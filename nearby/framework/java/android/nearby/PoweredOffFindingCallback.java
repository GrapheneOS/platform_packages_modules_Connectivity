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

package android.nearby;

import android.annotation.FlaggedApi;
import android.annotation.NonNull;
import android.annotation.SuppressLint;
import android.annotation.SystemApi;

import com.android.nearby.flags.Flags;

/**
 * Callbacks to request the Finder client to generate ephemeral IDs for
 * Powered Off Finding and notify the offload status.
 *
 * <p>Powered Off Finding (also known as Find My Device Network or Find Hub Network)
 * allows a device to broadcast secure, rotating Bluetooth Low Energy (BLE) beacon signals
 * (Ephemeral IDs) when the device is offline (no network connectivity), powered off, or
 * suspended (low-power mode). The framework requests the client to generate these Ephemeral IDs,
 * which are then offloaded to the Bluetooth Controller.
 */
@SystemApi
@SuppressLint("SingularCallback")
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public interface PoweredOffFindingCallback {
    /**
     * Requests the client to generate a list of Ephemeral IDs (EIDs) for Powered Off Finding.
     *
     * <p>These pre-generated EIDs are sent to the Bluetooth Controller to be broadcasted
     * sequentially when the main CPU suspends or the device is powered off.
     *
     * @param params parameters specifying the size and number of keys to generate
     * @return an {@link EphemeralIdList} containing the timestamp, rotation period, and the list of
     *         generated ephemeral IDs
     */
    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    EphemeralIdList onGenerateEphemeralIds(@NonNull EphemeralIdGenerateParams params);

    /**
     * Called when Powered Off Finding offload has started.
     *
     * <p>This indicates that the Bluetooth Controller has started broadcasting the pre-programmed
     * Ephemeral IDs (e.g., when the host CPU enters a suspended state or the system
     * is shutting down).
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    default void onPoweredOffFindingStarted() {}

    /**
     * Called when Powered Off Finding offload has stopped.
     *
     * <p>This indicates that offloaded beaconing has ceased (e.g., when the host CPU
     * resumes active state and normal Bluetooth advertising is restarted). This is not called
     * after device is rebooted. The controller will stop beaconing without sending a notice.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    default void onPoweredOffFindingStopped() {}
}
