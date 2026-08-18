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

package android.net.cts

import android.Manifest.permission.NETWORK_SETTINGS
import android.content.Context
import android.net.ConnectivitySettingsManager
import android.net.ConnectivitySettingsManager.L4S_DEVELOPER_OPTION_AUTOMATIC
import android.net.ConnectivitySettingsManager.L4S_DEVELOPER_OPTION_ENABLED
import android.net.Network
import android.net.connectivity.com.android.net.module.util.IpUtils
import android.os.Build
import android.os.SystemClock
import android.platform.test.annotations.AppModeFull
import android.system.OsConstants.IPPROTO_TCP
import com.android.net.module.util.NetworkStackConstants.IPV4_CHECKSUM_OFFSET
import com.android.net.module.util.NetworkStackConstants.TCPHDR_ACK
import com.android.net.module.util.NetworkStackConstants.TCPHDR_AE
import com.android.net.module.util.NetworkStackConstants.TCPHDR_DOFF_MASK
import com.android.net.module.util.NetworkStackConstants.TCPHDR_FIN
import com.android.net.module.util.NetworkStackConstants.TCPHDR_FLAGS_MASK
import com.android.net.module.util.NetworkStackConstants.TCPHDR_PSH
import com.android.net.module.util.NetworkStackConstants.TCPHDR_SYN
import com.android.net.module.util.NetworkStackConstants.TCP_CHECKSUM_OFFSET
import com.android.net.module.util.NetworkStackConstants.TCP_HEADER_MIN_LEN
import com.android.net.module.util.Struct
import com.android.net.module.util.structs.AccEcnOpt172Len11
import com.android.net.module.util.structs.AccEcnOpt174Len11
import com.android.net.module.util.structs.Ipv4Header
import com.android.net.module.util.structs.Ipv6Header
import com.android.net.module.util.structs.TcpHeader
import com.android.testutils.ConnectivityModuleTest
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.DumpTestUtils
import com.android.testutils.runAsShell
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@IgnoreUpTo(Build.VERSION_CODES.BAKLAVA)
@RunWith(DevSdkIgnoreRunner::class)
@AppModeFull(reason = "Cannot create test network in instant app mode")
@ConnectivityModuleTest
class L4sTest : TestInterfaceBase() {
    // ECN Congestion Experienced values in the IP header.
    private val IPV4_TOS_CE: Int = 0b11
    private val IPV6_VTF_CE: Int = 0b11 shl 20

    private val L4S_SYN_FLAGS = TCPHDR_SYN or ace(0b111)

    private var l4sOptionval: Int? = null

    // Convenience functions to avoid calling toInt() frequently.
    private infix fun Byte.and(i: Int) = (this.toInt() and i).toByte()
    private infix fun Byte.or(i: Int) = (this.toInt() or i).toByte()

    @Before
    fun ensureL4sEnabled() {
        assumeTrue("L4S not enabled", isL4sEnabled() != null)
        l4sOptionval = ConnectivitySettingsManager.getL4sDeveloperOption(context)
    }

    @After
    fun maybeRestoreL4sSetting() {
        if (l4sOptionval != null) {
            setL4sDeveloperOptionAndCheck(l4sOptionval!!)
        }
    }

