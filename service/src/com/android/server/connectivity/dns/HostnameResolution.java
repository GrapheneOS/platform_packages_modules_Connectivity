/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.server.connectivity.dns;

import android.annotation.NonNull;
import android.net.DnsResolver;
import android.net.Network;
import android.os.CancellationSignal;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Encapsulates a hostname resolution.
 *
 * TODO: replace this simple implementation with code extracted from NetworkMonitor, handling
 *  timeouts in particular.
 */
public class HostnameResolution {
    /** Callback for HostnameResolution */
    public interface Callback {
        /** Called when a resolution is complete. */
        void onResolutionComplete(int netId, int configId, List<InetAddress> results);
    }

    private final Network mNetwork;
    private final int mConfigId;
    private final String mHostname;
    private final Executor mExecutor;
    private final Callback mCallback;
    private final DnsResolver mDnsResolver;
    private final List<InetAddress> mResults = new ArrayList<>();
    private int mPendingQueries;

    private CancellationSignal mCancelSignal = new CancellationSignal();

    /** Constructor */
    public HostnameResolution(Network network, int configId, String hostname,
            Executor executor, Callback callback, DnsResolver dnsResolver) {
        mNetwork = network;
        mConfigId = configId;
        mHostname = hostname;
        mExecutor = executor;
        mCallback = callback;
        mDnsResolver = dnsResolver;
    }

    private class ResolverCallback implements DnsResolver.Callback<List<InetAddress>> {
        private final CancellationSignal mCallbackSignal;

        private ResolverCallback(CancellationSignal callbackSignal) {
            mCallbackSignal = callbackSignal;
        }

        @Override
        public void onAnswer(@NonNull List<InetAddress> answer, int rcode) {
            if (mCallbackSignal.isCanceled()) {
                return;
            }
            handleAnswer(answer);
        }

        @Override
        public void onError(@NonNull DnsResolver.DnsException error) {
            if (mCallbackSignal.isCanceled()) {
                return;
            }
            handleAnswer(null);
        }
    }

    /** Start resolution */
    public void start() {
        mResults.clear();
        mPendingQueries = 2;

        mDnsResolver.query(mNetwork, mHostname, DnsResolver.TYPE_AAAA,
                DnsResolver.FLAG_NO_CACHE_LOOKUP,
                mExecutor, mCancelSignal, new ResolverCallback(mCancelSignal));

        mDnsResolver.query(mNetwork, mHostname, DnsResolver.TYPE_A,
                DnsResolver.FLAG_NO_CACHE_LOOKUP,
                mExecutor, mCancelSignal, new ResolverCallback(mCancelSignal));
    }

    private void handleAnswer(List<InetAddress> answer) {
        if (answer != null) {
            mResults.addAll(answer);
        }
        mPendingQueries--;
        if (mPendingQueries == 0) {
            mCallback.onResolutionComplete(mNetwork.getNetId(), mConfigId,
                    new ArrayList<>(mResults));
        }
    }

    /** Cancel resolution */
    public void cancel() {
        mCancelSignal.cancel();
        mCancelSignal = new CancellationSignal();
    }
}
