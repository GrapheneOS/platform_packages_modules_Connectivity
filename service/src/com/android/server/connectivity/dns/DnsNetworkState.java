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

import static com.android.server.connectivity.dns.DnsConfig.PROTO_DOH;
import static com.android.server.connectivity.dns.DnsConfig.PROTO_DOT;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.DnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.text.TextUtils;
import android.util.SparseArray;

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
    private final DnsResolver mDnsResolverClient;
    @NonNull
    private final NetworkStateCallback mCb;
    @NonNull
    private final SharedLog mLog;
    @NonNull
    private final Handler mHandler;

    DnsNetworkState(int netId, @NonNull NetworkStateCallback cb, @NonNull Handler handler,
            @NonNull SharedLog log, @NonNull DnsResolver dnsResolverClient) {
        this.netId = netId;
        mCb = cb;
        mHandler = handler;
        mLog = log;
        mDnsResolverClient = dnsResolverClient;
    }

    interface NetworkStateCallback {
        void notifyNetworkResolverParamsUpdated(int netId, NetworkResolverParams params);

        void notifyQueryParametersUpdated(DnsNetworkState netState, int configId);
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
        @Nullable
        private final HostnameResolution mHostnameResolution;

        NetworkConfigState(int configId, @NonNull DnsConfig config) {
            this.configId = configId;
            this.config = config;
            // TODO: when adding DDR support, do not start resolution on DDR configs as DdrTracker
            // uses the DoT resolution results to ensure servers that match the private DNS setting
            // are used (see DdrTracker#getTargetNameIpAddresses)
            if (config.protocolType == PROTO_DOT || config.protocolType == PROTO_DOH) {
                final Network network =
                        new Network(netId).getPrivateDnsBypassingCopy();
                mHostnameResolution = new HostnameResolution(network, configId,
                        config.serverName, mHandler::post,
                        (n, c, results) -> handleResolutionComplete(results),
                        mDnsResolverClient);
            } else {
                mHostnameResolution = null;
            }
        }

        void restartResolution() {
            if (mHostnameResolution == null || TextUtils.isEmpty(config.serverName)) {
                return;
            }
            mLog.log("startResolution: netId=" + netId + ", configId=" + configId
                    + ", host=" + config.serverName);
            cancelActiveResolution();
            mHostnameResolution.start();
        }

        void cancelActiveResolution() {
            if (mHostnameResolution == null) {
                return;
            }
            mHostnameResolution.cancel();
        }

        void handleResolutionComplete(List<InetAddress> results) {
            mLog.log("handleResolutionComplete: netId=" + netId + ", configId=" + configId
                    + ", results=" + results);
            if (results.isEmpty()) {
                return;
            }
            queryParameters = new QueryParameters(config, results);

            if (params.isComplete()) {
                mCb.notifyNetworkResolverParamsUpdated(netId, params);
            }

            mCb.notifyQueryParametersUpdated(DnsNetworkState.this, configId);
        }
    }

    @NonNull
    NetworkConfigState getOrInitConfig(int configId, DnsConfig config) {
        NetworkConfigState cState = configStates.get(configId);
        if (cState == null) {
            cState = new NetworkConfigState(configId, config);
            configStates.put(configId, cState);
        }
        cState.restartResolution();
        return cState;
    }

    /**
     * Update NetworkConfigStates to reflect all configs that apply to the network.
     */
    void updateConfigStatesForNetwork(@NonNull SparseArray<DnsConfig> newConfigs) {
        // All configs in newConfigs apply to all networks, so make sure there is a configStates
        // entry for all newConfigs
        for (int i = configStates.size() - 1; i >= 0; i--) {
            final int configId = configStates.keyAt(i);
            if (!newConfigs.contains(configId)) {
                configStates.valueAt(i).cancelActiveResolution();
                configStates.removeAt(i);
            }
        }

        for (int i = 0; i < newConfigs.size(); i++) {
            final int configId = newConfigs.keyAt(i);
            if (!configStates.contains(configId)) {
                getOrInitConfig(configId, newConfigs.valueAt(i));
            }
        }
    }
    void handleLinkPropertiesChange(LinkProperties lp) {
        linkProperties = lp;
        // Note NetworkResolverParams is only updated with properties that are the same for all
        // UIDs: cleartext DNS server addresses in particular. Per-UID properties of the
        // LinkProperties like private DNS configuration are not used here.
        final boolean lpChanged = params.updateWithLinkProperties(lp);
        if (!lpChanged) {
            return;
        }

        mCb.notifyNetworkResolverParamsUpdated(netId, params);

        // Strict mode resolution needs to be restarted if resolver parameters like cleartext DNS
        // servers changed
        for (int i = 0; i < configStates.size(); i++) {
            NetworkConfigState cState = configStates.valueAt(i);
            cState.restartResolution();
        }
    }

    void handleNetworkCapabilitiesChange(NetworkCapabilities nc) {
        final boolean capChanged = params.updateWithNetworkCapabilities(nc);
        if (capChanged) {
            mCb.notifyNetworkResolverParamsUpdated(netId, params);
        }
    }

    void cancelAllOperations() {
        for (int i = 0; i < configStates.size(); i++) {
            configStates.valueAt(i).cancelActiveResolution();
        }
    }
}
