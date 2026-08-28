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

import android.net.ConnectivityManager.ACTION_CLEAR_DNS_CACHE
import android.net.ConnectivitySettingsManager
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED
import android.net.NetworkCapabilities.NET_CAPABILITY_TRUSTED
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.ResolverParamsParcel
import android.net.RouteInfo
import android.net.shared.PrivateDnsConfig
import android.os.Build
import com.android.net.module.util.ArrayTrackRecord
import com.android.testutils.ConnectivityModuleTest
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.parcelingRoundTrip
import com.android.tethering.flags.Flags.FLAG_FORCE_USE_QUICHE_0_17
import com.android.tethering.flags.Flags.FLAG_FORCE_USE_QUICHE_0_24
import com.android.tethering.flags.Flags.FLAG_USE_QUICHE_0_24
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer

private const val DNS_ADDR = "8.8.8.8"
private const val IPV4_ADDR = "192.168.2.1"
private const val PRIVATE_DNS_HOSTNAME = "ignore.example.com"
private const val DEFAULT_ROUTE_PREFIX = "0.0.0.0/0"
private const val TLS_IP_ADDR = "1.1.1.1"

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.S)
class CSDnsManagerTest : CSTest() {

    private fun setupNetworkWithDnsServerReachableAfterRouteUpdate(
        capturedResolverConfigs: ArrayTrackRecord<ResolverParamsParcel>.ReadHead
    ): CSAgentWrapper {
        ConnectivitySettingsManager.setPrivateDnsMode(
            context,
            ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME,
        )
        ConnectivitySettingsManager.setPrivateDnsHostname(
            context,
            PRIVATE_DNS_HOSTNAME
        )
        val nc =
            defaultNc().apply {
                addTransportType(TRANSPORT_WIFI)
                addCapability(NET_CAPABILITY_TRUSTED)
                addCapability(NET_CAPABILITY_INTERNET)
                addCapability(NET_CAPABILITY_NOT_SUSPENDED)
            }
        // Initial LinkProperties: DNS server set but NO route to it.
        val lp =
            LinkProperties().apply {
                interfaceName = "wlan0"
                addDnsServer(InetAddresses.parseNumericAddress(DNS_ADDR))
            }
        val clearDnsCacheIntent = context.nextBroadcastIntent(ACTION_CLEAR_DNS_CACHE)
        val agent = Agent(nc = nc, lp = lp)
        agent.connect()
        // Wait for the first configuration push (from connect).
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(DNS_ADDR, servers[0])
            assertTrue(tlsServers.isEmpty())
        }
        // Verify ACTION_CLEAR_DNS_CACHE broadcast.
        assertNotNull(clearDnsCacheIntent.get(HANDLER_TIMEOUT_MS, TimeUnit.MILLISECONDS))

        val tlsIp = InetAddresses.parseNumericAddress(TLS_IP_ADDR)
        val privateDnsConfig = PrivateDnsConfig(PRIVATE_DNS_HOSTNAME, arrayOf(tlsIp))
        val clearDnsCacheIntent2 = context.nextBroadcastIntent(ACTION_CLEAR_DNS_CACHE)
        agent.nmCallbacks.notifyPrivateDnsConfigResolved(privateDnsConfig.toParcel())

