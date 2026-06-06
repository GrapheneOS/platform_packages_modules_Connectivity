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

import static android.net.InetAddresses.parseNumericAddress;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import static java.util.Collections.emptyList;

import android.net.Network;
import android.os.Build;

import com.android.net.module.util.HexDump;
import com.android.testutils.DevSdkIgnoreRule;
import com.android.testutils.DevSdkIgnoreRunner;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.net.DatagramPacket;
import java.util.List;

// The record test data does not use compressed names (label pointers), since that would require
// additional data to populate the label dictionary accordingly.
@RunWith(DevSdkIgnoreRunner.class)
@DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.S_V2)
public class MdnsResponseTests {
    private static final String TAG = "MdnsResponseTests";
    // MDNS response packet for name "test" with an IPv4 address of 10.1.2.3
    private static final byte[] DATAIN_IPV4 = HexDump.hexStringToByteArray(
            "0474657374000001" + "0001000011940004" + "0A010203");
    // MDNS response w/name "test" & IPv6 address of aabb:ccdd:1122:3344:a0b0:c0d0:1020:3040
    private static final byte[] DATAIN_IPV6 = HexDump.hexStringToByteArray(
            "047465737400001C" + "0001000011940010" + "AABBCCDD11223344" + "A0B0C0D010203040");
    // MDNS response w/name "test" & PTR to foo.bar.quxx
    private static final byte[] DATAIN_PTR = HexDump.hexStringToByteArray(
            "047465737400000C" + "000100001194000E" + "03666F6F03626172" + "047175787800");
    // MDNS response w/name "test" & Service for host foo.bar.quxx
    private static final byte[] DATAIN_SERVICE = HexDump.hexStringToByteArray(
            "0474657374000021"
            + "0001000011940014"
            + "000100FF1F480366"
            + "6F6F036261720471"
            + "75787800");
    // MDNS response w/name "test" & the following text strings:
    // "a=hello there", "b=1234567890", and "xyz=!$$$"
    private static final byte[] DATAIN_TEXT = HexDump.hexStringToByteArray(
            "0474657374000010"
            + "0001000011940024"
            + "0D613D68656C6C6F"
            + "2074686572650C62"
            + "3D31323334353637"
            + "3839300878797A3D"
            + "21242424");
    private static final String[] TEST_SERVICE_NAME =
            new String[] { "test", "_type", "_tcp", "local" };

    private static final int INTERFACE_INDEX = 999;
    private static final int TEST_TTL_MS = 120_000;
    private final Network mNetwork = mock(Network.class);

    // The following helper classes act as wrappers so that IPv4 and IPv6 address records can
    // be explicitly created by type using same constructor signature as all other records.
    static class MdnsInet4AddressRecord extends MdnsInetAddressRecord {
        MdnsInet4AddressRecord(String[] name, MdnsPacketReader reader) throws IOException {
            super(name, MdnsRecord.TYPE_A, reader);
        }
    }

    static class MdnsInet6AddressRecord extends MdnsInetAddressRecord {
        MdnsInet6AddressRecord(String[] name, MdnsPacketReader reader) throws IOException {
            super(name, MdnsRecord.TYPE_AAAA, reader);
        }
    }

