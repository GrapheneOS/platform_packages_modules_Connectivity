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

package com.android.server.connectivity.dns;

import android.annotation.Hide;
import android.annotation.IntDef;
import android.annotation.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Objects;

/**
 * Represents a technical DNS configuration (protocol, server name, etc.).
 *
 * @hide
 */
@Hide
public final class DnsConfig {
    @IntDef(
            prefix = {"PROTO_"},
            value = {PROTO_CLEARTEXT, PROTO_DOT, PROTO_DOH})
    @Retention(RetentionPolicy.SOURCE)
    public @interface ProtocolType {}

    public static final int PROTO_CLEARTEXT = 0;
    public static final int PROTO_DOT = 1;
    public static final int PROTO_DOH = 2;

    public static final DnsConfig CLEARTEXT_CONFIG =
            new DnsConfig(
                    PROTO_CLEARTEXT,
                    /* serverName= */ null,
                    /* port= */ 0,
                    /* dohPath= */ null);
    public static final DnsConfig OPPORTUNISTIC_DOT_CONFIG =
            new DnsConfig(
                    PROTO_DOT, /* serverName= */ null, /* port= */ 0, /* dohPath= */ null);

    /** The protocol type (e.g. DoT, DoH, Cleartext). */
    @ProtocolType public final int protocolType;

    /** The server hostname, if applicable. */
    @Nullable public final String serverName;

    /** The port number to use. */
    public final int port;

    /** The path for DoH, if applicable. */
    @Nullable public final String dohPath;

    /** Cached hash code for optimization. */
    private final int mHashCode;

    /** Constructs a new DnsConfig. */
    public DnsConfig(
            @ProtocolType int protocolType,
            @Nullable String serverName,
            int port,
            @Nullable String dohPath) {
        this.protocolType = protocolType;
        this.serverName = serverName;
        this.port = port;
        this.dohPath = dohPath;
        int result = protocolType;
        result = 31 * result + (serverName != null ? serverName.hashCode() : 0);
        result = 31 * result + port;
        result = 31 * result + (dohPath != null ? dohPath.hashCode() : 0);
        mHashCode = result;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DnsConfig)) return false;
        DnsConfig that = (DnsConfig) o;
        if (mHashCode != that.mHashCode) return false;
        return protocolType == that.protocolType
                && port == that.port
                && Objects.equals(serverName, that.serverName)
                && Objects.equals(dohPath, that.dohPath);
    }

    @Override
    public int hashCode() {
        return mHashCode;
    }

    @Override
    public String toString() {
        return "DnsConfig{"
                + "protocolType=" + protocolType
                + ", serverName='" + serverName + '\''
                + ", port=" + port
                + ", dohPath='" + dohPath + '\''
                + '}';
    }
}
