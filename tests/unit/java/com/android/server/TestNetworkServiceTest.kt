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

import android.content.Context
import android.net.ConnectivityManager
import android.net.INetd
import android.net.InetAddresses
import android.net.LinkAddress
import android.net.NetworkProvider
import android.net.TestNetworkInterface
import android.net.TestNetworkManager.TEST_TAP_PREFIX
import android.net.TestNetworkManager.TEST_TUN_PREFIX
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.test.filters.SmallTest
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify

private val TEST_LINK_ADDR = LinkAddress(InetAddresses.parseNumericAddress("2001:db8::1"), 64)

@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
@DevSdkIgnoreRunner.MonitorThreadLeak
class TestNetworkServiceTest {
    private val context = mock(Context::class.java)
    private val netd = mock(INetd::class.java)
    private val netdBinder = mock(IBinder::class.java)
    private val cm = mock(ConnectivityManager::class.java)
    private val deps = mock(TestNetworkService.Dependencies::class.java)

    private lateinit var service: TestNetworkService

    private fun createMockFd(): Int {
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[0].close()
        return pipe[1].detachFd()
    }

    private fun createMockTestNetworkInterface(
        pfd: ParcelFileDescriptor,
        iface: String
    ): TestNetworkInterface {
        val parcel = Parcel.obtain()
        try {
            parcel.writeParcelable(pfd, 0)
            parcel.writeString(iface)
            parcel.writeParcelable(null, 0)
            parcel.writeInt(1500)
            parcel.setDataPosition(0)
            return TestNetworkInterface.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Before
    fun setUp() {
        doReturn(netdBinder).`when`(netd).asBinder()
        doReturn(netdBinder).`when`(context).getSystemService(Context.NETD_SERVICE)
        doReturn(cm).`when`(context).getSystemService(ConnectivityManager::class.java)
        doReturn(cm).`when`(context).getSystemService(Context.CONNECTIVITY_SERVICE)

        doAnswer { createMockFd() }.`when`(deps).createTunTap(
            anyBoolean(), anyBoolean(), anyBoolean(), anyString()
        )
        doAnswer { inv ->
            createMockTestNetworkInterface(
                inv.getArgument(0) as ParcelFileDescriptor,
                inv.getArgument(1) as String
            )
        }.`when`(deps).createTestNetworkInterface(any(), any())

        service = TestNetworkService(context, netd, deps)
    }

    @After
    fun tearDown() {
        service.cleanup()
    }

    @Test
    fun testConstructor_registersNetworkProvider() {
        verify(cm).registerNetworkProvider(any(NetworkProvider::class.java))
    }

    @Test
    fun testCreateInterface_tun() {
        val iface: TestNetworkInterface = service.createInterface(
            true /* isTun */,
            true /* hasCarrier */,
            true /* bringUp */,
            false /* disableIpv6ProvisioningDelay */,
            arrayOf(TEST_LINK_ADDR),
            null /* iface */
        )

        assertNotNull(iface)
        assertNotNull(iface.fileDescriptor)
        assertTrue(iface.interfaceName.startsWith(TEST_TUN_PREFIX))

        verify(deps).createTunTap(
            eq(true),
            eq(true),
            eq(true) /* setIffMulticast = bringUp */,
            eq(iface.interfaceName)
        )
        verify(netd).interfaceAddAddress(
            eq(iface.interfaceName),
            eq(TEST_LINK_ADDR.address.hostAddress),
            eq(TEST_LINK_ADDR.prefixLength)
        )
        verify(deps).bringUpInterface(eq(iface.interfaceName))
        verify(netd, never()).setProcSysNet(
            anyInt(), anyInt(), anyString(), anyString(), anyString()
        )

        iface.fileDescriptor.close()
    }

    @Test
    fun testCreateInterface_tap() {
        val iface: TestNetworkInterface = service.createInterface(
            false /* isTun */,
            false /* hasCarrier */,
            false /* bringUp */,
            false /* disableIpv6ProvisioningDelay */,
            arrayOf(),
            null /* iface */
        )

        assertNotNull(iface)
        assertNotNull(iface.fileDescriptor)
        assertTrue(iface.interfaceName.startsWith(TEST_TAP_PREFIX))

        verify(deps).createTunTap(
            eq(false),
            eq(false),
            eq(false) /* setIffMulticast = bringUp */,
            eq(iface.interfaceName)
        )
        verify(deps, never()).bringUpInterface(anyString())

        iface.fileDescriptor.close()
    }

    @Test
    fun testCreateInterface_disableIpv6ProvisioningDelay() {
        val iface: TestNetworkInterface = service.createInterface(
            true /* isTun */,
            true /* hasCarrier */,
            false /* bringUp */,
            true /* disableIpv6ProvisioningDelay */,
            arrayOf(),
            null /* iface */
        )

        verify(netd).setProcSysNet(
            INetd.IPV6, INetd.CONF, iface.interfaceName, "router_solicitation_delay", "0"
        )
        verify(netd).setProcSysNet(
            INetd.IPV6, INetd.CONF, iface.interfaceName, "dad_transmits", "0"
        )

        iface.fileDescriptor.close()
    }

    @Test
    fun testCreateInterface_customIfaceName() {
        val customName = "v4-testtun99"
        val iface: TestNetworkInterface = service.createInterface(
            true /* isTun */,
            true /* hasCarrier */,
            true /* bringUp */,
            false /* disableIpv6ProvisioningDelay */,
            arrayOf(),
            customName
        )

        assertEquals(customName, iface.interfaceName)
        verify(deps).createTunTap(eq(true), eq(true), eq(true), eq(customName))

        iface.fileDescriptor.close()
    }

    @Test
    fun testCreateInterface_invalidIfaceNameThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createInterface(
                true, true, true, false, arrayOf(), "invalid_iface_name"
            )
        }
    }

    @Test
    fun testCreateInterface_nullLinkAddrsThrows() {
        assertThrows(NullPointerException::class.java) {
            service.createInterface(
                true, true, true, false, null, null
            )
        }
    }

    @Test
    fun testSetCarrierEnabled() {
        val fd = ParcelFileDescriptor.adoptFd(createMockFd()).use {
            val iface = createMockTestNetworkInterface(it, "testtun0")

            service.setCarrierEnabled(iface, true)

            verify(deps).setTunTapCarrierEnabled(eq("testtun0"), anyInt(), eq(true))
        }
    }
}