    private fun checkOutgoingSyn(network: Network, addr: InetAddress, expectL4sFlags: Boolean) {
        val expectedFlags = if (expectL4sFlags) L4S_SYN_FLAGS else TCPHDR_SYN
        attemptTcpConnection(network, addr)
        var pkt = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
            matchTcpPacket(packet, addr, TCPHDR_SYN, expectedFlags)
        })
        val protoDesc = if (addr is Inet4Address) "IPv4" else "IPv6"
        val flagsDesc = if (expectL4sFlags) "L4S" else "non-L4s"
        assertNotNull(pkt, "Did not receive $protoDesc SYN with $flagsDesc flags")
    }

    @Test
    fun testL4sSyn() {
        checkOutgoingSyn(network, OFF_LINK_IPV4_ADDRESS, false)
        checkOutgoingSyn(network, OFF_LINK_IPV6_ADDRESS, false)

        setL4sDeveloperOptionAndCheck(L4S_DEVELOPER_OPTION_ENABLED)

        checkOutgoingSyn(network, OFF_LINK_IPV4_ADDRESS, true)
        checkOutgoingSyn(network, OFF_LINK_IPV6_ADDRESS, true)
    }

    private fun ace(cep: Int) = cep shl 6

    fun doTestAccEcnOption(network: Network, addr: InetAddress) {
        setL4sDeveloperOptionAndCheck(L4S_DEVELOPER_OPTION_ENABLED)

        val channel = startTcpConnection(network, addr)
        try {
            // Open connection and expect a SYN with L4S flags.
            var flags = L4S_SYN_FLAGS
            val syn = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
                matchTcpPacket(packet, addr, TCPHDR_SYN, flags)
            })
            assertNotNull(syn, "Did not receive SYN with L4S flags")

            // Respond with a SYN+ACK that has the L4S flags and AccECN option, and a CE mark
            // to simulate that the SYN+ACK encountered congestion on the way back.
            val synAck = reflectTcpPacket(syn, true /* markCe */)
            packetReader.sendResponse(synAck)

            // Expect concluding ACK. The SYN+ACK was marked CE, so client r.cep=6 and ACE=110.
            flags = TCPHDR_ACK or ace(0b110)
            val ack = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
                matchTcpPacket(packet, addr, TCPHDR_ACK, flags)})
            assertNotNull(ack, "Did not receive concluding ACK")

            // Send a data packet.
            val data = byteArrayOf(0x01, 0x02, 0x03, 0x04)
            channel.finishConnect()
            channel.write(ByteBuffer.wrap(data))

            // Since the client has not received anything else, the data packet still has ACE=110.
            flags = TCPHDR_ACK or TCPHDR_PSH or ace(0b110)
            val pkt = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
                matchTcpPacket(packet, addr, TCPHDR_ACK or TCPHDR_PSH, flags)})
            assertNotNull(pkt, "Did not receive data packet")

            // The AccECN option should count 1 byte, and 1 byte experiencing congestion.
            val optSize = Struct.getSize(AccEcnOpt174Len11::class.java)
            val optOffset = pkt.size - data.size - optSize - 1 // 1 byte of padding after option
            val accEcnOpt = Struct.parse(
                AccEcnOpt174Len11::class.java,
                Arrays.copyOfRange(pkt, optOffset, optOffset + optSize)
            )
            assertEquals(174, accEcnOpt.kind)
            assertEquals(11, accEcnOpt.length)
            // TODO: the only byte received was the SYN+ACK, and that was CE marked.
            // Per section 3.2.1., the counters are initialized to e0b=1, ceb=0, e1b=0.
            // Since then, the only byte received was the SYN+ACK, and that was CE marked.
            // So shouldn't the counters be e0b=1, ceb=1, e1b=0?
            assertContentEquals(byteArrayOf(0, 0, 1), accEcnOpt.ee1b)
            assertContentEquals(byteArrayOf(0, 0, 0), accEcnOpt.eceb)
            assertContentEquals(byteArrayOf(0, 0, 1), accEcnOpt.ee0b)
        } finally {
            channel.close()
        }
    }

    @Test
    fun testAccEcnOptionIpv4() {
        doTestAccEcnOption(network, OFF_LINK_IPV4_ADDRESS)
    }

    @Test
    fun testAccEcnOptionIpv6() {
        doTestAccEcnOption(network, OFF_LINK_IPV6_ADDRESS)
    }

    private fun doTestSynRetransmitNoACE(network: Network, addr: InetAddress) {
        setL4sDeveloperOptionAndCheck(L4S_DEVELOPER_OPTION_ENABLED)

        val channel = startTcpConnection(network, addr)
        try {
            // The first SYN should have L4S flags (ACE=111).
            val syn = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
                matchTcpPacket(packet, addr, TCPHDR_SYN, L4S_SYN_FLAGS)
            })
            assertNotNull(syn, "Did not receive first SYN with L4S flags")

            // Do not respond to the SYN.
            // Wait for the retransmitted SYN and verify it does NOT have ACE=111.
            val retransmitSyn = packetReader.poll(TEST_TIMEOUT_MS, { packet ->
                matchTcpPacket(packet, addr, TCPHDR_SYN, TCPHDR_SYN)
            })
            assertNotNull(retransmitSyn,
                "Did not receive retransmitted SYN without L4S flags")
        } finally {
            channel.close()
        }
    }

    @Test
    fun testSynRetransmitNoACEIpv4() {
        doTestSynRetransmitNoACE(network, OFF_LINK_IPV4_ADDRESS)
    }

    @Test
    fun testSynRetransmitNoACEIpv6() {
        doTestSynRetransmitNoACE(network, OFF_LINK_IPV6_ADDRESS)
    }

    private fun reflectTcpPacket(packet: ByteArray, markCe: Boolean): ByteBuffer {
        val pkt = ByteBuffer.wrap(packet)
        // Might have to add an AccECN option.
        val capacity = packet.size + Struct.getSize(AccEcnOpt172Len11::class.java) + 1
        val reflected = ByteBuffer.allocate(capacity)

        val ver = (pkt.get(0).toInt() and 0xf0) shr 4
        val ipHdr = when {
            ver == 6 -> Struct.parse(Ipv6Header::class.java, pkt)
            ver == 4 -> Struct.parse(Ipv4Header::class.java, pkt)
            else -> throw IllegalArgumentException("Invalid IP protocol: $ver")
        }

        // There are no options or extension headers, and TCP header is right after the IP header.
        // Otherwise the IP header construction code further down will throw.
        val headerLength = pkt.position()
        val tcpHdr = Struct.parse(TcpHeader::class.java, pkt)
        var docb = tcpHdr.dataOffsetAndControlBits.toInt()
        var tcpHeaderLength = ((docb and TCPHDR_DOFF_MASK) shr 12) * 4
        val tcpOptions = ByteBuffer.allocate(tcpHeaderLength - TCP_HEADER_MIN_LEN)
        pkt.get(tcpOptions.array())
        val data = ByteArray(pkt.capacity() - pkt.position())
        pkt.get(data)

        // SYN and FIN occupy 1 byte of sequence space.
        val isSynOrFin = docb and (TCPHDR_SYN or TCPHDR_FIN) != 0
        val ack = if (isSynOrFin) tcpHdr.seq + 1 else tcpHdr.seq

        // Respond to SYN or FIN with SYN+ACK or FIN+ACK, and to SYN+ACK or FIN+ACK with ACK.
        if (isSynOrFin) {
            if (docb and TCPHDR_ACK == 0) {
                docb = docb or TCPHDR_ACK
            } else {
                docb = docb and TCPHDR_SYN.inv() and TCPHDR_FIN.inv()
            }
        }

        // L4S SYN+ACK must declare ECT(1).
        var appendAccEcnOption = false
        if (docb and L4S_SYN_FLAGS == L4S_SYN_FLAGS) {
            docb = docb and TCPHDR_AE.inv() // ECT(1): L4S_SYN_FLAGS has ACE=111, ECT(1) has ACE=011
            appendAccEcnOption = true
            tcpHeaderLength += 12
            docb = (tcpHeaderLength shr 2 shl 12) or (docb and TCPHDR_FLAGS_MASK)
        }

        when {
            ipHdr is Ipv6Header -> {
                assertEquals(IPPROTO_TCP, ipHdr.nextHeader.toInt(),
                    "Only TCP packets are supported. Update this test method.")
                val vtf = if (markCe) ipHdr.vtf or IPV6_VTF_CE else ipHdr.vtf
                Ipv6Header(
                    vtf,
                    if (appendAccEcnOption) ipHdr.payloadLength + 12 else ipHdr.payloadLength,
                    ipHdr.nextHeader,
                    ipHdr.hopLimit,
                    ipHdr.dstIp,
                    ipHdr.srcIp
                ).writeToByteBuffer(reflected)
            }

            ipHdr is Ipv4Header -> {
                assertEquals(IPPROTO_TCP, ipHdr.protocol.toInt(),
                    "Only TCP packets are supported. Update this test method.")
                assertEquals(5, ipHdr.vi and 0x0f,
                    "Packets with IP options not supported. Update this test method.")
                val tos = if (markCe) ipHdr.tos or IPV4_TOS_CE else ipHdr.tos
                Ipv4Header(
                    tos,
                    if (appendAccEcnOption) ipHdr.totalLength + 12 else ipHdr.totalLength,
                    ipHdr.id,
                    ipHdr.flagsAndFragmentOffset,
                    ipHdr.ttl,
                    ipHdr.protocol,
                    0, // Checksum
                    ipHdr.dstIp,
                    ipHdr.srcIp
                ).writeToByteBuffer(reflected)
                val ipChecksum = IpUtils.ipChecksum(reflected, 0)
                reflected.putShort(IPV4_CHECKSUM_OFFSET, ipChecksum)
            }
        }

        // Construct reflected packet.
        TcpHeader(tcpHdr.dstPort, tcpHdr.srcPort, 0 /* seq */, ack,
            docb.toShort(), tcpHdr.window, 0, tcpHdr.urgentPointer)
            .writeToByteBuffer(reflected)
        reflected.put(tcpOptions)
        if (appendAccEcnOption) {
            val zeros = byteArrayOf(0, 0, 0)
            AccEcnOpt172Len11(172, 11, zeros, zeros, zeros).writeToByteBuffer(reflected)
            reflected.put(0) // 11-byte option requires 1 byte padding
        }
        reflected.put(data)
        reflected.limit(reflected.position())
        reflected.flip()

        // Write TCP checksum.
        val checksum = IpUtils.tcpChecksum(reflected, 0, headerLength,
                reflected.limit() - headerLength)
        reflected.putShort(headerLength + TCP_CHECKSUM_OFFSET, checksum)

        return reflected
    }

    private fun setL4sDeveloperOption(state: Int) {
        runAsShell(NETWORK_SETTINGS) {
            ConnectivitySettingsManager.setL4sDeveloperOption(context, state)
        }
    }

    private fun isL4sEnabled(): Boolean? {
        val dump = DumpTestUtils.dumpServiceWithShellPermission(
            Context.CONNECTIVITY_SERVICE,
            "trafficcontroller"
        )
        return when {
            dump.contains("sL4sEnabledMap: true") -> true
            dump.contains("sL4sEnabledMap: false") || dump.contains("sL4sEnabledMap: auto") -> false
            else -> null
        }
    }

    private fun setL4sDeveloperOptionAndCheck(state: Int) {
        setL4sDeveloperOption(state)

        // We cannot check for AUTOMATIC because in CS L4S is either enabled or disabled.
        if (state == L4S_DEVELOPER_OPTION_AUTOMATIC) return

        val expectedEnabled = state == L4S_DEVELOPER_OPTION_ENABLED
        val startTime = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startTime < TEST_TIMEOUT_MS) {
            if (isL4sEnabled() == expectedEnabled) {
                return
            }
            SystemClock.sleep(100)
        }
        fail("L4S state not set to to $expectedEnabled in bpf map after $TEST_TIMEOUT_MS ms")
    }
}
