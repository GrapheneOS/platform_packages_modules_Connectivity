/*
 * Copyright (C) 2024 The Android Open Source Project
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

import android.Manifest.permission.MANAGE_TEST_NETWORKS
import android.Manifest.permission.READ_DEVICE_CONFIG
import android.net.DnsResolver
import android.net.InetAddresses.parseNumericAddress
import android.net.IpPrefix
import android.net.MacAddress
import android.net.RouteInfo
import android.os.CancellationSignal
import android.os.HandlerThread
import android.os.SystemClock
import android.platform.test.annotations.AppModeFull
import android.provider.DeviceConfig
import android.provider.DeviceConfig.NAMESPACE_NETD_NATIVE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.android.net.module.util.NetworkStackConstants.ETHER_HEADER_LEN
import com.android.net.module.util.NetworkStackConstants.IPV6_HEADER_LEN
import com.android.net.module.util.NetworkStackConstants.UDP_HEADER_LEN
import com.android.testutils.AutoReleaseNetworkCallbackRule
import com.android.testutils.DeviceConfigRule
import com.android.testutils.DnsResolverModuleTest
import com.android.testutils.DnsResponder
import com.android.testutils.IPv6UdpFilter
import com.android.testutils.NdResponder
import com.android.testutils.PollPacketReader
import com.android.testutils.TapPacketReaderRule
import com.android.testutils.TestDnsPacket
import com.android.testutils.TestableNetworkAgent
import com.android.testutils.TestableNetworkCallback.Event.LinkPropertiesChanged
import com.android.testutils.com.android.testutils.SetFeatureFlagsRule
import com.android.testutils.runAsShell
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val TEST_DNSSERVER1_MAC = MacAddress.fromString("00:11:22:33:44:55")
private val TEST_DNSSERVER1_UPDATED_MAC = MacAddress.fromString("00:11:22:33:44:56")
private val TEST_DNSSERVER2_MAC = MacAddress.fromString("00:11:22:33:44:66")
private val TEST_DNSSERVER2_UPDATED_MAC = MacAddress.fromString("00:11:22:33:44:67")
private val TAG = DnsResolverTapTest::class.java.simpleName
private const val TEST_TIMEOUT_MS = 10_000L

@AppModeFull(reason = "Test networks cannot be created in instant app mode")
@DnsResolverModuleTest
@RunWith(AndroidJUnit4::class)
class DnsResolverTapTest {
    private val context by lazy { InstrumentationRegistry.getInstrumentation().context }
    private val handlerThread = HandlerThread(TAG)
    private val dnsResolver by lazy { DnsResolver(context, handlerThread.looper) }

    @get:Rule(order = 1)
    val deviceConfigRule = DeviceConfigRule()

    @get:Rule(order = 2)
    val featureFlagsRule = SetFeatureFlagsRule(
        setFlagsMethod = { name, enabled ->
            val value = when (enabled) {
                null -> null
                true -> "1"
                false -> "0"
            }
            deviceConfigRule.setConfig(NAMESPACE_NETD_NATIVE, name, value)
        },
        getFlagsMethod = {
            runAsShell(READ_DEVICE_CONFIG) {
                DeviceConfig.getInt(NAMESPACE_NETD_NATIVE, it, 0) == 1
            }
        }
    )

    @get:Rule(order = 3)
    val network1PacketReaderRule = TapPacketReaderRule()

    @get:Rule(order = 4)
    val network2PacketReaderRule = TapPacketReaderRule()

    @get:Rule(order = 5)
    val cbRule = AutoReleaseNetworkCallbackRule()

    private inner class NetworkSetup(
        val packetReaderRule: TapPacketReaderRule,
        val dnsServerAddr: Inet6Address,
        val updatedDnsServerAddr: Inet6Address,
        val dnsServerMac: MacAddress,
        val updatedDnsServerMac: MacAddress,
        val dnsAnswers: Map<String, List<InetAddress>>
    ) {
        val ndResponder = NdResponder(packetReaderRule.reader)
        val dnsResponder = DnsResponder(packetReaderRule.reader, dnsAnswers)
        lateinit var agent: TestableNetworkAgent

        fun setUpAgent(initialDnsServer: Inet6Address = dnsServerAddr) {
            val interfaceName = packetReaderRule.iface.interfaceName
            val cb = cbRule.requestNetwork(
                TestableNetworkAgent.makeNetworkRequestForInterface(interfaceName)
            )
            agent = runAsShell(MANAGE_TEST_NETWORKS) {
                TestableNetworkAgent.createOnInterface(
                    context,
                    handlerThread.looper,
                    interfaceName,
                    TEST_TIMEOUT_MS
                )
            }
            ndResponder.addNeighborEntry(dnsServerMac, dnsServerAddr)
            ndResponder.addNeighborEntry(updatedDnsServerMac, updatedDnsServerAddr)
            ndResponder.start()
            agent.lp.apply {
                addDnsServer(initialDnsServer)
                addRoute(RouteInfo(IpPrefix("::/0"), null, null))
            }
            agent.sendLinkProperties(agent.lp)
            cb.eventuallyExpect<LinkPropertiesChanged> {
                it.lp.dnsServers.contains(initialDnsServer)
            }
        }

        fun updateDnsServer(newDnsServer: Inet6Address) {
            val cb = cbRule.requestNetwork(
                TestableNetworkAgent.makeNetworkRequestForInterface(
                    packetReaderRule.iface.interfaceName
                )
            )
            agent.lp.apply {
                removeDnsServer(dnsServerAddr)
                addDnsServer(newDnsServer)
            }
            agent.sendLinkProperties(agent.lp)
            cb.eventuallyExpect<LinkPropertiesChanged> {
                it.lp.dnsServers.contains(newDnsServer)
            }
        }

        fun doQueryAndVerifyPacketSent(
            domain: String,
            expectedAnswer: InetAddress,
            otherReaders: List<PollPacketReader> = emptyList(),
            expectedServerAddr: Inet6Address = dnsServerAddr
        ) {
            val cancellationSignal = CancellationSignal()
            val future = CompletableFuture<List<InetAddress>>()
            val dnsCb = object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    if (rcode == 0) {
                        future.complete(answer)
                    } else {
                        future.completeExceptionally(DnsResolver.DnsException(rcode, null))
                    }
                }

                override fun onError(error: DnsResolver.DnsException) {
                    future.completeExceptionally(error)
                }
            }
            dnsResolver.query(
                agent.network,
                domain,
                0,
                Runnable::run,
                cancellationSignal,
                dnsCb
            )
            val filter = IPv6UdpFilter(dstPort = 53).and {
                TestDnsPacket(
                    it.copyOfRange(ETHER_HEADER_LEN + IPV6_HEADER_LEN + UDP_HEADER_LEN, it.size),
                    dstAddr = expectedServerAddr
                ).isQueryFor(domain, DnsResolver.TYPE_AAAA)
            }
            assertNotNull(
                packetReaderRule.reader.poll(TEST_TIMEOUT_MS, filter),
                "Query for $domain not sent to expected DNS server $expectedServerAddr"
            )
            for (otherReader in otherReaders) {
                assertNull(
                    otherReader.poll(0, filter),
                    "Query for $domain unexpectedly sent to wrong interface"
                )
            }
            val answer = future.get(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            assertEquals(listOf(expectedAnswer), answer, "Unexpected DNS answer for $domain")
        }

        fun tearDown() {
            ndResponder.stop()
            dnsResponder.stop()
            if (::agent.isInitialized) {
                agent.unregister()
            }
        }
    }

    private val network1Setup by lazy {
        NetworkSetup(
            packetReaderRule = network1PacketReaderRule,
            dnsServerAddr = parseNumericAddress(
                "fe80::124%${network1PacketReaderRule.iface.interfaceName}"
            ) as Inet6Address,
            updatedDnsServerAddr = parseNumericAddress(
                "fe80::125%${network1PacketReaderRule.iface.interfaceName}"
            ) as Inet6Address,
            dnsServerMac = TEST_DNSSERVER1_MAC,
            updatedDnsServerMac = TEST_DNSSERVER1_UPDATED_MAC,
            dnsAnswers = mapOf(
                "test1.example.com" to listOf(parseNumericAddress("2001:db8::1")),
                "test2.example.com" to listOf(parseNumericAddress("2001:db8::2")),
                "net1.example.com" to listOf(parseNumericAddress("2001:db8::10")),
                "initial1.example.com" to listOf(parseNumericAddress("2001:db8::11")),
                "updated1.example.com" to listOf(parseNumericAddress("2001:db8::12"))
            )
        )
    }

    private val network2Setup by lazy {
        NetworkSetup(
            packetReaderRule = network2PacketReaderRule,
            dnsServerAddr = parseNumericAddress(
                "fe80::126%${network2PacketReaderRule.iface.interfaceName}"
            ) as Inet6Address,
            updatedDnsServerAddr = parseNumericAddress(
                "fe80::127%${network2PacketReaderRule.iface.interfaceName}"
            ) as Inet6Address,
            dnsServerMac = TEST_DNSSERVER2_MAC,
            updatedDnsServerMac = TEST_DNSSERVER2_UPDATED_MAC,
            dnsAnswers = mapOf(
                "net2.example.com" to listOf(parseNumericAddress("2001:db8::20")),
                "initial2.example.com" to listOf(parseNumericAddress("2001:db8::21")),
                "updated2.example.com" to listOf(parseNumericAddress("2001:db8::22"))
            )
        )
    }

    @Before
    fun setUp() {
        handlerThread.start()
        network1Setup.setUpAgent()
    }

    @After
    fun tearDown() {
        network1Setup.tearDown()
        network2Setup.tearDown()
        handlerThread.quitSafely()
        handlerThread.join()
    }

    /**
     * Run a cancellation test.
     *
     * @param setup The network setup to test on
     * @param domain Domain name to query
     * @param waitTimeForNoRetryAfterCancellationMs If positive, cancel the query and wait for that
     *                                              delay to check no retry is sent.
     * @return The duration it took to receive all expected replies.
     */
    private fun doCancellationTest(
        setup: NetworkSetup,
        domain: String,
        waitTimeForNoRetryAfterCancellationMs: Long
    ): Long {
        val cancellationSignal = CancellationSignal()
        val dnsCb = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) = Unit
            override fun onError(error: DnsResolver.DnsException) = Unit
        }
        val queryStart = SystemClock.elapsedRealtime()
        dnsResolver.query(
            setup.agent.network,
            domain,
            0,
            Runnable::run,
            cancellationSignal,
            dnsCb
        )

        if (waitTimeForNoRetryAfterCancellationMs > 0) {
            cancellationSignal.cancel()
        }
        val filter = IPv6UdpFilter(dstPort = 53).and {
            TestDnsPacket(
                it.copyOfRange(ETHER_HEADER_LEN + IPV6_HEADER_LEN + UDP_HEADER_LEN, it.size),
                dstAddr = setup.dnsServerAddr
            ).isQueryFor(domain, DnsResolver.TYPE_AAAA)
        }

        val reader = setup.packetReaderRule.reader
        assertNotNull(reader.poll(TEST_TIMEOUT_MS, filter), "Original query not found")
        if (waitTimeForNoRetryAfterCancellationMs > 0) {
            assertNull(
                reader.poll(waitTimeForNoRetryAfterCancellationMs, filter),
                "Expected no retry query"
            )
        } else {
            assertNotNull(reader.poll(TEST_TIMEOUT_MS, filter), "Retry query not found")
        }
        return SystemClock.elapsedRealtime() - queryStart
    }

    @Test
    fun testCancellation() {
        val timeWithRetryWhenNotCancelled = doCancellationTest(
            network1Setup,
            "test1.example.com",
            waitTimeForNoRetryAfterCancellationMs = 0L
        )
        doCancellationTest(
            network1Setup,
            "test2.example.com",
            waitTimeForNoRetryAfterCancellationMs = timeWithRetryWhenNotCancelled + 50L
        )
    }

    @Test
    fun testMultiNetworkPlaintextUdp_queriesSentToServers() {
        network2Setup.setUpAgent()
        network1Setup.dnsResponder.start()
        network2Setup.dnsResponder.start()
        network1Setup.doQueryAndVerifyPacketSent(
            "net1.example.com",
            parseNumericAddress("2001:db8::10"),
            otherReaders = listOf(network2PacketReaderRule.reader)
        )
        network2Setup.doQueryAndVerifyPacketSent(
            "net2.example.com",
            parseNumericAddress("2001:db8::20"),
            otherReaders = listOf(network1PacketReaderRule.reader)
        )
    }

    @Test
    fun testMultiNetworkPlaintextUdp_queriesSentToUpdatedServers() {
        network2Setup.setUpAgent()
        network1Setup.dnsResponder.start()
        network2Setup.dnsResponder.start()
        network1Setup.doQueryAndVerifyPacketSent(
            "initial1.example.com",
            parseNumericAddress("2001:db8::11"),
            otherReaders = listOf(network2PacketReaderRule.reader)
        )
        network2Setup.doQueryAndVerifyPacketSent(
            "initial2.example.com",
            parseNumericAddress("2001:db8::21"),
            otherReaders = listOf(network1PacketReaderRule.reader)
        )

        network1Setup.updateDnsServer(network1Setup.updatedDnsServerAddr)
        network2Setup.updateDnsServer(network2Setup.updatedDnsServerAddr)

        network1Setup.doQueryAndVerifyPacketSent(
            "updated1.example.com",
            parseNumericAddress("2001:db8::12"),
            otherReaders = listOf(network2PacketReaderRule.reader),
            expectedServerAddr = network1Setup.updatedDnsServerAddr
        )
        network2Setup.doQueryAndVerifyPacketSent(
            "updated2.example.com",
            parseNumericAddress("2001:db8::22"),
            otherReaders = listOf(network1PacketReaderRule.reader),
            expectedServerAddr = network2Setup.updatedDnsServerAddr
        )
    }
}
