/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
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

package com.android.server.connectivity.mdns.util

import android.net.InetAddresses
import android.net.nsd.NsdServiceInfo
import android.net.nsd.OffloadEngine
import android.os.Build
import com.android.net.module.util.CollectionUtils
import com.android.server.connectivity.mdns.MdnsConstants
import com.android.server.connectivity.mdns.MdnsConstants.EMPTY_NETWORK_CAPABILITIES
import com.android.server.connectivity.mdns.MdnsConstants.FLAG_TRUNCATED
import com.android.server.connectivity.mdns.MdnsConstants.IPV4_SOCKET_ADDR
import com.android.server.connectivity.mdns.MdnsConstants.IPV6_SOCKET_ADDR
import com.android.server.connectivity.mdns.MdnsFeatureFlags
import com.android.server.connectivity.mdns.MdnsInetAddressRecord
import com.android.server.connectivity.mdns.MdnsPacket
import com.android.server.connectivity.mdns.MdnsPacketReader
import com.android.server.connectivity.mdns.MdnsPointerRecord
import com.android.server.connectivity.mdns.MdnsRecord
import com.android.server.connectivity.mdns.MdnsResponse
import com.android.server.connectivity.mdns.MdnsServiceInfo
import com.android.server.connectivity.mdns.MdnsServiceRecord
import com.android.server.connectivity.mdns.MdnsServiceTypeClient
import com.android.server.connectivity.mdns.MdnsTextRecord
import com.android.server.connectivity.mdns.SocketKey
import com.android.server.connectivity.mdns.util.MdnsUtils.createQueryDatagramPackets
import com.android.server.connectivity.mdns.util.MdnsUtils.responseMatchesInstanceNameAndSubtypes
import com.android.server.connectivity.mdns.util.MdnsUtils.truncateServiceName
import com.android.testutils.DevSdkIgnoreRule
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.assertEmpty
import com.android.testutils.assertSameElements
import com.google.common.truth.Truth.assertThat
import java.net.DatagramPacket
import java.net.Inet4Address
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock

@RunWith(DevSdkIgnoreRunner::class)
@DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.S_V2)
class MdnsUtilsTest {
    companion object {
        private const val SERVICE_TYPE = "_googlecast._tcp.local"
        private val SERVICE_TYPE_LABELS: Array<String> =
            SERVICE_TYPE.split('.').toTypedArray()

        // Use a fixed value for testing purposes
        const val FAKE_RESPONSE_RECEIVE_TIME = 1000L
    }

    @Test
    fun testTruncateServiceName() {
        assertEquals(truncateServiceName("测试abcde", 7), "测试a")
        assertEquals(truncateServiceName("测试abcde", 100), "测试abcde")
    }

    @Test
    fun testTypeEqualsOrIsSubtype() {
        assertTrue(MdnsUtils.typeEqualsOrIsSubtype(
            arrayOf("_type", "_tcp", "local"),
            arrayOf("_type", "_TCP", "local")
        ))
        assertTrue(MdnsUtils.typeEqualsOrIsSubtype(
            arrayOf("_type", "_tcp", "local"),
            arrayOf("a", "_SUB", "_type", "_TCP", "local")
        ))
        assertFalse(MdnsUtils.typeEqualsOrIsSubtype(
            arrayOf("_sub", "_type", "_tcp", "local"),
                arrayOf("_type", "_TCP", "local")
        ))
        assertFalse(MdnsUtils.typeEqualsOrIsSubtype(
                arrayOf("a", "_other", "_type", "_tcp", "local"),
                arrayOf("a", "_SUB", "_type", "_TCP", "local")
        ))
    }

