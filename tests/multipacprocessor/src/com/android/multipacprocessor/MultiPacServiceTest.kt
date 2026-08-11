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

package com.android.multipacprocessor

import android.content.Intent
import android.net.Network
import android.net.Uri
import android.net.commercial.IMultiPacService
import android.net.commercial.IPacProcessorStartedCallback
import android.net.commercial.PacKey
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SmallTest
import androidx.test.rule.ServiceTestRule
import com.google.common.util.concurrent.MoreExecutors
import java.util.concurrent.TimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`

@SmallTest
class MultiPacServiceTest {

    @get:Rule
    val serviceRule = ServiceTestRule()

    private val callback1 = mock(IPacProcessorStartedCallback::class.java)
    private val callback2 = mock(IPacProcessorStartedCallback::class.java)

    private lateinit var service: IMultiPacService

    private val mDeps = mock(MultiPacService.Dependencies::class.java)

    private val mExecutor = MoreExecutors.newDirectExecutorService()

    @Before
    @Throws(TimeoutException::class)
    fun setUp() {
        `when`(mDeps.createExecutor()).thenReturn(mExecutor)
        MultiPacService.setDependenciesForTest(mDeps)
        val serviceIntent = Intent(
            ApplicationProvider.getApplicationContext(),
            MultiPacService::class.java
        )
        val binder = serviceRule.bindService(serviceIntent)
        service = IMultiPacService.Stub.asInterface(binder)
    }

    @After
    fun tearDown() {
        MultiPacService.setDependenciesForTest(MultiPacService.Dependencies())
    }

    @Test
    @Throws(RemoteException::class)
    fun testStartAndResolvePac() {
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        val script = "function FindProxyForURL(url, host) { return \"PROXY localhost:8080\"; }"

        service.startPacProcessor(pacKey, script, callback1)

        verify(callback1, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()

        assertEquals("PROXY localhost:8080", service.resolvePacFile(pacKey, "http://localhost"))
    }

    @Test
    @Throws(RemoteException::class)
    fun testMultipleProcessors() {
        val pacKey1 = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        val script1 = "function FindProxyForURL(url, host) { return \"PROXY host1:8080\"; }"

        val pacKey2 = PacKey(Uri.parse("http://example.com/pac2"), makeNetwork(2))
        val script2 = "function FindProxyForURL(url, host) { return \"PROXY host2:8080\"; }"

        service.startPacProcessor(pacKey1, script1, callback1)
        service.startPacProcessor(pacKey2, script2, callback2)

        verify(callback1, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()
        verify(callback2, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()

        assertEquals("PROXY host1:8080", service.resolvePacFile(pacKey1, "http://localhost"))
        assertEquals("PROXY host2:8080", service.resolvePacFile(pacKey2, "http://localhost"))
    }

    @Test
    @Throws(RemoteException::class)
    fun testReplaceProcessor() {
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        val script1 = "function FindProxyForURL(url, host) { return \"PROXY host1:8080\"; }"
        val script2 = "function FindProxyForURL(url, host) { return \"PROXY host2:8080\"; }"

        service.startPacProcessor(pacKey, script1, callback1)
        verify(callback1, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()
        assertEquals("PROXY host1:8080", service.resolvePacFile(pacKey, "http://localhost"))

        service.startPacProcessor(pacKey, script2, callback2)
        verify(callback2, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()
        assertEquals("PROXY host2:8080", service.resolvePacFile(pacKey, "http://localhost"))
    }

    @Test
    @Throws(RemoteException::class)
    fun testInvalidScript() {
        val pacKey1 = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        val script1 = "invalid js"

        val pacKey2 = PacKey(Uri.parse("http://example.com/pac2"), makeNetwork(1))
        val script2 = "function FindProxyForURL(url, host) { return \"DIRECT\"; }"

        service.startPacProcessor(pacKey1, script1, callback1)
        service.startPacProcessor(pacKey2, script2, callback2)

        // Wait for the second (valid) script to start.
        // Since the executor is single-threaded, the first (invalid) script task
        // must have finished before the second one starts.
        verify(callback2, timeout(HANDLER_TIMEOUT_MS)).onPacProcessorStarted()

        // Now we can verify that callback1 was never called.
        verifyNoMoreInteractions(callback1)

        assertThrows(IllegalStateException::class.java) {
            service.resolvePacFile(pacKey1, "http://localhost")
        }

        assertEquals("DIRECT", service.resolvePacFile(pacKey2, "http://localhost"))
    }

    @Test
    @Throws(RemoteException::class)
    fun testStartPacProcessorWithNulls() {
        // We expect these calls to throw NullPointerException due to Objects.requireNonNull.
        val validScript = "function FindProxyForURL(url, host) { return \"DIRECT\"; }"
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))

        // Null PacKey
        assertThrows(NullPointerException::class.java) {
            service.startPacProcessor(null, validScript, callback1)
        }

        // Null script
        assertThrows(NullPointerException::class.java) {
            service.startPacProcessor(pacKey, null, callback1)
        }

        // Null callback
        assertThrows(NullPointerException::class.java) {
            service.startPacProcessor(pacKey, validScript, null)
        }
    }

    @Test
    @Throws(RemoteException::class)
    fun testResolvePacFileWithNulls() {
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))

        // Null url
        assertThrows(NullPointerException::class.java) {
            service.resolvePacFile(pacKey, null)
        }
        // Null pacKey
        assertThrows(NullPointerException::class.java) {
            service.resolvePacFile(null, "http://localhost")
        }
    }

    @Test
    @Throws(RemoteException::class)
    fun testResolvePacFileWithMalformedUrl() {
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        assertThrows(IllegalArgumentException::class.java) {
            service.resolvePacFile(pacKey, "invalid_url")
        }
    }

    @Test
    @Throws(RemoteException::class)
    fun testResolvePacFileWithInvalidHost() {
        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))

        assertThrows(IllegalArgumentException::class.java) {
            service.resolvePacFile(pacKey, "http://local_host")
        }

        assertThrows(IllegalArgumentException::class.java) {
            service.resolvePacFile(pacKey, "http://localhost;inject")
        }
    }

    @Test
    @Throws(RemoteException::class)
    fun testStartPacProcessorWithoutPermission() {
        doThrow(SecurityException("Permission denied")).`when`(mDeps)
            .checkNetworkStackPermission(any())

        val pacKey = PacKey(Uri.parse("http://example.com/pac1"), makeNetwork(1))
        val script = "function FindProxyForURL(url, host) { return \"PROXY localhost:8080\"; }"

        assertThrows(SecurityException::class.java) {
            service.startPacProcessor(pacKey, script, callback1)
        }
    }

    companion object {
        private val HANDLER_TIMEOUT_MS = 2_000L

        private fun makeNetwork(netId: Int): Network {
            // TODO (b/525725600): we'll probably need a more sophisticated mock that actually considers
            // netId when we create PacProcessors on specific networks. For the testing purposes we can
            // probably simply import framework-connectivity library implementation.
            return mock(Network::class.java)
        }
    }
}
