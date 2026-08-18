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

import static android.net.ConnectivitySettingsManager.DNS_RESOLVER_MAX_SAMPLES;
import static android.net.ConnectivitySettingsManager.DNS_RESOLVER_MIN_SAMPLES;
import static android.net.ConnectivitySettingsManager.DNS_RESOLVER_SAMPLE_VALIDITY_SECONDS;
import static android.net.ConnectivitySettingsManager.DNS_RESOLVER_SUCCESS_THRESHOLD_PERCENT;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_DEFAULT_MODE;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OFF;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_SPECIFIER;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.ConnectivitySettingsManager;
import android.net.IDnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.resolv.aidl.DnsHealthEventParcel;
import android.net.resolv.aidl.Nat64PrefixEventParcel;
import android.net.resolv.unstable.ConfigPriority;
import android.net.resolv.unstable.QueryParamsAssignmentParcel;
import android.net.resolv.unstable.QueryParamsParcel;
import android.net.resolv.unstable.ResolverParamsParcel;
import android.net.shared.PrivateDnsConfig;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;

import com.android.internal.annotations.VisibleForTesting;
import com.android.net.module.util.SharedLog;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Service to manage DNS configurations, supporting multi-user Private DNS.
 *
 * @hide
 */
public class DnsConfigService extends BaseDnsConfigService {
    private static final String TAG = DnsConfigService.class.getSimpleName();

    /** User ID representing the device-wide (global) configuration. */
    public static final int USER_ID_DEVICE_WIDE = -1;

    /** Config ID reserved for the cleartext configuration. */
    @VisibleForTesting
    public static final int CONFIG_ID_CLEARTEXT = 1;

    /* Defaults for resolver parameters. */
    private static final int DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS = 1800;
    private static final int DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT = 25;
    private static final int DNS_RESOLVER_DEFAULT_MIN_SAMPLES = 8;
    private static final int DNS_RESOLVER_DEFAULT_MAX_SAMPLES = 64;
    private static final int DNS_RESOLVER_BASE_TIMEOUT_MSEC = 3000;
    private static final int DNS_RESOLVER_RETRY_COUNT = 2;

    /** Callback interface for DnsConfigService to notify ConnectivityService of events. */
    public interface Callbacks {
        /** Called when device-global private DNS server validation status changes. */
        void onPrivateDnsValidationStatusChanged(int netId);

        /**
         * Called when the device default private DNS configuration changes, so NetworkMonitor must
         * be notified.
         */
        void onDeviceDefaultPrivateDnsConfigChanged(@NonNull PrivateDnsConfig cfg);

        /** Called when DNS health events are received. */
        void onDnsHealthEvent(@NonNull DnsHealthEventParcel event);

        /** Called when a NAT64 prefix is resolved. */
        void onNat64PrefixEvent(@NonNull Nat64PrefixEventParcel event);
    }

    /** Dependencies of DnsConfigService, for injection in tests. */
    public static class Dependencies {
        public boolean shouldSetBaseTimeout() {
            return com.android.tethering.flags.Flags.dnsManagerSetBaseTimeout();
        }
    }


    /** Mutable helper to track per-network resolver parameters before building parcel. */
    private static class NetworkResolverParams {
        public int sampleValiditySeconds = DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS;
        public int successThreshold = DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT;
        public int minSamples = DNS_RESOLVER_DEFAULT_MIN_SAMPLES;
        public int maxSamples = DNS_RESOLVER_DEFAULT_MAX_SAMPLES;
        public int baseTimeoutMsec = 0;
        public int retryCount = 0;
        public String[] domains = new String[0];
        public String[] interfaceNames = new String[0];
        public int[] transportTypes = new int[0];
        public boolean meteredNetwork = false;
        public String[] cleartextServers = null;
        // TODO: Currently configGroup only supports device-wide configuration.
        // Upgrade to support multi-user configuration.
        public SparseIntArray configGroup = null;

        ResolverParamsParcel toParcel() {
            return new ResolverParamsParcel(
                    sampleValiditySeconds,
                    successThreshold,
                    minSamples,
                    maxSamples,
                    baseTimeoutMsec,
                    retryCount,
                    domains,
                    interfaceNames,
                    transportTypes,
                    meteredNetwork);
        }
    }

    /** Parameters to use for querying on a network. */
    private static class QueryParameters {
        @NonNull public final DnsConfig config;
        @NonNull public final List<InetAddress> serverAddresses;

