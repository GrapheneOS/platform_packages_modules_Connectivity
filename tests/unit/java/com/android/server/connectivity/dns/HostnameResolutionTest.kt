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
import android.net.DnsResolver.Callback as ResolverCallback
import android.net.DnsResolver.DnsException
import android.net.DnsResolver.FLAG_NO_CACHE_LOOKUP
import android.net.DnsResolver.TYPE_A
import android.net.DnsResolver.TYPE_AAAA
import android.net.InetAddresses.parseNumericAddress
import android.net.Network
import android.os.CancellationSignal
import androidx.test.filters.SmallTest
import com.android.testutils.DevSdkIgnoreRunner
import java.net.InetAddress
import java.util.concurrent.Executor
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify

private const val TEST_NETID = 100
private const val TEST_CONFIG_ID = 1
private const val TEST_HOSTNAME = "dns.example.com"
private val TEST_IPV6_ADDR = parseNumericAddress("2001:db8::1")
private val TEST_IPV4_ADDR = parseNumericAddress("192.0.2.1")

@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
class HostnameResolutionTest {
    private val network = Network(TEST_NETID)
    private val callback = mock(HostnameResolution.Callback::class.java)
    private val dnsResolver = mock(DnsResolver::class.java)
    private val directExecutor = Executor { it.run() }

    private val hostnameResolution = HostnameResolution(
        network,
        TEST_CONFIG_ID,
        TEST_HOSTNAME,
        directExecutor,
        callback,
        dnsResolver
    )

    private fun captureCallbacks():
            Pair<ResolverCallback<List<InetAddress>>, ResolverCallback<List<InetAddress>>> {
        val callbackCaptor = ArgumentCaptor.forClass(ResolverCallback::class.java)
                as ArgumentCaptor<ResolverCallback<List<InetAddress>>>
        verify(dnsResolver).query(
            eq(network),
            eq(TEST_HOSTNAME),
            eq(TYPE_AAAA),
            eq(FLAG_NO_CACHE_LOOKUP),
            eq(directExecutor),
            any(CancellationSignal::class.java),
            callbackCaptor.capture()
        )
        val aaaaCallback = callbackCaptor.value

        verify(dnsResolver).query(
            eq(network),
            eq(TEST_HOSTNAME),
            eq(TYPE_A),
            eq(FLAG_NO_CACHE_LOOKUP),
            eq(directExecutor),
            any(CancellationSignal::class.java),
            callbackCaptor.capture()
        )
        val aCallback = callbackCaptor.value
        return Pair(aaaaCallback, aCallback)
    }

    @Test
    fun testStart_resolutionSuccess() {
        hostnameResolution.start()
        val (aaaaCallback, aCallback) = captureCallbacks()

        aaaaCallback.onAnswer(listOf(TEST_IPV6_ADDR), 0)
        verify(callback, never()).onResolutionComplete(anyInt(), anyInt(), any())

        aCallback.onAnswer(listOf(TEST_IPV4_ADDR), 0)
        verify(callback).onResolutionComplete(
            TEST_NETID,
            TEST_CONFIG_ID,
            listOf(TEST_IPV6_ADDR, TEST_IPV4_ADDR)
        )
    }

    @Test
    fun testStart_partialSuccess() {
        hostnameResolution.start()
        val (aaaaCallback, aCallback) = captureCallbacks()

        aaaaCallback.onError(DnsException(DnsResolver.ERROR_SYSTEM, null))
        aCallback.onAnswer(listOf(TEST_IPV4_ADDR), 0)

        verify(callback).onResolutionComplete(
            TEST_NETID,
            TEST_CONFIG_ID,
            listOf(TEST_IPV4_ADDR)
        )
    }

    @Test
    fun testStart_allQueriesFail() {
        hostnameResolution.start()
        val (aaaaCallback, aCallback) = captureCallbacks()

        aaaaCallback.onError(DnsException(DnsResolver.ERROR_SYSTEM, null))
        aCallback.onError(DnsException(DnsResolver.ERROR_SYSTEM, null))

        verify(callback).onResolutionComplete(
            TEST_NETID,
            TEST_CONFIG_ID,
            emptyList()
        )
    }

    @Test
    fun testCancel() {
        hostnameResolution.start()
        val (aaaaCallback, aCallback) = captureCallbacks()

        hostnameResolution.cancel()

        aaaaCallback.onAnswer(listOf(TEST_IPV6_ADDR), 0)
        aCallback.onAnswer(listOf(TEST_IPV4_ADDR), 0)

        verify(callback, never()).onResolutionComplete(anyInt(), anyInt(), any())
    }
}
