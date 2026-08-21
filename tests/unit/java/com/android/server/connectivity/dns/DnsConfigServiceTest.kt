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

package com.android.server.connectivity.dns

import android.content.Context
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OFF
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME
import android.net.ConnectivitySettingsManager.setPrivateDnsHostname
import android.net.ConnectivitySettingsManager.setPrivateDnsMode
import android.net.IDnsResolver
import android.net.InetAddresses.parseNumericAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.resolv.unstable.ConfigPriority
import android.net.resolv.unstable.IDnsResolverUnstable
import android.net.resolv.unstable.QueryParamsAssignmentParcel
import android.net.resolv.unstable.QueryParamsParcel
import android.net.resolv.unstable.ResolverParamsParcel
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.test.mock.MockContentResolver
import android.testing.AndroidTestingRunner
import androidx.test.filters.SmallTest
import com.android.internal.util.test.FakeSettingsProvider
import com.android.server.connectivity.dns.DnsConfigService.CONFIG_ID_CLEARTEXT
import com.android.testutils.postAndWait
import java.net.InetAddress
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify

private const val TEST_NETID = 100
private const val TEST_IFACENAME = "wlan0"
private const val TEST_TIMEOUT_MS = 10_000L
private val TEST_SERVERS = arrayOf("8.8.8.8", "8.8.4.4")

@RunWith(AndroidTestingRunner::class)
@SmallTest
class DnsConfigServiceTest {
    private val contentResolver = MockContentResolver()
    private val context = mock(Context::class.java)
    private val callbacks = mock(DnsConfigService.Callbacks::class.java)
    private val mockDnsResolver = mock(IDnsResolver::class.java)
    private val mockDnsResolverUnstable = mock(IDnsResolverUnstable::class.java)
    private val binder = mock(IBinder::class.java)
    private val deps = mock(DnsConfigService.Dependencies::class.java)
    private val handlerThread = HandlerThread("DnsConfigServiceTest")
    private val handler by lazy { Handler(handlerThread.looper) }

    @Before
    fun setUp() {
        contentResolver.addProvider(Settings.AUTHORITY, FakeSettingsProvider())
        doReturn(contentResolver).`when`(context).contentResolver
        doReturn(mockDnsResolverUnstable).`when`(binder).queryLocalInterface(anyString())
        doReturn(binder).`when`(mockDnsResolver).unstableInterface
        doReturn(true).`when`(deps).shouldSetBaseTimeout()

        handlerThread.start()
    }

    @After
    fun tearDown() {
        handlerThread.quitSafely()
        handlerThread.join()
    }

    private fun createService(): DnsConfigService {
        val service = DnsConfigService(
            context,
            callbacks,
            handlerThread.looper,
            mockDnsResolver,
            deps,
        )
        service.initializeDnsResolverUnstable(mockDnsResolver, "", false)
        return service
    }

    @Test
    fun testEmptyMethods_DoesNotCrash() {
        val service = createService()
        val network = Network(TEST_NETID)
        val lp = LinkProperties()
        val nc = NetworkCapabilities()

        service.getPrivateDnsConfig(network)
        service.removeNetwork(network)
        service.onCapabilitiesChanged(TEST_NETID, nc)
        service.onLinkPropertiesChanged(TEST_NETID, lp)
        service.updatePrivateDnsStatus(TEST_NETID, lp, 1000)
        service.forceRestartPrivateDnsValidation(TEST_NETID)
    }

