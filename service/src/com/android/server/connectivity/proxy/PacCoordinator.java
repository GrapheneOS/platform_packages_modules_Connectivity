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

import android.annotation.Hide;
import android.annotation.Nullable;
import android.annotation.RequiresNoPermission;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.net.Network;
import android.net.ProxyInfo;
import android.net.commercial.IMultiPacService;
import android.net.commercial.IPacProcessorStartedCallback;
import android.net.commercial.PacKey;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.ArrayMap;
import android.util.Log;

import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.util.IndentingPrintWriter;
import com.android.net.module.util.HandlerUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * This class is responsible for coordinating the PAC script download and managing
 * the MultiPacService service. It keeps track of the PAC scripts that are currently in use and
 * ensures that the corresponding PAC components serving these scripts are running.
 */
@Hide
public class PacCoordinator {
    private static final String TAG = "PacCoordinator";

    private static final String MULTI_PAC_INTENT_ACTION =
            "com.android.server.connectivity.intent.service.MULTI_PAC_SERVICE";

    private static final String CONNECTIVITY_RES_PKG_DIR = "/apex/" + TETHERING_MODULE_NAME + "/";

    private final Context mContext;
    private final Handler mConnectivityServiceHandler;
    private final PacDownloader mPacDownloader;

    // mMultiPacService is only updated on the mConnectivityServiceHandler thread, but it's read
    // from binder threads via getMultiPacServiceBinder(). volatile keyword is needed to establish
    // the happens-before ordering of the events on mMultiPacService.
    private volatile IMultiPacService mMultiPacService;

    private ServiceConnection mMultiPacServiceConnection;

    // The listener (MultiProxyTracker) that should be notified when the PAC script is downloaded
    // and set in PacProcessor for a certain entity.
    private final MultiPacProxyInstalledListener mListener;

    /**
     * Dependencies of PacCoordinator, for injection in tests.
     */
    public static class Dependencies {
        @VisibleForTesting
        PacDownloader createPacDownloader() {
            return new PacDownloader();
        }
    }

    // A map that stores information about the status of a certain PAC key. An entry for a PAC
    // script is created in this map when that script is downloaded.
    // Strictly speaking, this is suboptimal since we may download the same PAC script multiple
    // times (if it's requested on different networks). However, this doesn't seem to be a common
    // use case, and we can optimize for it later.
    private final Map<PacKey, PacData> mPacData = new ArrayMap<>();

    public PacCoordinator(Context context, Handler connectivityServiceHandler,
            MultiPacProxyInstalledListener listener) {
        this(context, connectivityServiceHandler, listener, new Dependencies());
    }

    @VisibleForTesting
    PacCoordinator(Context context, Handler connectivityServiceHandler,
            MultiPacProxyInstalledListener listener, Dependencies deps) {
        mContext = context;
        mConnectivityServiceHandler = connectivityServiceHandler;
        mListener = listener;
        mPacDownloader = deps.createPacDownloader();
    }

    /**
     * Binds to a MultiPacService instance (if not bound yet). Schedules PAC script download,
     * notifies MultiPacService to start a PacProcessor for the given PAC script. mListener will be
     * notified when the PAC setup is complete.
     */
    public void startServingPacScript(ProxyInfo proxy, Network network) {
        ensureRunningOnHandlerThread();
        bindToMultiPacServiceIfNeeded();

        PacKey pacKey = new PacKey(proxy.getPacFileUrl(), network);

        if (!mPacData.containsKey(pacKey)) {
            mPacData.put(pacKey, new PacData());
            maybeDownloadScript(pacKey);
        } else {
            maybeRenotifyListener(pacKey);
        }
    }

    /**
     * Notifies MultiPacService to stop the PacProcessor for the given PAC script and network.
     * Invoked by MultiProxyTracker when the PAC script is no longer being used.
     */
    public void stopServingPacScript(ProxyInfo proxy, Network network) {
        ensureRunningOnHandlerThread();

        PacKey pacKey = new PacKey(proxy.getPacFileUrl(), network);

        PacData removedEntry = mPacData.remove(pacKey);
        if (removedEntry != null && mMultiPacService != null) {
            try {
                mMultiPacService.stopPacProcessor(pacKey);
            } catch (RemoteException e) {
                Log.e(TAG, "Unable to stop a PacProcessor for PAC key: " + pacKey, e);
            }
        }
    }

    private void ensureRunningOnHandlerThread() {
        HandlerUtils.ensureRunningOnHandlerThread(mConnectivityServiceHandler);
    }

