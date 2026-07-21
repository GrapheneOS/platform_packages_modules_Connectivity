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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Ephemeral ID list for powered off finding.
 *
 * <p>Contains the metadata and the list of pre-generated Ephemeral IDs
 * to be programmed into the Bluetooth Controller for offloaded beaconing.
 */
@SystemApi
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public final class EphemeralIdList implements Parcelable {

    private final long mFirstEphemeralIdTimestamp;
    private final int mRotationExponent;
    private final List<PoweredOffFindingEphemeralId> mEphemeralIds;

    /**
     * Creates a new EphemeralIdList with the given parameters.
     *
     * @param firstEphemeralIdTimestamp the timestamp (Unix epoch seconds) of the first
     *                                  ephemeral ID.
     * @param rotationExponent the exponent determining the ephemeral ID rotation interval
     *                         (2^rotationExponent seconds).
     * @param ephemeralIds the list of pre-generated ephemeral IDs.
     */
    @Hide
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public EphemeralIdList(long firstEphemeralIdTimestamp, int rotationExponent,
            @NonNull List<PoweredOffFindingEphemeralId> ephemeralIds) {
        mFirstEphemeralIdTimestamp = firstEphemeralIdTimestamp;
        mRotationExponent = rotationExponent;
        mEphemeralIds = new ArrayList<>(Objects.requireNonNull(ephemeralIds));
    }

    private EphemeralIdList(Parcel in) {
        mFirstEphemeralIdTimestamp = in.readLong();
        mRotationExponent = in.readInt();
        mEphemeralIds = new ArrayList<>();
        in.readTypedList(mEphemeralIds, PoweredOffFindingEphemeralId.CREATOR);
    }

    /**
     * Returns the timestamp of the first ephemeral ID.
     *
     * @return the timestamp (Unix epoch seconds) corresponding to when the first ephemeral ID in
     *         the list
     *         becomes active.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public long getFirstEphemeralIdTimestamp() {
        return mFirstEphemeralIdTimestamp;
    }

    /**
     * Returns the rotation exponent.
     *
     * <p>The rotation exponent (K) determines the duration for which each ephemeral ID is active
     * before rotating. The rotation interval is computed as 2^K seconds.
     * For example, a rotation exponent of 10 means ephemeral IDs rotate every 1024 seconds
     * (approx 17 minutes).
     *
     * @return the rotation exponent value.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int getRotationExponent() {
        return mRotationExponent;
    }

    /**
     * Returns the list of pre-generated ephemeral IDs.
     *
     * @return a list of {@link PoweredOffFindingEphemeralId} instances representing the sequential
     *         rotating ephemeral IDs to be broadcasted.
     */
    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public List<PoweredOffFindingEphemeralId> getEphemeralIds() {
        return new ArrayList<>(mEphemeralIds);
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int describeContents() {
        return 0;
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeLong(mFirstEphemeralIdTimestamp);
        dest.writeInt(mRotationExponent);
        dest.writeTypedList(mEphemeralIds);
    }

    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final Creator<EphemeralIdList> CREATOR = new Creator<EphemeralIdList>() {
        @Override
        public EphemeralIdList createFromParcel(Parcel in) {
            return new EphemeralIdList(in);
        }

        @Override
        public EphemeralIdList[] newArray(int size) {
            return new EphemeralIdList[size];
        }
    };

    /**
     * Builder class for {@link EphemeralIdList}.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final class Builder {
        private final long mFirstEphemeralIdTimestamp;
        private final int mRotationExponent;
        private final List<PoweredOffFindingEphemeralId> mEphemeralIds;

        /**
         * Creates a new Builder with the required fields.
         *
         * @param firstEphemeralIdTimestamp the timestamp (Unix epoch seconds) of the first
         *                                  ephemeral ID.
         * @param rotationExponent the exponent determining the ephemeral ID rotation interval
         *                         (2^rotationExponent seconds).
         * @param ephemeralIds the list of pre-generated ephemeral IDs.
         */
        @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
        public Builder(long firstEphemeralIdTimestamp, int rotationExponent,
                @NonNull List<PoweredOffFindingEphemeralId> ephemeralIds) {
            mFirstEphemeralIdTimestamp = firstEphemeralIdTimestamp;
            mRotationExponent = rotationExponent;
            mEphemeralIds = new ArrayList<>(Objects.requireNonNull(ephemeralIds));
        }

        /**
         * Builds a new {@link EphemeralIdList} instance.
         */
        @NonNull
        @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
        public EphemeralIdList build() {
            return new EphemeralIdList(
                    mFirstEphemeralIdTimestamp, mRotationExponent, mEphemeralIds);
        }
    }
}
