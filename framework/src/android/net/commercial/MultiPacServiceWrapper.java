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
import android.os.RemoteException;
import android.util.Log;

/**
 * Wrapper class over IMultiPacService to provide syntax sugar and easier usage.
 */
@Hide
public class MultiPacServiceWrapper {
    private static final String TAG = "MultiPacServiceWrapper";

    private final IConnectivityManager mConnectivityService;
    private IMultiPacService mMultiPacService;

    public MultiPacServiceWrapper(@NonNull IConnectivityManager connectivityService) {
        mConnectivityService = connectivityService;
    }

    private void fetchService() {
        // TODO(b/524183120): fetch MultiPacService binder via ConnectivityService.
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
        // TODO(b/524182541): implement logic of refetching MultiPacService binder when necessary.
        if (mMultiPacService == null) {
            Log.e(TAG, "MultiPacService binder is null/invalid");
            return null;
        }

        String response;
        try {
            response = mMultiPacService.resolvePacFile(pacKey, url);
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
