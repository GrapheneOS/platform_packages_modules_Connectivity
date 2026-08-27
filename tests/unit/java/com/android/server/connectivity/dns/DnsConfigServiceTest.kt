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
import android.database.ContentObserver
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OFF
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME
import android.net.ConnectivitySettingsManager.PRIVATE_DNS_SPECIFIER
import android.net.ConnectivitySettingsManager.setPrivateDnsHostname
import android.net.ConnectivitySettingsManager.setPrivateDnsMode
import android.net.DnsResolver
import android.net.DnsResolver.Callback
import android.net.DnsResolver.DnsException
import android.net.DnsResolver.FLAG_NO_CACHE_LOOKUP
import android.net.DnsResolver.TYPE_A
import android.net.DnsResolver.TYPE_AAAA
import android.net.IDnsResolver
import android.net.InetAddresses.parseNumericAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.Uri
import android.net.resolv.unstable.ConfigPriority
import android.net.resolv.unstable.IDnsResolverUnstable
import android.net.resolv.unstable.QueryParamsAssignmentParcel
import android.net.resolv.unstable.QueryParamsParcel
import android.net.resolv.unstable.ResolverParamsParcel
import android.net.shared.PrivateDnsConfig
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.test.mock.MockContentResolver
import android.testing.AndroidTestingRunner
import androidx.test.filters.SmallTest
import com.android.internal.util.test.FakeSettingsProvider
import com.android.net.module.util.ArrayTrackRecord
import com.android.server.connectivity.dns.DnsConfigService.CONFIG_ID_CLEARTEXT
import com.android.server.connectivity.dns.DnsConfigService.getPrivateDnsSettingsUris
import com.android.testutils.postAndWait
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.argThat
import org.mockito.ArgumentMatchers.eq
import org.mockito.InOrder
import org.mockito.Mockito
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify

private const val TEST_NETID = 100
private const val TEST_IFACENAME = "wlan0"
private const val TEST_HOSTNAME = "strict.example.com"
private const val TEST_TIMEOUT_MS = 10_000L
private val TEST_CLEARTEXT_SERVERS = arrayOf("2001:db8::1", "192.0.2.1")
private val TEST_TLS_SERVER_IPV6_ADDR = parseNumericAddress("2001:db8::1")
private val TEST_TLS_SERVER_IPV4_ADDR = parseNumericAddress("192.0.2.2")
private val TEST_CAPABILITIES = NetworkCapabilities().apply {
    transportTypes = intArrayOf(TRANSPORT_WIFI)
}
private val TEST_LINKPROPERTIES = LinkProperties().apply {
    interfaceName = TEST_IFACENAME
    for (server in TEST_CLEARTEXT_SERVERS) {
        addDnsServer(parseNumericAddress(server))
    }
}
private val CLEARTEXT_QUERY_PARAMS = QueryParamsParcel(
    CONFIG_ID_CLEARTEXT,
    "",
    TEST_CLEARTEXT_SERVERS,
    "",
    "",
    -1
)
private val TLS_QUERY_PARAMS = QueryParamsParcel(
    CONFIG_ID_CLEARTEXT,
    "",
    TEST_CLEARTEXT_SERVERS,
    "",
    "",
    -1
)

@RunWith(AndroidTestingRunner::class)
@SmallTest
class DnsConfigServiceTest {
    private val contentResolver = MockContentResolver()
    private val contentObservers = mutableListOf<Pair<Uri, ContentObserver>>()
    private val settingChanges = ArrayTrackRecord<Uri>().newReadHead()
    private val context = mock(Context::class.java)
    private val callbacks = mock(DnsConfigService.Callbacks::class.java)
    private val mockDnsResolver = mock(IDnsResolver::class.java)
    private val mockDnsResolverUnstable = mock(IDnsResolverUnstable::class.java)
    private val mockDnsResolverClient = mock(DnsResolver::class.java)
    private val binder = mock(IBinder::class.java)
    private val deps = mock(DnsConfigService.Dependencies::class.java)
    private val handlerThread = HandlerThread("DnsConfigServiceTest")
    private val handler by lazy { Handler(handlerThread.looper) }

