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

import android.net.metrics.INetdEventListener;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.android.internal.annotations.VisibleForTesting;
import com.android.net.module.util.BpfRingbuf;
import com.android.net.module.util.SdkUtil;
import com.android.net.module.util.TcpConnectEvent;
import com.android.server.ConnectivityStatsLog;

import java.net.Inet6Address;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Logger for TCP metrics.
 * Listens to TCP connect events from BPF ring buffer.
 */
@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
public class TcpMetricsLogger {
    private static final String TAG = "TcpMetricsLogger";
    private static final int METRICS_SUBSAMPLING_FACTOR = 100;
    private static final boolean DBG = true;

    private final Handler mHandler;
    private final Dependencies mDeps;
    private final BpfRingbuf<TcpConnectEvent> mRingbuf;
    private final TcpConnectEvent mRecycleStruct = new TcpConnectEvent();
    private final Random mRandom = new Random();
    // netd_listener is registered during PHASE_SYSTEM_SERVICES_READY, which happens
    // after ConnectivityService is instantiated. Thus, we cannot fetch it in the
    // constructor and fetch it in start() instead.
    private INetdEventListener mNetdEventListener;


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

        /**
         * Get the INetdEventListener service.
         */
        @android.annotation.Nullable
        public INetdEventListener getNetdEventListener() {
            android.os.IBinder binder = com.android.net.module.util.CommonConnectivityJni
                    .waitForService("netd_listener");
            return INetdEventListener.Stub.asInterface(binder);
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
        mNetdEventListener = mDeps.getNetdEventListener();
        if (mNetdEventListener == null) {
            throw new IllegalStateException("Failed to get netd_listener service");
        }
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

    private void maybeLogToLogcat(TcpConnectEvent event) {
        if (!DBG) return;
        final int netId = (int) (event.fwmark & 0xffff);
        Log.d(TAG, "connect: uid=" + event.uid + " netId=" + netId
                + " dst=[" + event.daddr.getHostAddress() + "]:" + event.port
                + " latencyMs=" + event.latencyMs + " err=" + event.error);
    }

    private void maybeLogToNetdEventListener(TcpConnectEvent event) {
        if (!SdkUtil.isAtLeast26Q4()) return;
        try {
            final int netId = (int) (event.fwmark & 0xffff);
            mNetdEventListener.onConnectEvent(
                    netId,
                    event.error,
                    (int) event.latencyMs,
                    event.daddr.getHostAddress(),
                    event.port,
                    (int) event.uid);
        } catch (android.os.RemoteException e) {
            Log.e(TAG, "Failed to report connect event", e);
        }
    }

    private void maybeLogToMetrics(TcpConnectEvent event) {
        if (mRandom.nextInt(METRICS_SUBSAMPLING_FACTOR) != 0) return;
        final int transportType = 0; // TT_UNKNOWN for now, in the future try to get it from
                                     // NetworkCapabilities
        final boolean isIpv6 = event.daddr instanceof Inet6Address;
        ConnectivityStatsLog.write_non_chained(
                ConnectivityStatsLog.TCP_HANDSHAKE_REPORTED,
                (int) event.uid,
                null,
                (int) event.latencyMs,
                event.error,
                transportType,
                isIpv6);
    }

    private void onTcpConnectEvent(TcpConnectEvent event) {
        maybeLogToLogcat(event);
        maybeLogToNetdEventListener(event);
        maybeLogToMetrics(event);
    }
}
