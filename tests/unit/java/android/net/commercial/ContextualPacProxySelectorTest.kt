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

package android.net.commercial

import android.net.Network
import android.net.Uri
import androidx.test.filters.SmallTest
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

@SmallTest
class ContextualPacProxySelectorTest {

    private val pacUrl = Uri.parse("http://pac.example.com/test.pac")
    private val sampleUrl = URI("http://example.com")
    private val network = Network(1234)
    private val multiPacServiceWrapper = mock(MultiPacServiceWrapper::class.java)
    private val expectedPacKey = PacKey(pacUrl, network)

    private val selector = ContextualPacProxySelector(pacUrl, network, multiPacServiceWrapper)

    @Test
    fun testSelect_NullUri_throwsIllegalArgumentException() {
        assertFailsWith<IllegalArgumentException> {
            selector.select(null)
        }
    }

    @Test
    fun testSelect_DirectProxy() {
        doReturn("DIRECT").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        assertEquals(listOf(Proxy.NO_PROXY), result)
    }

    @Test
    fun testSelect_SingleHttpProxy() {
        doReturn("PROXY proxy.example.com:8080").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        val expectedProxy = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress.createUnresolved("proxy.example.com", 8080)
        )
        assertEquals(listOf(expectedProxy), result)
    }

    @Test
    fun testSelect_SingleSocksProxy() {
        doReturn("SOCKS socksproxy.example.com:1080").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        val expectedProxy = Proxy(
            Proxy.Type.SOCKS,
            InetSocketAddress.createUnresolved("socksproxy.example.com", 1080)
        )
        assertEquals(listOf(expectedProxy), result)
    }

    @Test
    fun testSelect_MultipleProxiesWithFallback() {
        doReturn("PROXY p1.example.com:8080; SOCKS p2.example.com:1080; DIRECT")
            .`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        val expectedP1 = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress.createUnresolved("p1.example.com", 8080)
        )
        val expectedP2 = Proxy(
            Proxy.Type.SOCKS,
            InetSocketAddress.createUnresolved("p2.example.com", 1080)
        )
        assertEquals(listOf(expectedP1, expectedP2, Proxy.NO_PROXY), result)
    }

    @Test
    fun testSelect_MultipleProxiesSomeInvalid() {
        doReturn("PROXY p1.example.com:8080; PROXY proxy.example.com:not_a_number; DIRECT")
            .`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        val expectedP1 = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress.createUnresolved("p1.example.com", 8080)
        )
        assertEquals(listOf(expectedP1, Proxy.NO_PROXY), result)
    }

    @Test
    fun testSelect_NullResponse_returnsUnreachableProxy() {
        doReturn(null).`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        assertEquals(ContextualPacProxySelector.UNREACHABLE_PROXY, result)
    }

    @Test
    fun testSelect_InvalidProxyResponse_returnsUnreachableProxy() {
        doReturn("UNKNOWN_TYPE proxy.example.com:8080").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        assertEquals(ContextualPacProxySelector.UNREACHABLE_PROXY, result)
    }

    @Test
    fun testSelect_InvalidHostPortResponse_returnsUnreachableProxy() {
        doReturn("PROXY invalid_no_port").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        assertEquals(ContextualPacProxySelector.UNREACHABLE_PROXY, result)
    }

    @Test
    fun testSelect_NonNumericPortResponse_returnsUnreachableProxy() {
        doReturn("PROXY proxy.example.com:not_a_number").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(sampleUrl.toString()))

        val result = selector.select(sampleUrl)

        assertEquals(ContextualPacProxySelector.UNREACHABLE_PROXY, result)
    }

    @Test
    fun testSelect_UriSanitization_NonHttpScheme() {
        val uri = URI("https://user:password@example.com:8443/path/to/resource?query=1#frag")
        doReturn("DIRECT").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(uri.toString()))

        selector.select(uri)

        verify(multiPacServiceWrapper).resolvePacFile(expectedPacKey, "https://example.com:8443/")
    }

    @Test
    fun testSelect_UriSanitization_HttpScheme() {
        val uri = URI("http://example.com:8080/path/to/resource")
        doReturn("DIRECT").`when`(multiPacServiceWrapper)
            .resolvePacFile(eq(expectedPacKey), eq(uri.toString()))

        selector.select(uri)

        verify(multiPacServiceWrapper).resolvePacFile(
            expectedPacKey,
            "http://example.com:8080/path/to/resource"
        )
    }
}
