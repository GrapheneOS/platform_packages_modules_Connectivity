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
import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.SystemApi;
import android.os.Parcel;
import android.os.Parcelable;

import com.android.nearby.flags.Flags;

import java.util.Objects;

/**
 * Ephemeral ID key parameters for powered off finding.
 *
 * <p>Specifies the requirements (ephemeral ID byte size and quantity) for the framework
 * when requesting the client to pre-generate Ephemeral IDs.
 */
@SystemApi
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public final class EphemeralIdGenerateParams implements Parcelable {

    private final int mEphemeralIdSize;
    private final int mNumKeys;

    /**
     * Creates a new EphemeralIdGenerateParams with the given parameters.
     *
     * @param ephemeralIdSize the size of each ephemeral ID in bytes.
     * @param numKeys the requested number of ephemeral ID keys to generate.
     */
    @Hide
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public EphemeralIdGenerateParams(int ephemeralIdSize, int numKeys) {
        mEphemeralIdSize = ephemeralIdSize;
        mNumKeys = numKeys;
    }

    private EphemeralIdGenerateParams(Parcel in) {
        mEphemeralIdSize = in.readInt();
        mNumKeys = in.readInt();
    }

    /**
     * Returns the size of the ephemeral ID in bytes.
     *
     * @return the ephemeral ID size. 20 or 32 bytes for Find My Device Network.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int getEphemeralIdSize() {
        return mEphemeralIdSize;
    }

    /**
     * Returns the number of keys to generate.
     *
     * <p>This dictates how many sequential rotating EIDs the client should generate
     * to cover the requested offload duration.
     *
     * @return the requested number of keys.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int getNumKeys() {
        return mNumKeys;
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int describeContents() {
        return 0;
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(mEphemeralIdSize);
        dest.writeInt(mNumKeys);
    }

    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final Creator<EphemeralIdGenerateParams> CREATOR =
            new Creator<EphemeralIdGenerateParams>() {
                @Override
                public EphemeralIdGenerateParams createFromParcel(Parcel in) {
                    return new EphemeralIdGenerateParams(in);
                }

                @Override
                public EphemeralIdGenerateParams[] newArray(int size) {
                    return new EphemeralIdGenerateParams[size];
                }
            };

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        EphemeralIdGenerateParams that = (EphemeralIdGenerateParams) o;
        return mEphemeralIdSize == that.mEphemeralIdSize && mNumKeys == that.mNumKeys;
    }

    @Override
    public int hashCode() {
        return Objects.hash(mEphemeralIdSize, mNumKeys);
    }

    @Override
    public String toString() {
        return "EphemeralIdGenerateParams{"
                + "mEphemeralIdSize=" + mEphemeralIdSize
                + ", mNumKeys=" + mNumKeys
                + '}';
    }
}
