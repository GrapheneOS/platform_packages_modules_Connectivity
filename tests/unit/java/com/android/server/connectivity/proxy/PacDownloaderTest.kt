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
package com.android.server.connectivity.proxy

import android.net.Network
import android.net.commercial.PacKey
import android.os.Handler
import android.os.HandlerThread
import androidx.core.net.toUri
import com.android.server.HANDLER_TIMEOUT_MS
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URL
import java.net.URLConnection
import java.util.function.BiConsumer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class PacDownloaderTest {
    private lateinit var mHandlerThread: HandlerThread
    private lateinit var mPacDownloader: PacDownloader

    private val mMockConnection = mock(URLConnection::class.java)

    @Suppress("UNCHECKED_CAST")
    private val mCallback = mock(BiConsumer::class.java) as BiConsumer<PacKey?, String?>
    private val mDeps = mock(PacDownloader.Dependencies::class.java)

    @Before
    @Throws(IOException::class)
    fun setUp() {
        mHandlerThread = HandlerThread("PacDownloaderTest")
        mHandlerThread.start()
        val mHandler = Handler(mHandlerThread.getLooper())
        `when`(mDeps.createDefaultHandler()).thenReturn(mHandler)
        `when`(mDeps.openConnection(ArgumentMatchers.any(), ArgumentMatchers.any()))
            .thenReturn(mMockConnection)
        mPacDownloader = PacDownloader(mDeps)
    }

    @After
    @Throws(Exception::class)
    fun tearDown() {
        mHandlerThread.quitSafely()
        mHandlerThread.join()
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_Success() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        `when`(mMockConnection.contentLengthLong).thenReturn(
            TEST_SCRIPT.length.toLong()
        )
        `when`(mMockConnection.getInputStream())
            .thenReturn(ByteArrayInputStream(TEST_SCRIPT.toByteArray()))

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(mCallback, timeout(HANDLER_TIMEOUT_MS)).accept(pacKey, TEST_SCRIPT)
    }

    @Test
    fun testDownloadPacScript_TooLargeContentLength() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        // 20MB + 1 byte
        val tooBig = (20 * 1000 * 1000 + 1).toLong()
        `when`(mMockConnection.contentLengthLong).thenReturn(tooBig)

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(mCallback, timeout(HANDLER_TIMEOUT_MS)).accept(pacKey, null)
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_TooLargeActualContent() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        `when`(mMockConnection.contentLengthLong).thenReturn(-1L)
        // Stream that returns more than MAX_PAC_SIZE.
        val largeData = ByteArray(20 * 1000 * 1000 + 1024)
        `when`(mMockConnection.getInputStream()).thenReturn(
            ByteArrayInputStream(largeData)
        )

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(mCallback, timeout(HANDLER_TIMEOUT_MS)).accept(pacKey, null)
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_OpenConnectionFailure() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        `when`(mDeps.openConnection(ArgumentMatchers.any(), ArgumentMatchers.any()))
            .thenThrow(IOException("Connection failed"))

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(mCallback, timeout(HANDLER_TIMEOUT_MS)).accept(pacKey, null)
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_ReadFailure() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        `when`(mMockConnection.getInputStream()).thenThrow(
            IOException("Read failed")
        )

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(mCallback, timeout(HANDLER_TIMEOUT_MS)).accept(pacKey, null)
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_onSpecificNetwork() {
        val mockNetwork = mock(Network::class.java)
        val pacKey = PacKey(TEST_URL.toUri(), mockNetwork)
        `when`(mMockConnection.getInputStream())
            .thenReturn(ByteArrayInputStream(TEST_SCRIPT.toByteArray()))

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(
            mDeps,
            timeout(HANDLER_TIMEOUT_MS)
        ).openConnection(ArgumentMatchers.eq(URL(TEST_URL)), ArgumentMatchers.eq(mockNetwork))
    }

    @Test
    @Throws(Exception::class)
    fun testDownloadPacScript_onDefaultNetwork() {
        val pacKey = PacKey(TEST_URL.toUri(), null)
        `when`(mMockConnection.getInputStream())
            .thenReturn(ByteArrayInputStream(TEST_SCRIPT.toByteArray()))

        mPacDownloader.downloadPacScript(pacKey, mCallback)

        verify(
            mDeps,
            timeout(HANDLER_TIMEOUT_MS)
        ).openConnection(ArgumentMatchers.eq(URL(TEST_URL)), ArgumentMatchers.eq(null))
    }

    companion object {
        private const val TEST_URL = "http://example.com/proxy.pac"
        private const val TEST_SCRIPT = "function FindProxyForURL(url, host) { return 'DIRECT'; }"
    }
}
