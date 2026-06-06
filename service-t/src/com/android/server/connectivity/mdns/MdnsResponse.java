/*
 * Copyright (C) 2021 The Android Open Source Project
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

package com.android.server.connectivity.mdns;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.Network;
import android.os.SystemClock;
import android.text.TextUtils;

import com.android.internal.annotations.VisibleForTesting;
import com.android.net.module.util.DnsUtils;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;

/** An mDNS response. */
public class MdnsResponse {
    public static final long EXPIRATION_NEVER = Long.MAX_VALUE;
    private final List<MdnsRecord> records;
    private final List<MdnsPointerRecord> pointerRecords;
    private final MdnsServiceRecord serviceRecord;
    private final MdnsTextRecord textRecord;
    @NonNull private final List<MdnsInetAddressRecord> inet4AddressRecords;
    @NonNull private final List<MdnsInetAddressRecord> inet6AddressRecords;
    private final long lastUpdateTime;
    private final int interfaceIndex;
    @Nullable private final Network network;
    @NonNull private final String[] serviceName;

    private MdnsResponse(Builder builder) {
        this.records = Collections.unmodifiableList(builder.mRecords);
        this.pointerRecords = Collections.unmodifiableList(builder.mPointerRecords);
        this.serviceRecord = builder.mServiceRecord;
        this.textRecord = builder.mTextRecord;
        this.inet4AddressRecords = Collections.unmodifiableList(builder.mInet4AddressRecords);
        this.inet6AddressRecords = Collections.unmodifiableList(builder.mInet6AddressRecords);
        this.lastUpdateTime = builder.mLastUpdateTime;
        this.serviceName = builder.mServiceName;
        this.interfaceIndex = builder.mInterfaceIndex;
        this.network = builder.mNetwork;
    }

    /**
     * Compare records for equality, including their TTL.
     *
     * MdnsRecord#equals ignores TTL and receiptTimeMillis, but methods in this class need to update
     * records when the TTL changes (especially for goodbye announcements).
     */
    private static boolean recordsAreSame(MdnsRecord a, MdnsRecord b) {
        if (!Objects.equals(a, b)) return false;
        return a == null || a.getTtl() == b.getTtl();
    }

    /**
     * @return True if this response contains an identical (original TTL included) record.
     */
    public boolean hasIdenticalRecord(@NonNull MdnsRecord record) {
        final int existing = records.indexOf(record);
        return existing >= 0 && recordsAreSame(record, records.get(existing));
    }


    /** Gets the pointer records. */
    public List<MdnsPointerRecord> getPointerRecords() {
        // Returns a shallow copy.
        return new LinkedList<>(pointerRecords);
    }

    /** Gets whether there are pointer records */
    public boolean hasPointerRecords() {
        return !pointerRecords.isEmpty();
    }

    @Nullable
    public List<String> getSubtypes() {
        List<String> subtypes = null;
        for (MdnsPointerRecord pointerRecord : pointerRecords) {
            String pointerRecordSubtype = pointerRecord.getSubtype();
            if (pointerRecordSubtype != null) {
                if (subtypes == null) {
                    subtypes = new LinkedList<>();
                }
                subtypes.add(pointerRecordSubtype);
            }
        }

        return subtypes;
    }


    /** Gets the service record. */
    public MdnsServiceRecord getServiceRecord() {
        return serviceRecord;
    }

    /** Gets whether there is a service record */
    public boolean hasServiceRecord() {
        return serviceRecord != null;
    }


    /** Gets the text record. */
    public MdnsTextRecord getTextRecord() {
        return textRecord;
    }

    /** Gets whether there is a text record */
    public boolean hasTextRecord() {
        return textRecord != null;
    }


    /** Gets the IPv4 address records. */
    @NonNull
    public List<MdnsInetAddressRecord> getInet4AddressRecords() {
        return inet4AddressRecords;
    }

    /** Return the first IPv4 address record or null if no record. */
    @Nullable
    public MdnsInetAddressRecord getInet4AddressRecord() {
        return inet4AddressRecords.isEmpty() ? null : inet4AddressRecords.get(0);
    }

    /** Check whether response has IPv4 address record */
    public boolean hasInet4AddressRecord() {
        return !inet4AddressRecords.isEmpty();
    }


    /**
     * Returns the index of the network interface at which this response was received. Can be set to
     * {@link MdnsSocket#INTERFACE_INDEX_UNSPECIFIED} if unset.
     */
    public int getInterfaceIndex() {
        return interfaceIndex;
    }

    /**
     * Returns the network at which this response was received, or null if the network is unknown.
     */
    @Nullable
    public Network getNetwork() {
        return network;
    }

    /** Gets all IPv6 address records. */
    public List<MdnsInetAddressRecord> getInet6AddressRecords() {
        return inet6AddressRecords;
    }

    /** Return the first IPv6 address record or null if no record. */
    @Nullable
    public MdnsInetAddressRecord getInet6AddressRecord() {
        return inet6AddressRecords.isEmpty() ? null : inet6AddressRecords.get(0);
    }

