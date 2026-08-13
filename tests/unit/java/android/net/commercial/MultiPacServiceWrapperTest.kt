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

import android.net.IConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.IBinder
import android.os.RemoteException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.junit.MockitoJUnit
import org.mockito.junit.MockitoRule

class MultiPacServiceWrapperTest {

    @get:Rule
    val mockito: MockitoRule = MockitoJUnit.rule()

    private val mConnectivityService = mock(IConnectivityManager::class.java)
    private val mMultiPacService = mock(IMultiPacService::class.java)
    private val mBinder = mock(IBinder::class.java)
    private val mPacKey = PacKey(Uri.parse("http://pac.example.com/test.pac"), Network(1234))
    private val sampleUrl = "http://example.com"
    private var expectedProxyResolution = "PROXY proxy.example.com:8080"

    private lateinit var mWrapper: MultiPacServiceWrapper

    @Before
    fun setUp() {
        doReturn(mBinder).`when`(mConnectivityService).getMultiPacServiceBinder()
        // This mock is required so that the binder can be successfully transformed into an AIDL
        // interface.
        doReturn(mMultiPacService).`when`(mBinder).queryLocalInterface(anyString())
        doReturn(mBinder).`when`(mMultiPacService).asBinder()
        doReturn(true).`when`(mBinder).isBinderAlive()

        mWrapper = MultiPacServiceWrapper(mConnectivityService)
    }

    @Test
    fun testResolvePacFile_whenValid_returnsResponse() {
        expectedProxyResolution = "PROXY proxy.example.com:8080"
        doReturn(expectedProxyResolution).`when`(mMultiPacService)
            .resolvePacFile(eq(mPacKey), eq(sampleUrl))

        val response1 = mWrapper.resolvePacFile(mPacKey, sampleUrl)
        // Resolve the URL again, the MultiPacService instance shouldn't be refetched.
        val response2 = mWrapper.resolvePacFile(mPacKey, sampleUrl)

        assertEquals(expectedProxyResolution, response1)
        assertEquals(expectedProxyResolution, response2)

        // MultiPacService instance should be fetched exactly once.
        verify(mConnectivityService, times(1)).getMultiPacServiceBinder()
        verify(mMultiPacService, times(2)).resolvePacFile(eq(mPacKey), eq(sampleUrl))
    }

    @Test
    fun testResolvePacFile_whenBinderDies_refetchesBinder() {
        expectedProxyResolution = "PROXY proxy.example.com:8080"
        doReturn(expectedProxyResolution).`when`(mMultiPacService)
            .resolvePacFile(eq(mPacKey), eq(sampleUrl))

        val response1 = mWrapper.resolvePacFile(mPacKey, sampleUrl)
        assertEquals(expectedProxyResolution, response1)
        verify(mConnectivityService, times(1)).getMultiPacServiceBinder()

        // Simulate binder death of the initial binder
        doReturn(false).`when`(mBinder).isBinderAlive()

        // Prepare a new binder and service for refetching
        val newMultiPacService = mock(IMultiPacService::class.java)
        val newBinder = mock(IBinder::class.java)
        doReturn(newMultiPacService).`when`(newBinder).queryLocalInterface(anyString())
        doReturn(newBinder).`when`(newMultiPacService).asBinder()
        doReturn(true).`when`(newBinder).isBinderAlive()
        doReturn(expectedProxyResolution).`when`(newMultiPacService)
            .resolvePacFile(eq(mPacKey), eq(sampleUrl))

        doReturn(newBinder).`when`(mConnectivityService).getMultiPacServiceBinder()

        val response2 = mWrapper.resolvePacFile(mPacKey, sampleUrl)
        assertEquals(expectedProxyResolution, response2)

        // ConnectivityService.getMultiPacServiceBinder() should be called 2 times in total
        verify(mConnectivityService, times(2)).getMultiPacServiceBinder()
        verify(newMultiPacService, times(1)).resolvePacFile(eq(mPacKey), eq(sampleUrl))
    }

    @Test
    fun testResolvePacFile_whenBinderNull_returnsNull() {
        doReturn(null).`when`(mConnectivityService).getMultiPacServiceBinder()

        val response = mWrapper.resolvePacFile(mPacKey, sampleUrl)

        assertNull(response)
    }

    @Test
    fun testResolvePacFile_whenBinderDead_returnsNull() {
        doReturn(false).`when`(mBinder).isBinderAlive()

        val response = mWrapper.resolvePacFile(mPacKey, sampleUrl)

        assertNull(response)
    }

    @Test
    fun testResolvePacFile_whenRemoteException_returnsNull() {
        doThrow(RemoteException("Binder dead")).`when`(mMultiPacService)
            .resolvePacFile(eq(mPacKey), eq(sampleUrl))

        val response = mWrapper.resolvePacFile(mPacKey, sampleUrl)

        assertNull(response)
    }
}