    /**
     * Get the component name of the package that contains MultiPacService.
     *
     * @return the component name if exactly one matching package is found, otherwise empty.
     */
    private Optional<ComponentName> findMultiPacServiceComponent() {
        final Intent intent = new Intent(MULTI_PAC_INTENT_ACTION);
        final List<ResolveInfo> pkgs = new ArrayList<>(
                mContext.getPackageManager().queryIntentServices(intent, MATCH_SYSTEM_ONLY));
        pkgs.removeIf(pkg -> !pkg.serviceInfo.applicationInfo.sourceDir.startsWith(
                CONNECTIVITY_RES_PKG_DIR));
        if (pkgs.size() > 1) {
            Log.wtf(TAG, String.format("More than one package found for intent %s",
                    MULTI_PAC_INTENT_ACTION));
            return Optional.empty();
        }
        if (pkgs.isEmpty()) {
            Log.wtf(TAG, String.format("No package found for intent %s",
                    MULTI_PAC_INTENT_ACTION));
            return Optional.empty();
        }

        final ComponentName component = new ComponentName(
                pkgs.get(0).serviceInfo.packageName,
                pkgs.get(0).serviceInfo.name);
        return Optional.of(component);
    }

    /**
     * Binds to MultiPacService instance.
     *
     * @param multiPacServiceIntent the intent to bind to MultiPacService.
     */
    private void startMultiPacService(Intent multiPacServiceIntent) {
        mMultiPacServiceConnection = new ServiceConnection() {
            @Override
            public void onServiceDisconnected(ComponentName component) {
                ensureRunningOnHandlerThread();
                mMultiPacService = null;
                Log.d(TAG, "MultiPacService is disconnected");
            }

            // TODO(b/538036956): implement onBindingDied method.

            @Override
            public void onServiceConnected(ComponentName component, IBinder binder) {
                ensureRunningOnHandlerThread();
                Log.d(TAG, "MultiPacService is connected");
                mMultiPacService = IMultiPacService.Stub.asInterface(binder);
                if (mMultiPacService == null) {
                    Log.e(TAG, "No MultiPacService binder");
                    return;
                }

                // Start a PAC processor for all the PAC scripts that were downloaded while
                // the service was not connected.
                // TODO(b/502460840): verify that MultiPacService crashes are correctly handled.
                for (Map.Entry<PacKey, PacData> entry : mPacData.entrySet()) {
                    PacKey pacKey = entry.getKey();
                    PacData pacDataEntry = entry.getValue();
                    if (pacDataEntry.getState() == PacData.State.INIT
                            || pacDataEntry.getState() == PacData.State.DOWNLOADING_SCRIPT) {
                        // The PAC script is not downloaded yet. The PacProcessor will be
                        // started in the event handler when the script is downloaded.
                        continue;
                    }
                    try {
                        PacProcessorStartedCallback callback = new PacProcessorStartedCallback(
                                pacKey);
                        mMultiPacService.startPacProcessor(pacKey, pacDataEntry.getPacScript(),
                                callback);
                    } catch (RemoteException e) {
                        Log.e(TAG, "Unable to start a new PacProcessor for PAC key: "
                                + pacKey.toString(), e);
                    }
                }
            }
        };
        mContext.bindService(multiPacServiceIntent,
                // BIND_NOT_FOREGOUND is required to prevent PAC script from affecting the
                // system performance (for example, in a scenario where a script loops forever).
                Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND,
                mConnectivityServiceHandler::post, mMultiPacServiceConnection);
    }

    /** Binds to a MultiPacService instance (if not bound yet). */
    private void bindToMultiPacServiceIfNeeded() {
        ensureRunningOnHandlerThread();
        if (mMultiPacServiceConnection != null) {
            // bindService was already called for MultiPacService.
            return;
        }

        Optional<ComponentName> multiPacComponent = findMultiPacServiceComponent();
        // TODO (b/473491360): can't use isEmpty here, since it's not support in the Connectivity
        //  module minimum API version. We can probably get rid of Optionals in general.
        if (!multiPacComponent.isPresent()) {
            throw new IllegalStateException("MultiPacService can't be found");
        }

        Intent intent = new Intent();
        intent.setComponent(multiPacComponent.get());
        startMultiPacService(intent);
    }

    /**
     * Invoked by PacDownloader when a PAC script is downloaded.
     *
     * @param pacKey    PAC script identifier (PAC URL + network).
     * @param pacScript the PAC script.
     */
    private void onPacScriptDownloaded(PacKey pacKey, String pacScript) {
        mConnectivityServiceHandler.post(() -> handleScriptDownloaded(pacKey, pacScript));
    }

