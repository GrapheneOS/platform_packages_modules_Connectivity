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

import static com.android.testutils.MiscAsserts.assertFieldCountEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import androidx.test.filters.SmallTest;

import org.junit.Test;

@SmallTest
public class DnsConfigTest {
    @Test
    public void testEqualsAndHashCode() {
        DnsConfig config1 = new DnsConfig(DnsConfig.PROTO_DOT, "dns.example.com", 853, null);
        DnsConfig config2 = new DnsConfig(DnsConfig.PROTO_DOT, "dns.example.com", 853, null);
        DnsConfig config3 = new DnsConfig(
                DnsConfig.PROTO_DOH, "dns.example.com", 443, "/dns-query");

        assertEquals(config1, config2);
        assertEquals(config1.hashCode(), config2.hashCode());
        assertNotEquals(config1, config3);
    }

    @Test
    public void testConstants() {
        assertEquals(DnsConfig.PROTO_CLEARTEXT, DnsConfig.CLEARTEXT_CONFIG.protocolType);
        assertEquals(DnsConfig.PROTO_DOT, DnsConfig.OPPORTUNISTIC_DOT_CONFIG.protocolType);
    }

    @Test
    public void testToString() {
        DnsConfig config = new DnsConfig(DnsConfig.PROTO_DOT, "dns.example.com", 853, null);
        String str = config.toString();
        assertEquals(
                "DnsConfig{protocolType=1, serverName='dns.example.com', port=853,"
                        + " dohPath='null'}",
                str);
        assertFieldCountEquals(5, DnsConfig.class);
    }
}