    @Before
    fun setUp() {
        doAnswer { invocation ->
            val uri = invocation.getArgument<Uri>(1)
            val observer = invocation.getArgument<ContentObserver>(3)
            contentObservers.add(Pair(uri, observer))
            null
        }.`when`(deps).registerContentObserver(any(), any(), anyBoolean(), any())

        val settingsProvider = FakeSettingsProvider { _, uri ->
            contentObservers.filter { it.first == uri }.forEach {
                it.second.dispatchChange(false, uri)
            }
            settingChanges.add(uri)
        }
        contentResolver.addProvider(Settings.AUTHORITY, settingsProvider)
        doReturn(contentResolver).`when`(context).contentResolver
        doReturn(mockDnsResolverUnstable).`when`(binder).queryLocalInterface(anyString())
        doReturn(binder).`when`(mockDnsResolver).unstableInterface
        doReturn(true).`when`(deps).shouldSetBaseTimeout()
        doReturn(mockDnsResolverClient).`when`(deps).getDnsResolver(any(), any())

        handlerThread.start()
    }

    @After
    fun tearDown() {
        handlerThread.quitSafely()
        handlerThread.join()
        FakeSettingsProvider.clearSettingsProvider()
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
        getPrivateDnsSettingsUris().forEach {
            verify(deps, timeout(TEST_TIMEOUT_MS))
                .registerContentObserver(any(), eq(it), anyBoolean(), any())
        }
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
    fun testDump_doesNotCrash() {
        val service = createService()
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        service.dump(pw)
        assertTrue(sw.toString().contains("DnsConfigService state:"))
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
        setPrivateDnsHostname(context, TEST_HOSTNAME)
        val service = createService()
        val cfg = handler.postAndWait { service.getPrivateDnsConfig() }
        assertNotNull(cfg)
        assertEquals(PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, cfg.mode)
        assertEquals(TEST_HOSTNAME, cfg.hostname)
    }

    private fun doTestSendDnsConfiguration(
        expectedQueryParamsCount: Int,
        expectedAssignmentsCount: Int,
        expectedHostname: String,
    ) {
        val service = createService()

        handler.post {
            service.onCapabilitiesChanged(TEST_NETID, TEST_CAPABILITIES)
            service.onLinkPropertiesChanged(TEST_NETID, TEST_LINKPROPERTIES)
        }

        val (resolverParams, queryParamsList) = verifySetQueryParamsList()
        val assignments = verifySetQueryParamsAssignments()

        assertArrayEquals(arrayOf(TEST_IFACENAME), resolverParams.interfaceNames)
        assertEquals(expectedQueryParamsCount, queryParamsList.size)
        assertEquals(expectedAssignmentsCount, assignments.size)

        val configIds = mutableSetOf<Int>()
        for (qp in queryParamsList) {
            configIds.add(qp.configId)
            if (qp.configId == CONFIG_ID_CLEARTEXT) {
                assertArrayEquals(TEST_CLEARTEXT_SERVERS, qp.ips)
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
        setPrivateDnsHostname(context, TEST_HOSTNAME)
        doTestSendDnsConfiguration(2, 1, TEST_HOSTNAME)
    }

    @Test
    fun testOnPrivateDnsConfigChanged_usesStoredLinkProperties() {
        val service = createService()
        val network = Network(TEST_NETID)

        val storedLp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            addDnsServer(parseNumericAddress(TEST_CLEARTEXT_SERVERS[0]))
        }
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable)

        handler.post { service.onCapabilitiesChanged(TEST_NETID, TEST_CAPABILITIES) }
        // 1. Changing settings before onLinkPropertiesChanged should NOT send config.
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)
        verifyGlobalSettingChanged(PRIVATE_DNS_MODE)
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsAssignmentsForNetwork(
            anyInt(),
            any(),
        )

        // 2. Calling onLinkPropertiesChanged stores storedLp and triggers config send.
        handler.post { service.onLinkPropertiesChanged(TEST_NETID, storedLp) }
        verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)

