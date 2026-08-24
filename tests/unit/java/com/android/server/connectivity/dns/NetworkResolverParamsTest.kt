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
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.testing.AndroidTestingRunner
import android.util.SparseIntArray
import androidx.test.filters.SmallTest
import com.android.server.connectivity.dns.DnsConfig.PROTO_CLEARTEXT
import com.android.server.connectivity.dns.DnsConfig.PROTO_DOT
import com.android.server.connectivity.dns.DnsConfigService.CONFIG_ID_CLEARTEXT
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val TEST_IFACE_1 = "wlan0"
private const val TEST_DOMAINS = "android.com google.com"
private const val CONFIG_ID_DOT_1 = 2

@RunWith(AndroidTestingRunner::class)
@SmallTest
class NetworkResolverParamsTest {

    private lateinit var params: NetworkResolverParams

    @Before
    fun setUp() {
        params = NetworkResolverParams()
    }

    @Test
    fun testUpdateWithNetworkCapabilities() {
        val nc1 = NetworkCapabilities().apply {
            transportTypes = intArrayOf(TRANSPORT_WIFI)
        }

        assertTrue(params.updateWithNetworkCapabilities(nc1))
        assertArrayEquals(intArrayOf(TRANSPORT_WIFI), params.transportTypes)
        assertTrue(params.meteredNetwork)

        // Calling with the same capabilities should return false (no change)
        assertFalse(params.updateWithNetworkCapabilities(nc1))

        // Updating with unmetered capability changes meteredNetwork
        val nc2 = NetworkCapabilities(nc1).apply {
            addCapability(NET_CAPABILITY_NOT_METERED)
        }
        assertTrue(params.updateWithNetworkCapabilities(nc2))
        assertArrayEquals(intArrayOf(TRANSPORT_WIFI), params.transportTypes)
        assertFalse(params.meteredNetwork)

        // Updating transports
        val nc3 = NetworkCapabilities(nc2).apply {
            transportTypes = intArrayOf(TRANSPORT_ETHERNET)
        }
        assertTrue(params.updateWithNetworkCapabilities(nc3))
        assertArrayEquals(intArrayOf(TRANSPORT_ETHERNET), params.transportTypes)
    }

    @Test
    fun testUpdateWithLinkProperties() {
        val lp1 = LinkProperties().apply {
            interfaceName = TEST_IFACE_1
            domains = TEST_DOMAINS
            addDnsServer(parseNumericAddress("8.8.8.8"))
            addDnsServer(parseNumericAddress("2001:4860:4860::8888"))
        }

        assertTrue(params.updateWithLinkProperties(lp1))
        assertArrayEquals(arrayOf("8.8.8.8", "2001:4860:4860::8888"), params.cleartextServers)
        assertArrayEquals(arrayOf("android.com", "google.com"), params.domains)
        assertArrayEquals(arrayOf(TEST_IFACE_1), params.interfaceNames)

        // Calling with same LinkProperties should return false
        assertFalse(params.updateWithLinkProperties(lp1))

        // Changing DNS servers
        val lp2 = LinkProperties(lp1).apply {
            setDnsServers(listOf(parseNumericAddress("8.8.4.4")))
        }
        assertTrue(params.updateWithLinkProperties(lp2))
        assertArrayEquals(arrayOf("8.8.4.4"), params.cleartextServers)

        // Changing domains
        val lp3 = LinkProperties(lp2).apply {
            domains = "example.com"
        }
        assertTrue(params.updateWithLinkProperties(lp3))
        assertArrayEquals(arrayOf("example.com"), params.domains)

        // Empty domains
        val lp4 = LinkProperties(lp3).apply {
            domains = null
        }
        assertTrue(params.updateWithLinkProperties(lp4))
        assertArrayEquals(emptyArray<String>(), params.domains)
    }

    @Test
    fun testUpdateWithPrivateDnsConfig() {
        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACE_1
            addDnsServer(parseNumericAddress("8.8.8.8"))
        }
        val group1 = SparseIntArray().apply {
            put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT)
        }

        // Initial update with LinkProperties and group
        assertTrue(params.updateWithPrivateDnsConfig(lp, group1))
        assertArrayEquals(arrayOf("8.8.8.8"), params.cleartextServers)
        assertEquals(group1.size(), params.configGroup?.size())
        assertEquals(CONFIG_ID_CLEARTEXT, params.configGroup?.get(PROTO_CLEARTEXT))

        // Same LinkProperties and same group -> no change
        val sameGroup1 = SparseIntArray().apply {
            put(PROTO_CLEARTEXT, CONFIG_ID_CLEARTEXT)
        }
        assertFalse(params.updateWithPrivateDnsConfig(lp, sameGroup1))

        // Updating only group
        val group2 = SparseIntArray().apply {
            put(PROTO_DOT, CONFIG_ID_DOT_1)
        }
        assertTrue(params.updateWithPrivateDnsConfig(lp, group2))
        assertEquals(group2.size(), params.configGroup?.size())
        assertEquals(CONFIG_ID_DOT_1, params.configGroup?.get(PROTO_DOT))

        // Passing null group
        assertTrue(params.updateWithPrivateDnsConfig(lp, null))
        assertNull(params.configGroup)

        // Passing null group again -> no change
        assertFalse(params.updateWithPrivateDnsConfig(lp, null))
    }

    @Test
    fun testIsComplete() {
        // Newly initialized params has empty transportTypes and null cleartextServers
        assertFalse(params.isComplete)

        // Set capabilities only (cleartextServers still null)
        val nc = NetworkCapabilities().apply {
            transportTypes = intArrayOf(TRANSPORT_WIFI)
        }
        params.updateWithNetworkCapabilities(nc)
        assertFalse(params.isComplete)

        // Set LinkProperties to populate cleartextServers -> isComplete is true
        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACE_1
            addDnsServer(parseNumericAddress("8.8.8.8"))
        }
        params.updateWithLinkProperties(lp)
        assertTrue(params.isComplete)

        // Empty transportTypes -> isComplete is false
        val emptyNc = NetworkCapabilities()
        params.updateWithNetworkCapabilities(emptyNc)
        assertFalse(params.isComplete)
    }

    @Test
    fun testToParcel() {
        params.sampleValiditySeconds = 1200
        params.successThreshold = 50
        params.minSamples = 10
        params.maxSamples = 32
        params.baseTimeoutMsec = 500
        params.retryCount = 3

        val nc = NetworkCapabilities().apply {
            transportTypes = intArrayOf(TRANSPORT_WIFI)
            addCapability(NET_CAPABILITY_NOT_METERED)
        }
        params.updateWithNetworkCapabilities(nc)

        val lp = LinkProperties().apply {
            interfaceName = TEST_IFACE_1
            domains = "example.com"
            addDnsServer(parseNumericAddress("8.8.8.8"))
        }
        params.updateWithLinkProperties(lp)

        val parcel = params.toParcel()
        assertEquals(1200, parcel.sampleValiditySeconds)
        assertEquals(50, parcel.successThreshold)
        assertEquals(10, parcel.minSamples)
        assertEquals(32, parcel.maxSamples)
        assertEquals(500, parcel.baseTimeoutMsec)
        assertEquals(3, parcel.retryCount)
        assertArrayEquals(arrayOf("example.com"), parcel.domains)
        assertArrayEquals(arrayOf(TEST_IFACE_1), parcel.interfaceNames)
        assertArrayEquals(intArrayOf(TRANSPORT_WIFI), parcel.transportTypes)
        assertFalse(parcel.meteredNetwork)
    }
}
