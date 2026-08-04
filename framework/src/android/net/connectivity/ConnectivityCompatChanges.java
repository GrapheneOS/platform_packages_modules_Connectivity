/*
 * Copyright (C) 2022 The Android Open Source Project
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
package android.net.connectivity;

import android.annotation.Hide;
import android.compat.annotation.ChangeId;
import android.compat.annotation.Disabled;
import android.compat.annotation.EnabledAfter;
import android.compat.annotation.EnabledSince;
import android.os.Build;

/**
 * The class contains all CompatChanges for the Connectivity module.
 *
 * <p>This is the centralized place for the CompatChanges used in the Connectivity module.
 * Putting all the CompatChanges in single place makes it possible to manage them under a single
 * platform_compat_config.
 */
@Hide
public final class ConnectivityCompatChanges {

    /**
     * The {@link android.net.LinkProperties#getRoutes()} now can contain excluded as well as
     * included routes. Use {@link android.net.RouteInfo#getType()} to determine route type.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.S_V2)
    public static final long EXCLUDED_ROUTES = 186082280;

    /**
     * When enabled, apps targeting < Android 12 are considered legacy for
     * the NSD native daemon.
     * The platform will only keep the daemon running as long as there are
     * any legacy apps connected.
     *
     * After Android 12, direct communication with the native daemon might not work since the native
     * daemon won't always stay alive. Using the NSD APIs from NsdManager as the replacement is
     * recommended.
     * Another alternative could be bundling your own mdns solutions instead of
     * depending on the system mdns native daemon.
     *
     * This compatibility change applies to Android 13 and later only. To toggle behavior on
     * Android 12 and Android 12L, use RUN_NATIVE_NSD_ONLY_IF_LEGACY_APPS.
     */
    @Hide
    @ChangeId
    @EnabledSince(targetSdkVersion = android.os.Build.VERSION_CODES.S)
    // This was a platform change ID with value 191844585L before T
    public static final long RUN_NATIVE_NSD_ONLY_IF_LEGACY_APPS_T_AND_LATER = 235355681L;

    /**
     * The self certified capabilities check should be enabled after android 13.
     *
     * <p> See {@link android.net.NetworkCapabilities} for more details.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.TIRAMISU)
    public static final long ENABLE_SELF_CERTIFIED_CAPABILITIES_DECLARATION = 266524688;

    /**
     * Apps targeting < Android 14 use a legacy NSD backend.
     *
     * The legacy apps use a legacy native daemon as NsdManager backend, but other apps use a
     * platform-integrated mDNS implementation as backend.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.TIRAMISU)
    public static final long ENABLE_PLATFORM_MDNS_BACKEND = 270306772L;

    /**
     * Apps targeting Android V or higher receive network callbacks from local networks as default
     *
     * Apps targeting lower than {@link android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM} need
     * to add {@link android.net.NetworkCapabilities#NET_CAPABILITY_LOCAL_NETWORK} to the
     * {@link android.net.NetworkCapabilities} of the {@link android.net.NetworkRequest} to receive
     * {@link android.net.ConnectivityManager.NetworkCallback} from local networks.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    public static final long ENABLE_MATCH_LOCAL_NETWORK = 319212206L;

    /**
     * On Android versions starting from 38, network access from apps targeting
     * Android 38 or higher, that do not have the {@link android.Manifest.permission#INTERNET}
     * permission, is considered blocked.
     * This results in API behaviors change for apps without
     * {@link android.Manifest.permission#INTERNET} permission.
     * {@link android.net.NetworkInfo} returned from {@link android.net.ConnectivityManager} APIs
     * always has {@link android.net.NetworkInfo.DetailedState#BLOCKED}.
     * {@link android.net.ConnectivityManager#getActiveNetwork()} always returns null.
     * {@link android.net.ConnectivityManager.NetworkCallback#onBlockedStatusChanged()} is always
     * called with blocked=true.
     * {@link android.net.ConnectivityManager#requestNetwork} can not bring up metered network if
     * the uid is restricted from using metered networks.
     * <p>
     * For backwards compatibility, apps running on older releases, or targeting older SDK levels,
     * network access from apps without {@link android.Manifest.permission#INTERNET} permission is
     * considered not blocked even though apps cannot access any networks.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.CINNAMON_BUN)
    public static final long NETWORK_BLOCKED_WITHOUT_INTERNET_PERMISSION = 333340911L;

    /**
     * Enable caching for TrafficStats#get* APIs.
     *
     * Apps targeting Android V or later or running on Android V or later may take up to several
     * seconds to see the updated results.
     * Apps targeting lower android SDKs do not see cached result for backward compatibility,
     * results of TrafficStats#get* APIs are reflecting network statistics immediately.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    public static final long ENABLE_TRAFFICSTATS_RATE_LIMIT_CACHE = 74210811L;

    /**
     * Restrict local network access.
     * Apps targeting a release after V will require permissions to access the local network.
     *
     * ToDo: Update the target SDK version once it's finalized.
     */
    @Hide
    @ChangeId
    @Disabled
    public static final long RESTRICT_LOCAL_NETWORK = 365139289L;

    /**
     * Enable match non-threads local networks.
     *
     * Apps targeting a release after B can have NetworkRequests matches non-thread local networks.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.BAKLAVA)
    public static final long ENABLE_MATCH_NON_THREAD_LOCAL_NETWORKS = 349487600L;

    /**
     * Show a service picker when {@link android.net.nsd.NsdManager} is used without
     * {@link android.Manifest.permission#ACCESS_LOCAL_NETWORK} permission.
     *
     * <p>Apps targeting a release after B that do not have the permission will see a service picker
     * when discovering using {@link android.net.nsd.NsdManager}, unless they specify
     * {@link android.net.nsd.DiscoveryRequest#FLAG_NO_PICKER}.
     *
     * <p>Apps targeting B- typically get the permission granted by default, as it is a
     * targetSdk-gated split-permission from {@link android.Manifest.permission#INTERNET}. However,
     * the permission may still be revoked manually by the user (with a warning in Settings that
     * the app may break), and the permission will also be revoked if the app requests it in its
     * manifest regardless of targetSdk.
     */
    @Hide
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.BAKLAVA)
    public static final long USE_NSD_PICKER_WHEN_NO_LOCAL_NET_PERMISSION = 490596785L;

    /**
     * Enforce cross-app communication restrictions over the loopback interface.
     *
     * <p>Apps targeting a release after C will require
     * {@link android.Manifest.permission#USE_LOOPBACK_INTERFACE} to use the loopback interface
     * to communicate with other apps. Loopback usage to communicate within the same app is not
     * restricted.
     *
     * <p>Apps targeting C or earlier will be allowed to continue using the loopback interface
     * if they request {@link android.Manifest.permission#INTERNET}.
     */
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.CINNAMON_BUN)
    public static final long ENFORCE_LOOPBACK_RESTRICTIONS = 514327662L;

    /**
     * Enforces that ProxyInfo#equals(Object) is symmetric.
     *
     * <p>When enabled, ProxyInfo objects are compared using all significant fields and ensure
     * {@code a.equals(b)} always returns the same result as {@code b.equals(a)}.
     *
     * <p>See {@link android.net.ProxyInfo#equals(Object)}.
     */
    @ChangeId
    @EnabledAfter(targetSdkVersion = Build.VERSION_CODES.CINNAMON_BUN)
    public static final long ENFORCE_SYMMETRIC_PROXY_INFO_EQUALITY = 491716510L;

    private ConnectivityCompatChanges() {
    }
}
