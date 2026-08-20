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

import android.provider.Settings
import androidx.test.filters.SmallTest
import com.android.server.CSTest
import com.android.server.TestableObserver.SettingsChange
import com.android.testutils.DevSdkIgnoreRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail
import org.junit.runner.RunWith

@DevSdkIgnoreRunner.MonitorThreadLeak
@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
class CSSettingsObserverTest : CSTest() {
    @Test
    fun testObservedSettingChange() {
        val observer = contentObservers.first {
            it.uri.toString().startsWith(Settings.Secure.CONTENT_URI.toString())
        }
        val settingKey = assertNotNull(observer.uri.lastPathSegment)

        val value = "2097"
        Settings.Secure.putString(contentResolver, settingKey, value)
        observer.expect<SettingsChange> {
            it.uri?.lastPathSegment == settingKey
        }
        assertEquals(value, Settings.Secure.getString(contentResolver, settingKey))
    }

    @Test
    fun testUnobservedSettingChange() {
        val unobservedKey = "unobserved_setting_key"
        contentObservers.forEach {
            if (it.uri.lastPathSegment == unobservedKey) {
                fail(
                    "Observer $it observing key \"${unobservedKey}\" used for testing. " +
                        "Change the key in the test for another key."
                )
            }
        }
        Settings.Secure.putString(contentResolver, unobservedKey, "test_value")
        contentObservers.forEach { it.assertNo<SettingsChange>() }
    }
}
