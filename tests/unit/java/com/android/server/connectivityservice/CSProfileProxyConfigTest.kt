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
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.ProfileProxyConfig
import android.net.ProxyInfo
import android.os.ConditionVariable
import android.os.Handler
import android.os.Process
import android.os.UserHandle
import androidx.test.filters.SmallTest
import com.android.connectivity.resources.R
import com.android.server.CSAgentWrapper
import com.android.server.CSTest
import com.android.server.defaultLp
import com.android.server.defaultNc
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.TestableNetworkCallback
import com.android.testutils.TestableNetworkCallback.Event.LinkPropertiesChanged
import com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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
    private val profileAppUid = UserHandle.getUid(managedUser.identifier, 10042)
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

    @Test
    fun testSetProfileProxyConfig_rejectsUserHandleCurrent() {
        assertFailsWith<IllegalArgumentException> {
            cm.setProfileProxyConfig(UserHandle.CURRENT, null, null, null)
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
        val managedUser = UserHandle.of(10)
        doReturn(true).`when`(userManager).isManagedProfile(managedUser.identifier)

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
        val managedUser = UserHandle.of(10)
        doReturn(true).`when`(userManager).isManagedProfile(managedUser.identifier)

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
        val managedUser = UserHandle.of(10)
        doReturn(true).`when`(userManager).isManagedProfile(managedUser.identifier)

        val validUid = UserHandle.getUid(managedUser.identifier, 10042)
        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .setExcludedUids(intArrayOf(validUid))
                .build()

        setProfileProxyConfigAndWait(managedUser, proxyConfig)
        setProfileProxyConfigAndWait(managedUser, null)
    }

    @Test
    @FeatureFlags([Flag(name = FLAG_ENABLE_MULTI_PROXY_SYSTEM, enabled = false)])
    fun testSetProfileProxyConfig_throwsWhenFlagDisabled() {
        setupManagedProfile()
        assertFailsWith<UnsupportedOperationException> {
            cm.setProfileProxyConfig(managedUser, null, null, null)
        }
    }

    @Test
    fun testProfileProxy_appliedToAppsInProfile() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        // App in profile should get the proxy
        deps.setCallingUid(profileAppUid)
        val callback = TestableNetworkCallback()
        cm.registerDefaultNetworkCallback(callback)

        callback.eventuallyExpect<LinkPropertiesChanged> {
            it.network == agent.network && it.lp.httpProxy == directProxy
        }

        val resolvedProxy = cm.getProxyForNetwork(agent.network)
        assertEquals(directProxy, resolvedProxy)

        // App in other profile should NOT get it
        deps.setCallingUid(otherUserAppUid)
        val otherCallback = TestableNetworkCallback()
        cm.registerDefaultNetworkCallback(otherCallback)

        otherCallback.eventuallyExpect<LinkPropertiesChanged> {
            it.network == agent.network && it.lp.httpProxy == null
        }

        val otherResolvedProxy = cm.getProxyForNetwork(agent.network)
        assertNull(otherResolvedProxy)

        deps.unmockCallingUid()
    }

    @Test
    fun testProfileProxy_appliedToRegisterDefaultNetworkCallbackForUid() {
        setupManagedProfile()

        val agent = makeAgent(TRANSPORT_CELLULAR)
        agent.connect()

        val proxyConfig = ProfileProxyConfig.Builder()
                .setDefaultProxy(directProxy)
                .build()
        setProfileProxyConfigAndWait(managedUser, proxyConfig)

        // System/privileged caller registers callback on behalf of profileAppUid
        deps.setCallingUid(Process.SYSTEM_UID)

        val callback = TestableNetworkCallback()
        cm.registerDefaultNetworkCallbackForUid(
                profileAppUid, callback, Handler(csHandlerThread.looper))

        callback.eventuallyExpect<LinkPropertiesChanged> {
            it.network == agent.network && it.lp.httpProxy == directProxy
        }

        val defaultCallback = TestableNetworkCallback()
        cm.registerDefaultNetworkCallback(defaultCallback)

        defaultCallback.eventuallyExpect<LinkPropertiesChanged> {
            it.network == agent.network && it.lp.httpProxy == null
        }

        deps.unmockCallingUid()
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
