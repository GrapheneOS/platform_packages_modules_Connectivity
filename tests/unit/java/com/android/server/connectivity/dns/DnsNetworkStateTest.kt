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

import android.net.InetAddresses.parseNumericAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.testing.AndroidTestingRunner
import android.util.SparseIntArray
import androidx.test.filters.SmallTest
import com.android.net.module.util.SharedLog
import com.android.server.connectivity.dns.DnsConfig.PROTO_CLEARTEXT
import com.android.server.connectivity.dns.DnsConfigService.CONFIG_ID_CLEARTEXT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify

private const val TEST_NETID = 100
private const val TEST_IFACE_1 = "wlan0"

private val TEST_SERVER_1 = parseNumericAddress("192.0.2.1")

@RunWith(AndroidTestingRunner::class)
@SmallTest
class DnsNetworkStateTest {
    private val callback = mock(DnsNetworkState.NetworkStateCallback::class.java)
    private val log = SharedLog("DnsNetworkStateTest")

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
        state = DnsNetworkState(TEST_NETID, callback, log)
    }

    @Test
    fun testHandleLinkPropertiesChange_incompleteParams_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Capabilities have not been set yet, so params.isComplete() is false
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)

        assertEquals(testLinkProperties, state.linkProperties)
        assertFalse(state.params.isComplete)
        verify(callback, never()).notifyNetworkConfigUpdated(anyInt(), any())
    }

    @Test
    fun testHandleLinkPropertiesChange_completeParams_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Set capabilities first
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, never()).notifyNetworkConfigUpdated(anyInt(), any())

        // Set link properties to make params complete
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)

        assertEquals(testLinkProperties, state.linkProperties)
        assertTrue(state.params.isComplete)
        verify(callback).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))
    }

    @Test
    fun testHandleLinkPropertiesChange_unchanged_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleNetworkCapabilitiesChange(testCapabilities)
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(callback, times(1)).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))

        // Call again with identical LinkProperties and deviceWideGroup
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(callback, times(1)).notifyNetworkConfigUpdated(anyInt(), any())
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_incompleteParams_noCallback() {
        // LinkProperties have not been set yet, so params.isComplete() is false
        state.handleNetworkCapabilitiesChange(testCapabilities)

        assertFalse(state.params.isComplete)
        verify(callback, never()).notifyNetworkConfigUpdated(anyInt(), any())
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_completeParams_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        // Set LinkProperties first (cleartext servers set)
        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        verify(callback, never()).notifyNetworkConfigUpdated(anyInt(), any())

        // Set capabilities to complete params
        state.handleNetworkCapabilitiesChange(testCapabilities)

        assertTrue(state.params.isComplete)
        verify(callback).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_unchanged_noCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, times(1)).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))

        // Call again with identical capabilities
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, times(1)).notifyNetworkConfigUpdated(anyInt(), any())
    }

    @Test
    fun testHandleNetworkCapabilitiesChange_capabilitiesChange_triggersCallback() {
        val deviceWideGroup = SparseIntArray().apply { put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT) }

        state.handleLinkPropertiesChange(testLinkProperties, deviceWideGroup)
        state.handleNetworkCapabilitiesChange(testCapabilities)
        verify(callback, times(1)).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))

        // Change capability (not metered; note in practice this should use
        // NET_CAPABILITY_TEMPORARILY_NOT_METERED but production code still only looks at the
        // immutable capability)
        val unmeteredCapabilities = NetworkCapabilities(testCapabilities).apply {
            addCapability(NET_CAPABILITY_NOT_METERED)
        }
        state.handleNetworkCapabilitiesChange(unmeteredCapabilities)
        verify(callback, times(2)).notifyNetworkConfigUpdated(eq(TEST_NETID), eq(state.params))
    }
}
