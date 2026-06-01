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

package com.android.server

import android.net.LinkProperties
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import android.net.ProxyInfo
import com.android.connectivity.resources.R
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.TestableNetworkCallback
import com.android.testutils.TestableNetworkCallback.Event.LinkPropertiesChanged
import com.android.testutils.TestableNetworkCallback.Event.Lost
import com.android.testutils.TestableNetworkCallback.Event.ProxyChanged
import com.android.tethering.flags.Flags.FLAG_ENABLE_MULTI_PROXY_SYSTEM
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests for onProxyChanged callback in ConnectivityService and ConnectivityManager.
 */
@RunWith(DevSdkIgnoreRunner::class)
class CSOnProxyChangedTest : CSTest() {
    @Test
    @FeatureFlags([Flag(FLAG_ENABLE_MULTI_PROXY_SYSTEM, true)])
    @ConfigProperty(bools = [BoolConfig(R.bool.config_enable_multi_proxy_system, true)])
    fun testOnProxyChanged_Enabled() {
        assertTrue(deps.capturedMultiProxyEnabled!!, "Multi-proxy should be enabled")

        // Use registerProxyCallbackForTest instead of requestNetwork for testing proxy updates
        val proxyCallback = TestableNetworkCallback()
        cm.registerProxyCallbackForTest(proxyCallback, csHandler)

        // Also use a normal callback to monitor other events.
        val wifiCallback = TestableNetworkCallback()
        val wifiRequest = NetworkRequest.Builder().addTransportType(TRANSPORT_WIFI).build()
        cm.requestNetwork(wifiRequest, wifiCallback)

        val proxy1 = ProxyInfo.buildDirectProxy("proxy1.com", 8080)
        val proxy2 = ProxyInfo.buildDirectProxy("proxy2.com", 8080)

        // Connect Cellular first. It becomes the default.
        val cellCallback = TestableNetworkCallback()
        // File a specific request for cell to keep it connected even when WiFi is default,
        // to show that proxy updates are received for the current default network only.
        val cellRequest = NetworkRequest.Builder()
                .addTransportType(TRANSPORT_CELLULAR).build()
        cm.requestNetwork(cellRequest, cellCallback)

        val cellLp = LinkProperties().apply {
            httpProxy = proxy1
        }
        val cellAgent =
            Agent(
                TRANSPORT_CELLULAR,
                lp = cellLp,
                baseNc = defaultNc().addCapability(NET_CAPABILITY_INTERNET)
            )
        cellAgent.connect()
        cellCallback.expectAvailableCallbacks(cellAgent.network, validated = false)

        // Proxy callback should get ProxyChanged for Cellular (the default network)
        proxyCallback.expect<ProxyChanged>(cellAgent) { it.proxyInfo == proxy1 }
        proxyCallback.assertNoCallback()

        // Now connect WiFi. It will become the new default (WiFi preferred over Cell).
        val wifiLp = LinkProperties().apply {
            httpProxy = proxy1
        }
        val wifiAgent =
            Agent(
                TRANSPORT_WIFI,
                lp = wifiLp,
                baseNc = defaultNc().addCapability(NET_CAPABILITY_INTERNET)
            )
        wifiAgent.connect()
        wifiCallback.expectAvailableCallbacks(wifiAgent.network, validated = false)

        // Proxy callback should get ProxyChanged for WiFi (new default)
        proxyCallback.expect<ProxyChanged>(wifiAgent) { it.proxyInfo == proxy1 }
        proxyCallback.assertNoCallback()

        // Verify that proxy change for non-default network doesn't trigger the onProxyChanged
        // callback.
        cellLp.httpProxy = proxy2
        cellAgent.sendLinkProperties(cellLp)
        cellCallback.expect<LinkPropertiesChanged>(cellAgent)
        // Ensure proxy callback is NOT triggered for non-default updates.
        proxyCallback.assertNoCallback()

        // Update WiFi proxy to proxy2. Should trigger onProxyChanged.
        wifiLp.httpProxy = proxy2
        wifiAgent.sendLinkProperties(wifiLp)
        wifiCallback.expect<LinkPropertiesChanged>(wifiAgent)
        proxyCallback.expect<ProxyChanged>(wifiAgent) { it.proxyInfo == proxy2 }

        // Remove proxy from WiFi. Should trigger onProxyChanged with null.
        wifiLp.httpProxy = null
        wifiAgent.sendLinkProperties(wifiLp)
        wifiCallback.expect<LinkPropertiesChanged>(wifiAgent)
        proxyCallback.expect<ProxyChanged>(wifiAgent) { it.proxyInfo == null }

        // Disconnect WiFi. Should trigger onLost.
        wifiAgent.disconnect()
        wifiCallback.expect<Lost>(wifiAgent)
        // Proxy callback should also get onLost for the disconnected default network.
        proxyCallback.expect<Lost>(wifiAgent)
        // Default network switches back to Cell. ProxyChanged(cellAgent, proxy2) is expected.
        proxyCallback.expect<ProxyChanged>(cellAgent) { it.proxyInfo == proxy2 }

        // Clean up
        cellAgent.disconnect()
        cm.unregisterNetworkCallback(wifiCallback)
        cm.unregisterNetworkCallback(cellCallback)
        cm.unregisterNetworkCallback(proxyCallback)
    }

    @Test
    @FeatureFlags([Flag(FLAG_ENABLE_MULTI_PROXY_SYSTEM, false)])
    @ConfigProperty(bools = [BoolConfig(R.bool.config_enable_multi_proxy_system, true)])
    fun testOnProxyChanged_Disabled() {
        val proxyCallback = TestableNetworkCallback()
        cm.registerProxyCallbackForTest(proxyCallback, csHandler)

        val proxy1 = ProxyInfo.buildDirectProxy("proxy1.com", 8080)
        val lp = LinkProperties().apply {
            httpProxy = proxy1
        }
        val wifiAgent =
            Agent(
                TRANSPORT_WIFI,
                lp = lp,
                baseNc = defaultNc().addCapability(NET_CAPABILITY_INTERNET)
            )
        wifiAgent.connect()

        // NO onProxyChanged here when flag is disabled
        proxyCallback.assertNoCallback()

        wifiAgent.disconnect()
        cm.unregisterNetworkCallback(proxyCallback)
    }
}