        /** Constructs a new QueryParameters. */
        QueryParameters(DnsConfig config, List<InetAddress> serverAddresses) {
            this.config = config;
            this.serverAddresses = serverAddresses;
        }
    }

    /** Helper class for tracking Discovery of Designated Resolvers (DDR). */
    private static class DdrTracker {}

    /** Map of configId to DnsConfig. */
    private final SparseArray<DnsConfig> mConfigs = new SparseArray<>();

    /** Map of userId to active protocol group (protocolType -> configId). */
    private final SparseArray<SparseIntArray> mUserConfigs = new SparseArray<>();

    /** State associated with a specific DNS configuration on a network. */
    private static class NetworkConfigState {
        public final int netId;
        public final int configId;
        @NonNull public final DnsConfig config;
        @Nullable public QueryParameters queryParameters;
        @Nullable public DdrTracker ddrTracker;
        @Nullable public CancellationSignal activeResolution;

        NetworkConfigState(int netId, int configId, @NonNull DnsConfig config) {
            this.netId = netId;
            this.configId = configId;
            this.config = config;
        }
    }

    /** State associated with a specific network. */
    private static class NetworkState {
        public final int netId;
        @NonNull public final NetworkResolverParams params = new NetworkResolverParams();
        @Nullable public LinkProperties linkProperties;
        @NonNull public final SparseArray<NetworkConfigState> configStates = new SparseArray<>();

        NetworkState(int netId) {
            this.netId = netId;
        }
    }

    /** Map of netId to active NetworkState. */
    private final SparseArray<NetworkState> mNetworkStates = new SparseArray<>();

    // The configId for cleartext (private DNS mode OFF) is hardcoded to CONFIG_ID_CLEARTEXT.
    // Dynamic config IDs for other configurations start from CONFIG_ID_CLEARTEXT + 1.
    private int mNextConfigId = CONFIG_ID_CLEARTEXT + 1;

    @NonNull private final Callbacks mCallbacks;
    @NonNull private final Handler mHandler;
    @NonNull private final SharedLog mLog;
    @NonNull private final SettingsObserver mSettingsObserver;
    @NonNull private final IDnsResolver mDnsResolver;
    @NonNull private final Dependencies mDeps;

    private int mSampleValidity;
    private int mSuccessThreshold;
    private int mMinSamples;
    private int mMaxSamples;

    public static Uri[] getPrivateDnsSettingsUris() {
        return new Uri[] {
            Settings.Global.getUriFor(PRIVATE_DNS_DEFAULT_MODE),
            Settings.Global.getUriFor(PRIVATE_DNS_MODE),
            Settings.Global.getUriFor(PRIVATE_DNS_SPECIFIER),
        };
    }

    /**
     * Constructs a new DnsConfigService.
     *
     * @param context the application context.
     * @param callbacks the callback to notify ConnectivityService of events.
     * @param looper the looper for the handler thread.
     * @param dnsResolver the DNS resolver service interface.
     * @param deps the dependencies for testing and configuration.
     */
    public DnsConfigService(
            @NonNull Context context,
            @NonNull Callbacks callbacks,
            @NonNull Looper looper,
            @NonNull IDnsResolver dnsResolver,
            @NonNull Dependencies deps) {
        super(context);
        mCallbacks = callbacks;
        mHandler = new Handler(looper);
        mLog = new SharedLog(/* maxRecords= */ 20, TAG);
        mDnsResolver = dnsResolver;
        mDeps = deps;

        mSettingsObserver = new SettingsObserver(mHandler);
        mHandler.post(() -> {
            // Pre-populate cleartext config at ID CONFIG_ID_CLEARTEXT
            mConfigs.put(CONFIG_ID_CLEARTEXT, DnsConfig.CLEARTEXT_CONFIG);

            // Initialize device-wide config group
            handleGlobalSettingsChanged();

            mSettingsObserver.observe();
        });
    }