    /** Check whether response has IPv6 address record */
    public boolean hasInet6AddressRecord() {
        return !inet6AddressRecords.isEmpty();
    }


    /** Gets all of the records. */
    public List<MdnsRecord> getRecords() {
        return new LinkedList<>(records);
    }

    /** Gets the number of records. */
    int getNumRecords() {
        return records.size();
    }




    /**
     * Tests if the response is complete. A response is considered complete if it contains SRV,
     * TXT, and A (for IPv4) or AAAA (for IPv6) records. The service type->name mapping is always
     * known when constructing a MdnsResponse, so this may return true when there is no PTR record.
     */
    public boolean isComplete() {
        return (serviceRecord != null)
                && (textRecord != null)
                && (!inet4AddressRecords.isEmpty() || !inet6AddressRecords.isEmpty());
    }

    /**
     * Returns the key for this response. The key uniquely identifies the response by its service
     * name.
     */
    @Nullable
    public String getServiceInstanceName() {
        return serviceName.length > 0 ? serviceName[0] : null;
    }

    @NonNull
    public String[] getServiceName() {
        return serviceName;
    }

    /** Get the min remaining ttl time from received records */
    public long getMinRemainingTtl(long now) {
        long minRemainingTtl = EXPIRATION_NEVER;
        // TODO: Check other records(A, AAAA, TXT) ttl time.
        if (!hasServiceRecord()) {
            return EXPIRATION_NEVER;
        }
        // Check ttl time.
        long remainingTtl = serviceRecord.getRemainingTTL(now);
        if (remainingTtl < minRemainingTtl) {
            minRemainingTtl = remainingTtl;
        }
        return minRemainingTtl;
    }