        // 3. Changing settings (exercising handleGlobalSettingsChanged via SettingsObserver)
        // should use storedLp (which has TEST_CLEARTEXT_SERVERS and TEST_IFACENAME).
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OPPORTUNISTIC)
        verifyGlobalSettingChanged(PRIVATE_DNS_MODE)
        val (resolverParams, _) = verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)
        assertArrayEquals(arrayOf(TEST_IFACENAME), resolverParams.interfaceNames)

        // 4. Calling removeNetwork removes stored LinkProperties so subsequent
        // settings changes do not send config.
        handler.post { service.removeNetwork(network) }
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)
        verifyGlobalSettingChanged(PRIVATE_DNS_MODE)
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsListForNetwork(
            anyInt(),
            any(),
            any(),
        )
        inOrder.verify(mockDnsResolverUnstable, never()).setQueryParamsAssignmentsForNetwork(
            anyInt(),
            any(),
        )
    }

    @Test
    fun testStrictHostnameResolution_resolutionSucceeds_updatesConfigWithResolvedIps() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val (service, queries) = setupStrictModeService(inOrder)
        val cbOrder = Mockito.inOrder(callbacks)
        val initialCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        assertEquals(
            PrivateDnsConfig(TEST_HOSTNAME, null).toParcel(),
            initialCfg.toParcel(),
        )

        handler.post { queries.v6Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV6_ADDR), 0) }
        handler.post { queries.v4Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV4_ADDR), 0) }

        // Verify DNS configuration was sent again upon resolution complete with resolved IPs
        val (resolverParams, queryParamsList) = verifySetQueryParamsList(inOrder)
        val assignments = verifySetQueryParamsAssignments(inOrder)

        assertArrayEquals(arrayOf(TEST_IFACENAME), resolverParams.interfaceNames)
        assertEquals(2, queryParamsList.size)
        assertEquals(CLEARTEXT_QUERY_PARAMS, queryParamsList[0])
        assertEqualsTlsParams(
            queryParamsList[1],
            TEST_HOSTNAME,
            listOf(TEST_TLS_SERVER_IPV6_ADDR, TEST_TLS_SERVER_IPV4_ADDR)
        )
        assertArrayEquals(arrayOf(QueryParamsAssignmentParcel(
            1,
            Int.MAX_VALUE,
            ConfigPriority.PRIORITY_DEVICE,
            queryParamsList[1].configId
        )), assignments)

        // Verify the device-wide config in callback and getPrivateDnsConfig
        val expectedCfg = PrivateDnsConfig(
            TEST_HOSTNAME,
            arrayOf(TEST_TLS_SERVER_IPV6_ADDR, TEST_TLS_SERVER_IPV4_ADDR)
        ).toParcel()
        val defaultCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        cbOrder.verifyNoMoreInteractions()
        assertEquals(expectedCfg, defaultCfg.toParcel())
        assertEquals(expectedCfg, service.getPrivateDnsConfig(Network(TEST_NETID)).toParcel())
    }

    @Test
    fun testStrictHostnameResolution_resolutionFails_noUpdate() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val (_, queries) = setupStrictModeService(inOrder)

        handler.post { queries.v6Cb.onError(DnsException(DnsResolver.ERROR_SYSTEM, null)) }
        handler.postAndWait { queries.v4Cb.onError(DnsException(DnsResolver.ERROR_SYSTEM, null)) }

        inOrder.verifyNoMoreInteractions()
    }

    @Test
    fun testStrictHostnameResolution_removeNetwork_cancelsResolution() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val (service, queries) = setupStrictModeService(inOrder)

        assertFalse(queries.v6Cancellation.isCanceled)
        assertFalse(queries.v4Cancellation.isCanceled)

        handler.postAndWait { service.removeNetwork(Network(TEST_NETID)) }

        inOrder.verifyNoMoreInteractions()
        assertTrue(queries.v6Cancellation.isCanceled)
        assertTrue(queries.v4Cancellation.isCanceled)
    }

    @Test
    fun testStrictHostnameResolution_linkPropertiesChanged_cancelsPreviousAndRestartsResolution() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val (service, initialQueries) = setupStrictModeService(inOrder)

        assertFalse(initialQueries.v6Cancellation.isCanceled)
        assertFalse(initialQueries.v4Cancellation.isCanceled)

        val updatedLp = LinkProperties(TEST_LINKPROPERTIES).apply {
            setDnsServers(listOf(parseNumericAddress(TEST_CLEARTEXT_SERVERS[1])))
        }
        handler.post { service.onLinkPropertiesChanged(TEST_NETID, updatedLp) }

        val (_, queryParamsList) = verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)
        val queriesWithNewServer = verifyDualStackQueries(TEST_HOSTNAME, inOrder)

        assertEquals(listOf(TEST_CLEARTEXT_SERVERS[1]), queryParamsList[0].ips.toList())
        assertTrue(initialQueries.v6Cancellation.isCanceled)
        assertTrue(initialQueries.v4Cancellation.isCanceled)
        assertFalse(queriesWithNewServer.v6Cancellation.isCanceled)
        assertFalse(queriesWithNewServer.v4Cancellation.isCanceled)
    }

    @Test
    fun testStrictHostnameResolution_partialResolution_updatesConfigWithSuccessfulIps() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val (service, queries) = setupStrictModeService(inOrder)

        handler.post { queries.v6Cb.onError(DnsException(DnsResolver.ERROR_SYSTEM, null)) }
        handler.post { queries.v4Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV4_ADDR), 0) }

        val (_, queryParamsList) = verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)

        assertEquals(2, queryParamsList.size)
        assertEqualsTlsParams(
            queryParamsList[1],
            TEST_HOSTNAME,
            listOf(TEST_TLS_SERVER_IPV4_ADDR),
        )

        val expectedCfg = PrivateDnsConfig(
            TEST_HOSTNAME,
            arrayOf(TEST_TLS_SERVER_IPV4_ADDR),
        ).toParcel()
        assertEquals(expectedCfg, service.getPrivateDnsConfig(Network(TEST_NETID)).toParcel())
    }

    @Test
    fun testOnPrivateDnsConfigChanged_switchToStrictMode_startsResolution() {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)

        val service = createService()
        val cbOrder = Mockito.inOrder(callbacks)
        val offCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        assertEquals(PrivateDnsConfig().toParcel(), offCfg.toParcel())

        handler.post { service.onCapabilitiesChanged(TEST_NETID, TEST_CAPABILITIES) }
        handler.post { service.onLinkPropertiesChanged(TEST_NETID, TEST_LINKPROPERTIES) }

        verify(mockDnsResolverClient, never()).query(
            any(),
            any(),
            anyInt(),
            anyInt(),
            any(),
            any(),
            any(),
        )

        setPrivateDnsHostname(context, TEST_HOSTNAME)
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)

        val unresolvedCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        assertEquals(
            PrivateDnsConfig(TEST_HOSTNAME, null).toParcel(),
            unresolvedCfg.toParcel(),
        )
        val queries = verifyDualStackQueries(TEST_HOSTNAME)

        handler.post { queries.v6Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV6_ADDR), 0) }
        handler.post { queries.v4Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV4_ADDR), 0) }

        val resolvedCfg = PrivateDnsConfig(
            TEST_HOSTNAME,
            arrayOf(TEST_TLS_SERVER_IPV6_ADDR, TEST_TLS_SERVER_IPV4_ADDR),
        ).toParcel()
        assertEquals(resolvedCfg, verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder).toParcel())
    }

    @Test
    fun testOnPrivateDnsConfigChanged_switchFromStrictToOff_cancelsResolution() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val cbOrder = Mockito.inOrder(callbacks)
        val (_, queries) = setupStrictModeService(inOrder)
        verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        assertFalse(queries.v6Cancellation.isCanceled)
        assertFalse(queries.v4Cancellation.isCanceled)

        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)
        verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)

        assertTrue(queries.v6Cancellation.isCanceled)
        assertTrue(queries.v4Cancellation.isCanceled)
    }

    @Test
    fun testOnPrivateDnsConfigChanged_switchFromStrictToOff_notifiesCleartextConfig() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        val cbOrder = Mockito.inOrder(callbacks)
        val (_, queries) = setupStrictModeService(inOrder)

        val initialCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        assertEquals(
            PrivateDnsConfig(TEST_HOSTNAME, null).toParcel(),
            initialCfg.toParcel(),
        )

        handler.post { queries.v6Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV6_ADDR), 0) }
        handler.post { queries.v4Cb.onAnswer(listOf(TEST_TLS_SERVER_IPV4_ADDR), 0) }

        val resolvedCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        val expectedResolvedCfg = PrivateDnsConfig(
            TEST_HOSTNAME,
            arrayOf(TEST_TLS_SERVER_IPV6_ADDR, TEST_TLS_SERVER_IPV4_ADDR),
        ).toParcel()
        assertEquals(expectedResolvedCfg, resolvedCfg.toParcel())

        setPrivateDnsMode(context, PRIVATE_DNS_MODE_OFF)

        val offCfg = verifyOnDeviceDefaultPrivateDnsConfigChanged(cbOrder)
        cbOrder.verifyNoMoreInteractions()
        assertEquals(PrivateDnsConfig().toParcel(), offCfg.toParcel())
    }

    @Test
    fun testOnPrivateDnsConfigChanged_oldConfigDeletedWhenSettingsChange() {
        val inOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
        setupStrictModeService(inOrder)

        // Change global setting to a new hostname.
        val newHostname = "other.example.com"
        setPrivateDnsHostname(context, newHostname)
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)

        // Verify new query params are sent to resolver with new config ID
        val (_, newQueryParams) = verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)
        assertEquals(2, newQueryParams.size)
        val newConfigId = newQueryParams[1].configId
        assertTrue(newConfigId > CONFIG_ID_CLEARTEXT)
        assertEquals(newHostname, newQueryParams[1].serverName)

        // Change global setting back to TEST_HOSTNAME.
        // Because the old config was removed from mConfigs when newHostname was applied,
        // it generates a new config ID rather than reusing the old one.
        setPrivateDnsHostname(context, TEST_HOSTNAME)
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)

        val (_, revertedQueryParams) = verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)
        assertEquals(2, revertedQueryParams.size)
        val revertedConfigId = revertedQueryParams[1].configId
        assertTrue(revertedConfigId > newConfigId)
        assertEquals(TEST_HOSTNAME, revertedQueryParams[1].serverName)
    }

    private fun setupStrictModeService(
        inOrder: InOrder = Mockito.inOrder(mockDnsResolverUnstable, mockDnsResolverClient)
    ): Pair<DnsConfigService, DualStackQueries> {
        setPrivateDnsMode(context, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)
        setPrivateDnsHostname(context, TEST_HOSTNAME)
        verifyGlobalSettingChanged(PRIVATE_DNS_MODE)
        verifyGlobalSettingChanged(PRIVATE_DNS_SPECIFIER)

        val service = createService()

        handler.post { service.onCapabilitiesChanged(TEST_NETID, TEST_CAPABILITIES) }
        handler.post { service.onLinkPropertiesChanged(TEST_NETID, TEST_LINKPROPERTIES) }
        verifySetQueryParamsList(inOrder)
        verifySetQueryParamsAssignments(inOrder)

        val initialQueries = verifyDualStackQueries(TEST_HOSTNAME, inOrder)
        return Pair(service, initialQueries)
    }

    private data class DualStackQueries(
        val v6Cb: Callback<List<InetAddress>>,
        val v4Cb: Callback<List<InetAddress>>,
        val v6Cancellation: CancellationSignal,
        val v4Cancellation: CancellationSignal
    )

    private fun verifySetQueryParamsList(
        inOrder: InOrder = Mockito.inOrder(mockDnsResolverUnstable)
    ): Pair<ResolverParamsParcel, Array<QueryParamsParcel>> {
        val resolverParamsCaptor = ArgumentCaptor.forClass(ResolverParamsParcel::class.java)
        val queryParamsListCaptor = ArgumentCaptor.forClass(Array<QueryParamsParcel>::class.java)

        inOrder.verify(
            mockDnsResolverUnstable,
            timeout(TEST_TIMEOUT_MS),
        ).setQueryParamsListForNetwork(
            eq(TEST_NETID),
            resolverParamsCaptor.capture(),
            queryParamsListCaptor.capture(),
        )
        return Pair(resolverParamsCaptor.value, queryParamsListCaptor.value)
    }

    private fun verifySetQueryParamsAssignments(
        inOrder: InOrder = Mockito.inOrder(mockDnsResolverUnstable)
    ): Array<QueryParamsAssignmentParcel> {
        val assignmentsCaptor =
            ArgumentCaptor.forClass(Array<QueryParamsAssignmentParcel>::class.java)
        inOrder.verify(
            mockDnsResolverUnstable,
            timeout(TEST_TIMEOUT_MS),
        ).setQueryParamsAssignmentsForNetwork(
            eq(TEST_NETID),
            assignmentsCaptor.capture(),
        )
        return assignmentsCaptor.value
    }

    private fun verifyOnDeviceDefaultPrivateDnsConfigChanged(
        inOrder: InOrder = Mockito.inOrder(callbacks)
    ): PrivateDnsConfig {
        val captor = ArgumentCaptor.forClass(PrivateDnsConfig::class.java)
        inOrder.verify(callbacks, timeout(TEST_TIMEOUT_MS)).onDeviceDefaultPrivateDnsConfigChanged(
            captor.capture()
        )
        return captor.value
    }

    private fun verifyDualStackQueries(
        hostname: String,
        order: InOrder = Mockito.inOrder(mockDnsResolverClient)
    ): DualStackQueries {
        @Suppress("UNCHECKED_CAST")
        val cbCaptor = ArgumentCaptor.forClass(Callback::class.java)
                as ArgumentCaptor<Callback<List<InetAddress>>>
        val signalCaptor = ArgumentCaptor.forClass(CancellationSignal::class.java)
        val typesCaptor = ArgumentCaptor.forClass(Int::class.java)
        val netIdForResolv = Network(TEST_NETID).getPrivateDnsBypassingCopy().netIdForResolv
        order.verify(mockDnsResolverClient, timeout(TEST_TIMEOUT_MS).times(2)).query(
            argThat { it?.netIdForResolv == netIdForResolv },
            eq(hostname),
            typesCaptor.capture(),
            eq(FLAG_NO_CACHE_LOOKUP),
            any(Executor::class.java),
            signalCaptor.capture(),
            cbCaptor.capture(),
        )
        assertEquals(setOf(TYPE_AAAA, TYPE_A), typesCaptor.allValues.toSet())

        val v6Idx = typesCaptor.allValues.indexOf(TYPE_AAAA)
        val v4Idx = 1 - v6Idx
        return DualStackQueries(
            cbCaptor.allValues[v6Idx],
            cbCaptor.allValues[v4Idx],
            signalCaptor.allValues[v6Idx],
            signalCaptor.allValues[v4Idx]
        )
    }

    @Test
    fun testOnCapabilitiesChanged_initializesNetworkState() {
        val service = createService()
        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACENAME
            for (server in TEST_CLEARTEXT_SERVERS) {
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
            for (server in TEST_CLEARTEXT_SERVERS) {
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

    private fun verifyGlobalSettingChanged(setting: String) {
        assertEquals(Settings.Global.getUriFor(setting), settingChanges.poll(TEST_TIMEOUT_MS))
    }
}

private fun assertEqualsTlsParams(
    actual: QueryParamsParcel,
    tlsName: String,
    tlsIps: List<InetAddress>
) {
    assertEquals(tlsName, actual.serverName)
    assertEquals(tlsIps, actual.ips.map { parseNumericAddress(it) })
    assertEquals("", actual.caCertificate)
    assertEquals("", actual.dohpath)
    assertEquals(-1, actual.port)
}
