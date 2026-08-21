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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.MATCH_SYSTEM_ONLY
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.net.Network
import android.net.ProxyInfo
import android.net.commercial.IMultiPacService
import android.net.commercial.PacKey
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.net.toUri
import com.android.net.module.util.DeviceConfigUtils.TETHERING_MODULE_NAME
import com.android.server.HANDLER_TIMEOUT_MS
import com.android.testutils.DevSdkIgnoreRunner
import java.util.concurrent.Executor
import java.util.function.BiConsumer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Captor
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.junit.MockitoJUnit
import org.mockito.junit.MockitoRule

@RunWith(DevSdkIgnoreRunner::class)
class PacCoordinatorTest {

    private val PAC_PROCESSOR_PACKAGE_NAME = "com.android.multipacprocessor"

    private val PAC_SCRIPT = "function FindProxyForURL(url, host) { return \"DIRECT\"; }"
    private val PAC_URL = "http://example.com/pac"

    private val PAC_PROXY_INFO = ProxyInfo.buildPacProxy(PAC_URL.toUri())
    private val NETWORK = Network(1234)

    @get:Rule
    val mockito: MockitoRule = MockitoJUnit.rule()

    private val mContext = mock(Context::class.java)
    private val mPackageManager = mock(PackageManager::class.java)
    private val mListener = mock(MultiPacProxyInstalledListener::class.java)
    private val mPacDownloader = mock(PacDownloader::class.java)

    @Captor
    private lateinit var mPacKeyCaptor: ArgumentCaptor<PacKey>

    @Captor
    private lateinit var mIntentCaptor: ArgumentCaptor<Intent>

    private lateinit var mHandlerThread: HandlerThread
    private lateinit var mHandler: Handler

    private lateinit var mPacCoordinator: PacCoordinator

    private val mDeps = mock(PacCoordinator.Dependencies::class.java)

    @Before
    fun setUp() {
        doReturn(mPackageManager).`when`(mContext).packageManager
        doReturn(mPacDownloader).`when`(mDeps).createPacDownloader()

        mHandlerThread = HandlerThread("PacCoordinatorTest")
        mHandlerThread.start()
        mHandler = Handler(mHandlerThread.looper)

        mPacCoordinator = PacCoordinator(mContext, mHandler, mListener, mDeps)

        setupMockMultiPacService()
    }

    @After
    fun tearDown() {
        mHandlerThread.quitSafely()
        mHandlerThread.join()
    }

    private fun setupMockMultiPacService() {
        val pacResolveInfo = ResolveInfo()
        pacResolveInfo.serviceInfo = ServiceInfo()
        pacResolveInfo.serviceInfo.name = "com.android.multipacprocessor.MultiPacService"
        pacResolveInfo.serviceInfo.packageName = PAC_PROCESSOR_PACKAGE_NAME
        pacResolveInfo.serviceInfo.applicationInfo = ApplicationInfo()
        pacResolveInfo.serviceInfo.applicationInfo.sourceDir =
            "/apex/$TETHERING_MODULE_NAME/app/MultiPacProcessor/MultiPacProcessor.apk"

        val pacInfos = ArrayList<ResolveInfo>()
        pacInfos.add(pacResolveInfo)

        doAnswer { invocation ->
            val intent = invocation.getArgument<Intent>(0)
            if ("com.android.server.connectivity.intent.service.MULTI_PAC_SERVICE" ==
                intent.action
            ) {
                pacInfos
            } else {
                ArrayList()
            }
        }.`when`(
            mPackageManager
        ).queryIntentServices(any(Intent::class.java), eq(MATCH_SYSTEM_ONLY))
    }

    @Test
    fun testStartServingPacScript_downloadsPacScript() {
        mHandler.post {
            mPacCoordinator.startServingPacScript(PAC_PROXY_INFO, NETWORK)
        }

        verify(
            mPacDownloader,
            timeout(HANDLER_TIMEOUT_MS)
        ).downloadPacScript(mPacKeyCaptor.capture(), any())

        val key = mPacKeyCaptor.value
        assertEquals(PAC_URL.toUri(), key.pacUrl)
        assertEquals(NETWORK, key.network)
    }

    @Test
    fun testStartServingPacScript_bindsToServices() {
        mHandler.post {
            mPacCoordinator.startServingPacScript(PAC_PROXY_INFO, NETWORK)
        }

        verify(
            mContext,
            timeout(HANDLER_TIMEOUT_MS)
        ).bindService(
            mIntentCaptor.capture(),
            anyInt(),
            any(Executor::class.java),
            any(ServiceConnection::class.java)
        )

        val intent = mIntentCaptor.value
        assertEquals(PAC_PROCESSOR_PACKAGE_NAME, intent.component?.packageName)
    }

