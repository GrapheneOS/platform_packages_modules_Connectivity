/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.android.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.connectivity

import android.net.metrics.INetdEventListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.android.net.module.util.BpfRingbuf
import com.android.net.module.util.SdkUtil
import com.android.net.module.util.TcpConnectEvent
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import com.android.testutils.DevSdkIgnoreRunner
import java.net.InetAddress
import java.util.function.Consumer
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Captor
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.junit.MockitoJUnit
import org.mockito.junit.MockitoRule

private const val TIMEOUT_MS = 2000L

@RunWith(DevSdkIgnoreRunner::class)
@IgnoreUpTo(Build.VERSION_CODES.TIRAMISU)
class TcpMetricsLoggerTest {
    @get:Rule
    val mockito: MockitoRule = MockitoJUnit.rule()

    private val deps = mock(TcpMetricsLogger.Dependencies::class.java)
    @Suppress("UNCHECKED_CAST")
    private val ringbuf = mock(BpfRingbuf::class.java) as BpfRingbuf<TcpConnectEvent>
    private val handler = Handler(Looper.getMainLooper())
    private val netdEventListener = mock(INetdEventListener::class.java)

    @Captor
    private lateinit var callbackCaptor: ArgumentCaptor<Consumer<TcpConnectEvent>>

    private lateinit var tcpMetricsLogger: TcpMetricsLogger

    @Before
    fun setup() {
        doReturn(ringbuf).`when`(deps).makeRingbuf(any(), any(), any())
        doReturn(netdEventListener).`when`(deps).getNetdEventListener()
        tcpMetricsLogger = TcpMetricsLogger(handler, deps)
    }

    @Test
    fun testStartStop() {
        verify(deps).makeRingbuf(eq(handler), any(), callbackCaptor.capture())

        tcpMetricsLogger.start()
        verify(deps).getNetdEventListener()
        verify(ringbuf, timeout(TIMEOUT_MS)).start()

        tcpMetricsLogger.stop()
        verify(ringbuf, timeout(TIMEOUT_MS)).stop()
    }

    @Test
    fun testStart_nullNetdEventListener_throwsIllegalStateException() {
        doReturn(null).`when`(deps).getNetdEventListener()
        assertThrows(IllegalStateException::class.java) {
            tcpMetricsLogger.start()
        }
    }

    @Test
    fun testOnTcpConnectEvent() {
        assumeTrue(SdkUtil.isAtLeast26Q4())

        verify(deps).makeRingbuf(eq(handler), any(), callbackCaptor.capture())
        val callback = callbackCaptor.value

        tcpMetricsLogger.start()
        verify(deps).getNetdEventListener()
        verify(ringbuf, timeout(TIMEOUT_MS)).start()

        val event = TcpConnectEvent().apply {
            daddr = InetAddress.getByName("2001:db8::1")
            uid = 10001L
            latencyMs = 42L
            fwmark = 0xc0010065L // netId = 101
            port = 443
            error = 110
        }

        callback.accept(event)

        verify(netdEventListener).onConnectEvent(
            eq(101), // netId
            eq(110), // error
            eq(42), // latencyMs
            eq("2001:db8::1"), // ipAddr
            eq(443), // port
            eq(10001) // uid
        )
    }
}
