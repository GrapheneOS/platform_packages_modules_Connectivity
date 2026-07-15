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
import android.annotation.SystemApi;
import android.os.Parcel;
import android.os.Parcelable;

import com.android.nearby.flags.Flags;

import java.util.Arrays;

/**
 * Ephemeral ID for powered off finding.
 *
 * <p>Represents a single rotating, secure, end-to-end encrypted identifier (EID)
 * broadcasted over Bluetooth Low Energy (BLE) when the device is offline (e.g., no network
 * connectivity), powered off, or in a suspended low-power mode.
 */
@SystemApi
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public final class PoweredOffFindingEphemeralId implements Parcelable {

    private final byte[] mBytes;

    /**
     * Creates a new PoweredOffFindingEphemeralId with the given bytes.
     *
     * @param bytes the raw ephemeral ID array. Must be either 20 or 32 bytes.
     * @throws IllegalArgumentException if the byte array length is neither 20 nor 32 bytes.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public PoweredOffFindingEphemeralId(@NonNull byte[] bytes) {
        java.util.Objects.requireNonNull(bytes);
        if (bytes.length != 20 && bytes.length != 32) {
            throw new IllegalArgumentException("Bytes length must be either 20 or 32 bytes");
        }
        mBytes = Arrays.copyOf(bytes, bytes.length);
    }

    private PoweredOffFindingEphemeralId(Parcel in) {
        int length = in.readInt();
        if (length != 20 && length != 32) {
            throw new IllegalArgumentException("Invalid ephemeral ID length: " + length);
        }
        mBytes = new byte[length];
        in.readByteArray(mBytes);
    }

    /**
     * Returns the raw bytes of the ephemeral ID.
     *
     * @return a copy of the raw ephemeral ID byte array.
     */
    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public byte[] getBytes() {
        return Arrays.copyOf(mBytes, mBytes.length);
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int describeContents() {
        return 0;
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(mBytes.length);
        dest.writeByteArray(mBytes);
    }

    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final Creator<PoweredOffFindingEphemeralId> CREATOR =
            new Creator<PoweredOffFindingEphemeralId>() {
                @Override
                public PoweredOffFindingEphemeralId createFromParcel(Parcel in) {
                    return new PoweredOffFindingEphemeralId(in);
                }

                @Override
                public PoweredOffFindingEphemeralId[] newArray(int size) {
                    return new PoweredOffFindingEphemeralId[size];
                }
            };

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        PoweredOffFindingEphemeralId that = (PoweredOffFindingEphemeralId) o;
        return Arrays.equals(mBytes, that.mBytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(mBytes);
    }

    @Override
    public String toString() {
        return "PoweredOffFindingEphemeralId{"
                + "mBytes=" + Arrays.toString(mBytes)
                + '}';
    }
}