    private MdnsResponse makeCompleteResponse(int recordsTtlMillis, int receiptTimeMillis) {
        final String[] hostname = new String[] { "MyHostname" };
        final String[] serviceName = new String[] { "MyService", "_type", "_tcp", "local" };
        final String[] serviceType = new String[] { "_type", "_tcp", "local" };
        final MdnsResponse.Builder builder = new MdnsResponse.Builder(
                /* now= */ 0, serviceName, INTERFACE_INDEX, mNetwork);
        builder.addPointerRecord(new MdnsPointerRecord(serviceType, receiptTimeMillis,
                false /* cacheFlush */, recordsTtlMillis, serviceName));
        builder.setServiceRecord(new MdnsServiceRecord(serviceName, receiptTimeMillis,
                true /* cacheFlush */, recordsTtlMillis, 0 /* servicePriority */,
                0 /* serviceWeight */, 0 /* servicePort */, hostname));
        builder.setTextRecord(new MdnsTextRecord(serviceName, receiptTimeMillis,
                true /* cacheFlush */, recordsTtlMillis, emptyList() /* entries */));
        builder.addInet4AddressRecord(new MdnsInetAddressRecord(
                hostname, receiptTimeMillis, true /* cacheFlush */,
                recordsTtlMillis, parseNumericAddress("192.0.2.123")));
        builder.addInet6AddressRecord(new MdnsInetAddressRecord(
                hostname, receiptTimeMillis, true /* cacheFlush */,
                recordsTtlMillis, parseNumericAddress("2001:db8::123")));
        return builder.build();
    }

    @Test
    public void getInet4AddressRecord_returnsAddedRecord() throws IOException {
        DatagramPacket packet = new DatagramPacket(DATAIN_IPV4, DATAIN_IPV4.length);
        MdnsPacketReader reader = new MdnsPacketReader(packet);
        String[] name = reader.readLabels();
        reader.skip(2); // skip record type indication.
        MdnsInetAddressRecord record = new MdnsInetAddressRecord(name, MdnsRecord.TYPE_A, reader);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(
                0, TEST_SERVICE_NAME, INTERFACE_INDEX, mNetwork);
        assertFalse(builder.build().hasInet4AddressRecord());
        assertTrue(builder.addInet4AddressRecord(record));
        assertEquals(builder.build().getInet4AddressRecord(), record);
    }

    @Test
    public void getInet6AddressRecord_returnsAddedRecord() throws IOException {
        DatagramPacket packet = new DatagramPacket(DATAIN_IPV6, DATAIN_IPV6.length);
        MdnsPacketReader reader = new MdnsPacketReader(packet);
        String[] name = reader.readLabels();
        reader.skip(2); // skip record type indication.
        MdnsInetAddressRecord record =
                new MdnsInetAddressRecord(name, MdnsRecord.TYPE_AAAA, reader);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(
                0, TEST_SERVICE_NAME, INTERFACE_INDEX, mNetwork);
        assertFalse(builder.build().hasInet6AddressRecord());
        assertTrue(builder.addInet6AddressRecord(record));
        assertEquals(builder.build().getInet6AddressRecord(), record);
    }

    @Test
    public void getPointerRecords_returnsAddedRecord() throws IOException {
        DatagramPacket packet = new DatagramPacket(DATAIN_PTR, DATAIN_PTR.length);
        MdnsPacketReader reader = new MdnsPacketReader(packet);
        String[] name = reader.readLabels();
        reader.skip(2); // skip record type indication.
        MdnsPointerRecord record = new MdnsPointerRecord(name, reader);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(
                0, record.getPointer(), INTERFACE_INDEX, mNetwork);
        assertFalse(builder.build().hasPointerRecords());
        assertTrue(builder.addPointerRecord(record));
        List<MdnsPointerRecord> recordList = builder.build().getPointerRecords();
        assertNotNull(recordList);
        assertEquals(1, recordList.size());
        assertEquals(record, recordList.get(0));
    }

    @Test
    public void getServiceRecord_returnsAddedRecord() throws IOException {
        DatagramPacket packet = new DatagramPacket(DATAIN_SERVICE, DATAIN_SERVICE.length);
        MdnsPacketReader reader = new MdnsPacketReader(packet);
        String[] name = reader.readLabels();
        reader.skip(2); // skip record type indication.
        MdnsServiceRecord record = new MdnsServiceRecord(name, reader);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(0, name, INTERFACE_INDEX, mNetwork);
        assertFalse(builder.build().hasServiceRecord());
        assertTrue(builder.setServiceRecord(record));
        assertEquals(builder.build().getServiceRecord(), record);
    }

