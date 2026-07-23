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

package com.android.server.connectivityservice

import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.ProfileProxyConfig
import android.net.ProxyInfo
import android.os.ConditionVariable
import android.os.Handler
import android.os.Process
import android.os.UserHandle
import androidx.test.filters.SmallTest
import com.android.compatibility.common.util.PollingCheck
import com.android.connectivity.resources.R
import com.android.server.CSAgentWrapper
import com.android.server.CSTest
import com.android.server.defaultLp
import com.android.server.defaultNc
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.TestableNetworkCallback
import com.android.testutils.TestableNetworkCallback.Event.LinkPropertiesChanged
import com.android.testutils.TestableNetworkCallback.Event.ProxyChanged
import com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM
import java.util.concurrent.Executor
import kotlin.test.assertFailsWith
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify

private const val TIMEOUT_MS = 2_000L

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
class CSProfileProxyConfigTest : CSTest() {
    @get:Rule
    val ignoreRule = DevSdkIgnoreRule()

    @Before
    override fun setUp() {
        setFeatureEnabled(FLAG_ENABLE_MULTI_PROXY_SYSTEM, true)
        doReturn(true).`when`(sysResources).getBoolean(R.bool.config_enable_multi_proxy_system)
        super.setUp()
        // Ensure ConnectivityService is idle after startup to avoid it
        // accessing userManager.isManagedProfile while it's being mocked.
        waitForIdle()
    }

    private val directProxy = ProxyInfo.buildDirectProxy("proxy.example.com", 8080)
    private val managedUser = UserHandle.of(10)
    private val profileAppUid1 = UserHandle.getUid(managedUser.identifier, 10042)
    private val profileAppUid2 = UserHandle.getUid(managedUser.identifier, 10043)
    private val otherUserAppUid = UserHandle.getUid(0, 10044)

    private fun setupManagedProfile() {
        doReturn(true).`when`(userManager).isManagedProfile(managedUser.identifier)
    }

    private fun makeAgent(transport: Int, lp: LinkProperties = defaultLp()): CSAgentWrapper {
        return Agent(
            transport,
            lp = lp,
            baseNc = defaultNc().addCapability(NET_CAPABILITY_INTERNET)
        )
    }

    private fun <T> doAsUid(uid: Int, block: () -> T): T {
        deps.setCallingUid(uid)
        try {
            return block()
        } finally {
            deps.unmockCallingUid()
        }
    }

    private fun setProfileProxyConfigAndWait(
        profile: UserHandle,
        proxyConfig: ProfileProxyConfig?
    ) {
        val cv = ConditionVariable()
        cm.setProfileProxyConfig(profile, proxyConfig, Runnable::run) {
            cv.open()
        }
        cv.block()
    }

    private fun registerDefaultNetworkCallback(uid: Int): TestableNetworkCallback {
        val cb = TestableNetworkCallback()
        doAsUid(uid) { cm.registerDefaultNetworkCallback(cb) }
        return cb
    }

    private fun registerProxyCallback(uid: Int): TestableNetworkCallback {
        val cb = TestableNetworkCallback()
        doAsUid(uid) { cm.registerProxyCallbackForTest(cb, csHandler) }
        return cb
    }

    private fun assertProxyForNetworkEventually(
        network: Network,
        expectedProxy: ProxyInfo?,
        uid: Int
    ) {
        PollingCheck.check(
            "Proxy for network $network did not become $expectedProxy in $TIMEOUT_MS ms",
            TIMEOUT_MS
        ) {
            doAsUid(uid) { cm.getProxyForNetwork(network) } == expectedProxy
        }
    }