    @Test
    fun testGetPrivateDnsConfig_offMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)
        val service = createService()
        val cfg = handler.postAndWait { service.getPrivateDnsConfig() }
        assertNotNull(cfg)
        assertEquals(PRIVATE_DNS_MODE_OFF, cfg.mode)
    }

    @Test
    fun testGetPrivateDnsConfig_automaticMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OPPORTUNISTIC)
        val service = createService()
        val cfg = handler.postAndWait { service.getPrivateDnsConfig() }
        assertNotNull(cfg)
        assertEquals(PRIVATE_DNS_MODE_OPPORTUNISTIC, cfg.mode)
    }

    @Test
    fun testGetPrivateDnsConfig_strictMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)
        setPrivateDnsHostname(context, "strict.example.com")
        val service = createService()
        val cfg = handler.postAndWait { service.getPrivateDnsConfig() }
        assertNotNull(cfg)
        assertEquals(PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, cfg.mode)
        assertEquals("strict.example.com", cfg.hostname)
    }

    private fun doTestSendDnsConfiguration(
        expectedQueryParamsCount: Int,
        expectedAssignmentsCount: Int,
        expectedHostname: String
    ) {
        val service = createService()

        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            for (server in TEST_SERVERS) {
                addDnsServer(InetAddress.getByName(server))
            }
        }
        val nc = NetworkCapabilities().apply {
            setTransportTypes(intArrayOf(TRANSPORT_WIFI))
        }

        handler.post {
            service.onCapabilitiesChanged(TEST_NETID, nc)
            service.onLinkPropertiesChanged(TEST_NETID, lp)
        }

        val resolverParamsCaptor = ArgumentCaptor.forClass(ResolverParamsParcel::class.java)
        val queryParamsListCaptor = ArgumentCaptor.forClass(Array<QueryParamsParcel>::class.java)
        val assignmentsCaptor =
            ArgumentCaptor.forClass(Array<QueryParamsAssignmentParcel>::class.java)

        verify(mockDnsResolverUnstable, timeout(TEST_TIMEOUT_MS)).setQueryParamsListForNetwork(
            eq(TEST_NETID),
            resolverParamsCaptor.capture(),
            queryParamsListCaptor.capture()
        )
        verify(mockDnsResolverUnstable, timeout(TEST_TIMEOUT_MS))
            .setQueryParamsAssignmentsForNetwork(
                eq(TEST_NETID),
                assignmentsCaptor.capture()
            )

        val resolverParams = resolverParamsCaptor.value
        assertArrayEquals(arrayOf(TEST_IFACENAME), resolverParams.interfaceNames)

        val queryParamsList = queryParamsListCaptor.value
        assertEquals(expectedQueryParamsCount, queryParamsList.size)

        val assignments = assignmentsCaptor.value
        assertEquals(expectedAssignmentsCount, assignments.size)

        val configIds = mutableSetOf<Int>()
        for (qp in queryParamsList) {
            configIds.add(qp.configId)
            if (qp.configId == CONFIG_ID_CLEARTEXT) {
                assertArrayEquals(TEST_SERVERS, qp.ips)
                assertEquals("", qp.serverName)
            } else {
                assertArrayEquals(emptyArray(), qp.ips)
                assertEquals(expectedHostname, qp.serverName)
            }
        }
        assertEquals(expectedQueryParamsCount, configIds.size)

        for (assignment in assignments) {
            assertEquals(1, assignment.startUid)
            assertEquals(Int.MAX_VALUE, assignment.endUid)
            assertEquals(ConfigPriority.PRIORITY_DEVICE, assignment.priority)
            assertTrue(configIds.contains(assignment.configId))
        }
    }

    @Test
    fun testSendDnsConfiguration_offMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)
        doTestSendDnsConfiguration(1, 1, "")
    }

    @Test
    fun testSendDnsConfiguration_automaticMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OPPORTUNISTIC)
        doTestSendDnsConfiguration(2, 2, "")
    }

    @Test
    fun testSendDnsConfiguration_strictMode() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)
        setPrivateDnsHostname(context, "strict.example.com")
        doTestSendDnsConfiguration(2, 1, "strict.example.com")
    }

    @Test
    fun testOnPrivateDnsConfigChanged_usesStoredLinkProperties() {
        val service = createService()
        val network = Network(TEST_NETID)
        val storedLp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            addDnsServer(InetAddress.getByName(TEST_SERVERS[0]))
        }
        val nc = NetworkCapabilities().apply {
            setTransportTypes(intArrayOf(TRANSPORT_WIFI))
        }
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable)

        handler.post { service.onCapabilitiesChanged(TEST_NETID, nc) }
        // 1. Calling onPrivateDnsConfigChanged before onLinkPropertiesChanged
        // should NOT send config.
        handler.postAndWait { service.onPrivateDnsConfigChanged(TEST_NETID) }
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )

        // 2. Calling onLinkPropertiesChanged stores storedLp and triggers config send.
        handler.post { service.onLinkPropertiesChanged(TEST_NETID, storedLp) }
        inOrder.verify(mockDnsResolverUnstable, timeout(TEST_TIMEOUT_MS))
            .setQueryParamsListForNetwork(eq(TEST_NETID), any(), any())

        // 3. Modifying storedLp and calling onPrivateDnsConfigChanged(netId)
        // should use storedLp (which has TEST_SERVERS and TEST_IFACENAME).
        storedLp.addDnsServer(InetAddress.getByName(TEST_SERVERS[1]))
        handler.post { service.onPrivateDnsConfigChanged(TEST_NETID) }
        val resolverParamsCaptor = ArgumentCaptor.forClass(ResolverParamsParcel::class.java)
        inOrder.verify(mockDnsResolverUnstable, timeout(TEST_TIMEOUT_MS))
            .setQueryParamsListForNetwork(
                eq(TEST_NETID),
                resolverParamsCaptor.capture(),
                any()
            )
        assertArrayEquals(arrayOf(TEST_IFACENAME), resolverParamsCaptor.value.interfaceNames)

        // 4. Calling removeNetwork removes stored LinkProperties so subsequent
        // onPrivateDnsConfigChanged does not send config.
        handler.post { service.removeNetwork(network) }
        handler.postAndWait { service.onPrivateDnsConfigChanged(TEST_NETID) }
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )
    }

    @Test
    fun testOnCapabilitiesChanged_initializesNetworkState() {
        val service = createService()
        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            for (server in TEST_SERVERS) {
                addDnsServer(parseNumericAddress(server))
            }
        }
        val nc = NetworkCapabilities().apply {
            transportTypes = intArrayOf(TRANSPORT_WIFI)
        }

        handler.post {
            service.onCapabilitiesChanged(TEST_NETID, nc)
            service.onLinkPropertiesChanged(TEST_NETID, lp)
        }
        verify(mockDnsResolverUnstable, timeout(TEST_TIMEOUT_MS))
            .setQueryParamsListForNetwork(eq(TEST_NETID), any(), any())
    }

    @Test
    fun testOnLinkPropertiesChanged_unknownNetwork_ignored() {
        val service = createService()
        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            for (server in TEST_SERVERS) {
                addDnsServer(InetAddress.getByName(server))
            }
        }

        handler.postAndWait { service.onLinkPropertiesChanged(TEST_NETID, lp) }

        verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )
    }

    @Test
    fun testForceRestartPrivateDnsValidation_unknownNetwork_ignored() {
        val service = createService()

        handler.postAndWait { service.forceRestartPrivateDnsValidation(TEST_NETID) }

        verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )
    }
}
