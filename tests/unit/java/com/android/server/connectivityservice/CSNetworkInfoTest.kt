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

package com.android.server

import android.Manifest.permission.NETWORK_STACK
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.INetd.PERMISSION_INTERNET
import android.net.INetd.PERMISSION_NONE
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkInfo.DetailedState.BLOCKED
import android.net.NetworkInfo.DetailedState.CONNECTED
import android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK
import android.net.connectivity.ConnectivityCompatChanges.NETWORK_BLOCKED_WITHOUT_INTERNET_PERMISSION
import android.os.Build
import android.os.Process
import androidx.test.filters.SmallTest
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.doReturn

@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
@IgnoreUpTo(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class CSNetworkInfoTest : CSTest() {

    fun doTestGetActiveNetworkInfo(
            changeEnabled: Boolean,
            permissions: Int,
            expectBlocked: Boolean
    ) {
        deps.setChangeIdEnabled(changeEnabled, NETWORK_BLOCKED_WITHOUT_INTERNET_PERMISSION)
        doReturn(permissions).`when`(bpfNetMaps).getNetPermForUid(anyInt())

        val agent = Agent(nc = nc(TRANSPORT_WIFI, NET_CAPABILITY_INTERNET))
        agent.connect()

        val networkInfo = cm.activeNetworkInfo
        assertNotNull(networkInfo)
        if (expectBlocked) {
            assertEquals(BLOCKED, networkInfo.detailedState)
        } else {
            assertEquals(CONNECTED, networkInfo.detailedState)
        }
        assertEquals(expectBlocked, cm.activeNetwork == null)
        agent.disconnect()
    }

    @Test
    fun testGetActiveNetworkInfo() {
        doReturn(true).`when`(bpfNetMaps).isUidNetworkingBlocked(anyInt(), anyBoolean())
        doTestGetActiveNetworkInfo(
                changeEnabled = true,
                permissions = PERMISSION_NONE,
                expectBlocked = true
        )
        doTestGetActiveNetworkInfo(
                changeEnabled = false,
                permissions = PERMISSION_INTERNET,
                expectBlocked = true
        )
        // Network access is considered not blocked if the compat change is disabled and an app
        // does not have PERMISSION_INTERNET
        doTestGetActiveNetworkInfo(
                changeEnabled = false,
                permissions = PERMISSION_NONE,
                expectBlocked = false
        )
    }

    @Test
    fun testGetNetworkInfoForUidPermission() {
        val myUid = Process.myUid()
        val otherUid = myUid + 1
        val accessDownloadManager = "android.permission.ACCESS_DOWNLOAD_MANAGER"

        // By default, the service has access permission.
        context.setPermission(NETWORK_STACK, PERMISSION_DENIED)
        context.setPermission(PERMISSION_MAINLINE_NETWORK_STACK, PERMISSION_DENIED)
        context.setPermission(accessDownloadManager, PERMISSION_DENIED)

        // When uid == callingUid, no NETWORK_STACK permission is required.
        deps.setCallingUid(myUid)
        service.getNetworkInfoForUid(null, myUid, false)

        // When uid != callingUid and all required permissions are denied,
        // SecurityException is thrown.
        deps.setCallingUid(otherUid)
        assertThrows(SecurityException::class.java) {
            service.getNetworkInfoForUid(null, myUid, false)
        }

        // On pre-V devices, ACCESS_DOWNLOAD_MANAGER is sufficient.
        deps.setBuildSdk(Build.VERSION_CODES_FULL.UPSIDE_DOWN_CAKE)
        context.setPermission(accessDownloadManager, PERMISSION_GRANTED)
        service.getNetworkInfoForUid(null, myUid, false)

        // On V+ devices, ACCESS_DOWNLOAD_MANAGER is not sufficient.
        deps.setBuildSdk(Build.VERSION_CODES_FULL.VANILLA_ICE_CREAM)
        assertThrows(SecurityException::class.java) {
            service.getNetworkInfoForUid(null, myUid, false)
        }

        // When uid != callingUid and NETWORK_STACK permission is granted,
        // no exception is thrown on any version.
        context.setPermission(NETWORK_STACK, PERMISSION_GRANTED)
        service.getNetworkInfoForUid(null, myUid, false)

        // Restore calling UID.
        deps.setCallingUid(CALLING_UID_UNMOCKED)
    }
}
