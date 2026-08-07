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

package android.net

import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import androidx.test.filters.SmallTest
import com.android.testutils.DevSdkIgnoreRunner
import com.android.testutils.parcelingRoundTrip
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(DevSdkIgnoreRunner::class)
@SmallTest
class ProfileProxyConfigTest {

    private val defaultProxy = ProxyInfo.buildDirectProxy("default.proxy.example.com", 8080)
    private val appProxy1 = ProxyInfo.buildDirectProxy("app1.proxy.example.com", 8081)
    private val appProxy2 = ProxyInfo.buildDirectProxy("app2.proxy.example.com", 8082)

    private val appUid1 = UserHandle.getUid(0, 10042)
    private val appUid2 = UserHandle.getUid(0, 10099)
    private val appUid3 = UserHandle.getUid(0, 10123)

    @Test
    fun testBuilderAndGetters_Success() {
        val config = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setAppProxies(mapOf(appUid1 to appProxy1))
                .setExcludedUids(intArrayOf(appUid2))
                .build()

        assertEquals(defaultProxy, config.defaultProxy)
        assertEquals(mapOf(appUid1 to appProxy1), config.appProxies)
        assertContentEquals(intArrayOf(appUid2), config.excludedUids)
        assertTrue(config.isUidExcluded(appUid2))
        assertFalse(config.isUidExcluded(appUid1))
        assertFalse(config.isUidExcluded(appUid3))
    }

    @Test
    fun testBuilder_NullDefaultProxy() {
        val config = ProfileProxyConfig.Builder()
                .setDefaultProxy(null)
                .setAppProxies(mapOf(appUid1 to appProxy1))
                .build()

        assertNull(config.defaultProxy)
        assertEquals(mapOf(appUid1 to appProxy1), config.appProxies)
    }

    @Test
    fun testBuilder_NullDefaultProxyWithEmptyAppProxies_throwsException() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(null)

