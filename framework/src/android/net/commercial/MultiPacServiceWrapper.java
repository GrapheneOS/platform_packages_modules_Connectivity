/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.net.commercial;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.IConnectivityManager;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

/**
 * Wrapper class over IMultiPacService to provide syntax sugar and easier usage.
 */
@Hide
public class MultiPacServiceWrapper {
    private static final String TAG = "MultiPacServiceWrapper";

    private final IConnectivityManager mConnectivityService;
    // This object may be accessed on different threads. volatile is necessary to enforce that all
    // threads read the last state of this variable and to prevent instruction reordering that can
    // cause incomplete object reads.
    private volatile IMultiPacService mMultiPacService;

    private final Object mLock = new Object();

    public MultiPacServiceWrapper(@NonNull IConnectivityManager connectivityService) {
        mConnectivityService = connectivityService;
    }

    /**
     * Retrieves a valid IMultiPacService instance in a thread-safe manner.
     * Uses double-checked locking: fast-path is lock-free; slow-path is synchronized.
     */
    @Nullable
    private IMultiPacService getOrRefetchService() {
        IMultiPacService service = mMultiPacService;

        if (!needToRefetchService(service)) {
            return service;
        }

        synchronized (mLock) {
            // Recheck inside lock in case another thread refetched while waiting.
            service = mMultiPacService;
            if (!needToRefetchService(service)) {
                return service;
            }

            Log.d(TAG, "MultiPacService binder is null/invalid. Refetching...");
            IBinder binder;
            try {
                binder = mConnectivityService.getMultiPacServiceBinder();
            } catch (RemoteException e) {
                Log.e(TAG, "Failed to fetch MultiPacService instance");
                mMultiPacService = null;
                return null;
            }

            IMultiPacService newService = IMultiPacService.Stub.asInterface(binder);
            if (needToRefetchService(newService)) {
                Log.e(TAG, "MultiPacService binder is null/invalid after refetch");
                mMultiPacService = null;
                return null;
            }
            mMultiPacService = newService;
            return newService;
        }
    }

    private static boolean needToRefetchService(@Nullable IMultiPacService service) {
        if (service == null) {
            return true;
        }
        IBinder binder = service.asBinder();
        return binder == null || !binder.isBinderAlive();
    }

    /**
     * Resolves proxy for the given URL.
     *
     * @param pacKey            PAC script identifier (PAC URL + optional network).
     * @param url               URL to resolve proxy for.
     * @return                  {@link String} resolution response or null if the resolution failed.
     */
    @Nullable
    public String resolvePacFile(@NonNull PacKey pacKey, @NonNull String url) {
        IMultiPacService multiPacService = getOrRefetchService();
        if (multiPacService == null) {
            Log.d(TAG, "MultiPacService binder is null after refetch");
            return null;
        }

        // Note that at this point multiPacService can't be null, as it's a variable local to this
        // thread (and it was checked against null in the lines above). The actual binder it refers
        // to can become dead as there are no locks for reading operations. In that case
        // DeadObjectException is thrown and the request is considered failed.
        String response;
        try {
            response = multiPacService.resolvePacFile(pacKey, url);
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to call MultiPacService: ", e);
            return null;
        }
        if (response == null) {
            Log.e(TAG, "PacProcessor failed to resolve PAC file");
        }
        return response;
    }
}
