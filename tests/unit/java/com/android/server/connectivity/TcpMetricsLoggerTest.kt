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

import android.os.Build
import android.os.Handler
import android.os.Looper
import com.android.net.module.util.BpfRingbuf
import com.android.net.module.util.TcpConnectEvent
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import com.android.testutils.DevSdkIgnoreRunner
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
import java.net.InetAddress
import java.util.function.Consumer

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

    @Captor
    private lateinit var callbackCaptor: ArgumentCaptor<Consumer<TcpConnectEvent>>

    private lateinit var tcpMetricsLogger: TcpMetricsLogger

    @Before
    fun setup() {
        doReturn(ringbuf).`when`(deps).makeRingbuf(any(), any(), any())
        tcpMetricsLogger = TcpMetricsLogger(handler, deps)
    }

    @Test
    fun testStartStop() {
        verify(deps).makeRingbuf(eq(handler), any(), callbackCaptor.capture())

        tcpMetricsLogger.start()
        verify(ringbuf, timeout(TIMEOUT_MS)).start()

        tcpMetricsLogger.stop()
        verify(ringbuf, timeout(TIMEOUT_MS)).stop()
    }

    @Test
    fun testOnTcpConnectEvent() {
        verify(deps).makeRingbuf(eq(handler), any(), callbackCaptor.capture())
        val callback = callbackCaptor.value

        val event = TcpConnectEvent().apply {
            daddr = InetAddress.getByName("2001:db8::1")
            uid = 10001L
            latencyMs = 42L
            fwmark = 0x1234L
            port = 443
            error = 0
        }

        // Currently onTcpConnectEvent just logs, so we verify it runs without crash.
        callback.accept(event)
    }
}