    @Test
    fun testCreateQueryDatagramPackets() {
        // Question data bytes:
        // Name label(17)(duplicated labels) + PTR type(2) + cacheFlush(2) = 21
        //
        // Known answers data bytes:
        // Name label(17)(duplicated labels) + PTR type(2) + cacheFlush(2) + receiptTimeMillis(4)
        // + Data length(2) + Pointer data(18)(duplicated labels) = 45
        val questions = mutableListOf<MdnsRecord>()
        val knownAnswers = mutableListOf<MdnsRecord>()
        for (i in 1..100) {
            questions.add(MdnsPointerRecord(arrayOf("_testservice$i", "_tcp", "local"), false))
            knownAnswers.add(MdnsPointerRecord(
                    arrayOf("_testservice$i", "_tcp", "local"),
                    0L,
                    false,
                    4_500_000L,
                    arrayOf("MyTestService$i", "_testservice$i", "_tcp", "local")
            ))
        }
        // MdnsPacket data bytes:
        // Questions(21 * 100) + Answers(45 * 100) = 6600 -> at least 5 packets
        val query = MdnsPacket(
                MdnsConstants.FLAGS_QUERY,
                questions as List<MdnsRecord>,
                knownAnswers as List<MdnsRecord>,
                emptyList(),
                emptyList()
        )
        // Expect the oversize MdnsPacket to be separated into 5 DatagramPackets.
        val bufferSize = 1500
        val packets = createQueryDatagramPackets(
                ByteArray(bufferSize),
                query,
                MdnsConstants.IPV4_SOCKET_ADDR
        )
        assertEquals(5, packets.size)
        assertTrue(packets.all { packet -> packet.length < bufferSize })

        val mdnsPacket = createMdnsPacketFromMultipleDatagramPackets(packets)
        assertEquals(query.flags, mdnsPacket.flags)
        assertContentEquals(query.questions, mdnsPacket.questions)
        assertContentEquals(query.answers, mdnsPacket.answers)
    }

    private fun createMdnsPacketFromMultipleDatagramPackets(
            packets: List<DatagramPacket>
    ): MdnsPacket {
        var flags = 0
        val questions = mutableListOf<MdnsRecord>()
        val answers = mutableListOf<MdnsRecord>()
        for ((index, packet) in packets.withIndex()) {
            val mdnsPacket = MdnsPacket.parse(
                MdnsPacketReader(
                    packet.data,
                    packet.length
                )
            )
            if (index != packets.size - 1) {
                assertTrue((mdnsPacket.flags and FLAG_TRUNCATED) == FLAG_TRUNCATED)
            }
            flags = mdnsPacket.flags
            questions.addAll(mdnsPacket.questions)
            answers.addAll(mdnsPacket.answers)
        }
        return MdnsPacket(flags, questions, answers, emptyList(), emptyList())
    }

