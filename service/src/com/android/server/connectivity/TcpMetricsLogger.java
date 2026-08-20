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

package com.android.server.connectivity;

import static android.net.BpfNetMapsConstants.TCP_METRICS_RINGBUF_PATH;

import android.os.Build;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.android.internal.annotations.VisibleForTesting;
import com.android.net.module.util.BpfRingbuf;
import com.android.net.module.util.TcpConnectEvent;

import java.util.function.Consumer;

/**
 * Logger for TCP metrics.
 * Listens to TCP connect events from BPF ring buffer.
 */
@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
public class TcpMetricsLogger {
    private static final String TAG = "TcpMetricsLogger";

    private final Handler mHandler;
    private final Dependencies mDeps;
    private final BpfRingbuf<TcpConnectEvent> mRingbuf;
    private final TcpConnectEvent mRecycleStruct = new TcpConnectEvent();

    /**
     * Dependencies class for testing.
     */
    public static class Dependencies {
        /**
         * Create a BpfRingbuf instance.
         */
        public BpfRingbuf<TcpConnectEvent> makeRingbuf(
                Handler handler, TcpConnectEvent recycleStruct,
                Consumer<TcpConnectEvent> callback) {
            try {
                return new BpfRingbuf<>(
                        TCP_METRICS_RINGBUF_PATH,
                        handler,
                        TcpConnectEvent.class,
                        recycleStruct,
                        callback);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to create BpfRingbuf", e);
            }
        }
    }

    public TcpMetricsLogger(Handler handler) {
        this(handler, new Dependencies());
    }

    @VisibleForTesting
    public TcpMetricsLogger(Handler handler, Dependencies deps) {
        mHandler = handler;
        mDeps = deps;
        mRingbuf = mDeps.makeRingbuf(mHandler, mRecycleStruct, this::onTcpConnectEvent);
    }

    /**
     * Start the logger.
     */
    public void start() {
        mHandler.post(() -> {
            mRingbuf.start();
            Log.i(TAG, "Started TCP metrics logger");
        });
    }

    /**
     * Stop the logger.
     */
    public void stop() {
        mHandler.post(() -> {
            mRingbuf.stop();
            Log.i(TAG, "Stopped TCP metrics logger");
        });
    }

    private void onTcpConnectEvent(TcpConnectEvent event) {
        // Do nothing for now.
        // In future, will be used to send to statsd and INetdEventListener.
    }

}
