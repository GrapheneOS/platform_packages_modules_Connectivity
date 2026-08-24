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

package com.android.server.connectivity.dns;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.util.SparseArray;
import android.util.SparseIntArray;

import com.android.net.module.util.SharedLog;
import com.android.server.connectivity.DdrTracker;

import java.net.InetAddress;
import java.util.List;

/**
 * State associated with a specific network.
 */
class DnsNetworkState {
    public final int netId;
    @NonNull
    public final NetworkResolverParams params = new NetworkResolverParams();
    @Nullable
    public LinkProperties linkProperties;
    @NonNull
    public final SparseArray<NetworkConfigState> configStates = new SparseArray<>();
    @NonNull
    private final NetworkStateCallback mCb;
    @NonNull
    private final SharedLog mLog;

    DnsNetworkState(int netId, @NonNull NetworkStateCallback cb, @NonNull SharedLog log) {
        this.netId = netId;
        mCb = cb;
        mLog = log;
    }

    interface NetworkStateCallback {
        void notifyNetworkConfigUpdated(int netId, NetworkResolverParams params);
    }

    /** Parameters to use for querying on a network. */
    static class QueryParameters {
        @NonNull public final DnsConfig config;
        @NonNull public final List<InetAddress> serverAddresses;

        /** Constructs a new QueryParameters. */
        QueryParameters(DnsConfig config, List<InetAddress> serverAddresses) {
            this.config = config;
            this.serverAddresses = serverAddresses;
        }
    }

    /**
     * State associated with a specific DNS configuration on a network.
     */
    class NetworkConfigState {
        public final int configId;
        @NonNull
        public final DnsConfig config;
        @Nullable
        public QueryParameters queryParameters;
        @Nullable
        public DdrTracker ddrTracker;

        NetworkConfigState(int configId, @NonNull DnsConfig config) {
            this.configId = configId;
            this.config = config;
        }
    }

    void handleLinkPropertiesChange(LinkProperties lp, SparseIntArray deviceWideGroup) {
        linkProperties = lp;
        final boolean lpChanged = params.updateWithPrivateDnsConfig(lp, deviceWideGroup);
        if (!lpChanged) {
            return;
        }

        if (params.isComplete()) {
            mLog.log("Setting DNS servers for network " + netId + " to " + lp.getDnsServers());
            mCb.notifyNetworkConfigUpdated(netId, params);
        }
    }

    void handleNetworkCapabilitiesChange(NetworkCapabilities nc) {
        final boolean capChanged = params.updateWithNetworkCapabilities(nc);

        if (capChanged && params.isComplete()) {
            mCb.notifyNetworkConfigUpdated(netId, params);
            // TODO: Call flushVmDnsCache() to clear DNS cache.
        }
    }
}
