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

import android.net.DnsResolver
import android.net.DnsResolver.Callback
import android.net.DnsResolver.FLAG_NO_CACHE_LOOKUP
import android.net.DnsResolver.TYPE_A
import android.net.DnsResolver.TYPE_AAAA
import android.net.InetAddresses.parseNumericAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.testing.AndroidTestingRunner
import android.util.SparseArray
import android.util.SparseIntArray
import androidx.test.filters.SmallTest
import com.android.net.module.util.SharedLog
import com.android.server.connectivity.dns.DnsConfig.PROTO_CLEARTEXT
import com.android.server.connectivity.dns.DnsConfig.PROTO_DOT
import com.android.server.connectivity.dns.DnsConfigService.CONFIG_ID_CLEARTEXT
import com.android.testutils.postAndWait
import java.net.InetAddress
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.argThat
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify

private const val TEST_NETID = 100
private const val CONFIG_ID_DOT_1 = 2
private const val CONFIG_ID_DOT_2 = 3
private const val TEST_HOSTNAME_1 = "dot1.example.com"
private const val TEST_HOSTNAME_2 = "dot2.example.com"
private const val TEST_IFACE_1 = "wlan0"

private val TEST_SERVER_1 = parseNumericAddress("192.0.2.1")
private val TEST_SERVER_2 = parseNumericAddress("192.0.2.2")
private val TEST_RESOLVED_ADDR = parseNumericAddress("2001:db8::1")

@RunWith(AndroidTestingRunner::class)
@SmallTest
class DnsNetworkStateTest {
    private val callback = mock(DnsNetworkState.NetworkStateCallback::class.java)
    private val dnsResolverClient = mock(DnsResolver::class.java)
    private val log = SharedLog("DnsNetworkStateTest")
    private val handlerThread = HandlerThread("DnsNetworkStateTest")
    private val handler by lazy { Handler(handlerThread.looper) }

    private val cleartextConfig = DnsConfig(PROTO_CLEARTEXT, null, 0, null)
    private val dotConfig1 = DnsConfig(PROTO_DOT, TEST_HOSTNAME_1, 853, null)
    private val dotConfig2 = DnsConfig(PROTO_DOT, TEST_HOSTNAME_2, 853, null)

    private val testCapabilities = NetworkCapabilities().apply {
        transportTypes = intArrayOf(TRANSPORT_WIFI)
    }
    private val testLinkProperties = LinkProperties().apply {
        interfaceName = TEST_IFACE_1
        addDnsServer(TEST_SERVER_1)
    }

    private lateinit var state: DnsNetworkState

    @Before
    fun setUp() {
        handlerThread.start()
        state = DnsNetworkState(TEST_NETID, callback, handler, log, dnsResolverClient)
    }

    @After
    fun tearDown() {
        handlerThread.quitSafely()
        handlerThread.join()
    }

    @Test
    fun testUpdateConfigStatesForNetwork_addRetainRemove() {
        val initialConfigs = SparseArray<DnsConfig>().apply {
            put(CONFIG_ID_CLEARTEXT, cleartextConfig)
            put(CONFIG_ID_DOT_1, dotConfig1)
        }

        state.updateConfigStatesForNetwork(initialConfigs)

        assertEquals(2, state.configStates.size())
        val initialDot1State = state.configStates.get(CONFIG_ID_DOT_1)
        assertNotNull(initialDot1State)
        assertEquals(dotConfig1, initialDot1State.config)

        // Verify that resolution was started for dotConfig1
        val signalCaptor1 = ArgumentCaptor.forClass(CancellationSignal::class.java)
        verifyDualStackQueryStarted(TEST_HOSTNAME_1, signalCaptor1)

        // Update with dotConfig1 retained, cleartext removed, dotConfig2 added
        val updatedConfigs = SparseArray<DnsConfig>().apply {
            put(CONFIG_ID_DOT_1, dotConfig1)
            put(CONFIG_ID_DOT_2, dotConfig2)
        }

        clearInvocations(dnsResolverClient)
        state.updateConfigStatesForNetwork(updatedConfigs)

        assertEquals(2, state.configStates.size())
        assertNull(state.configStates.get(CONFIG_ID_CLEARTEXT))
        // Verify dotConfig1 is retained (same instance)
        assertSame(initialDot1State, state.configStates.get(CONFIG_ID_DOT_1))
        val dot2State = state.configStates.get(CONFIG_ID_DOT_2)
        assertNotNull(dot2State)
        assertEquals(dotConfig2, dot2State.config)

        // Verify resolution was started for dotConfig2
        val signalCaptor2 = ArgumentCaptor.forClass(CancellationSignal::class.java)
        verifyDualStackQueryStarted(TEST_HOSTNAME_2, signalCaptor2)

        // Remove all configs
        state.updateConfigStatesForNetwork(SparseArray())
        assertEquals(0, state.configStates.size())

        // Verify active queries were cancelled when removed
        assertTrue(signalCaptor2.allValues.all { it.isCanceled })
    }

