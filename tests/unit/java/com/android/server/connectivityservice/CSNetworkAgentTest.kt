/*
 * Copyright (C) 2025 The Android Open Source Project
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

import android.net.ConnectivityManager
import android.net.ConnectivitySettingsManager
import android.net.INetworkAgent
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NativeNetworkConfig
import android.net.NetworkAgentConfig
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.net.NetworkCapabilities.NET_CAPABILITY_TRUSTED
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkInfo
import android.net.NetworkScore
import android.net.ResolverParamsParcel
import android.net.RouteInfo
import android.net.VpnManager
import android.net.VpnTransportInfo
import android.net.netd.aidl.NativeUidRangeConfig
import android.os.Binder
import android.os.Build
import android.os.Process
import android.util.Range
import com.android.net.module.util.ArrayTrackRecord
import com.android.server.connectivity.ConnectivityFlags.QUEUE_NETWORK_AGENT_EVENTS_AFTER_B
import com.android.testutils.ConnectivityModuleTest
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.parcelingRoundTrip
import com.android.tethering.mainline.beta.Flags.FLAG_QUEUE_NETWORK_AGENT_EVENTS_IN_SYSTEM_SERVER
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.argThat
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never

private const val DNS_ADDR = "8.8.8.8"
private const val IPV4_ADDR = "192.168.2.1"
private const val ROUTE_PREFIX = "0.0.0.0/0"

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.S)
class CSNetworkAgentTest : CSTest() {

    @Test fun testVpnUidAgent() = testUidAgent(
        TRANSPORT_VPN,
        expectAddUidRanges = true
    )
    @ConnectivityModuleTest
    @Test fun testWifiUidAgent() = testUidAgent(TRANSPORT_WIFI, expectAddUidRanges = false)

    fun testUidAgent(transport: Int, expectAddUidRanges: Boolean) {
        val netdInOrder = inOrder(netd)
        val uid = Process.myUid()

        val nc = defaultNc()
            .addTransportType(transport)
            .setUids(setOf(Range(uid, uid)))
        if (TRANSPORT_VPN == transport) {
            nc.removeCapability(NET_CAPABILITY_NOT_VPN)
            nc.setTransportInfo(
                VpnTransportInfo(
                    VpnManager.TYPE_VPN_SERVICE,
                    "MySession12345",
                    true /* bypassable */,
                    false /* longLivedTcpConnectionsExpensive */
                )
            )
        }
        val agent = Agent(nc)
        agent.connect()

        netdInOrder.verify(netd).networkCreate(argThat { it: NativeNetworkConfig ->
            it.netId == agent.network.netId
        })
        if (deps.isAtLeastU()) {
          // The call to setNetworkAllowlist was added in U.
          netdInOrder.verify(netd).setNetworkAllowlist(any())
        }
        if (expectAddUidRanges) {
            netdInOrder.verify(netd).networkAddUidRangesParcel(argThat { it: NativeUidRangeConfig ->
                it.netId == agent.network.netId &&
                        it.uidRanges.size == 1 &&
                        it.uidRanges[0].start == uid &&
                        it.uidRanges[0].stop == uid &&
                        it.subPriority == 0 // VPN priority
            })
        } else {
            netdInOrder.verify(netd, never()).networkAddUidRangesParcel(any())
        }
        // The old method should never be called in any case
        netdInOrder.verify(netd, never()).networkAddUidRanges(anyInt(), any())
    }

    // Test the early link properties update for the VPN network when the flag
    // QUEUE_NETWORK_AGENT_EVENTS_IN_SYSTEM_SERVER is disabled. That flag is enabled by default in
    // the CSTest.
    @ConnectivityModuleTest
    @FeatureFlags(flags = [Flag(QUEUE_NETWORK_AGENT_EVENTS_AFTER_B, false),
        Flag(FLAG_QUEUE_NETWORK_AGENT_EVENTS_IN_SYSTEM_SERVER, false)])
    @Test
    fun testEarlyLinkPropertiesUpdateForVPN() =
            testEarlyLinkPropertiesUpdate(TRANSPORT_VPN, expectEarlyLinkPropertiesUpdate = true)

    // Test the early link properties update for the non-VPN network when the flag
    // QUEUE_NETWORK_AGENT_EVENTS_IN_SYSTEM_SERVER is disabled. That flag is enabled by default in
    // the CSTest.
    @ConnectivityModuleTest
    @FeatureFlags(flags = [Flag(QUEUE_NETWORK_AGENT_EVENTS_AFTER_B, false),
        Flag(FLAG_QUEUE_NETWORK_AGENT_EVENTS_IN_SYSTEM_SERVER, false)])
    @Test
    fun testEarlyLinkPropertiesUpdateForNonVPN() =
            testEarlyLinkPropertiesUpdate(TRANSPORT_WIFI, expectEarlyLinkPropertiesUpdate = false)

    private fun testEarlyLinkPropertiesUpdate(
            transport: Int,
            expectEarlyLinkPropertiesUpdate: Boolean
    ) {
        val capturedResolverConfigs = ArrayTrackRecord<ResolverParamsParcel>().newReadHead()
        doAnswer { inv ->
            capturedResolverConfigs.add(inv.getArgument<ResolverParamsParcel>(0).copy())
            null
        }.`when`(dnsResolver).setResolverConfiguration(any())

        val nc = defaultNc()
                .addTransportType(transport)
                .addCapability(NET_CAPABILITY_TRUSTED)
                .addCapability(NET_CAPABILITY_INTERNET)
        if (TRANSPORT_VPN == transport) {
            nc.removeCapability(NET_CAPABILITY_NOT_VPN)
            nc.setTransportInfo(
                    VpnTransportInfo(
                            VpnManager.TYPE_VPN_SERVICE,
                            "MySession12345",
                            true /* bypassable */,
                            false /* longLivedTcpConnectionsExpensive */
                    )
            )
        }
        val linkAddress = LinkAddress(InetAddresses.parseNumericAddress(IPV4_ADDR), 32)
        val lp = LinkProperties().apply {
            addLinkAddress(linkAddress)
            addRoute(RouteInfo(IpPrefix(ROUTE_PREFIX), null, null))
            addDnsServer(InetAddresses.parseNumericAddress(DNS_ADDR))
        }
        ConnectivitySettingsManager.setPrivateDnsMode(
                context,
                ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC
        )
        val agent = Agent(nc = nc, lp = lp)
        agent.connect()

        val netdInOrder = inOrder(netd)
        netdInOrder.verify(netd).networkCreate(argThat { it.netId == agent.network.netId })
        netdInOrder.verify(netd).networkAddRouteParcel(
                eq(agent.network.netId),
                argThat { it.destination == ROUTE_PREFIX }
        )
        netdInOrder.verify(netd).networkAddRouteParcel(
                eq(agent.network.netId),
                argThat { it.destination == linkAddress.toString() }
        )

        if (expectEarlyLinkPropertiesUpdate) {
            // Update the DNS without the TLS servers because the private DNS hasn't been set.
            assertNotNull(capturedResolverConfigs.poll(0L) {
                it.netId == agent.network.netId &&
                it.servers.any { s -> s == DNS_ADDR } &&
                it.tlsServers.isEmpty()
            })
            // The private DNS has been set. Update the DNS again with the TLS servers.
            assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS) {
                it.netId == agent.network.netId &&
                it.servers.any { s -> s == DNS_ADDR } &&
                it.tlsServers.any { s -> s == DNS_ADDR }
            })
        } else {
            // Update the DNS with the TLS servers because the private DNS has been set.
            // For non-VPN, there is only one push because LinkProperties are applied after
            // the per-network private DNS config is set.
            assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS) {
                it.netId == agent.network.netId &&
                it.servers.any { s -> s == DNS_ADDR } &&
                it.tlsServers.any { s -> s == DNS_ADDR }
            })
            assertNull(capturedResolverConfigs.poll(0L))
        }
    }

    @Test
    fun testRegisterNetworkAgent_nullAgent_throwsNullPointerException() {
        val ni = NetworkInfo(ConnectivityManager.TYPE_WIFI, 0, "WIFI", "")
        val lp = LinkProperties()
        val nc = defaultNc()
        val score = NetworkScore.Builder().build()
        val config = NetworkAgentConfig.Builder().build()
        assertFailsWith<NullPointerException> {
            service.registerNetworkAgent(
                null,
                ni,
                lp,
                nc,
                score,
                null /* localNetworkConfig */,
                config,
                0 /* providerId */
            )
        }
    }

    @Test
    fun testNetworkAgentRegistry_nullArguments_throwNullPointerException() {
        val ni = NetworkInfo(ConnectivityManager.TYPE_WIFI, 0, "WIFI", "")
        val lp = LinkProperties()
        val nc = defaultNc()
        val score = NetworkScore.Builder().build()
        val config = NetworkAgentConfig.Builder().build()
        val na = mock(INetworkAgent::class.java)
        doReturn(Binder()).`when`(na).asBinder()
        val result = service.registerNetworkAgent(
            na,
            ni,
            lp,
            nc,
            score,
            null /* localNetworkConfig */,
            config,
            0 /* providerId */
        )
        assertNotNull(result)
        val registry = result.registry
        assertNotNull(registry)
        assertFailsWith<NullPointerException> { registry.sendScore(null) }
        assertFailsWith<NullPointerException> { registry.sendLocalNetworkConfig(null) }
        assertFailsWith<NullPointerException> { registry.sendAddDscpPolicy(null) }
    }
}

private fun ResolverParamsParcel.copy(): ResolverParamsParcel = parcelingRoundTrip(this)
