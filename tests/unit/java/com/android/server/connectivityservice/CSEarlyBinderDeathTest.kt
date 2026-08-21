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

package com.android.server.connectivityservice

import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.test.filters.SmallTest
import com.android.server.CSTest
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.TestableNetworkAgent.Event.OnNetworkUnwanted
import com.android.testutils.TestableNetworkCallback
import org.junit.Test
import org.junit.runner.RunWith

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
@IgnoreUpTo(Build.VERSION_CODES.TIRAMISU)
class CSEarlyBinderDeathTest : CSTest() {
    private inner class CSEarlyBinderDeps : CSDeps() {
        override fun interceptCallbackBinder(b: IBinder): IBinder = EarlyDeathBinder(b)
    }

    override val deps: CSDeps = CSEarlyBinderDeps()

    private class EarlyDeathBinder(private val target: IBinder) : IBinder by target {
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            target.linkToDeath(recipient, flags)
            recipient.binderDied()
        }
    }

    @Test
    fun testEarlyBinderDeathLeaksNetworkRequest() {
        val cb = TestableNetworkCallback()
        val request = NetworkRequest.Builder()
            .addTransportType(TRANSPORT_WIFI)
            .build()
        cm.requestNetwork(request, cb)

        val wifiAgent = Agent(TRANSPORT_WIFI)
        wifiAgent.connect()

        // The callback receives Available because the request is still registered in CS
        // despite the early binder death.
        cb.expectAvailableCallbacks(wifiAgent.network, validated = false)

        // The agent does not receive OnNetworkUnwanted because the leaked request keeps it active.
        wifiAgent.assertNo<OnNetworkUnwanted>()
    }
}
