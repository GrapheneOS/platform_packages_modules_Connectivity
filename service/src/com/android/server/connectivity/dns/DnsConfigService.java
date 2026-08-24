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
import android.net.DnsResolver;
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
import android.net.shared.PrivateDnsConfig;
import android.os.Binder;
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
import com.android.net.module.util.CollectionUtils;
import com.android.net.module.util.SharedLog;
import com.android.tethering.flags.Flags;

import java.io.PrintWriter;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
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
        /** @see Flags#dnsManagerSetBaseTimeout() */
        public boolean shouldSetBaseTimeout() {
            return Flags.dnsManagerSetBaseTimeout();
        }

        /** @see DnsResolver#DnsResolver(Context, Looper)  */
        public DnsResolver getDnsResolver(@NonNull Context context, @NonNull Looper looper) {
            return new DnsResolver(context, looper);
        }

        /** @see ContentResolver#registerContentObserver(Uri, boolean, ContentObserver)  */
        public void registerContentObserver(
                @NonNull ContentResolver cr,
                @NonNull Uri uri,
                boolean notifyForDescendants,
                @NonNull ContentObserver observer) {
            cr.registerContentObserver(uri, notifyForDescendants, observer);
        }
    }

    /** Map of configId to DnsConfig. */
    private final SparseArray<DnsConfig> mConfigs = new SparseArray<>();
    private final SparseArray<List<ConfigSource>> mConfigSources = new SparseArray<>();

    /** Map of userId to active protocol group (protocolType -> configId). */
    private final SparseArray<SparseIntArray> mUserConfigs = new SparseArray<>();

    private interface ConfigSource {
        default boolean appliesToNetwork(int netId) {
            // Apply to all networks by default
            return true;
        }
    }

    // The cleartext config is hardcoded and has its own source
    private static class CleartextConfigSource implements ConfigSource {}

    private static class DdrConfigSource implements ConfigSource {
        private final int mNetId;
        private final int mBaseConfigId;

        DdrConfigSource(int netId, int baseConfigId) {
            mNetId = netId;
            mBaseConfigId = baseConfigId;
        }

        @Override
        public boolean appliesToNetwork(int netId) {
            return mNetId == netId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof DdrConfigSource)) return false;
            final DdrConfigSource that = (DdrConfigSource) o;
            return mNetId == that.mNetId && mBaseConfigId == that.mBaseConfigId;
        }

        @Override
        public int hashCode() {
            return Objects.hash(mNetId, mBaseConfigId);
        }

        @Override
        public String toString() {
            return "DdrConfigSource{netId=" + mNetId + ", baseConfigId=" + mBaseConfigId + "}";
        }
    }

    private static class SettingsSource implements ConfigSource {
        // May be USER_ID_DEVICE_WIDE
        private final int mSettingUserId;

        SettingsSource(int settingUserId) {
            mSettingUserId = settingUserId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SettingsSource)) return false;
            final SettingsSource that = (SettingsSource) o;
            return mSettingUserId == that.mSettingUserId;
        }

        @Override
        public int hashCode() {
            return Objects.hash(mSettingUserId);
        }

        @Override
        public String toString() {
            return "SettingsSource{userId=" + mSettingUserId + "}";
        }
    }

    private class StateCallback implements DnsNetworkState.NetworkStateCallback {
        @Override
        public void notifyNetworkResolverParamsUpdated(int netId, NetworkResolverParams params) {
            sendDnsConfigurationForNetwork(netId, params);
        }

        @Override
        public void notifyQueryParametersUpdated(DnsNetworkState netState, int configId) {
            final SparseIntArray deviceWideGroup = mUserConfigs.get(USER_ID_DEVICE_WIDE);
            if (isConfigUsedDeviceWide(configId, deviceWideGroup)) {
                final PrivateDnsConfig resolvedCfg =
                        toPrivateDnsConfig(deviceWideGroup, mConfigs, netState);
                mCallbacks.onDeviceDefaultPrivateDnsConfigChanged(resolvedCfg);
            }
        }
    }

    private final DnsNetworkState.NetworkStateCallback mNetworkStateCallback = new StateCallback();

    /** Map of netId to active NetworkState. */
    private final SparseArray<DnsNetworkState> mNetworkStates = new SparseArray<>();

    // The configId for cleartext (private DNS mode OFF) is hardcoded to CONFIG_ID_CLEARTEXT.
    // Dynamic config IDs for other configurations start from CONFIG_ID_CLEARTEXT + 1.
    private int mNextConfigId = CONFIG_ID_CLEARTEXT + 1;

    @NonNull private final Callbacks mCallbacks;
    @NonNull private final Handler mHandler;
    @NonNull private final SharedLog mLog;
    @NonNull private final SettingsObserver mSettingsObserver;
    @NonNull private final IDnsResolver mDnsResolver;
    @NonNull private final DnsResolver mDnsResolverClient;
    @NonNull private final Dependencies mDeps;

    private int mSampleValidity;
    private int mSuccessThreshold;
    private int mMinSamples;
    private int mMaxSamples;
    @Nullable private List<DnsConfig> mLastGlobalDnsConfigs;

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
        mDnsResolverClient = deps.getDnsResolver(context, looper);
        mDeps = deps;

        mSettingsObserver = new SettingsObserver(mHandler);
        mHandler.post(() -> {
            // Pre-populate cleartext config at ID CONFIG_ID_CLEARTEXT
            mConfigs.put(CONFIG_ID_CLEARTEXT, DnsConfig.CLEARTEXT_CONFIG);
            addConfigSource(CONFIG_ID_CLEARTEXT, new CleartextConfigSource());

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
                mDeps.registerContentObserver(r, uri, /* notifyForDescendants= */ false, this);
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
        // The legacy global settings have 2 keys, hostname and mode, so update events may be
        // fired even if the parsed object does not change (for example changing the hostname while
        // the mode is off will trigger a setting change callback, but the parsed config is still
        // the same)
        if (Objects.equals(mLastGlobalDnsConfigs, newConfigs)) {
            return;
        }
        mLastGlobalDnsConfigs = newConfigs;
        mLog.log("Global settings changed, new configs: " + newConfigs);
        updateUserConfigGroup(USER_ID_DEVICE_WIDE, newConfigs);

        final SparseIntArray deviceWideGroup = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        // Update DNS configurations for all connected networks
        for (int i = 0; i < mNetworkStates.size(); i++) {
            final DnsNetworkState netState = mNetworkStates.valueAt(i);
            netState.updateConfigStatesForNetwork(getConfigsForNetwork(netState.netId));
            if (netState.params.updateWithConfigGroup(deviceWideGroup)) {
                sendDnsConfigurationForNetwork(netState.netId, netState.params);
            }
        }

        final PrivateDnsConfig privateDnsConfig = getPrivateDnsConfig();
        mCallbacks.onDeviceDefaultPrivateDnsConfigChanged(privateDnsConfig);
    }

    private SparseArray<DnsConfig> getConfigsForNetwork(int netId) {
        final SparseArray<DnsConfig> res = new SparseArray<>();
        for (int i = 0; i < mConfigs.size(); i++) {
            final int configId = mConfigs.keyAt(i);
            final List<ConfigSource> sources = mConfigSources.get(configId);
            if (sources == null) {
                throw new IllegalStateException("Missing sources for config " + configId);
            }
            if (CollectionUtils.any(sources, s -> s.appliesToNetwork(netId))) {
                res.put(configId, mConfigs.valueAt(i));
            }
        }
        return res;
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
        final ConfigSource source = new SettingsSource(userId);

        for (DnsConfig config : newConfigs) {
            final int configId = getOrRegisterConfig(config, source);
            newGroup.put(config.protocolType, configId);
        }

        final SparseIntArray oldGroup = mUserConfigs.get(userId);
        mUserConfigs.put(userId, newGroup);
        mLog.log("User " + userId + " associated with new config group " + newGroup);

        if (oldGroup == null) {
            return;
        }
        for (int i = 0; i < oldGroup.size(); i++) {
            final int oldConfigId = oldGroup.valueAt(i);
            if (newGroup.indexOfValue(oldConfigId) < 0) {
                removeConfigSource(oldConfigId, source);
            }
        }
    }

    private int getOrRegisterConfig(@NonNull DnsConfig config, @NonNull ConfigSource source) {
        int configId = findConfigId(config);
        if (configId == -1) {
            configId = generateNewConfigId();
            mConfigs.put(configId, config);
        }
        addConfigSource(configId, source);
        return configId;
    }

    private void addConfigSource(int configId, @NonNull ConfigSource source) {
        List<ConfigSource> sources = mConfigSources.get(configId);
        if (sources == null) {
            sources = new ArrayList<>();
            mConfigSources.put(configId, sources);
        }
        if (!sources.contains(source)) {
            sources.add(source);
        }
    }

    private void removeConfigSource(int configId, @NonNull ConfigSource source) {
        final List<ConfigSource> sources = mConfigSources.get(configId);
        if (sources == null) {
            return;
        }
        sources.remove(source);
        if (sources.isEmpty() && configId != CONFIG_ID_CLEARTEXT) {
            mConfigSources.remove(configId);
            mConfigs.remove(configId);
        }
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
            SparseIntArray group, SparseArray<DnsConfig> configs,
            @Nullable DnsNetworkState netState) {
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
        final InetAddress[] ips;
        if (netState != null && dotConfigId != -1) {
            final DnsNetworkState.NetworkConfigState dotConfigState =
                    netState.configStates.get(dotConfigId);
            final DnsNetworkState.QueryParameters qp = dotConfigState != null
                    ? dotConfigState.queryParameters : null;
            ips = (qp != null && qp.serverAddresses != null)
                    ? qp.serverAddresses.toArray(new InetAddress[0]) : null;
        } else {
            ips = null;
        }

        return new PrivateDnsConfig(
                mode,
                hostname,
                ips,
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
        final DnsNetworkState state = mNetworkStates.get(netId);
        if (state != null) {
            state.cancelAllOperations();
        }
        mNetworkStates.remove(netId);
    }

    /** Called when capabilities of a network change. */
    @Override
    public void onCapabilitiesChanged(int netId, @NonNull NetworkCapabilities nc) {
        // TODO: use a separate method called on network creation instead of relying on
        //  onCapabilitiesChanged being the first method called on network creation
        DnsNetworkState networkState = mNetworkStates.get(netId);
        final boolean isNewNetwork = networkState == null;
        if (isNewNetwork) {
            networkState = new DnsNetworkState(
                    netId, mNetworkStateCallback, mHandler, mLog, mDnsResolverClient);
            mNetworkStates.put(netId, networkState);
            networkState.updateConfigStatesForNetwork(getConfigsForNetwork(netId));
            final SparseIntArray deviceWideGroup = mUserConfigs.get(USER_ID_DEVICE_WIDE);
            networkState.params.updateWithConfigGroup(deviceWideGroup);
        }

        networkState.handleNetworkCapabilitiesChange(nc);
    }

    /** Called when LinkProperties of a network change. */
    @Override
    public void onLinkPropertiesChanged(int netId, @NonNull LinkProperties lp) {
        final DnsNetworkState state = mNetworkStates.get(netId);
        if (state == null) {
            mLog.w("Ignoring LinkProperties change for unknown netId=" + netId);
            return;
        }
        state.handleLinkPropertiesChange(lp);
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
            lp.setValidatedPrivateDnsServers(List.of());
            return;
        }

        int dotConfigId = group.get(DnsConfig.PROTO_DOT, -1);
        int dohConfigId = group.get(DnsConfig.PROTO_DOH, -1);
        if (dotConfigId == -1 && dohConfigId == -1) {
            lp.setUsePrivateDns(false);
            lp.setPrivateDnsServerName(null);
            lp.setValidatedPrivateDnsServers(List.of());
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
        lp.setValidatedPrivateDnsServers(List.of());
    }

    /** Forces a restart of the private DNS validation for the given network. */
    @Override
    public void forceRestartPrivateDnsValidation(int netId) {
        // TODO: Add an AIDL call in IDnsResolver to trigger revalidation of existing configs
        // without resending the entire configuration list.
        final DnsNetworkState state = mNetworkStates.get(netId);
        if (state == null) {
            mLog.w("Ignoring forceRestartPrivateDnsValidation for unknown netId=" + netId);
            return;
        }
        final NetworkResolverParams params = state.params;
        sendDnsConfigurationForNetwork(netId, params);
    }

    /** Gets the active PrivateDnsConfig for the default user on the given network. */
    @Override
    @NonNull
    public PrivateDnsConfig getPrivateDnsConfig(@NonNull Network network) {
        final SparseIntArray group = mUserConfigs.get(USER_ID_DEVICE_WIDE);
        final int netId = network.getNetId();
        return toPrivateDnsConfig(group, mConfigs, mNetworkStates.get(netId));
    }

    private void sendDnsConfigurationForNetwork(int netId, NetworkResolverParams params) {
        if (!params.isComplete()) {
            return;
        }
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
                final DnsNetworkState netState = mNetworkStates.get(netId);
                final DnsNetworkState.NetworkConfigState cState =
                        (netState != null) ? netState.configStates.get(configId) : null;
                final DnsNetworkState.QueryParameters
                        qp = (cState != null) ? cState.queryParameters : null;
                final List<String> tlsServersList = new ArrayList<>();
                if (qp != null && qp.serverAddresses != null) {
                    for (InetAddress addr : qp.serverAddresses) {
                        tlsServersList.add(addr.getHostAddress());
                    }
                }
                final String[] ips = tlsServersList.toArray(new String[0]);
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
                        + ", cleartext addrs=" + Arrays.toString(cleartextIps));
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
        flushVmDnsCache();
    }

    private void flushVmDnsCache() {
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
    private boolean isConfigUsedDeviceWide(int configId, SparseIntArray deviceWideGroup) {
        if (deviceWideGroup == null) return false;
        for (int i = 0; i < deviceWideGroup.size(); i++) {
            if (deviceWideGroup.valueAt(i) == configId) {
                return true;
            }
        }
        return false;
    }

    /**
     * Dump the log contents to a {@link PrintWriter}.
     */
    public void dump(PrintWriter pw) {
        pw.println("DnsConfigService state:");
        mLog.dump(null, pw, null);
    }
}