    private class PacProcessorStartedCallback extends IPacProcessorStartedCallback.Stub {
        private final PacKey mPacKey;

        PacProcessorStartedCallback(PacKey pacKey) {
            mPacKey = pacKey;
        }

        @Override
        @RequiresNoPermission
        public void onPacProcessorStarted() {
            mConnectivityServiceHandler.post(() -> handlePacProcessorStarted(mPacKey));
        }
    }

    private void maybeDownloadScript(PacKey pacKey) {
        ensureRunningOnHandlerThread();
        PacData entry = mPacData.get(pacKey);
        if (entry == null) {
            return;
        }

        if (entry.getState() != PacData.State.INIT) {
            // TODO(b/502460386): there should be more states allowed when the PAC redownloads
            // are implemented.
            logUnexpectedState(PacData.State.INIT, entry.getState());
            return;
        }

        // TODO(b/502460386): schedule PAC redownloads both periodically and when the
        // download failed.
        entry.setState(PacData.State.DOWNLOADING_SCRIPT);
        mPacDownloader.downloadPacScript(pacKey, PacCoordinator.this::onPacScriptDownloaded);
    }

    private void handleScriptDownloaded(PacKey pacKey, String pacScript) {
        ensureRunningOnHandlerThread();
        PacData entry = mPacData.get(pacKey);
        if (entry == null) {
            // This situation can happen when stopServingPacScript() is called while PAC script is
            // being downloaded. In this case, there's nothing to be done after the script is
            // downloaded.
            return;
        }
        if (entry.getState() != PacData.State.DOWNLOADING_SCRIPT) {
            logUnexpectedState(PacData.State.DOWNLOADING_SCRIPT, entry.getState());
            return;
        }

        // Start a new PAC processor when the PAC script is downloaded.
        entry.setPacScript(pacScript);
        entry.setState(PacData.State.STARTING_PAC_PROCESSOR);

        if (mMultiPacService == null) {
            // A PAC processor will be started when the service connects.
            return;
        }

        try {
            PacProcessorStartedCallback callback = new PacProcessorStartedCallback(pacKey);
            mMultiPacService.startPacProcessor(pacKey, entry.getPacScript(), callback);
        } catch (RemoteException e) {
            // TODO (b/514696356): handle PacProcessor creation crashes.
            Log.e(TAG, "Unable to start a new PacProcessor for PAC script: "
                    + entry.getPacScript(), e);
        }
    }

    private void handlePacProcessorStarted(PacKey pacKey) {
        ensureRunningOnHandlerThread();
        PacData entry = mPacData.get(pacKey);
        if (entry == null) {
            return;
        }

        if (entry.getState() != PacData.State.STARTING_PAC_PROCESSOR) {
            logUnexpectedState(PacData.State.STARTING_PAC_PROCESSOR, entry.getState());
            return;
        }

        // Notify listeners when a PAC processor is started for the PAC script.
        mListener.onPacProxyInstalled(pacKey, entry.getPacScript());
        entry.setState(PacData.State.DONE);
    }

    private void maybeRenotifyListener(PacKey pacKey) {
        ensureRunningOnHandlerThread();
        PacData entry = mPacData.get(pacKey);
        if (entry == null) {
            return;
        }

        // Only renotify the listener if PAC script is ready to be used.
        if (entry.getState() != PacData.State.DONE) {
            return;
        }

        mListener.onPacProxyInstalled(pacKey, entry.getPacScript());
    }

    private void logUnexpectedState(PacData.State expectedState, PacData.State realState) {
        Log.e(TAG, "Unexpected state. Expected " + expectedState + " but got " + realState);
    }

    /**
     * Get the binder for MultiPacService.
     */
    @Nullable
    public IBinder getMultiPacServiceBinder() {
        final IMultiPacService service = mMultiPacService;
        return service != null ? service.asBinder() : null;
    }

    /**
     * Dumps the internal state of PacCoordinator for diagnostics.
     */
    public void dump(IndentingPrintWriter pw) {
        pw.println("PacCoordinator:");
        pw.increaseIndent();
        pw.println("MultiPacService connection: " + (mMultiPacServiceConnection != null ? "bound"
                : "unbound"));
        pw.println("MultiPacService binder: " + (mMultiPacService != null ? "available" : "null"));
        pw.println("PAC scripts count: " + mPacData.size());
        if (!mPacData.isEmpty()) {
            pw.increaseIndent();
            for (Map.Entry<PacKey, PacData> entry : mPacData.entrySet()) {
                pw.println(entry.getKey() + " -> state=" + entry.getValue().getState());
            }
            pw.decreaseIndent();
        }
        pw.decreaseIndent();
    }
}