    @Test
    public void getTextRecord_returnsAddedRecord() throws IOException {
        DatagramPacket packet = new DatagramPacket(DATAIN_TEXT, DATAIN_TEXT.length);
        MdnsPacketReader reader = new MdnsPacketReader(packet);
        String[] name = reader.readLabels();
        reader.skip(2); // skip record type indication.
        MdnsTextRecord record = new MdnsTextRecord(name, reader);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(0, name, INTERFACE_INDEX, mNetwork);
        assertFalse(builder.build().hasTextRecord());
        assertTrue(builder.setTextRecord(record));
        assertEquals(builder.build().getTextRecord(), record);
    }

    @Test
    public void getInterfaceIndex() {
        final MdnsResponse response1 = new MdnsResponse.Builder(/* now= */ 0, TEST_SERVICE_NAME,
                INTERFACE_INDEX, mNetwork).build();
        assertEquals(INTERFACE_INDEX, response1.getInterfaceIndex());

        final MdnsResponse response2 = new MdnsResponse.Builder(/* now= */ 0, TEST_SERVICE_NAME,
                1234 /* interfaceIndex */, mNetwork).build();
        assertEquals(1234, response2.getInterfaceIndex());
    }

    @Test
    public void testGetNetwork() {
        final MdnsResponse response1 = new MdnsResponse.Builder(/* now= */ 0, TEST_SERVICE_NAME,
                INTERFACE_INDEX, null /* network */).build();
        assertNull(response1.getNetwork());

        final MdnsResponse response2 = new MdnsResponse.Builder(/* now= */ 0, TEST_SERVICE_NAME,
                1234 /* interfaceIndex */, mNetwork).build();
        assertEquals(mNetwork, response2.getNetwork());
    }

    @Test
    public void copyConstructor() {
        final MdnsResponse response = makeCompleteResponse(TEST_TTL_MS, 0 /* receiptTimeMillis */);
        final MdnsResponse copy = new MdnsResponse.Builder(response).build();

        assertEquals(response.getInet6AddressRecord(), copy.getInet6AddressRecord());
        assertEquals(response.getInet4AddressRecord(), copy.getInet4AddressRecord());
        assertEquals(response.getPointerRecords(), copy.getPointerRecords());
        assertEquals(response.getServiceRecord(), copy.getServiceRecord());
        assertEquals(response.getTextRecord(), copy.getTextRecord());
        assertEquals(response.getRecords(), copy.getRecords());
        assertEquals(response.getNetwork(), copy.getNetwork());
        assertEquals(response.getInterfaceIndex(), copy.getInterfaceIndex());
    }

    @Test
    public void addRecords_noChange() {
        final MdnsResponse response = makeCompleteResponse(TEST_TTL_MS, 0 /* receiptTimeMillis */);
        final MdnsResponse.Builder builder = new MdnsResponse.Builder(response);

        assertFalse(builder.addPointerRecord(response.getPointerRecords().get(0)));
        final String[] serviceName = new String[] { "MYSERVICE", "_TYPE", "_tcp", "local" };
        final String[] serviceType = new String[] { "_TYPE", "_tcp", "local" };
        MdnsPointerRecord pointerRecordCaseInsensitive =
                new MdnsPointerRecord(serviceType, 0L /* receiptTimeMillis */,
                        false /* cacheFlush */, TEST_TTL_MS, serviceName);
        assertFalse(builder.addPointerRecord(pointerRecordCaseInsensitive));
        assertFalse(builder.addInet6AddressRecord(response.getInet6AddressRecord()));
        assertFalse(builder.addInet4AddressRecord(response.getInet4AddressRecord()));
        assertFalse(builder.setServiceRecord(response.getServiceRecord()));
        assertFalse(builder.setTextRecord(response.getTextRecord()));
    }

