/*
 * Copyright (C) 2022 The Android Open Source Project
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

package android.nearby.cts;

import static android.Manifest.permission.BLUETOOTH_PRIVILEGED;
import static android.Manifest.permission.READ_DEVICE_CONFIG;
import static android.Manifest.permission.WRITE_ALLOWLISTED_DEVICE_CONFIG;
import static android.Manifest.permission.WRITE_DEVICE_CONFIG;
import static android.nearby.PresenceCredential.IDENTITY_TYPE_PRIVATE;
import static android.nearby.ScanCallback.ERROR_UNSUPPORTED;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assert.assertThrows;

import android.app.UiAutomation;
import android.bluetooth.test_utils.EnableBluetoothRule;
import android.content.Context;
import android.location.LocationManager;
import android.nearby.BroadcastCallback;
import android.nearby.BroadcastRequest;
import android.nearby.EphemeralIdGenerateParams;
import android.nearby.EphemeralIdList;
import android.nearby.NearbyDevice;
import android.nearby.NearbyManager;
import android.nearby.OffloadCapability;
import android.nearby.PoweredOffFindingCallback;
import android.nearby.PoweredOffFindingEphemeralId;
import android.nearby.PresenceBroadcastRequest;
import android.nearby.PresenceDevice;
import android.nearby.PrivateCredential;
import android.nearby.ScanCallback;
import android.nearby.ScanRequest;
import android.os.Build;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.Process;
import android.os.UserHandle;
import android.platform.test.annotations.RequiresFlagsEnabled;
import android.platform.test.flag.junit.CheckFlagsRule;
import android.platform.test.flag.junit.DeviceFlagsValueProvider;
import android.provider.DeviceConfig;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.test.InstrumentationRegistry;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import com.android.compatibility.common.util.SystemUtil;
import com.android.modules.utils.build.SdkLevel;
import com.android.nearby.flags.Flags;

import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * TODO(b/215435939) This class doesn't include any logic yet. Because SELinux denies access to
 * NearbyManager.
 */
@RunWith(AndroidJUnit4.class)
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
public class NearbyManagerTest {

    @ClassRule public static final EnableBluetoothRule sEnableBluetooth = new EnableBluetoothRule();

    @Rule
    public final CheckFlagsRule mCheckFlagsRule = DeviceFlagsValueProvider.createCheckFlagsRule();

    private static final byte[] SALT = new byte[] {1, 2};
    private static final byte[] SECRET_ID = new byte[] {1, 2, 3, 4};
    private static final byte[] META_DATA_ENCRYPTION_KEY = new byte[14];
    private static final byte[] AUTHENTICITY_KEY = new byte[] {0, 1, 1, 1};
    private static final String DEVICE_NAME = "test_device";
    private static final int BLE_MEDIUM = 1;

    private Context mContext;
    private NearbyManager mNearbyManager;
    private UiAutomation mUiAutomation =
            InstrumentationRegistry.getInstrumentation().getUiAutomation();

    private ScanRequest mScanRequest =
            new ScanRequest.Builder()
                    .setScanType(ScanRequest.SCAN_TYPE_FAST_PAIR)
                    .setScanMode(ScanRequest.SCAN_MODE_LOW_LATENCY)
                    .setBleEnabled(true)
                    .build();
    private PresenceDevice.Builder mBuilder =
            new PresenceDevice.Builder("deviceId", SALT, SECRET_ID, META_DATA_ENCRYPTION_KEY);

    private ScanCallback mScanCallback =
            new ScanCallback() {
                @Override
                public void onDiscovered(@NonNull NearbyDevice device) {}

                @Override
                public void onUpdated(@NonNull NearbyDevice device) {}

                @Override
                public void onLost(@NonNull NearbyDevice device) {}

                @Override
                public void onError(int errorCode) {}
            };

    private static final Executor EXECUTOR = Executors.newSingleThreadExecutor();

    @Before
    public void setUp() {
        mUiAutomation.adoptShellPermissionIdentity(
                READ_DEVICE_CONFIG,
                WRITE_DEVICE_CONFIG,
                WRITE_ALLOWLISTED_DEVICE_CONFIG,
                BLUETOOTH_PRIVILEGED);
        String nameSpace =
                SdkLevel.isAtLeastU()
                        ? DeviceConfig.NAMESPACE_NEARBY
                        : DeviceConfig.NAMESPACE_TETHERING;
        DeviceConfig.setProperty(
                nameSpace, "nearby_enable_presence_broadcast_legacy", "true", false);

        mContext = InstrumentationRegistry.getContext();
        mNearbyManager = mContext.getSystemService(NearbyManager.class);
    }

    @Test
    @SdkSuppress(minSdkVersion = 32, codeName = "T")
    public void test_startAndStopScan() {
        mNearbyManager.startScan(mScanRequest, EXECUTOR, mScanCallback);
        mNearbyManager.stopScan(mScanCallback);
    }