    @Test
    fun testCheckAllPacketsWithSameAddress() {
        val buffer = ByteArray(10)
        val v4Packet = DatagramPacket(buffer, buffer.size, IPV4_SOCKET_ADDR)
        val otherV4Packet = DatagramPacket(
            buffer,
            buffer.size,
            InetAddresses.parseNumericAddress("192.0.2.1"),
            1234
        )
        val v6Packet = DatagramPacket(ByteArray(10), 10, IPV6_SOCKET_ADDR)
        val otherV6Packet = DatagramPacket(
            buffer,
            buffer.size,
            InetAddresses.parseNumericAddress("2001:db8::"),
            1234
        )
        assertTrue(MdnsUtils.checkAllPacketsWithSameAddress(listOf()))
        assertTrue(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v4Packet)))
        assertTrue(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v4Packet, v4Packet)))
        assertFalse(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v4Packet, otherV4Packet)))
        assertTrue(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v6Packet)))
        assertTrue(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v6Packet, v6Packet)))
        assertFalse(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v6Packet, otherV6Packet)))
        assertFalse(MdnsUtils.checkAllPacketsWithSameAddress(listOf(v4Packet, v6Packet)))
    }

    @Test
    fun testConvertNsdServiceInfoToMdnsResponseWhenServiceIsNull() {
        val nsdServiceInfo = NsdServiceInfo(null, null)
        assertNull(MdnsUtils.convertNsdServiceInfoToMdnsResponse(
            nsdServiceInfo,
            false,
            null,
            FAKE_RESPONSE_RECEIVE_TIME,
            null
        ))
    }

    @Test
    fun testConvertNsdServiceInfoToMdnsResponseWhenServiceIsEmpty() {
        val nsdServiceInfo = NsdServiceInfo("", "")
        assertNull(MdnsUtils.convertNsdServiceInfoToMdnsResponse(
            nsdServiceInfo,
            false,
            null,
            FAKE_RESPONSE_RECEIVE_TIME,
            null
        ))
    }

    @Test
    fun testCreateOffloadServiceInfoSetsAllPropertiesCorrectly() {
        val discoveryOffloadInfo = MdnsServiceTypeClient.DiscoveryOffloadInfo(
            "MyService",
            SERVICE_TYPE,
            listOf("subtype0", "subtype1"),
            "My.TestHost"
        )
        val offloadType =
            (OffloadEngine.OFFLOAD_TYPE_QUERY or OffloadEngine.OFFLOAD_TYPE_FILTER_REPLIES).toLong()

        val result = MdnsUtils.createOffloadServiceInfoFromDiscoveryOffload(
            discoveryOffloadInfo,
            offloadType
        )

        assertEquals(discoveryOffloadInfo.hostname, result.hostname)
        assertEquals("_googlecast._tcp", result.key.serviceType)
        assertEquals(discoveryOffloadInfo.serviceName, result.key.serviceName)
        assertSameElements(discoveryOffloadInfo.subtypes, result.subtypes)
        assertThat(offloadType).isEqualTo(result.offloadType)
    }

    @Test
    fun testConvertIncompleteNsdServiceInfoToMdnsResponse() {
        val featureFlags = MdnsFeatureFlags.newBuilder().setAllFlagsForTesting()
            .setAvoidAdvertisingEmptyTxtRecords(true).build()
        val nsdServiceInfo = NsdServiceInfo("MyService", SERVICE_TYPE).also { it ->
            it.subtypes = setOf("subtype0", "subtype1")
        }
        val responseReceiveTime = FAKE_RESPONSE_RECEIVE_TIME
        val isServiceLost = false
        val expectedPointerRecords = listOf(
            MdnsPointerRecord(
                arrayOf(*SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
            MdnsPointerRecord(
                arrayOf(
                    "subtype0",
                    MdnsConstants.SUBTYPE_LABEL,
                    *SERVICE_TYPE_LABELS,
                    MdnsUtils.LOCAL_TLD
                ),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
            MdnsPointerRecord(
                arrayOf(
                    "subtype1",
                    MdnsConstants.SUBTYPE_LABEL,
                    *SERVICE_TYPE_LABELS,
                    MdnsUtils.LOCAL_TLD
                ),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
        )

        val mdnsResponse = MdnsUtils.convertNsdServiceInfoToMdnsResponse(
            nsdServiceInfo,
            isServiceLost,
            SocketKey(
                null,
                1,
                "lo",
                EMPTY_NETWORK_CAPABILITIES
            ),
            responseReceiveTime,
            featureFlags
        )

        assertEquals(3, mdnsResponse.pointerRecords.size)
        assertSameElements(expectedPointerRecords, mdnsResponse.pointerRecords)
        assertNull(mdnsResponse.serviceRecord)
        assertNull(mdnsResponse.textRecord)
        assertEmpty(mdnsResponse.inet4AddressRecords)
        assertEmpty(mdnsResponse.inet6AddressRecords)
    }

    @Test
    fun testConvertCompleteNsdServiceInfoToMdnsResponse() {
        val nsdServiceInfo = NsdServiceInfo("MyService", SERVICE_TYPE).also { it ->
            it.hostname = "My.TestHost"
            it.port = 5353
            it.subtypes = setOf("subtype0", "subtype1")
            it.setAttribute("attr1", "attr1Value".toByteArray())
            it.setAttribute("attr2", "attr2Value".toByteArray())
            it.hostAddresses = listOf(
                InetAddresses.parseNumericAddress("192.0.2.123"),
                InetAddresses.parseNumericAddress("2001:db8::123")
            )
        }
        val responseReceiveTime = FAKE_RESPONSE_RECEIVE_TIME
        val isServiceLost = false
        val featureFlags = MdnsFeatureFlags.newBuilder().setAllFlagsForTesting()
            .setAvoidAdvertisingEmptyTxtRecords(true).build()
        val expectedSrvRecord = MdnsServiceRecord (
            arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD),
            responseReceiveTime,
            true,
            MdnsRecord.EXPIRATION_MAX,
            0,
            0,
            5353,
            arrayOf("My", "TestHost")
        )
        val expectedTextRecord = MdnsTextRecord (
            arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD),
            responseReceiveTime,
            true,
            MdnsRecord.EXPIRATION_MAX,
            listOf(
                MdnsServiceInfo.TextEntry("attr1", "attr1Value".toByteArray()),
                MdnsServiceInfo.TextEntry("attr2", "attr2Value".toByteArray())
            )
        )
        val expectedPointerRecords = listOf(
            MdnsPointerRecord(
                arrayOf(*SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
            MdnsPointerRecord(
                arrayOf(
                    "subtype0",
                    MdnsConstants.SUBTYPE_LABEL,
                    *SERVICE_TYPE_LABELS,
                    MdnsUtils.LOCAL_TLD
                ),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
            MdnsPointerRecord(
                arrayOf(
                    "subtype1",
                    MdnsConstants.SUBTYPE_LABEL,
                    *SERVICE_TYPE_LABELS,
                    MdnsUtils.LOCAL_TLD
                ),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                arrayOf("MyService", *SERVICE_TYPE_LABELS, MdnsUtils.LOCAL_TLD)
            ),
        )
        val (ipv4, ipv6) = nsdServiceInfo.hostAddresses.partition { it is Inet4Address }
        val expectedInet4AddressRecordList = ipv4.map {
            MdnsInetAddressRecord(
                arrayOf(nsdServiceInfo.hostname, MdnsUtils.LOCAL_TLD),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                it
            )
        }
        val expectedInet6AddressRecordList = ipv6.map {
            MdnsInetAddressRecord(
                arrayOf(nsdServiceInfo.hostname, MdnsUtils.LOCAL_TLD),
                responseReceiveTime,
                true,
                MdnsRecord.EXPIRATION_MAX,
                it
            )
        }

        val mdnsResponse = MdnsUtils.convertNsdServiceInfoToMdnsResponse(
            nsdServiceInfo,
            isServiceLost,
            SocketKey(
                null,
                1,
                "lo",
                EMPTY_NETWORK_CAPABILITIES
            ),
            responseReceiveTime,
            featureFlags
        )

        assertNotNull(mdnsResponse.serviceRecord)
        assertEquals(expectedSrvRecord, mdnsResponse.serviceRecord)
        assertEquals(MdnsRecord.EXPIRATION_MAX, mdnsResponse.serviceRecord.ttl)
        assertNotNull(mdnsResponse.textRecord)
        assertEquals(expectedTextRecord, mdnsResponse.textRecord)
        assertEquals(3, mdnsResponse.pointerRecords.size)
        assertSameElements(expectedPointerRecords, mdnsResponse.pointerRecords)
        assertEquals(nsdServiceInfo.hostAddresses.size, ipv4.size + ipv6.size)
        assertSameElements(expectedInet4AddressRecordList, mdnsResponse.inet4AddressRecords)
        assertSameElements(expectedInet6AddressRecordList, mdnsResponse.inet6AddressRecords)
    }

    @Test
    fun testBuildMdnsServiceInfoFromResponse() {
        val serviceInstanceName = "MyTestService"
        val serviceType = "_testservice._tcp.local"
        val hostName = "Android_000102030405060708090A0B0C0D0E0F.local"
        val port = 12345
        val ttlTime = 120000L
        val testElapsedRealtime = 123L
        val serviceName = "$serviceInstanceName.$serviceType".split(".").toTypedArray()
        val v4Address = "192.0.2.1"
        val v6Address = "2001:db8::1"
        val interfaceIndex = 99
        val socketKey = mock(SocketKey::class.java)
        doReturn(1234567890L).`when`(socketKey).getCreationCapabilitiesBits()
        val builder = MdnsResponse.Builder(
            0 /* now */,
            serviceName,
            interfaceIndex,
            null /* network */
        )
        // Set PTR record
        builder.addPointerRecord(MdnsPointerRecord(
                serviceType.split(".").toTypedArray(),
                testElapsedRealtime,
                false /* cacheFlush */,
                ttlTime,
                serviceName
        ))
        // Set SRV record.
        builder.setServiceRecord(MdnsServiceRecord(
            serviceName,
            testElapsedRealtime,
            false /* cacheFlush */,
            ttlTime,
            0 /* servicePriority */,
            0 /* serviceWeight */,
            port,
            hostName.split(".").toTypedArray()
        ))
        // Set TXT record.
        builder.setTextRecord(MdnsTextRecord(
            serviceName,
            testElapsedRealtime,
            true /* cacheFlush */,
            0L /* ttlMillis */,
            listOf(MdnsServiceInfo.TextEntry.fromString("somedifferent=entry"))
        ))
        // Set InetAddress record.
        builder.addInet4AddressRecord(MdnsInetAddressRecord(
                hostName.split(".").toTypedArray(),
                testElapsedRealtime,
                true /* cacheFlush */,
                0L /* ttlMillis */,
                InetAddresses.parseNumericAddress(v4Address)
        ))
        builder.addInet6AddressRecord(MdnsInetAddressRecord(
                hostName.split(".").toTypedArray(),
                testElapsedRealtime,
                true /* cacheFlush */,
                0L /* ttlMillis */,
                InetAddresses.parseNumericAddress(v6Address)
        ))

        // Convert a MdnsResponse to a MdnsServiceInfo
        val serviceInfo = MdnsUtils.buildMdnsServiceInfoFromResponse(
                builder.build(),
                serviceType.split(".").toTypedArray(),
                testElapsedRealtime,
                socketKey
        )

        assertEquals(serviceInstanceName, serviceInfo.serviceInstanceName)
        assertArrayEquals(serviceType.split(".").toTypedArray(), serviceInfo.serviceType)
        assertArrayEquals(hostName.split(".").toTypedArray(), serviceInfo.hostName)
        assertEquals(port, serviceInfo.port)
        assertEquals(1, serviceInfo.ipv4Addresses.size)
        assertEquals(v4Address, serviceInfo.ipv4Addresses[0])
        assertEquals(1, serviceInfo.ipv6Addresses.size)
        assertEquals(v6Address, serviceInfo.ipv6Addresses[0])
        assertEquals(interfaceIndex, serviceInfo.interfaceIndex)
        assertEquals(null, serviceInfo.network)
        assertEquals(mapOf("somedifferent" to "entry"), serviceInfo.attributes)
        assertEquals(1234567890L, serviceInfo.creationCapabilitiesBits)
    }

    private fun createResponse(
            serviceInstanceName: String,
            serviceType: String,
            subType: String? = null
    ): MdnsResponse {
        val serviceTypeArray = if (subType != null) {
            MdnsUtils.constructFullSubtype(
                serviceType.split(".").toTypedArray(),
                "_$subType"
            )
        } else {
            serviceType.split(".").toTypedArray()
        }
        val serviceNameArray = CollectionUtils.prependArray(
                String::class.java,
                serviceTypeArray,
                serviceInstanceName
        )
        val builder =
            MdnsResponse.Builder(
                0 /* now */,
                serviceNameArray,
                99 /* interfaceIndex */,
                null /* network */
            )
        builder.addPointerRecord(MdnsPointerRecord(
                serviceTypeArray,
                120000L /* receiptTimeMillis */,
                false /* cacheFlush */,
                0L /* ttlTime */,
                serviceNameArray
        ))
        return builder.build()
    }

    @Test
    fun testResponseMatchesInstanceNameAndSubtypes() {
        val serviceInstanceName = "MyTestService"
        val serviceType = "_testservice._tcp.local"
        val subType = "subtype"
        val response = createResponse(serviceInstanceName, serviceType)
        val responseWithSubType = createResponse(serviceInstanceName, serviceType, subType)

        // No instance name and subtypes
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                response,
                null /* instanceName */,
                emptyList() /* subTypes */
        ))
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                null /* instanceName */,
                emptyList() /* subTypes */
        ))
        // Has instance name but no subtypes
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                response,
                serviceInstanceName,
                emptyList() /* subTypes */
        ))
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                serviceInstanceName,
                emptyList() /* subTypes */
        ))
        // Has subtypes but no instance name
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                response,
                null /* instanceName */,
                listOf(subType)
        ))
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                null /* instanceName */,
                listOf(subType)
        ))
        // Has both instance name and subtypes
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                response,
                serviceInstanceName,
                listOf(subType)
        ))
        assertTrue(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                serviceInstanceName,
                listOf(subType)
        ))
        // Has other instance name
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                response,
                "OtherTestService",
                emptyList() /* subTypes */
        ))
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                "OtherTestService",
                emptyList() /* subTypes */
        ))
        // Has other subtypes
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                response,
                null /* instanceName */,
                listOf("othersubtype")
        ))
        assertFalse(responseMatchesInstanceNameAndSubtypes(
                responseWithSubType,
                null /* instanceName */,
                listOf("othersubtype")
        ))
    }
}