    @Test
    public void addRecords_ttlChange() {
        final MdnsResponse response = makeCompleteResponse(TEST_TTL_MS, 0 /* receiptTimeMillis */);
        final MdnsResponse ttlZeroResponse = makeCompleteResponse(0, 0 /* receiptTimeMillis */);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(response);

        assertTrue(builder.addPointerRecord(ttlZeroResponse.getPointerRecords().get(0)));
        MdnsResponse builtResponse1 = builder.build();
        assertEquals(1, builtResponse1.getPointerRecords().size());
        assertEquals(0, builtResponse1.getPointerRecords().get(0).getTtl());
        final MdnsResponse finalResponse1 = builtResponse1;
        assertTrue(finalResponse1.getRecords().stream().anyMatch(r ->
                r == finalResponse1.getPointerRecords().get(0)));

        builder = new MdnsResponse.Builder(builtResponse1);
        assertTrue(builder.addInet6AddressRecord(ttlZeroResponse.getInet6AddressRecord()));
        MdnsResponse builtResponse2 = builder.build();
        assertEquals(1, builtResponse2.getInet6AddressRecords().size());
        assertEquals(0, builtResponse2.getInet6AddressRecord().getTtl());
        final MdnsResponse finalResponse2 = builtResponse2;
        assertTrue(finalResponse2.getRecords().stream().anyMatch(r ->
                r == finalResponse2.getInet6AddressRecord()));

        builder = new MdnsResponse.Builder(builtResponse2);
        assertTrue(builder.addInet4AddressRecord(ttlZeroResponse.getInet4AddressRecord()));
        MdnsResponse builtResponse3 = builder.build();
        assertEquals(1, builtResponse3.getInet4AddressRecords().size());
        assertEquals(0, builtResponse3.getInet4AddressRecord().getTtl());
        final MdnsResponse finalResponse3 = builtResponse3;
        assertTrue(finalResponse3.getRecords().stream().anyMatch(r ->
                r == finalResponse3.getInet4AddressRecord()));

        builder = new MdnsResponse.Builder(builtResponse3);
        assertTrue(builder.setServiceRecord(ttlZeroResponse.getServiceRecord()));
        MdnsResponse builtResponse4 = builder.build();
        assertEquals(0, builtResponse4.getServiceRecord().getTtl());
        final MdnsResponse finalResponse4 = builtResponse4;
        assertTrue(finalResponse4.getRecords().stream().anyMatch(r ->
                r == finalResponse4.getServiceRecord()));

        builder = new MdnsResponse.Builder(builtResponse4);
        assertTrue(builder.setTextRecord(ttlZeroResponse.getTextRecord()));
        MdnsResponse builtResponse5 = builder.build();
        assertEquals(0, builtResponse5.getTextRecord().getTtl());
        final MdnsResponse finalResponse5 = builtResponse5;
        assertTrue(finalResponse5.getRecords().stream().anyMatch(r ->
                r == finalResponse5.getTextRecord()));

        // All records were replaced, not added
        assertEquals(ttlZeroResponse.getRecords().size(), builtResponse5.getRecords().size());
    }

