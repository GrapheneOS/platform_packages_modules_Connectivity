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

import android.annotation.IntDef;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.database.ContentObserver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.resolv.aidl.DnsHealthEventParcel;
import android.net.resolv.aidl.Nat64PrefixEventParcel;
import android.net.shared.PrivateDnsConfig;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;
import android.util.SparseIntArray;

import com.android.net.module.util.SharedLog;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.InetAddress;
import java.util.List;

/**
 * Service to manage DNS configurations, supporting multi-user Private DNS.
 *
 * @hide
 */
public class DnsConfigService extends BaseDnsConfigService {
    private static final String TAG = DnsConfigService.class.getSimpleName();

    /**
     * Callback interface for DnsConfigService to notify ConnectivityService of events.
     */
    public interface Callbacks {
        /**
         * Called when device-global private DNS server validation status changes.
         */
        void onPrivateDnsValidationStatusChanged(int netId);

        /**
         * Called when the device default private DNS configuration changes, so NetworkMonitor must
         * be notified.
         */
        void onDeviceDefaultPrivateDnsConfigChanged(@NonNull PrivateDnsConfig cfg);

        /**
         * Called when DNS health events are received.
         */
        void onDnsHealthEvent(@NonNull DnsHealthEventParcel event);

        /**
         * Called when a NAT64 prefix is resolved.
         */
        void onNat64PrefixEvent(@NonNull Nat64PrefixEventParcel event);
    }

    /**
     * Represents a technical DNS configuration (protocol, server name, etc.).
     */
    private static class DnsConfig {
        @IntDef(prefix = {"PROTO_"}, value = {PROTO_CLEARTEXT, PROTO_DOT, PROTO_DOH})
        @Retention(RetentionPolicy.SOURCE)
        @interface ProtocolType {}
        private static final int PROTO_CLEARTEXT = 0;
        private static final int PROTO_DOT = 1;
        private static final int PROTO_DOH = 2;

        /** The protocol type (e.g. DoT, DoH, Cleartext). */
        @ProtocolType
        final int mProtocolType;
        /** The server hostname, if applicable. */
        @Nullable
        final String mServerName;
        /** The port number to use. */
        final int mPort;
        /** The CA certificate, if applicable. */
        @Nullable
        final String mCaCertificate;
        /** The path for DoH, if applicable. */
        @Nullable
        final String mDohPath;

        /**
         * Constructs a new DnsConfig.
         */
        DnsConfig(@ProtocolType int protocolType, @Nullable String serverName, int port,
                @Nullable String caCertificate, @Nullable String dohPath) {
            mProtocolType = protocolType;
            mServerName = serverName;
            mPort = port;
            mCaCertificate = caCertificate;
            mDohPath = dohPath;
        }

        // TODO: add "equals" implementation to be able to compare configs
    }

    /**
     * Parameters to use for querying on a network.
     */
    private static class QueryParameters {
        @NonNull
        public final DnsConfig config;
        @NonNull
        public final List<InetAddress> serverAddresses;

        /**
         * Constructs a new QueryParameters.
         */
        QueryParameters(DnsConfig config, List<InetAddress> serverAddresses) {
            this.config = config;
            this.serverAddresses = serverAddresses;
        }
    }

    /** Map of configId to DnsConfig. */
    private final SparseArray<DnsConfig> mConfigs = new SparseArray<>();

    /** Map of userId to active configId for that user. */
    private final SparseIntArray mUserConfigs = new SparseIntArray();

    /** Map of (netId -> (configId -> resolved QueryParameters)). */
    private final SparseArray<SparseArray<QueryParameters>> mQueryParameters = new SparseArray<>();

    /** Map of (netId -> (configId -> resolved DdrTracker)). */
    private final SparseArray<SparseArray<DdrTracker>> mDdrTrackers = new SparseArray<>();

    /** Map of (netId -> (configId -> active strict mode resolution and DDR signals)). */
    private final SparseArray<SparseArray<CancellationSignal>> mActiveResolutions =
            new SparseArray<>();

    @NonNull
    private final Callbacks mCallbacks;
    @NonNull
    private final Handler mHandler;
    @NonNull
    private final SharedLog mLog;
    @NonNull
    private final SettingsObserver mSettingsObserver;

    /**
     * Constructs a new DnsConfigService.
     *
     * @param context the application context.
     * @param callbacks the callback to notify ConnectivityService of events.
     * @param looper the looper for the handler thread.
     */
    public DnsConfigService(@NonNull Context context, @NonNull Callbacks callbacks,
            @NonNull Looper looper) {
        super(context);
        mCallbacks = callbacks;
        mHandler = new Handler(looper);
        mLog = new SharedLog(/* maxRecords= */20, TAG);
        mSettingsObserver = new SettingsObserver(mHandler);
        mSettingsObserver.observe();
    }

    private class SettingsObserver extends ContentObserver {
        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            // TODO: register content observers for Settings.Secure and Settings.Global
        }

        @Override
        public void onChange(boolean selfChange, Uri uri, int userId) {
            // TODO: handle settings change
        }
    }

    /**
     * Called when a network is removed from the system.
     */
    @Override
    public void removeNetwork(@NonNull Network network) {
    }

    /**
     * Called when capabilities of a network change.
     */
    @Override
    public void onCapabilitiesChanged(int netId, @NonNull NetworkCapabilities nc) {
    }

    /**
     * Called when LinkProperties of a network change.
     */
    @Override
    public void onLinkPropertiesChanged(int netId, @NonNull LinkProperties lp) {
    }

    /**
     * Updates the given LinkProperties with the private DNS status applicable to the specified UID.
     */
    @Override
    public void updatePrivateDnsStatus(int netId, @NonNull LinkProperties lp, int uid) {
    }

    /**
     * Forces a restart of the private DNS validation for the given network.
     */
    @Override
    public void forceRestartPrivateDnsValidation(int netId) {
    }

    /**
     * Gets the active PrivateDnsConfig for the default user on the given network.
     */
    @Override
    @NonNull
    public PrivateDnsConfig getPrivateDnsConfig(@NonNull Network network) {
        return new PrivateDnsConfig();
    }
}
