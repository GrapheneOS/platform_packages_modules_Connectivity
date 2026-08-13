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

package android.net;

import android.annotation.FlaggedApi;
import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.Process;
import android.os.UserHandle;
import android.util.ArrayMap;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * Proxy configuration to be applied to a specific user profile or user session.
 *
 * <p>Note that per-app proxy entries and exclusions strictly target application UIDs within
 * the profile. System processes are not affected by per-app configurations and will fall back to
 * the default profile proxy or per-network proxy.
 *
 * <p>A {@code ProfileProxyConfig} must contain either a global profile proxy
 * ({@link #getDefaultProxy()}) or at least one per-application proxy ({@link #getAppProxies()}).
 * If the global profile proxy is null, only the per-application proxies apply; in this case,
 * {@link #getExcludedUids()} must be empty, and {@link #getAppProxies()} must not be empty.
 *
 * <p>Proxy evaluation precedence (highest to lowest):
 * <ol>
 *   <li><b>Device-wide global proxy</b> ({@code ConnectivityManager#setGlobalProxy}): Legacy
 *   mechanism (not recommended and mutually exclusive with this policy).</li>
 *   <li><b>Per-app proxy override</b> ({@link #getAppProxies()}): Overrides profile default and
 *   network proxies for target UIDs.</li>
 *   <li><b>Excluded UIDs</b> ({@link #getExcludedUids()}): Bypasses profile proxies; falls back
 *   directly to the network proxy.</li>
 *   <li><b>Profile default proxy</b> ({@link #getDefaultProxy()}): Applies to non-excluded app UIDs
 *   in the profile; overrides network proxies.</li>
 *   <li><b>Per-network proxy</b> ({@code LinkProperties#getHttpProxy}): Fallback proxy provided by
 *   the network.</li>
 * </ol>
 */
@Hide
@FlaggedApi(com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM)
public final class ProfileProxyConfig implements Parcelable {

    static final int MAX_APPLICATION_UID_COUNT =
            Process.LAST_APPLICATION_UID - Process.FIRST_APPLICATION_UID + 1;

    @Nullable private final ProxyInfo mDefaultProxy;
    @NonNull private final Map<Integer, ProxyInfo> mAppProxies;
    @NonNull private final int[] mExcludedUids;

    private ProfileProxyConfig(
            @Nullable ProxyInfo defaultProxy,
            @NonNull Map<Integer, ProxyInfo> appProxies,
            @NonNull int[] excludedUids) {
        mDefaultProxy = defaultProxy;
        ArrayMap<Integer, ProxyInfo> appProxiesCopy = new ArrayMap<>();
        appProxiesCopy.putAll(Objects.requireNonNull(appProxies));
        mAppProxies = Collections.unmodifiableMap(appProxiesCopy);
        mExcludedUids = Objects.requireNonNull(excludedUids).clone();
        Arrays.sort(mExcludedUids);
        validateInvariants();
    }

    private ProfileProxyConfig(@NonNull Parcel in) {
        mDefaultProxy = in.readTypedObject(ProxyInfo.CREATOR);

        int appProxiesSize = in.readInt();
        if (appProxiesSize < 0 || appProxiesSize > MAX_APPLICATION_UID_COUNT) {
            throw new IllegalArgumentException("Invalid appProxiesSize: " + appProxiesSize);
        }
        Map<Integer, ProxyInfo> appProxies = new ArrayMap<>(appProxiesSize);
        for (int i = 0; i < appProxiesSize; i++) {
            int uid = in.readInt();
            ProxyInfo proxy = in.readTypedObject(ProxyInfo.CREATOR);
            appProxies.put(uid, proxy);
        }
        mAppProxies = Collections.unmodifiableMap(appProxies);

        int excludedUidsSize = in.readInt();
        if (excludedUidsSize < 0 || excludedUidsSize > MAX_APPLICATION_UID_COUNT) {
            throw new IllegalArgumentException("Invalid excludedUidsSize: " + excludedUidsSize);
        }
        mExcludedUids = new int[excludedUidsSize];
        for (int i = 0; i < excludedUidsSize; i++) {
            mExcludedUids[i] = in.readInt();
        }
        Arrays.sort(mExcludedUids);
        validateInvariants();
    }

    private static void validateUid(int uid) {
        if (!Process.isApplicationUid(uid)) {
            throw new IllegalArgumentException("UID must be an application UID: " + uid);
        }
    }

    private void validateInvariants() {
        // If the global profile proxy is null, only per-app proxies apply.
        // In this case, the exclusion list must be empty (as there is no global proxy to exclude
        // from), and the per-application proxy list must not be empty (otherwise this config has
        // no effect).
        if (mDefaultProxy == null) {
            if (mExcludedUids.length > 0) {
                throw new IllegalArgumentException(
                        "Exclusion list must be empty when the global profile proxy is null");
            }
            if (mAppProxies.isEmpty()) {
                throw new IllegalArgumentException(
                        "Per-application proxy list must not be empty when the global profile"
                                + " proxy is null");
            }
        }

        Integer expectedUserId = null;
        for (Map.Entry<Integer, ProxyInfo> entry : mAppProxies.entrySet()) {
            int uid = entry.getKey();
            validateUid(uid);
            int userId = UserHandle.getUserHandleForUid(uid).getIdentifier();
            if (expectedUserId == null) {
                expectedUserId = userId;
            } else if (expectedUserId != userId) {
                throw new IllegalArgumentException("All UIDs must belong to the same user");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException(
                        "ProxyInfo cannot be null for UID: " + entry.getKey());
            }
        }
        for (int i = 0; i < mExcludedUids.length; i++) {
            int uid = mExcludedUids[i];
            validateUid(uid);
            int userId = UserHandle.getUserHandleForUid(uid).getIdentifier();
            if (expectedUserId == null) {
                expectedUserId = userId;
            } else if (expectedUserId != userId) {
                throw new IllegalArgumentException("All UIDs must belong to the same user");
            }
            if (i > 0 && uid == mExcludedUids[i - 1]) {
                throw new IllegalArgumentException("Duplicate excluded UID: " + uid);
            }
            if (mAppProxies.containsKey(uid)) {
                throw new IllegalArgumentException(
                        "UID cannot be both excluded and have a specific proxy: " + uid);
            }
        }
    }

    /**
     * Returns the default profile proxy (the global proxy for this profile).
     *
     * <p>This global profile proxy has precedence over whatever the per-network proxy setting is.
     */
    @Nullable
    public ProxyInfo getDefaultProxy() {
        return mDefaultProxy;
    }

    /**
     * Returns a map of application UIDs to specific proxy configurations.
     *
     * <p>A per-app proxy setting has precedence over the global profile proxy
     * ({@link #getDefaultProxy()}) as well as the per-network proxy setting.
     */
    @NonNull
    public Map<Integer, ProxyInfo> getAppProxies() {
        return mAppProxies;
    }

    /**
     * Returns the array of application UIDs excluded from profile proxies.
     *
     * <p>For UIDs in this exclusion list, the global profile proxy ({@link #getDefaultProxy()}) is
     * not set so it will fall back to whatever the network has configured - if any.
     */
    @NonNull
    public int[] getExcludedUids() {
        return mExcludedUids.clone();
    }

    /**
     * Returns whether the specified application UID is excluded from profile proxies.
     *
     * <p>For UIDs in this exclusion list, the global profile proxy ({@link #getDefaultProxy()}) is
     * not set so it will fall back to whatever the network has configured - if any.
     */
    public boolean isUidExcluded(int uid) {
        return Arrays.binarySearch(mExcludedUids, uid) >= 0;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeTypedObject(mDefaultProxy, flags);

        dest.writeInt(mAppProxies.size());
        for (Map.Entry<Integer, ProxyInfo> entry : mAppProxies.entrySet()) {
            dest.writeInt(entry.getKey());
            dest.writeTypedObject(entry.getValue(), flags);
        }

        dest.writeInt(mExcludedUids.length);
        for (int uid : mExcludedUids) {
            dest.writeInt(uid);
        }
    }

    @NonNull
    public static final Parcelable.Creator<ProfileProxyConfig> CREATOR =
            new Parcelable.Creator<ProfileProxyConfig>() {
                @Override
                public ProfileProxyConfig createFromParcel(Parcel in) {
                    return new ProfileProxyConfig(in);
                }

                @Override
                public ProfileProxyConfig[] newArray(int size) {
                    return new ProfileProxyConfig[size];
                }
            };

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ProfileProxyConfig that = (ProfileProxyConfig) o;
        return Objects.equals(mDefaultProxy, that.mDefaultProxy)
                && Objects.equals(mAppProxies, that.mAppProxies)
                && Arrays.equals(mExcludedUids, that.mExcludedUids);
    }

    @Override
    public int hashCode() {
        return Objects.hash(mDefaultProxy, mAppProxies, Arrays.hashCode(mExcludedUids));
    }

    @Override
    public String toString() {
        return "ProfileProxyConfig{"
                + "defaultProxy=" + mDefaultProxy
                + ", appProxies=" + mAppProxies
                + ", excludedUids=" + Arrays.toString(mExcludedUids)
                + '}';
    }

    /**
     * Builder for {@link ProfileProxyConfig}.
     */
    @Hide
    @FlaggedApi(com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM)
    public static final class Builder {
        private ProxyInfo mDefaultProxy = null;
        private final Map<Integer, ProxyInfo> mAppProxies = new ArrayMap<>();
        private int[] mExcludedUids = new int[0];

        public Builder() {}

        /**
         * Creates a builder pre-populated with an existing configuration.
         */
        public Builder(@NonNull ProfileProxyConfig config) {
            Objects.requireNonNull(config, "config cannot be null");
            mDefaultProxy = config.mDefaultProxy;
            mAppProxies.putAll(config.mAppProxies);
            mExcludedUids = config.mExcludedUids.clone();
        }

        /**
         * Sets the default profile proxy (the global proxy for this profile).
         *
         * <p>This global profile proxy has precedence over whatever the per-network proxy setting
         * is.
         *
         * <p>If set to null, only per-application proxies ({@link #setAppProxies(Map)})
         * will apply for this profile. When the default profile proxy is null, at least one
         * per-application proxy must be configured and the exclusion list must be empty.
         */
        @NonNull
        public Builder setDefaultProxy(@Nullable ProxyInfo defaultProxy) {
            this.mDefaultProxy = defaultProxy;
            return this;
        }

        /**
         * Sets a map of application UIDs to specific proxy configurations.
         *
         * <p>A per-app proxy setting has precedence over the global profile proxy as well as the
         * per-network proxy setting.
         *
         * @throws IllegalArgumentException if any UID is invalid.
         */
        @NonNull
        public Builder setAppProxies(@NonNull Map<Integer, ProxyInfo> appProxies) {
            Objects.requireNonNull(appProxies, "appProxies cannot be null");
            mAppProxies.clear();
            for (Map.Entry<Integer, ProxyInfo> entry : appProxies.entrySet()) {
                Objects.requireNonNull(entry.getValue(), "proxyInfo cannot be null");
                validateUid(entry.getKey());
                mAppProxies.put(entry.getKey(), entry.getValue());
            }
            return this;
        }

        /**
         * Sets the array of application UIDs excluded from profile proxies.
         *
         * <p>For UIDs in this exclusion list, the global profile proxy is not set so it will fall
         * back to whatever the network has configured - if any.
         *
         * <p>Note: Exclusions can only be used when a global profile proxy
         * ({@link #setDefaultProxy(ProxyInfo)}) is set. If the global profile proxy is null when
         * {@link #build()} is called, an {@link IllegalArgumentException} is thrown.
         *
         * @throws IllegalArgumentException if any UID is invalid.
         */
        @NonNull
        public Builder setExcludedUids(@NonNull int[] excludedUids) {
            Objects.requireNonNull(excludedUids, "excludedUids cannot be null");
            for (int uid : excludedUids) {
                validateUid(uid);
            }
            mExcludedUids = excludedUids.clone();
            return this;
        }

        /**
         * Builds the {@link ProfileProxyConfig} instance.
         *
         * @throws IllegalArgumentException if the configuration is invalid (e.g. if the global
         *         profile proxy is null and either the per-application proxy list is empty or the
         *         exclusion list is not empty).
         */
        @NonNull
        public ProfileProxyConfig build() {
            return new ProfileProxyConfig(mDefaultProxy, mAppProxies, mExcludedUids);
        }
    }
}
