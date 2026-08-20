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

package com.android.multipacprocessor;

import android.annotation.Hide;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.NetworkStack;
import android.net.commercial.IMultiPacService;
import android.net.commercial.IPacProcessorStartedCallback;
import android.net.commercial.PacKey;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;
import android.webkit.PacProcessor;

import com.android.internal.annotations.VisibleForTesting;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * This class is responsible for running WebView PacProcessors.
 */
@Hide
public class MultiPacService extends Service {
    private static final String TAG = "MultiPacService";

    private final Map<PacKey, PacProcessor> mPacProcessors = new ConcurrentHashMap<>();
    private final MultiPacServiceStub mStub = new MultiPacServiceStub();
    private final ExecutorService mExecutor = sDeps.createExecutor();

    private static Dependencies sDeps = new Dependencies();

    public static class Dependencies {
        @VisibleForTesting
        ExecutorService createExecutor() {
            return Executors.newSingleThreadExecutor(
                    r -> new Thread(r, "MultiPacServiceThread"));
        }

        @VisibleForTesting
        void checkNetworkStackPermission(Context context) {
            context.enforceCallingPermission(
                    NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK,
                    "Only callers with MAINLINE_NETWORK_STACK permission can call "
                            + "startPacProcessor");
        }
    }

    @VisibleForTesting
    static void setDependenciesForTest(Dependencies deps) {
        sDeps = deps;
    }

    @Override
    public void onCreate() {
        super.onCreate();
    }

    @Override
    public void onDestroy() {
        // TODO(b/525734195): figure out if need to wait for the running tasks to finish.
        mExecutor.shutdown();
        Iterator<Map.Entry<PacKey, PacProcessor>> it = mPacProcessors.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<PacKey, PacProcessor> entry = it.next();
            PacProcessor processor = entry.getValue();
            synchronized (processor) {
                processor.release();
                it.remove();
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mStub;
    }

    private class MultiPacServiceStub extends IMultiPacService.Stub {

        @Override
        public void startPacProcessor(
                PacKey pacKey, String pacScript, IPacProcessorStartedCallback callback) {
            sDeps.checkNetworkStackPermission(MultiPacService.this);

            Log.d(TAG, "startPacProcessor: " + pacKey);
            verifyStartPacProcessorInputs(pacKey, pacScript, callback);

            mExecutor.execute(() -> {
                PacProcessor pacProcessor = PacProcessor.createInstance();
                // TODO (b/525725600): figure out if we need to call `setNetwork` on the
                //  `PacProcessor` instance.
                if (pacProcessor.setProxyScript(pacScript)) {
                    PacProcessor oldProcessor = mPacProcessors.put(pacKey, pacProcessor);
                    if (oldProcessor != null) {
                        Log.d(TAG, "Replacing old PacProcessor for " + pacKey);
                        synchronized (oldProcessor) {
                            // Releasing this instance is safe, because the `findProxyForUrl` method
                            // is invoked on a PacProcessor instance only after verifying that it's
                            // still present in the map (this check is done in the synchronised
                            // block).
                            oldProcessor.release();
                        }
                    }
                    try {
                        callback.onPacProcessorStarted();
                    } catch (RemoteException e) {
                        Log.e(TAG, "Failed to call callback", e);
                    }
                } else {
                    Log.e(TAG, "Failed to set proxy script for " + pacKey);
                    pacProcessor.release();

                    // Even if creation of the new `PacProcessor` fails, we need to remove the old
                    // `PacProcessor` for the given key. Obsolete PAC components should not be used.
                    mPacProcessors.remove(pacKey);
                }
                // TODO(b/514696356): report an error (probably invoking `callback` with some
                //  arguments) if `PacProcessor` creation fails.
            });
        }

        @Override
        public void stopPacProcessor(PacKey pacKey) {
            sDeps.checkNetworkStackPermission(MultiPacService.this);

            Log.d(TAG, "stopPacProcessor: " + pacKey);
            Objects.requireNonNull(pacKey, "pacKey must not be null");

            mExecutor.execute(() -> {
                PacProcessor pacProcessor = mPacProcessors.remove(pacKey);
                if (pacProcessor == null) {
                    Log.d(TAG, "No PacProcessor to stop for " + pacKey);
                    return;
                }
                synchronized (pacProcessor) {
                    pacProcessor.release();
                }
                Log.d(TAG, "Released PacProcessor for " + pacKey);
            });
        }

        @Override
        public String resolvePacFile(PacKey pacKey, String url) {
            // Unlike other methods, resolvePacFile is intended to be called from application
            // processes. Thus, no permissions should be checked to allow calling this method.

            verifyPacResolutionInputs(pacKey, url);

            // Loop is needed to handle concurrent replacement or removal of the PacProcessor.
            // We fetch the processor unsynchronised, and then verify it is still active
            // once we acquire the lock, retrying if it was replaced or removed in the meantime.
            while (true) {
                PacProcessor pacProcessor = mPacProcessors.get(pacKey);
                if (pacProcessor == null) {
                    throw new IllegalStateException("No PacProcessor found for " + pacKey);
                }
                synchronized (pacProcessor) {
                    if (mPacProcessors.get(pacKey) == pacProcessor) {
                        return pacProcessor.findProxyForUrl(url);
                    }
                    Log.d(TAG, "PacProcessor with the key " + pacKey
                            + " was replaced, retrying lookup");
                }
            }
        }

        private void verifyStartPacProcessorInputs(PacKey pacKey, String pacScript,
                IPacProcessorStartedCallback callback) {
            Objects.requireNonNull(pacKey, "pacKey must not be null");
            Objects.requireNonNull(pacScript, "pacScript must not be null");
            Objects.requireNonNull(callback, "callback must not be null");
        }

        private void verifyPacResolutionInputs(PacKey pacKey, String urlString)
                throws IllegalArgumentException {
            Objects.requireNonNull(pacKey, "pacKey must not be null");
            Objects.requireNonNull(urlString, "url must not be null");

            URL url;
            try {
                url = new URL(urlString);
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("Invalid URL was passed");
            }

            String host = url.getHost();
            Objects.requireNonNull(host, "invalid host");
            // Check for characters that could be used for an injection attack.
            for (int i = 0; i < host.length(); ++i) {
                char c = host.charAt(i);
                // TODO(b/525745742): right now this blocks IPv6 hosts, since they may contain `:`,
                //  `[` and `]`. We need to figure out if it's okay to just allow these characters
                //  or more sophisticated check is required.
                //  Additionally, we probably need to sanitize the URL better. See more information
                //  in the related bug.
                if (!Character.isLetterOrDigit(c) && (c != '.') && (c != '-')) {
                    throw new IllegalArgumentException("Invalid host was passed");
                }
            }
        }
    }
}
