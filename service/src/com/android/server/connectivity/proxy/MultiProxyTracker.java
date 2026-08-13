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

package com.android.server.connectivity.proxy;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.net.LinkProperties;
import android.net.Network;
import android.net.ProfileProxyConfig;
import android.net.ProxyInfo;
import android.net.commercial.PacKey;
import android.os.Handler;
import android.os.IBinder;
import android.os.UserHandle;

import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.util.IndentingPrintWriter;
import com.android.net.module.util.HandlerUtils;
import com.android.server.connectivity.IProxyTracker;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A multi-proxy tracker that can track multiple proxies for different entities.
 */
@Hide
public class MultiProxyTracker implements IProxyTracker, MultiPacProxyInstalledListener {
    private static final String TAG = "MultiProxyTracker";

    private final Context mContext;
    private final Handler mHandler;
    private final PacCoordinator mPacCoordinator;

    /**
     * Dependencies of MultiProxyTracker, for injection in tests.
     */
    @VisibleForTesting
    public static class Dependencies {
        /**
         * Creates a {@link PacCoordinator} instance.
         */
        @NonNull
        public PacCoordinator makePacCoordinator(@NonNull Context context,
                @NonNull Handler handler, @NonNull MultiPacProxyInstalledListener listener) {
            return new PacCoordinator(context, handler, listener);
        }
    }

    // While this is written on the CS handler thread, it's read from binder threads by apps
    // trying to get the proxy applicable to them.
    @NonNull
    private final ConcurrentMap<UserHandle, ProfileProxyConfig> mProfileProxyConfigs =
            new ConcurrentHashMap<>();

    /**
     * Creates a new {@link MultiProxyTracker} instance.
     */
    public MultiProxyTracker(@NonNull Context context, @NonNull Handler handler) {
        this(context, handler, new Dependencies());
    }

    /**
     * Creates a new {@link MultiProxyTracker} instance with injected dependencies for testing.
     */
    @VisibleForTesting
    public MultiProxyTracker(@NonNull Context context, @NonNull Handler handler,
            @NonNull Dependencies deps) {
        mContext = context;
        mHandler = handler;
        mPacCoordinator = deps.makePacCoordinator(context, handler, this);
    }

    @Override
    public void onPacProxyInstalled(PacKey pacKey, String pacScript) {
        // TODO(b/524184029): Implement
    }

    @Override
    public void loadGlobalProxy() {
        // TODO: Implement
    }

    @Override
    public boolean loadDeprecatedGlobalHttpProxy() {
        // TODO: Implement
        return false;
    }

    @Nullable
    @Override
    public ProxyInfo getGlobalProxy() {
        // TODO: Implement
        return null;
    }

    @Override
    public void setGlobalProxy(@Nullable ProxyInfo proxyInfo) {
        // TODO: Implement
    }

    @Override
    public void updateDefaultNetworkProxyPortForPAC(@NonNull LinkProperties lp,
            @Nullable Network network) {
        // TODO: Implement
    }

    @Override
    public void updateDefaultNetworkState(@Nullable Network newDefaultNetwork,
            @Nullable ProxyInfo proxyInfo) {
        // TODO: Implement
    }

    @Override
    public void updateNetworkProxy(@NonNull Network network, @Nullable ProxyInfo newProxyInfo,
            @Nullable ProxyInfo oldProxyInfo) {
        // TODO: Implement
    }

    @Override
    @Nullable
    public IBinder getMultiPacServiceBinder() {
        return mPacCoordinator.getMultiPacServiceBinder();
    }

    @Override
    public void setProfileProxyConfig(@NonNull UserHandle profile,
            @Nullable ProfileProxyConfig proxyConfig) {
        HandlerUtils.ensureRunningOnHandlerThread(mHandler);
        if (proxyConfig == null) {
            mProfileProxyConfigs.remove(profile);
        } else {
            mProfileProxyConfigs.put(profile, proxyConfig);
        }
    }

    @Override
    public void dump(@NonNull IndentingPrintWriter pw) {
        pw.println("MultiProxyTracker:");
        pw.increaseIndent();
        pw.println("Profile proxy configs count: " + mProfileProxyConfigs.size());
        if (!mProfileProxyConfigs.isEmpty()) {
            pw.increaseIndent();
            for (Map.Entry<UserHandle, ProfileProxyConfig> entry :
                    mProfileProxyConfigs.entrySet()) {
                pw.println("Profile " + entry.getKey() + ": " + entry.getValue());
            }
            pw.decreaseIndent();
        }
        mPacCoordinator.dump(pw);
        pw.decreaseIndent();
    }

    @Nullable
    @Override
    public ProxyInfo getProxyForUid(int uid) {
        final ProxyInfo globalProxy = getGlobalProxy();
        if (globalProxy != null) {
            return globalProxy;
        }

        final UserHandle profile = UserHandle.getUserHandleForUid(uid);
        final ProfileProxyConfig config = mProfileProxyConfigs.get(profile);
        if (config == null) {
            return null;
        }

        // Note: ProfileProxyConfig invariants enforce that appProxies and excludedUids are
        // mutually exclusive.
        // 1. Check app-specific proxy first
        final ProxyInfo appProxy = config.getAppProxies().get(uid);
        if (appProxy != null) {
            return appProxy;
        }

        // 2. Check UID exclusions
        if (config.isUidExcluded(uid)) {
            return null;
        }

        // 3. Fallback to profile default proxy
        return config.getDefaultProxy();
    }
}