    @Test
    fun testSetProfileProxyConfig_rejectsUserHandleCurrent() {
        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(UserHandle.CURRENT, null, null, null)
        }
    }

    @Test
    fun testSetProfileProxyConfig_rejectsUserHandleAll() {
        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(UserHandle.ALL, null, null, null)
        }
    }

    @Test
    fun testSetProfileProxyConfig_rejectsUnmanagedProfile() {
        val user = UserHandle.of(10)
        doReturn(false).`when`(userManager).isManagedProfile(user.identifier)

        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(user, null, null, null)
        }
    }

    @Test
    fun testSetProfileProxyConfig_rejectsCrossUserAppProxyUid() {
        setupManagedProfile()

        // UID belonging to user 0
        val crossUserUid = UserHandle.getUid(0, 10042)
        val proxyConfig = ProfileProxyConfig.Builder()
                .setAppProxies(mapOf(crossUserUid to directProxy))
                .build()

        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(managedUser, proxyConfig, null, null)
        }
    }

    @Test
    fun testSetProfileProxyConfig_rejectsCrossUserExcludedUid() {
        setupManagedProfile()

        // UID belonging to user 0
        val crossUserUid = UserHandle.getUid(0, 10042)
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .setExcludedUids(intArrayOf(crossUserUid))
                .build()

        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(managedUser, proxyConfig, null, null)
        }
    }

    @Test
    fun testSetProfileProxyConfig_success() {
        setupManagedProfile()

        val validUid = UserHandle.getUid(managedUser.identifier, 10042)
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .setExcludedUids(intArrayOf(validUid))
                .build()

        setProfileProxyConfigAndWait(managedUser, proxyConfig)
        setProfileProxyConfigAndWait(managedUser, proxyConfig = null)
    }

    @Test
    @FeatureFlags([Flag(name = FLAG_ENABLE_MULTI_PROXY_SYSTEM, enabled = false)])
    fun testSetProfileProxyConfig_throwsWhenFlagDisabled() {
        setupManagedProfile()
        assertFailsWith<UnsupportedOperationException> {
            cm.setProfileProxyConfig(managedUser, null, null, null)
        }
    }

    /**
     * Verifies that a profile default proxy is delivered to apps within that profile
     * and isolated from apps in other user profiles.
     */
    @Test
    fun testProfileProxy_appliedToAppsInProfile() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val profileDefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val profileProxyCb = registerProxyCallback(profileAppUid1)
        profileDefaultCb.expectAvailableCallbacksUnvalidated(agent)
        profileProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        val otherUserDefaultCb = registerDefaultNetworkCallback(otherUserAppUid)
        val otherUserProxyCb = registerProxyCallback(otherUserAppUid)
        otherUserDefaultCb.expectAvailableCallbacksUnvalidated(agent)
        otherUserProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        profileProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        profileDefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid1)

        otherUserDefaultCb.assertNoCallback()
        otherUserProxyCb.assertNoCallback()
        assertProxyForNetworkEventually(agent.network, null, otherUserAppUid)
    }

    /**
     * Verifies that apps explicitly excluded in ProfileProxyConfig receive no profile proxy,
     * while non-excluded apps in the same profile receive the profile default proxy.
     */
    @Test
    fun testProfileProxy_notAppliedToExcludedApps() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val app1DefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val app1ProxyCb = registerProxyCallback(profileAppUid1)
        app1DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        val app2DefaultCb = registerDefaultNetworkCallback(profileAppUid2)
        val app2ProxyCb = registerProxyCallback(profileAppUid2)
        app2DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        // Exclude profileAppUid1
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .setExcludedUids(intArrayOf(profileAppUid1))
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        app1DefaultCb.assertNoCallback()
        app1ProxyCb.assertNoCallback()
        assertProxyForNetworkEventually(agent.network, null, profileAppUid1)

        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        app2DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid2)
    }

    /**
     * Verifies that app-specific proxy overrides take precedence over the profile default proxy.
     */
    @Test
    fun testProfileProxy_appSpecificProxyWins() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val app1DefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val app1ProxyCb = registerProxyCallback(profileAppUid1)
        app1DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        val app2DefaultCb = registerDefaultNetworkCallback(profileAppUid2)
        val app2ProxyCb = registerProxyCallback(profileAppUid2)
        app2DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        val appProxy = ProxyInfo.buildDirectProxy("app.example.com", 9090)
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .setAppProxies(mapOf(profileAppUid1 to appProxy))
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == appProxy }
        app1DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == appProxy }
        assertProxyForNetworkEventually(agent.network, appProxy, profileAppUid1)

        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        app2DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid2)
    }

    /**
     * Verifies that when an underlying network proxy exists, excluded apps and apps in other profiles
     * fall back to the underlying network proxy rather than null.
     */
    @Test
    fun testProfileProxy_fallbackToUnderlyingNetworkProxy() {
        setupManagedProfile()

        val networkProxy = ProxyInfo.buildDirectProxy("wifi.example.com", 8080)
        val wifiLp = LinkProperties().apply { httpProxy = networkProxy }
        val agent = makeAgent(TRANSPORT_WIFI, lp = wifiLp)
        agent.connect()

        // 1. Initial connection
        val app1DefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val app1ProxyCb = registerProxyCallback(profileAppUid1)
        app1DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == networkProxy }
        assertProxyForNetworkEventually(agent.network, networkProxy, profileAppUid1)

        val otherUserDefaultCb = registerDefaultNetworkCallback(otherUserAppUid)
        val otherUserProxyCb = registerProxyCallback(otherUserAppUid)
        otherUserDefaultCb.expectAvailableCallbacksUnvalidated(agent)
        otherUserProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == networkProxy }
        assertProxyForNetworkEventually(agent.network, networkProxy, otherUserAppUid)

        // 2. Set profile proxy for managedUser -> managed user gets directProxy
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        app1DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid1)

        otherUserDefaultCb.assertNoCallback()
        otherUserProxyCb.assertNoCallback()
        assertProxyForNetworkEventually(agent.network, networkProxy, otherUserAppUid)

        // 3. Exclude app in managedUser -> falls back to underlying networkProxy
        val excludedConfig = ProfileProxyConfig.Builder(proxyConfig)
                .setExcludedUids(intArrayOf(profileAppUid1))
                .build()
        setProfileProxyConfigAndWait(managedUser, excludedConfig)

        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == networkProxy }
        app1DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == networkProxy }
        assertProxyForNetworkEventually(agent.network, networkProxy, profileAppUid1)

        otherUserDefaultCb.assertNoCallback()
        otherUserProxyCb.assertNoCallback()
        assertProxyForNetworkEventually(agent.network, networkProxy, otherUserAppUid)

        // 4. Clear profile proxy -> remains on underlying networkProxy
        setProfileProxyConfigAndWait(managedUser, proxyConfig = null)

        app1DefaultCb.assertNoCallback()
        app1ProxyCb.assertNoCallback()
        otherUserDefaultCb.assertNoCallback()
        otherUserProxyCb.assertNoCallback()
        assertProxyForNetworkEventually(agent.network, networkProxy, profileAppUid1)
        assertProxyForNetworkEventually(agent.network, networkProxy, otherUserAppUid)
    }

    /**
     * Verifies that adding and clearing a profile proxy dynamically notifies registered app callbacks.
     */
    @Test
    fun testProfileProxy_notificationOnUpdate() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val appDefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val appProxyCb = registerProxyCallback(profileAppUid1)
        appDefaultCb.expectAvailableCallbacksUnvalidated(agent)
        appProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }

        // Set profile proxy, verify callbacks
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        appProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        appDefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid1)

        // Clear profile proxy, verify callbacks
        setProfileProxyConfigAndWait(managedUser, proxyConfig = null)

        appProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }
        appDefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == null }
        assertProxyForNetworkEventually(agent.network, null, profileAppUid1)
    }

    /**
     * Verifies that targeted incremental policy changes (app-specific overrides, app exclusions)
     * only dispatch notifications to affected UIDs without notifying unchanged apps.
     */
    @Test
    fun testProfileProxy_notificationOnIncrementalUpdate() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        // 1. Set initial policy: default proxy = directProxy
        val initialConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, initialConfig)

        val app1DefaultCb = registerDefaultNetworkCallback(profileAppUid1)
        val app1ProxyCb = registerProxyCallback(profileAppUid1)
        app1DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid1)

        val app2DefaultCb = registerDefaultNetworkCallback(profileAppUid2)
        val app2ProxyCb = registerProxyCallback(profileAppUid2)
        app2DefaultCb.expectAvailableCallbacksUnvalidated(agent)
        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == directProxy }
        assertProxyForNetworkEventually(agent.network, directProxy, profileAppUid2)

        // 2. Incrementally update policy: add app-specific proxy for app 1
        val appProxy = ProxyInfo.buildDirectProxy("app.example.com", 9090)
        val newConfig = ProfileProxyConfig.Builder(initialConfig)
                .setAppProxies(mapOf(profileAppUid1 to appProxy))
                .build()
        setProfileProxyConfigAndWait(managedUser, newConfig)

        // App 1 should be notified of the change on both callbacks
        app1ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == appProxy }
        app1DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == appProxy }
        assertProxyForNetworkEventually(agent.network, appProxy, profileAppUid1)

        // App 2 should NOT be notified
        app2DefaultCb.assertNoCallback()
        app2ProxyCb.assertNoCallback()

        // 3. Incrementally update policy: exclude app 2
        val newConfig2 = ProfileProxyConfig.Builder(newConfig)
                .setExcludedUids(intArrayOf(profileAppUid2))
                .build()
        setProfileProxyConfigAndWait(managedUser, newConfig2)

        // App 2 should be notified (proxy cleared/falls back to network proxy) on both callbacks
        app2ProxyCb.expect<ProxyChanged>(agent) { it.proxyInfo == null }
        app2DefaultCb.expect<LinkPropertiesChanged>(agent) { it.lp.httpProxy == null }
        assertProxyForNetworkEventually(agent.network, null, profileAppUid2)

        // App 1 should NOT be notified (its policy did not change)
        app1DefaultCb.assertNoCallback()
        app1ProxyCb.assertNoCallback()
    }

    @Test
    fun testProfileProxy_appliedToRegisterDefaultNetworkCallbackForUid() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        // System/privileged caller registers callback on behalf of profileAppUid1
        doAsUid(Process.SYSTEM_UID) {
            val callback = TestableNetworkCallback()
            cm.registerDefaultNetworkCallbackForUid(
                profileAppUid1,
                callback,
                Handler(csHandlerThread.looper)
            )

            val defaultCallback = TestableNetworkCallback()
            cm.registerDefaultNetworkCallback(defaultCallback)

            callback.expectAvailableCallbacksUnvalidated(agent)
            defaultCallback.expectAvailableCallbacksUnvalidated(agent)

            // Set profile proxy dynamically and verify the delegated callback receives update
            val proxyConfig = ProfileProxyConfig.Builder()
                    .setDefaultProxy(directProxy)
                    .build()
            setProfileProxyConfigAndWait(managedUser, proxyConfig)

            callback.eventuallyExpect<LinkPropertiesChanged> {
                it.network == agent.network && it.lp.httpProxy == directProxy
            }
            defaultCallback.assertNoCallback()

            // Clear profile proxy dynamically and verify delegated callback receives update
            setProfileProxyConfigAndWait(managedUser, proxyConfig = null)

            callback.eventuallyExpect<LinkPropertiesChanged> {
                it.network == agent.network && it.lp.httpProxy == null
            }
            defaultCallback.assertNoCallback()
        }
    }

    @Test
    fun testSetProfileProxyConfig_listenerCalled() {
        setupManagedProfile()
        val executor = Executor { it.run() }
        val listener = mock(Runnable::class.java)

        cm.setProfileProxyConfig(managedUser, null, executor, listener)

        verify(listener, timeout(TIMEOUT_MS)).run()
    }
}
