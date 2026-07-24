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

import android.net.ProfileProxyConfig
import android.net.ProxyInfo
import android.os.UserHandle
import androidx.test.filters.SmallTest
import com.android.connectivity.resources.R
import com.android.server.CSTest
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM
import kotlin.test.assertFailsWith
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
class CSProfileProxyConfigTest : CSTest() {
    @get:Rule
    val ignoreRule = DevSdkIgnoreRule()

    init {
        setFeatureEnabled(FLAG_ENABLE_MULTI_PROXY_SYSTEM, true)
        doReturn(true).`when`(sysResources).getBoolean(R.bool.config_enable_multi_proxy_system)
    }

    private val directProxy = ProxyInfo.buildDirectProxy("proxy.example.com", 8080)

    @Before
    override fun setUp() {
        super.setUp()
        // Ensure ConnectivityService is idle after startup to avoid it
        // accessing userManager.isManagedProfile while it's being mocked.
        waitForIdle()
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

        cm.setProfileProxyConfig(managedUser, proxyConfig, null, null)
        cm.setProfileProxyConfig(managedUser, null, null, null)
    }
}