        // The private DNS has been set. As the TLS server is unreachable via the existing routes,
        // the TLS server is still empty.
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(DNS_ADDR, servers[0])
            assertTrue(tlsServers.isEmpty())
            assertEquals(PRIVATE_DNS_HOSTNAME, tlsName)
        }
        clearDnsCacheIntent2.assertNotReceived(SHORT_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        // Update LinkProperties to add a route which makes the TLS server reachable.
        // The DNS servers remain exactly the same.
        val lpWithRoute =
            LinkProperties(lp).apply {
                addLinkAddress(LinkAddress(InetAddresses.parseNumericAddress(IPV4_ADDR), 24))
                addRoute(RouteInfo(IpPrefix(DEFAULT_ROUTE_PREFIX), null, "wlan0"))
            }
        val clearDnsCacheIntent3 = context.nextBroadcastIntent(ACTION_CLEAR_DNS_CACHE)
        agent.sendLinkProperties(lpWithRoute)

        // Verify DNS resolver receives a new configuration push due to the route change.
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(DNS_ADDR, servers[0])
            assertTrue(TLS_IP_ADDR in tlsServers)
        }
        // Verify ACTION_CLEAR_DNS_CACHE broadcast.
        assertNotNull(clearDnsCacheIntent3.get(HANDLER_TIMEOUT_MS, TimeUnit.MILLISECONDS))

        return agent
    }

    @ConnectivityModuleTest
    @Test
    fun testDnsReachabilityUpdate() {
        val capturedResolverConfigs = ArrayTrackRecord<ResolverParamsParcel>().newReadHead()
        doAnswer { inv ->
                capturedResolverConfigs.add(inv.getArgument<ResolverParamsParcel>(0).copy())
                null
            }
            .`when`(dnsResolver)
            .setResolverConfiguration(any())

        setupNetworkWithDnsServerReachableAfterRouteUpdate(capturedResolverConfigs)
    }

    @ConnectivityModuleTest
    @Test
    fun testPrivateDnsResolvedTriggersPushAfterRouteUpdate() {
        val capturedResolverConfigs = ArrayTrackRecord<ResolverParamsParcel>().newReadHead()
        doAnswer { inv ->
                capturedResolverConfigs.add(inv.getArgument<ResolverParamsParcel>(0).copy())
                null
            }
            .`when`(dnsResolver)
            .setResolverConfiguration(any())

        val agent = setupNetworkWithDnsServerReachableAfterRouteUpdate(capturedResolverConfigs)

        // notifyPrivateDnsConfigResolved, as the private DNS config is identical to the existing one,
        // no new configuration push and no ACTION_CLEAR_DNS_CACHE broadcast is expected.
        val tlsIp = InetAddresses.parseNumericAddress(TLS_IP_ADDR)
        val privateDnsConfig = PrivateDnsConfig(PRIVATE_DNS_HOSTNAME, arrayOf(tlsIp))
        val clearDnsCacheIntent4 = context.nextBroadcastIntent(ACTION_CLEAR_DNS_CACHE)
        agent.nmCallbacks.notifyPrivateDnsConfigResolved(privateDnsConfig.toParcel())
        assertNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))
        clearDnsCacheIntent4.assertNotReceived(SHORT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
    @ConnectivityModuleTest
    @Test
    fun testPrivateDnsConfigResolvedStale() {
        val capturedResolverConfigs = ArrayTrackRecord<ResolverParamsParcel>().newReadHead()
        doAnswer { inv ->
                capturedResolverConfigs.add(inv.getArgument<ResolverParamsParcel>(0).copy())
                null
            }
            .`when`(dnsResolver)
            .setResolverConfiguration(any())

        // The default on Android is opportunistic mode ("Automatic").
        ConnectivitySettingsManager.setPrivateDnsMode(
            context,
            ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC,
        )
        ConnectivitySettingsManager.setPrivateDnsHostname(
            context,
            "ignored.example.com"
        )
        waitForIdle()

        val nc = defaultNc().apply {
            addTransportType(TRANSPORT_WIFI)
            addCapability(NET_CAPABILITY_TRUSTED)
            addCapability(NET_CAPABILITY_INTERNET)
            addCapability(NET_CAPABILITY_NOT_SUSPENDED)
        }
        val lp = LinkProperties().apply {
            interfaceName = "wlan0"
            addDnsServer(InetAddresses.parseNumericAddress(DNS_ADDR))
            addLinkAddress(LinkAddress(InetAddresses.parseNumericAddress(IPV4_ADDR), 24))
            addRoute(RouteInfo(IpPrefix(DEFAULT_ROUTE_PREFIX), null, "wlan0"))
        }
        val agent = Agent(nc = nc, lp = lp)
        agent.connect()

        // Capture initial configuration push (opportunistic mode, but TLS
        // server list is empty since it hasn't resolved yet).
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(DNS_ADDR, servers[0])
            assertTrue(tlsServers.isEmpty())
        }

        // In opportunistic mode, the resolver configuration is also updated with the opportunistic TLS servers.
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(DNS_ADDR, servers[0])
            assertTrue(DNS_ADDR in tlsServers)
        }

        // Switch setting to strict mode.
        ConnectivitySettingsManager.setPrivateDnsMode(
            context,
            ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME,
        )
        ConnectivitySettingsManager.setPrivateDnsHostname(
            context,
            "strict.example.com"
        )

        // CS receives the setting change and pushes config to dnsResolver.
        // It should still have empty tlsServers as strict mode server has not been resolved.
        // The mode change and hostname change trigger two resolver config updates.
        // The first update has empty tlsName (or old hostname).
        // The second update has strict.example.com tlsName.
        // We only care about the second one.
        val config = assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS) {
            it.tlsName == "strict.example.com"
        })
        with(config) {
            assertEquals(agent.network.netId, netId)
            assertTrue(tlsServers.isEmpty())
        }

        // Simulate receiving a resolved private DNS config for opportunistic mode
        // (which is now stale since setting is strict mode).
        val tlsIp = InetAddresses.parseNumericAddress(TLS_IP_ADDR)
        val staleConfig = PrivateDnsConfig(
            ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC,
            "",
            arrayOf(tlsIp),
            false,
            "",
            arrayOf(),
            "",
            -1
        )
        agent.nmCallbacks.notifyPrivateDnsConfigResolved(staleConfig.toParcel())

        // The stale resolved config should be ignored, so no configuration push should occur.
        assertNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))

        // Send a resolved config matching the current strict mode settings.
        val validConfig = PrivateDnsConfig(
            ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME,
            "strict.example.com",
            arrayOf(tlsIp),
            false,
            "",
            arrayOf(),
            "",
            -1
        )
        agent.nmCallbacks.notifyPrivateDnsConfigResolved(validConfig.toParcel())

        // This one should be applied, triggering a resolver params push with the resolved TLS server.
        with(assertNotNull(capturedResolverConfigs.poll(HANDLER_TIMEOUT_MS))) {
            assertEquals(agent.network.netId, netId)
            assertEquals(TLS_IP_ADDR, tlsServers[0])
        }
    }

    @Test
    fun testIsQuiche024Enabled_forceFlags() {
        // Default unforced: follows FLAG_USE_QUICHE_0_24
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_17, false)
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_24, false)
        setFeatureEnabled(FLAG_USE_QUICHE_0_24, false)
        assertFalse(deps.isQuiche024Enabled())

        setFeatureEnabled(FLAG_USE_QUICHE_0_24, true)
        assertTrue(deps.isQuiche024Enabled())

        // Force 0.24 overrides read-write flag when false
        setFeatureEnabled(FLAG_USE_QUICHE_0_24, false)
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_24, true)
        assertTrue(deps.isQuiche024Enabled())

        // Force 0.17 overrides read-write flag when true
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_24, false)
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_17, true)
        setFeatureEnabled(FLAG_USE_QUICHE_0_24, true)
        assertFalse(deps.isQuiche024Enabled())

        // Both forced: throws IllegalStateException
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_24, true)
        setFeatureEnabled(FLAG_FORCE_USE_QUICHE_0_17, true)
        assertFailsWith<IllegalStateException> {
            deps.isQuiche024Enabled()
        }
    }
}

private fun ResolverParamsParcel.copy(): ResolverParamsParcel = parcelingRoundTrip(this)
