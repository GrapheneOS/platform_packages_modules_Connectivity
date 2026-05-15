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

package com.android.server.connectivity.proxy;

import static android.content.pm.PackageManager.MATCH_SYSTEM_ONLY;

import static com.android.net.module.util.DeviceConfigUtils.TETHERING_MODULE_NAME;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.net.ProxyInfo;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;

import com.android.commercial.PacKey;
import com.android.multipacprocessor.IMultiPacService;
import com.android.net.module.util.HandlerUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * This class is responsible for coordinating the PAC script download and managing
 * the MultiPacService service. It keeps track of the PAC scripts that are currently in use and
 * ensures that the corresponding PAC components serving these scripts are running.
 *
 * @hide
 */
public class PacCoordinator {
    private static final String TAG = "PacCoordinator";

    private static final String MULTI_PAC_INTENT_ACTION =
            "com.android.server.connectivity.intent.service.MULTI_PAC_SERVICE";
    private static final String MULTI_PAC_SERVICE_NAME =
            "com.android.multipacprocessor.MultiPacService";

    private static final String CONNECTIVITY_RES_PKG_DIR = "/apex/" + TETHERING_MODULE_NAME + "/";

    private final Context mContext;
    private final Handler mConnectivityServiceHandler;
    private final PacDownloader mPacDownloader;

    private IMultiPacService mMultiPacService;

    private ServiceConnection mMultiPacServiceConnection;

    // The listener (MultiProxyTracker) that should be notified when the PAC script is downloaded
    // and set in PacProcessor for a certain entity.
    private final MultiPacProxyInstalledListener mListener;

    public PacCoordinator(
            Context context, Handler netThreadHandler, MultiPacProxyInstalledListener listener) {
        mContext = context;
        mConnectivityServiceHandler = netThreadHandler;
        mListener = listener;
        mPacDownloader = new PacDownloader();
    }

    /**
     * Binds to a MultiPacService instance (if not bound yet). Schedules PAC script download,
     * notifies MultiPacService to start a PacProcessor for the given PAC script. mListener will be
     * notified when the PAC setup is complete.
     */
    public void startServingPacScript(ProxyInfo proxy, Optional<Integer> netId) {
        ensureRunningOnHandlerThread();
        bindToMultiPacServiceIfNeeded();
        mPacDownloader.downloadPacScript(
                new PacKey(proxy.getPacFileUrl(), netId), this::onPacScriptDownloaded);
    }

    /**
     * Notifies MultiPacService to stop the PacProcessor for the given PAC script and (optionally)
     * network. Invoked by MultiProxyTracker when the PAC script is no longer be used.
     */
    public void stopServingPacScript(ProxyInfo proxy, Optional<Integer> netId) {
        ensureRunningOnHandlerThread();
        throw new UnsupportedOperationException("not implemented");
    }

    private void ensureRunningOnHandlerThread() {
        HandlerUtils.ensureRunningOnHandlerThread(mConnectivityServiceHandler);
    }

    /**
     * Get the name of the package that contains MultiPacService.
     *
     * @return the package name if exactly one matching package is found, otherwise empty.
     */
    private Optional<String> findMultiPacServicePackage() {
        final Intent intent = new Intent(MULTI_PAC_INTENT_ACTION);
        final List<ResolveInfo> pkgs =
                new ArrayList<>(
                        mContext.getPackageManager()
                                .queryIntentServices(intent, MATCH_SYSTEM_ONLY));
        pkgs.removeIf(
                pkg ->
                        !pkg.serviceInfo.applicationInfo.sourceDir.startsWith(
                                CONNECTIVITY_RES_PKG_DIR));
        if (pkgs.size() > 1) {
            Log.wtf(
                    TAG,
                    String.format(
                            "More than one package found for intent %s with service %s",
                            MULTI_PAC_INTENT_ACTION, MULTI_PAC_SERVICE_NAME));
            return Optional.empty();
        }
        if (pkgs.isEmpty()) {
            Log.wtf(
                    TAG,
                    String.format(
                            "No package found for intent %s with service %s",
                            MULTI_PAC_INTENT_ACTION, MULTI_PAC_SERVICE_NAME));
            return Optional.empty();
        }

        return Optional.of(pkgs.get(0).serviceInfo.packageName);
    }

    /**
     * Binds to MultiPacService instance.
     *
     * @param multiPacServiceIntent the intent to bind to MultiPacService.
     */
    private void startMultiPacService(Intent multiPacServiceIntent) {
        mMultiPacServiceConnection =
                new ServiceConnection() {
                    @Override
                    public void onServiceDisconnected(ComponentName component) {
                        ensureRunningOnHandlerThread();
                        Log.d(TAG, "MultiPacService is disconnected");
                    }

                    @Override
                    public void onServiceConnected(ComponentName component, IBinder binder) {
                        ensureRunningOnHandlerThread();
                        Log.d(TAG, "MultiPacService is connected");
                        mMultiPacService = IMultiPacService.Stub.asInterface(binder);
                        if (mMultiPacService == null) {
                            Log.e(TAG, "MultiPacService is null");
                        }
                    }
                };
        mContext.bindService(
                multiPacServiceIntent,
                // BIND_NOT_FOREGOUND is required to prevent PAC script from affecting the
                // system performance (for example, in a scenario where a script loops forever).
                Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND,
                mConnectivityServiceHandler::post,
                mMultiPacServiceConnection);
    }

    /** Binds to a MultiPacService instance (if not bound yet). */
    private void bindToMultiPacServiceIfNeeded() {
        if (mMultiPacServiceConnection != null) {
            // bindService was already called for MultiPacService.
            return;
        }

        Optional<String> multiPacPackageName = findMultiPacServicePackage();
        if (multiPacPackageName.isEmpty()) {
            throw new IllegalStateException("MultiPacService can't be found");
        }

        Intent intent = new Intent();
        intent.setClassName(multiPacPackageName.get(), MULTI_PAC_SERVICE_NAME);
        startMultiPacService(intent);
    }

    /**
     * Invoked by PacDownloader when a PAC script is downloaded.
     *
     * @param pacKey    PAC script identifier (URL and optional network ID).
     * @param pacScript the PAC script.
     */
    private void onPacScriptDownloaded(PacKey pacKey, String pacScript) {
        throw new UnsupportedOperationException("not implemented");
    }
}