    private data class StartPacScriptResult(
        val pacConnection: ServiceConnection,
        val downloadPacCallback: BiConsumer<PacKey, String>
    )

    private fun startServingPacScript(): StartPacScriptResult {
        mHandler.post {
            mPacCoordinator.startServingPacScript(PAC_PROXY_INFO, NETWORK)
        }

        val downloadPacCallbackCaptor = ArgumentCaptor.forClass(
            BiConsumer::class.java
        ) as ArgumentCaptor<BiConsumer<PacKey, String>>
        verify(
            mPacDownloader,
            timeout(HANDLER_TIMEOUT_MS)
        ).downloadPacScript(any(), downloadPacCallbackCaptor.capture())

        val connectionCaptor = ArgumentCaptor.forClass(ServiceConnection::class.java)
        verify(
            mContext,
            timeout(HANDLER_TIMEOUT_MS)
        ).bindService(
            mIntentCaptor.capture(),
            anyInt(),
            any(Executor::class.java),
            connectionCaptor.capture()
        )

        val intent = mIntentCaptor.value
        val connection = connectionCaptor.value
        assertEquals(PAC_PROCESSOR_PACKAGE_NAME, intent.component?.packageName)

        return StartPacScriptResult(
            connection,
            downloadPacCallbackCaptor.value
        )
    }

    @Test
    fun testStartPac_scriptDownloadedAfterServicesConnected() {
        val (pacConnection, downloadPacCallback) = startServingPacScript()

        val pacBinder = mock(IBinder::class.java)
        val multiPacService = mock(IMultiPacService::class.java)

        doReturn(multiPacService).`when`(pacBinder).queryLocalInterface(anyString())

        // Connect to services first.
        mHandler.post {
            pacConnection.onServiceConnected(
                ComponentName(
                    PAC_PROCESSOR_PACKAGE_NAME,
                    "com.android.multipacprocessor.MultiPacService"
                ),
                pacBinder
            )
        }

        // Now download the PAC script.
        val pacKey = PacKey(PAC_URL.toUri(), NETWORK)
        downloadPacCallback.accept(pacKey, PAC_SCRIPT)

        // Verify that the PacProcessor instance is started.
        verify(
            multiPacService,
            timeout(HANDLER_TIMEOUT_MS)
        ).startPacProcessor(eq(pacKey), eq(PAC_SCRIPT), any())
    }

    @Test
    fun testStartPac_servicesConnectedAfterScriptDownloaded() {
        val (pacConnection, downloadPacCallback) = startServingPacScript()

        val pacBinder = mock(IBinder::class.java)
        val multiPacService = mock(IMultiPacService::class.java)

        doReturn(multiPacService).`when`(pacBinder).queryLocalInterface(anyString())

        // Download the PAC script first.
        val pacKey = PacKey(PAC_URL.toUri(), NETWORK)
        downloadPacCallback.accept(pacKey, PAC_SCRIPT)

        // Now connect to services.
        mHandler.post {
            pacConnection.onServiceConnected(
                ComponentName(
                    PAC_PROCESSOR_PACKAGE_NAME,
                    "com.android.multipacprocessor.MultiPacService"
                ),
                pacBinder
            )
        }

        // Verify that the PacProcessor instance is started.
        verify(
            multiPacService,
            timeout(HANDLER_TIMEOUT_MS)
        ).startPacProcessor(eq(pacKey), eq(PAC_SCRIPT), any())
    }

    @Test
    fun testStopServingPacScript() {
        val (pacConnection, _) = startServingPacScript()

        val pacBinder = mock(IBinder::class.java)
        val multiPacService = mock(IMultiPacService::class.java)

        doReturn(multiPacService).`when`(pacBinder).queryLocalInterface(anyString())

        mHandler.post {
            pacConnection.onServiceConnected(
                ComponentName(
                    PAC_PROCESSOR_PACKAGE_NAME,
                    "com.android.multipacprocessor.MultiPacService"
                ),
                pacBinder
            )
        }

        mHandler.post {
            mPacCoordinator.stopServingPacScript(PAC_PROXY_INFO, NETWORK)
        }

        val pacKey = PacKey(PAC_URL.toUri(), NETWORK)
        verify(
            multiPacService,
            timeout(HANDLER_TIMEOUT_MS)
        ).stopPacProcessor(eq(pacKey))
    }
}