        assertFailsWith<IllegalArgumentException> {
            builder.build()
        }
    }

    @Test
    fun testBuilder_NullDefaultProxyWithExcludedUids_throwsException() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(null)
                .setAppProxies(mapOf(appUid1 to appProxy1))
                .setExcludedUids(intArrayOf(appUid2))

        assertFailsWith<IllegalArgumentException> {
            builder.build()
        }
    }

    @Test
    fun testParcelingRoundTrip_Lossless() {
        val before = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setAppProxies(mapOf(appUid1 to appProxy1, appUid2 to appProxy2))
                .setExcludedUids(intArrayOf(appUid3))
                .build()

        val after = parcelingRoundTrip(before)

        assertEquals(before, after)
        assertEquals(before.defaultProxy, after.defaultProxy)
        assertEquals(before.appProxies, after.appProxies)
        assertContentEquals(before.excludedUids, after.excludedUids)
    }

    @Test
    fun testUidValidation_ApplicationUidsOnly() {
        val builder = ProfileProxyConfig.Builder()

        // Valid application UIDs (FIRST_APPLICATION_UID 10000..LAST_APPLICATION_UID 19999 across users)
        builder.setAppProxies(mapOf(UserHandle.getUid(0, 10000) to appProxy1))
        builder.setExcludedUids(intArrayOf(UserHandle.getUid(5, 19999)))

        // System UIDs (appId < 10000) and invalid UIDs must be rejected
        assertFailsWith<IllegalArgumentException> {
            builder.setAppProxies(mapOf(Process.SYSTEM_UID to appProxy1))
        }
        assertFailsWith<IllegalArgumentException> {
            builder.setAppProxies(mapOf(Process.ROOT_UID to appProxy1))
        }
        assertFailsWith<IllegalArgumentException> {
            builder.setAppProxies(mapOf(-1 to appProxy1))
        }
        assertFailsWith<IllegalArgumentException> {
            builder.setAppProxies(mapOf(UserHandle.getUid(0, 20000) to appProxy1))
        }
        assertFailsWith<IllegalArgumentException> {
            builder.setExcludedUids(intArrayOf(Process.SYSTEM_UID))
        }
        assertFailsWith<IllegalArgumentException> {
            builder.setExcludedUids(intArrayOf(-1))
        }
    }

    @Test
    fun testBuilder_DuplicateExcludedUids_throwsException() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setExcludedUids(intArrayOf(appUid1, appUid1))

        assertFailsWith<IllegalArgumentException> {
            builder.build()
        }
    }

    @Test
    fun testBuilder_MutualExclusionConflicts() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setAppProxies(mapOf(appUid1 to appProxy1))
                .setExcludedUids(intArrayOf(appUid1))

        // Adding an already configured app proxy UID and calling build() should throw
        assertFailsWith<IllegalArgumentException> {
            builder.build()
        }

        val builder2 = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setExcludedUids(intArrayOf(appUid2))
                .setAppProxies(mapOf(appUid2 to appProxy2))

        // Adding an already excluded UID and calling build() should throw
        assertFailsWith<IllegalArgumentException> {
            builder2.build()
        }
    }

    @Test
    fun testBuilder_BulkSettersReplacePreviousValues() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setAppProxies(mapOf(appUid1 to appProxy1))
                .setExcludedUids(intArrayOf(appUid2))

        // Replacing with new collections should cleanly clear old values
        builder.setAppProxies(mapOf(appUid3 to appProxy2))
        builder.setExcludedUids(intArrayOf(appUid1))

        val config = builder.build()
        assertEquals(mapOf(appUid3 to appProxy2), config.appProxies)
        assertContentEquals(intArrayOf(appUid1), config.excludedUids)
    }

    @Test
    fun testParcelDeserialization_NullProxyInfoRejected() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(null, 0) // mDefaultProxy
            parcel.writeInt(1) // mAppProxies size
            parcel.writeInt(appUid1) // UID
            parcel.writeTypedObject(null, 0) // Null ProxyInfo for UID
            parcel.writeInt(0) // mExcludedUids size

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testParcelDeserialization_ExcessiveAppProxiesSizeRejected() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(null, 0) // mDefaultProxy
            parcel.writeInt(
                ProfileProxyConfig.MAX_APPLICATION_UID_COUNT + 1
            ) // appProxiesSize exceeding MAX_APPLICATION_UID_COUNT

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testParcelDeserialization_ExcessiveExcludedUidsSizeRejected() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(null, 0) // mDefaultProxy
            parcel.writeInt(0) // appProxiesSize
            parcel.writeInt(
                ProfileProxyConfig.MAX_APPLICATION_UID_COUNT + 1
            ) // excludedUidsSize exceeding MAX_APPLICATION_UID_COUNT

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testParcelDeserialization_NullDefaultProxyWithEmptyAppProxies_throwsException() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(null, 0) // mDefaultProxy = null
            parcel.writeInt(0) // appProxiesSize = 0
            parcel.writeInt(0) // excludedUidsSize = 0

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testParcelDeserialization_NullDefaultProxyWithExcludedUids_throwsException() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(null, 0) // mDefaultProxy = null
            parcel.writeInt(1) // appProxiesSize = 1
            parcel.writeInt(appUid1)
            parcel.writeTypedObject(appProxy1, 0)
            parcel.writeInt(1) // excludedUidsSize = 1
            parcel.writeInt(appUid2)

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testParcelDeserialization_DuplicateExcludedUidsRejected() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(defaultProxy, 0) // mDefaultProxy
            parcel.writeInt(0) // appProxiesSize = 0
            parcel.writeInt(2) // excludedUidsSize = 2
            parcel.writeInt(appUid1)
            parcel.writeInt(appUid1)

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun testBuilder_DifferentUserUids_throwsException() {
        val builder = ProfileProxyConfig.Builder()
                .setDefaultProxy(defaultProxy)
                .setAppProxies(mapOf(UserHandle.getUid(0, 10042) to appProxy1))
                .setExcludedUids(intArrayOf(UserHandle.getUid(10, 10099)))

        assertFailsWith<IllegalArgumentException> {
            builder.build()
        }
    }

    @Test
    fun testParcelDeserialization_DifferentUserUids_throwsException() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedObject(defaultProxy, 0)
            parcel.writeInt(1) // appProxiesSize
            parcel.writeInt(UserHandle.getUid(0, 10042))
            parcel.writeTypedObject(appProxy1, 0)
            parcel.writeInt(1) // excludedUidsSize
            parcel.writeInt(UserHandle.getUid(10, 10099))

            parcel.setDataPosition(0)
            assertFailsWith<IllegalArgumentException> {
                ProfileProxyConfig.CREATOR.createFromParcel(parcel)
            }
        } finally {
            parcel.recycle()
        }
    }
}