    @Test
    public void addRecords_receiptTimeChange() {
        final MdnsResponse response = makeCompleteResponse(TEST_TTL_MS, 0 /* receiptTimeMillis */);
        final MdnsResponse receiptTimeChangedResponse = makeCompleteResponse(TEST_TTL_MS,
                1 /* receiptTimeMillis */);
        MdnsResponse.Builder builder = new MdnsResponse.Builder(response);

        assertFalse(
                builder.addPointerRecord(receiptTimeChangedResponse.getPointerRecords().get(0)));
        MdnsResponse builtResponse1 = builder.build();
        assertEquals(1, builtResponse1.getPointerRecords().get(0).getReceiptTime());
        final MdnsResponse finalResponse1 = builtResponse1;
        assertTrue(finalResponse1.getRecords().stream().anyMatch(r ->
                r == finalResponse1.getPointerRecords().get(0)));

        builder = new MdnsResponse.Builder(builtResponse1);
        assertFalse(
                builder.addInet6AddressRecord(receiptTimeChangedResponse.getInet6AddressRecord()));
        MdnsResponse builtResponse2 = builder.build();
        assertEquals(1, builtResponse2.getInet6AddressRecords().size());
        assertEquals(1, builtResponse2.getInet6AddressRecord().getReceiptTime());
        final MdnsResponse finalResponse2 = builtResponse2;
        assertTrue(finalResponse2.getRecords().stream().anyMatch(r ->
                r == finalResponse2.getInet6AddressRecord()));

        builder = new MdnsResponse.Builder(builtResponse2);
        assertFalse(
                builder.addInet4AddressRecord(receiptTimeChangedResponse.getInet4AddressRecord()));
        MdnsResponse builtResponse3 = builder.build();
        assertEquals(1, builtResponse3.getInet4AddressRecords().size());
        assertEquals(1, builtResponse3.getInet4AddressRecord().getReceiptTime());
        final MdnsResponse finalResponse3 = builtResponse3;
        assertTrue(finalResponse3.getRecords().stream().anyMatch(r ->
                r == finalResponse3.getInet4AddressRecord()));

        builder = new MdnsResponse.Builder(builtResponse3);
        assertFalse(builder.setServiceRecord(receiptTimeChangedResponse.getServiceRecord()));
        MdnsResponse builtResponse4 = builder.build();
        assertEquals(1, builtResponse4.getServiceRecord().getReceiptTime());
        final MdnsResponse finalResponse4 = builtResponse4;
        assertTrue(finalResponse4.getRecords().stream().anyMatch(r ->
                r == finalResponse4.getServiceRecord()));

        builder = new MdnsResponse.Builder(builtResponse4);
        assertFalse(builder.setTextRecord(receiptTimeChangedResponse.getTextRecord()));
        MdnsResponse builtResponse5 = builder.build();
        assertEquals(1, builtResponse5.getTextRecord().getReceiptTime());
        final MdnsResponse finalResponse5 = builtResponse5;
        assertTrue(finalResponse5.getRecords().stream().anyMatch(r ->
                r == finalResponse5.getTextRecord()));

        // All records were replaced, not added
        assertEquals(
                receiptTimeChangedResponse.getRecords().size(),
                builtResponse5.getRecords().size());
    }

    @Test
    public void dropUnmatchedAddressRecords_caseInsensitive() {

        final String[] hostname = new String[] { "MyHostname" };
        final String[] upperCaseHostName = new String[] { "MYHOSTNAME" };
        final String[] serviceName = new String[] { "MyService", "_type", "_tcp", "local" };
        final String[] serviceType = new String[] { "_type", "_tcp", "local" };
        final MdnsResponse.Builder builder = new MdnsResponse.Builder(
                /* now= */ 0, serviceName, INTERFACE_INDEX, mNetwork);
        builder.addPointerRecord(new MdnsPointerRecord(serviceType, 0L /* receiptTimeMillis */,
                false /* cacheFlush */, TEST_TTL_MS, serviceName));
        builder.setServiceRecord(new MdnsServiceRecord(serviceName, 0L /* receiptTimeMillis */,
                true /* cacheFlush */, TEST_TTL_MS, 0 /* servicePriority */,
                0 /* serviceWeight */, 0 /* servicePort */, hostname));
        builder.setTextRecord(new MdnsTextRecord(serviceName, 0L /* receiptTimeMillis */,
                true /* cacheFlush */, TEST_TTL_MS, emptyList() /* entries */));
        builder.addInet4AddressRecord(new MdnsInetAddressRecord(
                upperCaseHostName , 0L /* receiptTimeMillis */, true /* cacheFlush */,
                TEST_TTL_MS, parseNumericAddress("192.0.2.123")));
        builder.addInet6AddressRecord(new MdnsInetAddressRecord(
                upperCaseHostName, 0L /* receiptTimeMillis */, true /* cacheFlush */,
                TEST_TTL_MS, parseNumericAddress("2001:db8::123")));

        assertFalse(builder.dropUnmatchedAddressRecords());
    }
}