    @Test
    @SdkSuppress(minSdkVersion = 32, codeName = "T")
    public void test_startScan_noPrivilegedPermission() {
        mUiAutomation.dropShellPermissionIdentity();
        assertThrows(
                SecurityException.class,
                () -> mNearbyManager.startScan(mScanRequest, EXECUTOR, mScanCallback));
    }

    @Test
    @SdkSuppress(minSdkVersion = 32, codeName = "T")
    public void test_stopScan_noPrivilegedPermission() {
        mNearbyManager.startScan(mScanRequest, EXECUTOR, mScanCallback);
        mUiAutomation.dropShellPermissionIdentity();
        assertThrows(SecurityException.class, () -> mNearbyManager.stopScan(mScanCallback));
    }

    @Test
    @SdkSuppress(minSdkVersion = 32, codeName = "T")
    public void testStartStopBroadcast() throws InterruptedException {
        PrivateCredential credential =
                new PrivateCredential.Builder(
                                SECRET_ID, AUTHENTICITY_KEY, META_DATA_ENCRYPTION_KEY, DEVICE_NAME)
                        .setIdentityType(IDENTITY_TYPE_PRIVATE)
                        .build();
        BroadcastRequest broadcastRequest =
                new PresenceBroadcastRequest.Builder(
                                Collections.singletonList(BLE_MEDIUM), SALT, credential)
                        .addAction(123)
                        .build();

        CountDownLatch latch = new CountDownLatch(1);
        BroadcastCallback callback =
                status -> {
                    latch.countDown();
                    assertThat(status).isEqualTo(BroadcastCallback.STATUS_OK);
                };
        mNearbyManager.startBroadcast(
                broadcastRequest, Executors.newSingleThreadExecutor(), callback);
        latch.await(10, TimeUnit.SECONDS);
        mNearbyManager.stopBroadcast(callback);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    public void queryOffloadScanSupport() {
        OffloadCallback callback = new OffloadCallback();
        mNearbyManager.queryOffloadCapability(EXECUTOR, callback);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    public void testAllCallbackMethodsExits() {
        mScanCallback.onDiscovered(mBuilder.setRssi(-10).build());
        mScanCallback.onUpdated(mBuilder.setRssi(-5).build());
        mScanCallback.onLost(mBuilder.setRssi(-8).build());
        mScanCallback.onError(ERROR_UNSUPPORTED);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testsetPoweredOffFindingEphemeralIds() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        mNearbyManager.setPoweredOffFindingEphemeralIds(List.of(new byte[20], new byte[20]));
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testsetPoweredOffFindingEphemeralIds_noPrivilegedPermission() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        mUiAutomation.dropShellPermissionIdentity();

        assertThrows(
                SecurityException.class,
                () -> mNearbyManager.setPoweredOffFindingEphemeralIds(List.of(new byte[20])));
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testSetAndGetPoweredOffFindingMode_enabled() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        enableLocation();
        // enableLocation() has dropped shell permission identity.
        mUiAutomation.adoptShellPermissionIdentity(BLUETOOTH_PRIVILEGED);

        mNearbyManager.setPoweredOffFindingMode(NearbyManager.POWERED_OFF_FINDING_MODE_ENABLED);
        assertThat(mNearbyManager.getPoweredOffFindingMode())
                .isEqualTo(NearbyManager.POWERED_OFF_FINDING_MODE_ENABLED);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testSetAndGetPoweredOffFindingMode_disabled() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        mNearbyManager.setPoweredOffFindingMode(NearbyManager.POWERED_OFF_FINDING_MODE_DISABLED);
        assertThat(mNearbyManager.getPoweredOffFindingMode())
                .isEqualTo(NearbyManager.POWERED_OFF_FINDING_MODE_DISABLED);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testSetPoweredOffFindingMode_noPrivilegedPermission() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        enableLocation();
        mUiAutomation.dropShellPermissionIdentity();

        assertThrows(
                SecurityException.class,
                () ->
                        mNearbyManager.setPoweredOffFindingMode(
                                NearbyManager.POWERED_OFF_FINDING_MODE_ENABLED));
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    public void testGetPoweredOffFindingMode_noPrivilegedPermission() {
        // Only test supporting devices.
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        mUiAutomation.dropShellPermissionIdentity();

        assertThrows(SecurityException.class, () -> mNearbyManager.getPoweredOffFindingMode());
    }

    private void enableLocation() {
        LocationManager locationManager = mContext.getSystemService(LocationManager.class);
        UserHandle user = Process.myUserHandle();
        SystemUtil.runWithShellPermissionIdentity(
                mUiAutomation, () -> locationManager.setLocationEnabledForUser(true, user));
    }

    private static class OffloadCallback implements Consumer<OffloadCapability> {
        @Override
        public void accept(OffloadCapability aBoolean) {
            // no-op for now
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @RequiresFlagsEnabled(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void testEnableAndDisablePoweredOffFinding() {
        if (mNearbyManager.getPoweredOffFindingMode()
                == NearbyManager.POWERED_OFF_FINDING_MODE_UNSUPPORTED) return;

        enableLocation();
        // enableLocation() has dropped shell permission identity.
        mUiAutomation.adoptShellPermissionIdentity(BLUETOOTH_PRIVILEGED);

        TestPoweredOffFindingCallback callback = new TestPoweredOffFindingCallback();
        mNearbyManager.setPoweredOffFindingEnabled(EXECUTOR, callback);

        // Attempting to register another callback should fail
        TestPoweredOffFindingCallback callback2 = new TestPoweredOffFindingCallback();
        assertThrows(IllegalStateException.class,
                () -> mNearbyManager.setPoweredOffFindingEnabled(EXECUTOR, callback2));

        mNearbyManager.clearPoweredOffFindingEnabled();
    }

    private static class TestPoweredOffFindingCallback implements PoweredOffFindingCallback {
        @Override
        public EphemeralIdList onGenerateEphemeralIds(EphemeralIdGenerateParams params) {
            return new EphemeralIdList.Builder(0L, 0, Collections.emptyList()).build();
        }

        @Override
        public void onPoweredOffFindingStarted() {}

        @Override
        public void onPoweredOffFindingStopped() {}
    }

    private <T extends Parcelable> T parcelAndUnparcel(
            T parcelable, Parcelable.Creator<T> creator) {
        Parcel parcel = Parcel.obtain();
        try {
            parcelable.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @RequiresFlagsEnabled(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void testEphemeralIdGenerateParams() {
        EphemeralIdGenerateParams params = new EphemeralIdGenerateParams(20, 10);
        assertThat(params.getEphemeralIdSize()).isEqualTo(20);
        assertThat(params.getNumKeys()).isEqualTo(10);

        EphemeralIdGenerateParams unparceled =
                parcelAndUnparcel(params, EphemeralIdGenerateParams.CREATOR);
        assertThat(unparceled.getEphemeralIdSize()).isEqualTo(20);
        assertThat(unparceled.getNumKeys()).isEqualTo(10);
        assertThat(unparceled).isEqualTo(params);
        assertThat(unparceled.hashCode()).isEqualTo(params.hashCode());
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @RequiresFlagsEnabled(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void testPoweredOffFindingEphemeralId() {
        byte[] bytes20 = new byte[20];
        Arrays.fill(bytes20, (byte) 1);
        PoweredOffFindingEphemeralId eid20 = new PoweredOffFindingEphemeralId(bytes20);
        assertThat(eid20.getBytes()).isEqualTo(bytes20);

        PoweredOffFindingEphemeralId unparceled20 =
                parcelAndUnparcel(eid20, PoweredOffFindingEphemeralId.CREATOR);
        assertThat(unparceled20.getBytes()).isEqualTo(bytes20);
        assertThat(unparceled20).isEqualTo(eid20);
        assertThat(unparceled20.hashCode()).isEqualTo(eid20.hashCode());

        byte[] bytes32 = new byte[32];
        Arrays.fill(bytes32, (byte) 2);
        PoweredOffFindingEphemeralId eid32 = new PoweredOffFindingEphemeralId(bytes32);
        assertThat(eid32.getBytes()).isEqualTo(bytes32);

        // Test invalid sizes
        assertThrows(IllegalArgumentException.class,
                () -> new PoweredOffFindingEphemeralId(new byte[19]));
        assertThrows(IllegalArgumentException.class,
                () -> new PoweredOffFindingEphemeralId(new byte[21]));
        assertThrows(IllegalArgumentException.class,
                () -> new PoweredOffFindingEphemeralId(new byte[31]));
        assertThrows(IllegalArgumentException.class,
                () -> new PoweredOffFindingEphemeralId(new byte[33]));
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @RequiresFlagsEnabled(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void testEphemeralIdList() {
        byte[] bytes = new byte[20];
        Arrays.fill(bytes, (byte) 1);
        PoweredOffFindingEphemeralId eid = new PoweredOffFindingEphemeralId(bytes);
        List<PoweredOffFindingEphemeralId> eids = List.of(eid);

        EphemeralIdList list = new EphemeralIdList.Builder(1000L, 10, eids).build();
        assertThat(list.getFirstEphemeralIdTimestamp()).isEqualTo(1000L);
        assertThat(list.getRotationExponent()).isEqualTo(10);
        assertThat(list.getEphemeralIds()).containsExactly(eid);

        EphemeralIdList unparceled = parcelAndUnparcel(list, EphemeralIdList.CREATOR);
        assertThat(unparceled.getFirstEphemeralIdTimestamp()).isEqualTo(1000L);
        assertThat(unparceled.getRotationExponent()).isEqualTo(10);
        assertThat(unparceled.getEphemeralIds()).containsExactly(eid);
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @RequiresFlagsEnabled(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void testPoweredOffFindingCallback_defaultMethods() {
        PoweredOffFindingCallback callback = new PoweredOffFindingCallback() {
            @Override
            public EphemeralIdList onGenerateEphemeralIds(EphemeralIdGenerateParams params) {
                return null;
            }
        };
        callback.onPoweredOffFindingStarted();
        callback.onPoweredOffFindingStopped();
    }
}