    private class SettingsObserver extends ContentObserver {
        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            final ContentResolver r = mContext.getContentResolver();
            for (Uri uri : getPrivateDnsSettingsUris()) {
                r.registerContentObserver(uri, /* notifyForDescendants= */ false, this);
            }
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            handleSettingsChanged(uri);
        }
    }

    private void handleSettingsChanged(Uri uri) {
        mLog.log("Settings changed: uri=" + uri);
        handleGlobalSettingsChanged();
    }

    private void handleGlobalSettingsChanged() {
        final List<DnsConfig> newConfigs = readLegacyGlobalDnsConfigs();
        mLog.log("Global settings changed, new configs: " + newConfigs);
        updateUserConfigGroup(USER_ID_DEVICE_WIDE, newConfigs);

        // Update DNS configurations for all connected networks
        for (int i = 0; i < mNetworkStates.size(); i++) {
            final int netId = mNetworkStates.keyAt(i);
            onPrivateDnsConfigChanged(netId);
        }

        final PrivateDnsConfig privateDnsConfig = getPrivateDnsConfig();
        mCallbacks.onDeviceDefaultPrivateDnsConfigChanged(privateDnsConfig);
    }

    @NonNull
    private List<DnsConfig> readLegacyGlobalDnsConfigs() {
        final int mode = ConnectivitySettingsManager.getPrivateDnsMode(mContext);
        if (PRIVATE_DNS_MODE_OFF == mode) {
            return List.of(DnsConfig.CLEARTEXT_CONFIG);
        } else if (PRIVATE_DNS_MODE_PROVIDER_HOSTNAME == mode) {
            final String specifier =
                    ConnectivitySettingsManager.getPrivateDnsHostname(mContext);
            final String hostname = (specifier != null) ? specifier : "";
            return List.of(new DnsConfig(DnsConfig.PROTO_DOT, hostname, 0, null));
        } else {
            return List.of(DnsConfig.CLEARTEXT_CONFIG, DnsConfig.OPPORTUNISTIC_DOT_CONFIG);
        }
    }

    private void updateUserConfigGroup(int userId, List<DnsConfig> newConfigs) {
        final SparseIntArray newGroup = new SparseIntArray();

        for (DnsConfig config : newConfigs) {
            int configId = findConfigId(config);
            if (configId == -1) {
                configId = generateNewConfigId();
                mConfigs.put(configId, config);
            }
            newGroup.put(config.protocolType, configId);
        }

        mUserConfigs.put(userId, newGroup);
        mLog.log("User " + userId + " associated with new config group " + newGroup);
    }

    private int findConfigId(DnsConfig dnsConfig) {
        for (int i = 0; i < mConfigs.size(); i++) {
            final DnsConfig config = mConfigs.valueAt(i);
            if (Objects.equals(config, dnsConfig)) {
                return mConfigs.keyAt(i);
            }
        }
        return -1;
    }

    private int generateNewConfigId() {
        return mNextConfigId++;
    }

    private static PrivateDnsConfig toPrivateDnsConfig(
            SparseIntArray group, SparseArray<DnsConfig> configs) {
        if (group == null
                || group.size() == 0
                || (group.size() == 1 && group.keyAt(0) == DnsConfig.PROTO_CLEARTEXT)) {
            return new PrivateDnsConfig();
        }

        int dotConfigId = group.get(DnsConfig.PROTO_DOT, -1);
        int dohConfigId = group.get(DnsConfig.PROTO_DOH, -1);
        if (dotConfigId == -1 && dohConfigId == -1) {
            return new PrivateDnsConfig();
        }
        DnsConfig dotConfig = (dotConfigId != -1) ? configs.get(dotConfigId) : null;
        DnsConfig dohConfig = (dohConfigId != -1) ? configs.get(dohConfigId) : null;
        if (dotConfigId != -1 && dotConfig == null) {
            throw new IllegalStateException("Config ID " + dotConfigId + " not found in configs");
        }
        if (dohConfigId != -1 && dohConfig == null) {
            throw new IllegalStateException("Config ID " + dohConfigId + " not found in configs");
        }

        final boolean strictMode = (dotConfig != null) && !TextUtils.isEmpty(dotConfig.serverName);
        final int mode =
                strictMode ? PRIVATE_DNS_MODE_PROVIDER_HOSTNAME : PRIVATE_DNS_MODE_OPPORTUNISTIC;
        final String hostname = strictMode ? dotConfig.serverName : "";

        final String dohName = (dohConfig != null) ? dohConfig.serverName : "";
        final String dohPath = (dohConfig != null) ? dohConfig.dohPath : null;
        final int dohPort = (dohConfig != null) ? dohConfig.port : -1;

        return new PrivateDnsConfig(
                mode,
                hostname,
                null,
                false /* ddrEnabled */,
                dohName,
                null,
                dohPath,
                dohPort);
    }

    /** Called when a network is removed from the system. */
    @Override
    public void removeNetwork(@NonNull Network network) {
        // TODO: Move the call to mDnsResolver.destroyNetworkCache from ConnectivityService to here.
        final int netId = network.getNetId();
        mNetworkStates.remove(netId);
    }

    /** Called when capabilities of a network change. */
    @Override
    public void onCapabilitiesChanged(int netId, @NonNull NetworkCapabilities nc) {
        final NetworkState state = getOrCreateNetworkState(netId);
        final NetworkResolverParams params = state.params;
        if (updateWithNetworkCapabilities(params, nc) && isComplete(params)) {
            sendDnsConfigurationForNetwork(netId, params);
            // TODO: Call flushVmDnsCache() to clear DNS cache.
        }
    }

    /** Called when LinkProperties of a network change. */
    @Override
    public void onLinkPropertiesChanged(int netId, @NonNull LinkProperties lp) {
        final NetworkState state = getOrCreateNetworkState(netId);
        state.linkProperties = lp;
        final NetworkResolverParams params = state.params;
        final SparseIntArray currentGroup = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        if (updateWithPrivateDnsConfig(params, lp, currentGroup) && isComplete(params)) {
            mLog.log("Setting DNS servers for network " + netId + " to " + lp.getDnsServers());
            sendDnsConfigurationForNetwork(netId, params);
            flushVmDnsCache();
        }
    }

    /**
     * Updates the given LinkProperties with the private DNS status applicable to the specified UID.
     */
    // TODO: Support per-UID data based on QueryParamsAssignments when per-app LinkProperties
    // update callbacks are implemented in NetworkCallback.
    @Override
    public void updatePrivateDnsStatus(int netId, @NonNull LinkProperties lp, int uid) {
        updatePrivateDnsStatus(netId, lp);
    }

    /** Fills in private DNS status on LinkProperties for device-wide configuration. */
    public void updatePrivateDnsStatus(int netId, @NonNull LinkProperties lp) {
        final SparseIntArray group = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        if (group == null
                || group.size() == 0
                || (group.size() == 1 && group.keyAt(0) == DnsConfig.PROTO_CLEARTEXT)) {
            lp.setUsePrivateDns(false);
            lp.setPrivateDnsServerName(null);
            lp.setValidatedPrivateDnsServers(Collections.EMPTY_LIST);
            return;
        }

        int dotConfigId = group.get(DnsConfig.PROTO_DOT, -1);
        int dohConfigId = group.get(DnsConfig.PROTO_DOH, -1);
        if (dotConfigId == -1 && dohConfigId == -1) {
            lp.setUsePrivateDns(false);
            lp.setPrivateDnsServerName(null);
            lp.setValidatedPrivateDnsServers(Collections.EMPTY_LIST);
            return;
        }
        DnsConfig dotConfig = (dotConfigId != -1) ? mConfigs.get(dotConfigId) : null;
        DnsConfig dohConfig = (dohConfigId != -1) ? mConfigs.get(dohConfigId) : null;
        if (dotConfigId != -1 && dotConfig == null) {
            throw new IllegalStateException("Config ID " + dotConfigId + " not found in mConfigs");
        }
        if (dohConfigId != -1 && dohConfig == null) {
            throw new IllegalStateException("Config ID " + dohConfigId + " not found in mConfigs");
        }

        final boolean strictMode = (dotConfig != null) && !TextUtils.isEmpty(dotConfig.serverName);
        lp.setUsePrivateDns(true);
        lp.setPrivateDnsServerName(strictMode ? dotConfig.serverName : null);
        // TODO: Implement the per-network/per-config validation tracking to populate
        // validatedPrivateDnsServers.
        lp.setValidatedPrivateDnsServers(Collections.EMPTY_LIST);
    }

    /** Forces a restart of the private DNS validation for the given network. */
    @Override
    public void forceRestartPrivateDnsValidation(int netId) {
        // TODO: Add an AIDL call in IDnsResolver to trigger revalidation of existing configs
        // without resending the entire configuration list.
        final NetworkState state = getOrCreateNetworkState(netId);
        final NetworkResolverParams params = state.params;
        if (isComplete(params)) {
            sendDnsConfigurationForNetwork(netId, params);
            flushVmDnsCache();
        }
    }

    /** Gets the active PrivateDnsConfig for the default user on the given network. */
    @Override
    @NonNull
    public PrivateDnsConfig getPrivateDnsConfig(@NonNull Network network) {
        final SparseIntArray group = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        return toPrivateDnsConfig(group, mConfigs);
    }

    /** Called when PrivateDnsConfig was updated for a Network. */
    @VisibleForTesting
    void onPrivateDnsConfigChanged(int netId) {
        final NetworkState netState = mNetworkStates.get(netId);
        if (netState == null) {
            mLog.log("onPrivateDnsConfigChanged: no state for netId " + netId);
            return;
        }
        final LinkProperties storedLp = netState.linkProperties;
        if (storedLp == null) {
            mLog.log("onPrivateDnsConfigChanged: no LinkProperties stored for netId " + netId);
            return;
        }
        final NetworkResolverParams params = netState.params;
        final SparseIntArray currentGroup = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        if (updateWithPrivateDnsConfig(params, storedLp, currentGroup) && isComplete(params)) {
            sendDnsConfigurationForNetwork(netId, params);
            flushVmDnsCache();
        }
    }

    private void sendDnsConfigurationForNetwork(int netId, NetworkResolverParams params) {
        updateParametersSettings();
        params.sampleValiditySeconds = mSampleValidity;
        params.successThreshold = mSuccessThreshold;
        params.minSamples = mMinSamples;
        params.maxSamples = mMaxSamples;
        if (mDeps.shouldSetBaseTimeout()) {
            params.baseTimeoutMsec = DNS_RESOLVER_BASE_TIMEOUT_MSEC;
            params.retryCount = DNS_RESOLVER_RETRY_COUNT;
        }

        final SparseIntArray group = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        if (group == null || group.size() == 0) return;

        List<QueryParamsParcel> queryParamsList = new ArrayList<>();
        List<QueryParamsAssignmentParcel> assignmentList = new ArrayList<>();

        // Always populate queryParamsList with CONFIG_ID_CLEARTEXT by default so cleartext servers
        // are available for Private DNS bypass queries even in Strict Mode.
        final String[] cleartextIps =
                (params.cleartextServers != null) ? params.cleartextServers : new String[0];
        queryParamsList.add(
                new QueryParamsParcel(
                        CONFIG_ID_CLEARTEXT,
                        "", // serverName
                        cleartextIps,
                        "", // caCertificate
                        "", // dohPath
                        -1 // port
                ));

        for (int i = 0; i < group.size(); i++) {
            int proto = group.keyAt(i);
            int configId = group.valueAt(i);
            DnsConfig dnsConfig = mConfigs.get(configId);
            if (dnsConfig == null) {
                throw new IllegalStateException("Config ID " + configId + " not found in mConfigs");
            }

            if (configId != CONFIG_ID_CLEARTEXT) {
                final String[] ips = new String[0];
                QueryParamsParcel queryParams =
                        new QueryParamsParcel(
                                configId,
                                (dnsConfig.serverName != null) ? dnsConfig.serverName : "",
                                ips,
                                "", // caCertificate
                                (dnsConfig.dohPath != null) ? dnsConfig.dohPath : "",
                                (dnsConfig.port > 0) ? dnsConfig.port : -1);
                queryParamsList.add(queryParams);
            }

            QueryParamsAssignmentParcel assignment =
                    new QueryParamsAssignmentParcel(
                            1, // startUid
                            Integer.MAX_VALUE, // endUid
                            ConfigPriority.PRIORITY_DEVICE,
                            configId);
            assignmentList.add(assignment);
        }

        mLog.log(
                "sendDnsConfigurationForNetwork("
                        + netId
                        + ", configs count="
                        + queryParamsList.size()
                        + ")");
        try {
            if (mUnstableService != null) {
                mUnstableService.setQueryParamsListForNetwork(
                        netId,
                        params.toParcel(),
                        queryParamsList.toArray(new QueryParamsParcel[0]));
                mUnstableService.setQueryParamsAssignmentsForNetwork(
                        netId, assignmentList.toArray(new QueryParamsAssignmentParcel[0]));
            }
        } catch (RemoteException | ServiceSpecificException e) {
            mLog.e("Error setting DNS query parameters for network " + netId + ": " + e);
        }
    }

    @NonNull
    private NetworkState getOrCreateNetworkState(int netId) {
        NetworkState state = mNetworkStates.get(netId);
        if (state == null) {
            state = new NetworkState(netId);
            mNetworkStates.put(netId, state);
        }
        return state;
    }

    private static boolean updateWithNetworkCapabilities(
            @NonNull NetworkResolverParams params, @NonNull NetworkCapabilities nc) {
        int[] transportTypes = nc.getTransportTypes();
        boolean meteredNetwork = nc.isMetered();
        boolean identical =
                Arrays.equals(params.transportTypes, transportTypes)
                        && params.meteredNetwork == meteredNetwork;
        params.transportTypes = transportTypes;
        params.meteredNetwork = meteredNetwork;
        return !identical;
    }

    private static boolean updateWithLinkProperties(
            @NonNull NetworkResolverParams params, @NonNull LinkProperties lp) {
        final String[] servers = makeStrings(lp.getDnsServers());
        final String[] domains = getDomainStrings(lp.getDomains());
        final String[] interfaceNames = lp.getAllInterfaceNames().toArray(new String[0]);

        final boolean identical =
                Arrays.equals(params.cleartextServers, servers)
                        && Arrays.equals(params.domains, domains)
                        && Arrays.equals(params.interfaceNames, interfaceNames);

        params.cleartextServers = servers;
        params.domains = domains;
        params.interfaceNames = interfaceNames;

        return !identical;
    }

    private static boolean isGroupIdentical(SparseIntArray a, SparseIntArray b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.keyAt(i) != b.keyAt(i) || a.valueAt(i) != b.valueAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean updateWithPrivateDnsConfig(
            @NonNull NetworkResolverParams params,
            @NonNull LinkProperties lp,
            @Nullable SparseIntArray currentGroup) {
        final boolean lpChanged = updateWithLinkProperties(params, lp);
        final boolean groupChanged = !isGroupIdentical(params.configGroup, currentGroup);
        params.configGroup = (currentGroup != null) ? currentGroup.clone() : null;
        return lpChanged || groupChanged;
    }

    private static boolean isComplete(@NonNull NetworkResolverParams params) {
        return params.transportTypes != null
                && params.transportTypes.length > 0
                && params.cleartextServers != null;
    }

    void flushVmDnsCache() {
        final Intent intent = new Intent(ConnectivityManager.ACTION_CLEAR_DNS_CACHE);
        intent.addFlags(Intent.FLAG_RECEIVER_REPLACE_PENDING);
        intent.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT);
        final long ident = Binder.clearCallingIdentity();
        try {
            mContext.sendBroadcastAsUser(intent, UserHandle.ALL);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private void updateParametersSettings() {
        mSampleValidity =
                getIntSetting(
                        DNS_RESOLVER_SAMPLE_VALIDITY_SECONDS,
                        DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS);
        if (mSampleValidity < 0 || mSampleValidity > 65535) {
            Log.w(
                    TAG,
                    "Invalid sampleValidity="
                            + mSampleValidity
                            + ", using default="
                            + DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS);
            mSampleValidity = DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS;
        }

        mSuccessThreshold =
                getIntSetting(
                        DNS_RESOLVER_SUCCESS_THRESHOLD_PERCENT,
                        DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT);
        if (mSuccessThreshold < 0 || mSuccessThreshold > 100) {
            Log.w(
                    TAG,
                    "Invalid successThreshold="
                            + mSuccessThreshold
                            + ", using default="
                            + DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT);
            mSuccessThreshold = DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT;
        }

        mMinSamples = getIntSetting(DNS_RESOLVER_MIN_SAMPLES, DNS_RESOLVER_DEFAULT_MIN_SAMPLES);
        mMaxSamples = getIntSetting(DNS_RESOLVER_MAX_SAMPLES, DNS_RESOLVER_DEFAULT_MAX_SAMPLES);
        if (mMinSamples < 0 || mMinSamples > mMaxSamples || mMaxSamples > 64) {
            Log.w(
                    TAG,
                    "Invalid sample count (min, max)=("
                            + mMinSamples
                            + ", "
                            + mMaxSamples
                            + "), using default=("
                            + DNS_RESOLVER_DEFAULT_MIN_SAMPLES
                            + ", "
                            + DNS_RESOLVER_DEFAULT_MAX_SAMPLES
                            + ")");
            mMinSamples = DNS_RESOLVER_DEFAULT_MIN_SAMPLES;
            mMaxSamples = DNS_RESOLVER_DEFAULT_MAX_SAMPLES;
        }
    }

    private int getIntSetting(String which, int dflt) {
        return Settings.Global.getInt(mContext.getContentResolver(), which, dflt);
    }

    private static String[] makeStrings(Collection<InetAddress> addrs) {
        String[] result = new String[addrs.size()];
        int i = 0;
        for (InetAddress addr : addrs) {
            result[i++] = addr.getHostAddress();
        }
        return result;
    }

    private static String[] getDomainStrings(String domains) {
        return (TextUtils.isEmpty(domains)) ? new String[0] : domains.split(" ");
    }
}