    /**
     * Tests if this response is a goodbye message. This will be true if a service record is present
     * and any of the records have a TTL of 0.
     */
    public boolean isGoodbye() {
        if (getServiceInstanceName() != null) {
            for (MdnsRecord record : records) {
                // Expiring PTR records with subtypes just signal a change in known supported
                // criteria, not the device itself going offline, so ignore those.
                if ((record instanceof MdnsPointerRecord)
                        && ((MdnsPointerRecord) record).hasSubtype()) {
                    continue;
                }

                if (record.getTtl() == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Writes the response to a packet.
     *
     * @param writer The writer to use.
     * @param now    The current time. This is used to write updated TTLs that reflect the remaining
     *               TTL
     *               since the response was received.
     * @return The number of records that were written.
     * @throws IOException If an error occurred while writing (typically indicating overflow).
     */
    public int write(MdnsPacketWriter writer, long now) throws IOException {
        int count = 0;
        for (MdnsPointerRecord pointerRecord : pointerRecords) {
            pointerRecord.write(writer, now);
            ++count;
        }

        if (serviceRecord != null) {
            serviceRecord.write(writer, now);
            ++count;
        }

        if (textRecord != null) {
            textRecord.write(writer, now);
            ++count;
        }

        for (MdnsInetAddressRecord inetAddressRecord : inet4AddressRecords) {
            inetAddressRecord.write(writer, now);
            ++count;
        }

        for (MdnsInetAddressRecord inetAddressRecord : inet6AddressRecords) {
            inetAddressRecord.write(writer, now);
            ++count;
        }

        return count;
    }

    @Override
    public String toString() {
        return "Name: " + TextUtils.join(".", serviceName)
                + ", pointerRecords: " + pointerRecords
                + ", serviceRecord: " + serviceRecord
                + ", textRecord: " + textRecord
                + ", inet4AddressRecords: " + inet4AddressRecords
                + ", inet6AddressRecords: " + inet6AddressRecords
                + ", interfaceIndex: " + interfaceIndex
                + ", network: " + network
                + ", lastUpdateTime: " + Instant.now().minusMillis(
                        SystemClock.elapsedRealtime() - lastUpdateTime);
    }

    /** A builder for {@link MdnsResponse}. */
    public static class Builder {
        private final List<MdnsRecord> mRecords = new ArrayList<>();
        private final List<MdnsPointerRecord> mPointerRecords = new ArrayList<>();
        private MdnsServiceRecord mServiceRecord;
        private MdnsTextRecord mTextRecord;
        private final List<MdnsInetAddressRecord> mInet4AddressRecords = new ArrayList<>();
        private final List<MdnsInetAddressRecord> mInet6AddressRecords = new ArrayList<>();
        private long mLastUpdateTime;
        private final int mInterfaceIndex;
        @Nullable private final Network mNetwork;
        @NonNull private final String[] mServiceName;

        /** Construct a new Builder. */
        public Builder(long now, @NonNull String[] serviceName, int interfaceIndex,
                @Nullable Network network) {
            mLastUpdateTime = now;
            mServiceName = serviceName;
            mInterfaceIndex = interfaceIndex;
            mNetwork = network;
        }

        /** Construct a new Builder from an existing response. */
        public Builder(@NonNull MdnsResponse base) {
            mRecords.addAll(base.records);
            mPointerRecords.addAll(base.pointerRecords);
            mServiceRecord = base.serviceRecord;
            mTextRecord = base.textRecord;
            mInet4AddressRecords.addAll(base.inet4AddressRecords);
            mInet6AddressRecords.addAll(base.inet6AddressRecords);
            mLastUpdateTime = base.lastUpdateTime;
            mServiceName = base.serviceName;
            mInterfaceIndex = base.interfaceIndex;
            mNetwork = base.network;
        }

        private <T extends MdnsRecord> boolean addOrReplaceRecord(@NonNull T record,
                @NonNull List<T> recordsList) {
            final int existing = recordsList.indexOf(record);
            boolean isSame = false;
            if (existing >= 0) {
                isSame = recordsAreSame(record, recordsList.get(existing));
                final MdnsRecord existedRecord = recordsList.remove(existing);
                mRecords.remove(existedRecord);
            }
            recordsList.add(record);
            mRecords.add(record);
            return !isSame;
        }

        /**
         * Adds a pointer record.
         *
         * @return <code>true</code> if the record was added, or <code>false</code> if a matching
         * pointer record is already present in the response with the same TTL.
         */
        public boolean addPointerRecord(MdnsPointerRecord pointerRecord) {
            if (!DnsUtils.equalsDnsLabelIgnoreDnsCase(mServiceName, pointerRecord.getPointer())) {
                throw new IllegalArgumentException(
                        "Pointer records for different service names cannot be added");
            }
            return addOrReplaceRecord(pointerRecord, mPointerRecords);
        }

        /** Clear all pointer records. */
        @VisibleForTesting
        public void clearPointerRecords() {
            mPointerRecords.clear();
        }

        /** Sets the service record. */
        public boolean setServiceRecord(MdnsServiceRecord serviceRecord) {
            boolean isSame = recordsAreSame(mServiceRecord, serviceRecord);
            if (mServiceRecord != null) {
                mRecords.remove(mServiceRecord);
            }
            mServiceRecord = serviceRecord;
            if (mServiceRecord != null) {
                mRecords.add(mServiceRecord);
            }
            return !isSame;
        }

        /** Sets the text record. */
        public boolean setTextRecord(MdnsTextRecord textRecord) {
            boolean isSame = recordsAreSame(mTextRecord, textRecord);
            if (mTextRecord != null) {
                mRecords.remove(mTextRecord);
            }
            mTextRecord = textRecord;
            if (mTextRecord != null) {
                mRecords.add(mTextRecord);
            }
            return !isSame;
        }

        /** Add the IPv4 address record. */
        public boolean addInet4AddressRecord(@NonNull MdnsInetAddressRecord newInet4AddressRecord) {
            return addOrReplaceRecord(newInet4AddressRecord, mInet4AddressRecords);
        }

        /** Clear all IPv4 address records */
        public void clearInet4AddressRecords() {
            for (MdnsInetAddressRecord record : mInet4AddressRecords) {
                mRecords.remove(record);
            }
            mInet4AddressRecords.clear();
        }

        /** Sets the IPv6 address records. */
        public boolean addInet6AddressRecord(@NonNull MdnsInetAddressRecord newInet6AddressRecord) {
            return addOrReplaceRecord(newInet6AddressRecord, mInet6AddressRecords);
        }

        /** Clear all IPv6 address records */
        public void clearInet6AddressRecords() {
            for (MdnsInetAddressRecord record : mInet6AddressRecords) {
                mRecords.remove(record);
            }
            mInet6AddressRecords.clear();
        }

        /**
         * Drop address records if they are for a hostname that does not match the service record.
         *
         * @return True if the records were dropped.
         */
        public boolean dropUnmatchedAddressRecords() {
            if (mServiceRecord == null) return false;
            boolean dropAddressRecords = false;

            for (MdnsInetAddressRecord inetAddressRecord : mInet4AddressRecords) {
                if (!DnsUtils.equalsDnsLabelIgnoreDnsCase(
                        mServiceRecord.getServiceHost(), inetAddressRecord.getName())) {
                    dropAddressRecords = true;
                }
            }
            for (MdnsInetAddressRecord inetAddressRecord : mInet6AddressRecords) {
                if (!DnsUtils.equalsDnsLabelIgnoreDnsCase(
                        mServiceRecord.getServiceHost(), inetAddressRecord.getName())) {
                    dropAddressRecords = true;
                }
            }

            if (dropAddressRecords) {
                clearInet4AddressRecords();
                clearInet6AddressRecords();
                return true;
            }
            return false;
        }

        /** Get the service name. */
        public String[] getServiceName() {
            return mServiceName;
        }

        /** Get the service record. */
        public MdnsServiceRecord getServiceRecord() {
            return mServiceRecord;
        }

        /** Get the number of records. */
        public int getNumRecords() {
            return mRecords.size();
        }

        /** Build the MdnsResponse instance. */
        public MdnsResponse build() {
            return new MdnsResponse(this);
        }
    }
}
