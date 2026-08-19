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
import android.net.resolv.unstable.ResolverParamsParcel;
import android.text.TextUtils;
import android.util.SparseIntArray;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collection;

/**
 * Mutable helper to track per-network resolver parameters before building parcel.
 *
 * @hide
 */
class NetworkResolverParams {
    public static final int DNS_RESOLVER_DEFAULT_SAMPLE_VALIDITY_SECONDS = 1800;
    public static final int DNS_RESOLVER_DEFAULT_SUCCESS_THRESHOLD_PERCENT = 25;
    public static final int DNS_RESOLVER_DEFAULT_MIN_SAMPLES = 8;
    public static final int DNS_RESOLVER_DEFAULT_MAX_SAMPLES = 64;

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

    boolean updateWithNetworkCapabilities(@NonNull NetworkCapabilities nc) {
        final int[] newTransportTypes = nc.getTransportTypes();
        final boolean newMetered = nc.isMetered();
        final boolean identical =
                Arrays.equals(transportTypes, newTransportTypes)
                        && meteredNetwork == newMetered;
        transportTypes = newTransportTypes;
        meteredNetwork = newMetered;
        return !identical;
    }

    boolean updateWithLinkProperties(@NonNull LinkProperties lp) {
        final String[] servers = makeStrings(lp.getDnsServers());
        final String[] newDomains = getDomainStrings(lp.getDomains());
        final String[] newInterfaceNames = lp.getAllInterfaceNames().toArray(new String[0]);

        final boolean identical =
                Arrays.equals(cleartextServers, servers)
                        && Arrays.equals(domains, newDomains)
                        && Arrays.equals(interfaceNames, newInterfaceNames);

        cleartextServers = servers;
        domains = newDomains;
        interfaceNames = newInterfaceNames;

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

    boolean updateWithPrivateDnsConfig(
            @NonNull LinkProperties lp,
            @Nullable SparseIntArray currentGroup) {
        final boolean lpChanged = updateWithLinkProperties(lp);
        final boolean groupChanged = !isGroupIdentical(configGroup, currentGroup);
        configGroup = (currentGroup != null) ? currentGroup.clone() : null;
        return lpChanged || groupChanged;
    }

    boolean isComplete() {
        return transportTypes != null
                && transportTypes.length > 0
                && cleartextServers != null;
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
