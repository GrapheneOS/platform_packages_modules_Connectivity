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
 */
@SystemApi
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public final class EidList implements Parcelable {

    private final long mFirstEidTimestamp;
    private final int mRotationExponent;
    private final List<PoweredOffFindingEphemeralId> mEids;

    /**
     * Creates a new EidList with the given parameters.
     */
    @Hide
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public EidList(long firstEidTimestamp, int rotationExponent,
            @NonNull List<PoweredOffFindingEphemeralId> eids) {
        mFirstEidTimestamp = firstEidTimestamp;
        mRotationExponent = rotationExponent;
        mEids = new ArrayList<>(Objects.requireNonNull(eids));
    }

    private EidList(Parcel in) {
        mFirstEidTimestamp = in.readLong();
        mRotationExponent = in.readInt();
        mEids = new ArrayList<>();
        in.readTypedList(mEids, PoweredOffFindingEphemeralId.CREATOR);
    }

    /**
     * Returns the timestamp of the first ephemeral ID.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public long getFirstEidTimestamp() {
        return mFirstEidTimestamp;
    }

    /**
     * Returns the rotation exponent.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int getRotationExponent() {
        return mRotationExponent;
    }

    /**
     * Returns the list of ephemeral IDs.
     */
    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public List<PoweredOffFindingEphemeralId> getEids() {
        return new ArrayList<>(mEids);
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public int describeContents() {
        return 0;
    }

    @Override
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeLong(mFirstEidTimestamp);
        dest.writeInt(mRotationExponent);
        dest.writeTypedList(mEids);
    }

    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final Creator<EidList> CREATOR = new Creator<EidList>() {
        @Override
        public EidList createFromParcel(Parcel in) {
            return new EidList(in);
        }

        @Override
        public EidList[] newArray(int size) {
            return new EidList[size];
        }
    };

    /**
     * Builder class for {@link EidList}.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    public static final class Builder {
        private final long mFirstEidTimestamp;
        private final int mRotationExponent;
        private final List<PoweredOffFindingEphemeralId> mEids;

        /**
         * Creates a new Builder with the required fields.
         */
        @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
        public Builder(long firstEidTimestamp, int rotationExponent,
                @NonNull List<PoweredOffFindingEphemeralId> eids) {
            mFirstEidTimestamp = firstEidTimestamp;
            mRotationExponent = rotationExponent;
            mEids = new ArrayList<>(Objects.requireNonNull(eids));
        }

        /**
         * Builds a new {@link EidList} instance.
         */
        @NonNull
        @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
        public EidList build() {
            return new EidList(mFirstEidTimestamp, mRotationExponent, mEids);
        }
    }
}
