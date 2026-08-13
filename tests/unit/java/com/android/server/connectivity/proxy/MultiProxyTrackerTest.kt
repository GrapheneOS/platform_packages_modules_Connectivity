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

package com.android.server.connectivity.proxy

import android.content.Context
import android.content.pm.PackageManager
import android.net.ProfileProxyConfig
import android.net.ProxyInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.UserHandle
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.visibleOnHandlerThread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock

@RunWith(DevSdkIgnoreRunner::class)
@DevSdkIgnoreRunner.MonitorThreadLeak
class MultiProxyTrackerTest {
    private val context = mock(Context::class.java)
    private val packageManager = mock(PackageManager::class.java)
    private val pacCoordinator = mock(PacCoordinator::class.java)
    private val deps = object : MultiProxyTracker.Dependencies() {
        override fun makePacCoordinator(
            context: Context,
            handler: Handler,
            listener: MultiPacProxyInstalledListener
        ): PacCoordinator = pacCoordinator
    }

    private lateinit var handlerThread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var tracker: MultiProxyTracker

    private val directProxy = ProxyInfo.buildDirectProxy("proxy.example.com", 8080)
    private val appProxy = ProxyInfo.buildDirectProxy("app.example.com", 9090)

    private val user10 = UserHandle.of(10)
    private val user10AppUid1 = UserHandle.getUid(10, 10042)
    private val user10AppUid2 = UserHandle.getUid(10, 10043)

    private val user11 = UserHandle.of(11)
    private val user11AppUid1 = UserHandle.getUid(11, 10042)

    private val user0AppUid1 = UserHandle.getUid(0, 10042)

    @Before
    fun setUp() {
        doReturn(packageManager).`when`(context).packageManager
        handlerThread = HandlerThread("MultiProxyTrackerTest").apply { start() }
        handler = Handler(handlerThread.looper)
        tracker = MultiProxyTracker(context, handler, deps)
    }

    @After
    fun tearDown() {
        handlerThread.quitSafely()
        handlerThread.join()
    }

    private fun setProfileProxyConfig(profile: UserHandle, proxyConfig: ProfileProxyConfig?) {
        visibleOnHandlerThread(handler) {
            tracker.setProfileProxyConfig(profile, proxyConfig)
        }
    }

    @Test
    fun testSetProfileProxyConfig_onNonHandlerThread_throws() {
        // Calling directly from the test thread (which is not handlerThread) throws
        assertFailsWith<IllegalStateException> {
            tracker.setProfileProxyConfig(user10, null)
        }
    }

    @Test
    fun testGetProxyForUid_noConfig_returnsNull() {
        assertNull(tracker.getProxyForUid(user10AppUid1))
        assertNull(tracker.getProxyForUid(user0AppUid1))
    }

    @Test
    fun testSetAndGetProfileProxyConfig_defaultProxy() {
        val config = ProfileProxyConfig.Builder()
            .setDefaultProxy(directProxy)
            .build()
        setProfileProxyConfig(user10, config)

        // UIDs in user 10 get the default proxy
        assertEquals(directProxy, tracker.getProxyForUid(user10AppUid1))
        assertEquals(directProxy, tracker.getProxyForUid(user10AppUid2))

        // UIDs in other users do not get the proxy
        assertNull(tracker.getProxyForUid(user0AppUid1))
        assertNull(tracker.getProxyForUid(user11AppUid1))
    }

    @Test
    fun testSetAndGetProfileProxyConfig_appSpecificProxyWins() {
        val config = ProfileProxyConfig.Builder()
            .setDefaultProxy(directProxy)
            .setAppProxies(mapOf(user10AppUid1 to appProxy))
            .build()
        setProfileProxyConfig(user10, config)

        // App with specific proxy gets appProxy
        assertEquals(appProxy, tracker.getProxyForUid(user10AppUid1))

        // Other app in user 10 gets default directProxy
        assertEquals(directProxy, tracker.getProxyForUid(user10AppUid2))
    }

    @Test
    fun testSetAndGetProfileProxyConfig_excludedUids() {
        val config = ProfileProxyConfig.Builder()
            .setDefaultProxy(directProxy)
            .setExcludedUids(intArrayOf(user10AppUid1))
            .build()
        setProfileProxyConfig(user10, config)

        // Excluded UID gets null
        assertNull(tracker.getProxyForUid(user10AppUid1))

        // Non-excluded UID in user 10 gets default directProxy
        assertEquals(directProxy, tracker.getProxyForUid(user10AppUid2))
    }

    @Test
    fun testClearProfileProxyConfig() {
        val config = ProfileProxyConfig.Builder()
            .setDefaultProxy(directProxy)
            .build()
        setProfileProxyConfig(user10, config)
        assertEquals(directProxy, tracker.getProxyForUid(user10AppUid1))

        // Clear config
        setProfileProxyConfig(user10, null)
        assertNull(tracker.getProxyForUid(user10AppUid1))
    }

    @Test
    fun testMultipleProfiles() {
        val proxy10 = ProxyInfo.buildDirectProxy("proxy10.example.com", 8080)
        val proxy11 = ProxyInfo.buildDirectProxy("proxy11.example.com", 8080)

        val config10 = ProfileProxyConfig.Builder().setDefaultProxy(proxy10).build()
        val config11 = ProfileProxyConfig.Builder().setDefaultProxy(proxy11).build()

        setProfileProxyConfig(user10, config10)
        setProfileProxyConfig(user11, config11)

        assertEquals(proxy10, tracker.getProxyForUid(user10AppUid1))
        assertEquals(proxy11, tracker.getProxyForUid(user11AppUid1))
        assertNull(tracker.getProxyForUid(user0AppUid1))
    }
}