    @Test
    fun testHandleLinkPropertiesChange_incompleteParams_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Capabilities have not been set yet, so params.isComplete() is false
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)

        assertEquals(testLinkProperties, state.linkProperties)
        assertFalse(state.params.isComplete())
        verify(callback, never()).notifyNetworkResolverParamsUpdated(anyInt(), any())
    }

    @Test
    fun testHandleLinkPropertiesChange_completeParams_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Set capabilities first
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, never()).notifyNetworkResolverParamsUpdated(anyInt(), any())

        // Set link properties to make params complete
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)

        assertEquals(testLinkProperties, state.linkProperties)
        assertTrue(state.params.isComplete())
        verify(callback).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))
    }

    @Test
    fun testHandleLinkPropertiesChange_unchanged_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleNetworkCapabilitiesChange(testCapabilities)
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(
            callback,
            times(1)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))

        // Call again with identical LinkProperties and deviceWideGroup
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(callback, times(1)).notifyNetworkResolverParamsUpdated(anyInt(), any())
    }

    @Test
    fun testHandleLinkPropertiesChange_restartsResolution() {
        val configs = SparseArray<DnsConfig>().apply {
            put(CONFIG_ID_DOT_1, dotConfig1)
        }
        state.updateConfigStatesForNetwork(configs)
        val initialSignalCaptor = ArgumentCaptor.forClass(CancellationSignal::class.java)
        verifyDualStackQueryStarted(TEST_HOSTNAME_1, initialSignalCaptor)

        val updatedLp = LinkProperties(testLinkProperties).apply {
            addDnsServer(TEST_SERVER_2)
        }
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_DOT, CONFIG_ID_DOT_1) }

        clearInvocations(dnsResolverClient)
        state.handleLinkPropertiesChange(updatedLp, deviceWideGroup)

        // Previous resolution cancelled and restarted
        assertTrue(initialSignalCaptor.allValues.all { it.isCanceled })
        verifyDualStackQueryStarted(TEST_HOSTNAME_1)
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_incompleteParams_noCallback() {
        // LinkProperties have not been set yet, so params.isComplete() is false
        state.handleNetworkCapabilitiesChange(testCapabilities)

        assertFalse(state.params.isComplete())
        verify(callback, never()).notifyNetworkResolverParamsUpdated(anyInt(), any())
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_completeParams_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Set LinkProperties first (cleartext servers set)
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(callback, never()).notifyNetworkResolverParamsUpdated(anyInt(), any())

        // Set capabilities to complete params
        state.handleNetworkCapabilitiesChange(testCapabilities)

        assertTrue(state.params.isComplete())
        verify(callback).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_unchanged_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(
            callback,
            times(1)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))

        // Call again with identical capabilities
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, times(1)).notifyNetworkResolverParamsUpdated(anyInt(), any())
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_capabilitiesChange_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(
            callback,
            times(1)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))

        // Change capability (not metered; note in practice this should use
        // NET_CAPABILITY_TEMPORARILY_NOT_METERED but production code still only looks at the
        // immutable capability)
        val unmeteredCapabilities = NetworkCapabilities(testCapabilities).apply {
            addCapability(NET_CAPABILITY_NOT_METERED)
        }
        state.handleNetworkCapabilitiesChange(unmeteredCapabilities)
        verify(
            callback,
            times(2)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))
    }

    @Test
    fun testHandleResolutionComplete_triggersCallbacks() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_DOT, CONFIG_ID_DOT_1) }
        state.handleNetworkCapabilitiesChange(testCapabilities)
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(
            callback,
            times(1)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))

        val configs = SparseArray<DnsConfig>().apply {
            put(CONFIG_ID_DOT_1, dotConfig1)
        }
        state.updateConfigStatesForNetwork(configs)

        val cbCaptor = ArgumentCaptor.forClass(Callback::class.java)
                as ArgumentCaptor<Callback<List<InetAddress>>>

        val typesCaptor = ArgumentCaptor.forClass(Int::class.java)
        val netIdForResolv = Network(TEST_NETID).getPrivateDnsBypassingCopy().netIdForResolv

        verify(dnsResolverClient, times(2)).query(
            argThat { it?.netIdForResolv == netIdForResolv },
            eq(TEST_HOSTNAME_1),
            typesCaptor.capture(),
            eq(FLAG_NO_CACHE_LOOKUP),
            any(Executor::class.java),
            any(CancellationSignal::class.java),
            cbCaptor.capture(),
        )

        // Post answer on both callbacks
        val v6Idx = typesCaptor.allValues.indexOf(TYPE_AAAA)
        val v4Idx = 1 - v6Idx
        handler.postAndWait {
            cbCaptor.allValues[v6Idx].onAnswer(listOf(TEST_RESOLVED_ADDR), 0)
            cbCaptor.allValues[v4Idx].onAnswer(listOf(TEST_SERVER_1), 0)
        }

        val dot1State = state.configStates.get(CONFIG_ID_DOT_1)
        assertNotNull(dot1State.queryParameters)
        assertEquals(
            listOf(TEST_RESOLVED_ADDR, TEST_SERVER_1),
            dot1State.queryParameters?.serverAddresses
        )

        // Verify callbacks were fired
        verify(
            callback,
            times(2)
        ).notifyNetworkResolverParamsUpdated(eq(TEST_NETID), eq(state.params))
        verify(callback).notifyQueryParametersUpdated(eq(state), eq(CONFIG_ID_DOT_1))
    }

    @Test
    fun testCancelAllOperations() {
        val configs = SparseArray<DnsConfig>().apply {
            put(CONFIG_ID_DOT_1, dotConfig1)
            put(CONFIG_ID_DOT_2, dotConfig2)
        }
        state.updateConfigStatesForNetwork(configs)

        val signalCaptor = ArgumentCaptor.forClass(CancellationSignal::class.java)
        verify(dnsResolverClient, times(4)).query(
            any(),
            any(),
            anyInt(),
            anyInt(),
            any(),
            signalCaptor.capture(),
            any(),
        )

        assertFalse(signalCaptor.allValues.any { it.isCanceled })

        state.cancelAllOperations()

        assertTrue(signalCaptor.allValues.all { it.isCanceled })
    }

    private fun verifyDualStackQueryStarted(
        hostname: String,
        signalCaptor: ArgumentCaptor<CancellationSignal>? = null
    ) {
        val netIdForResolv = Network(TEST_NETID).getPrivateDnsBypassingCopy().netIdForResolv
        val typesCaptor = ArgumentCaptor.forClass(Int::class.java)
        if (signalCaptor != null) {
            verify(dnsResolverClient, times(2)).query(
                argThat { it?.netIdForResolv == netIdForResolv },
                eq(hostname),
                typesCaptor.capture(),
                eq(FLAG_NO_CACHE_LOOKUP),
                any(Executor::class.java),
                signalCaptor.capture(),
                any(),
            )
        } else {
            verify(dnsResolverClient, times(2)).query(
                argThat { it?.netIdForResolv == netIdForResolv },
                eq(hostname),
                typesCaptor.capture(),
                eq(FLAG_NO_CACHE_LOOKUP),
                any(Executor::class.java),
                any(CancellationSignal::class.java),
                any(),
            )
        }
        assertEquals(setOf(TYPE_AAAA, TYPE_A), typesCaptor.allValues.toSet())
    }
}
