/*
 * Copyright (C) 2020 The Android Open Source Project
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
package com.android.networkstack.tethering;

import static android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
import static android.net.NetworkCapabilities.TRANSPORT_VPN;
import static android.net.NetworkCapabilities.TRANSPORT_WIFI;
import static android.net.TetheringManager.CONNECTIVITY_SCOPE_GLOBAL;
import static android.net.TetheringManager.CONNECTIVITY_SCOPE_LOCAL;
import static android.net.TetheringManager.TETHERING_BLUETOOTH;
import static android.net.TetheringManager.TETHERING_ETHERNET;
import static android.net.TetheringManager.TETHERING_USB;
import static android.net.TetheringManager.TETHERING_WIFI;
import static android.net.TetheringManager.TETHERING_WIFI_P2P;
import static android.net.ip.IpServer.CMD_NOTIFY_PREFIX_CONFLICT;

import static com.android.net.module.util.PrivateAddressCoordinator.TETHER_FORCE_RANDOM_PREFIX_BASE_SELECTION;
import static com.android.networkstack.tethering.util.PrefixUtils.asIpPrefix;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ip.IpServer;
import android.os.Build;
import android.os.IBinder;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.modules.utils.build.SdkLevel;
import com.android.net.module.util.IIpv4PrefixRequest;
import com.android.net.module.util.PrivateAddressCoordinator;
import com.android.testutils.DevSdkIgnoreRule;
import com.android.testutils.DevSdkIgnoreRule.IgnoreAfter;
import com.android.testutils.DevSdkIgnoreRule.IgnoreUpTo;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

@RunWith(AndroidJUnit4.class)
@SmallTest
public final class PrivateAddressCoordinatorTest {
    private static final String TEST_IFNAME = "test0";

    @Rule
    public final DevSdkIgnoreRule mIgnoreRule = new DevSdkIgnoreRule();

    @Mock private IpServer mHotspotIpServer;
    @Mock private IpServer mLocalHotspotIpServer;
    @Mock private IpServer mUsbIpServer;
    @Mock private IpServer mEthernetIpServer;
    @Mock private IpServer mWifiP2pIpServer;
    @Mock private IpServer mBluetoothIpServer;
    @Mock private Context mContext;
    @Mock private ConnectivityManager mConnectivityMgr;
    @Mock private PrivateAddressCoordinator.Dependencies mDeps;

    private PrivateAddressCoordinator mPrivateAddressCoordinator;
    private final LinkAddress mLegacyBluetoothAddress = new LinkAddress("192.168.44.1/24");
    private final LinkAddress mLegacyWifiP2pAddress = new LinkAddress("192.168.49.1/24");
    private final Network mWifiNetwork = new Network(1);
    private final Network mMobileNetwork = new Network(2);
    private final Network mVpnNetwork = new Network(3);
    private final Network mMobileNetwork2 = new Network(4);
    private final Network mMobileNetwork3 = new Network(5);
    private final Network mMobileNetwork4 = new Network(6);
    private final Network mMobileNetwork5 = new Network(7);
    private final Network mMobileNetwork6 = new Network(8);
    private final Network[] mAllNetworks = {mMobileNetwork, mWifiNetwork, mVpnNetwork,
            mMobileNetwork2, mMobileNetwork3, mMobileNetwork4, mMobileNetwork5, mMobileNetwork6};

    private PrivateAddressCoordinator makePrivateAddressCoordinator() {
        return spy(new PrivateAddressCoordinator(mConnectivityMgr::getAllNetworks, mDeps));
    }

    private void setUpIpServer(IpServer ipServer, int interfaceType) throws Exception {
        when(ipServer.interfaceType()).thenReturn(interfaceType);
        final IIpv4PrefixRequest request = mock(IIpv4PrefixRequest.class);
        when(ipServer.getIpv4PrefixRequest()).thenReturn(request);
        when(request.asBinder()).thenReturn(mock(IBinder.class));
        doAnswer(
                        invocation -> {
                            ipServer.processMessage(CMD_NOTIFY_PREFIX_CONFLICT);
                            return null;
                        })
                .when(request)
                .onIpv4PrefixConflict(any());
    }

    private void setUpIpServers() throws Exception {
        setUpIpServer(mUsbIpServer, TETHERING_USB);
        setUpIpServer(mEthernetIpServer, TETHERING_ETHERNET);
        setUpIpServer(mHotspotIpServer, TETHERING_WIFI);
        setUpIpServer(mLocalHotspotIpServer, TETHERING_WIFI);
        setUpIpServer(mWifiP2pIpServer, TETHERING_WIFI_P2P);
        setUpIpServer(mBluetoothIpServer, TETHERING_BLUETOOTH);
    }

    @Before
    public void setUp() throws Exception {
        MockitoAnnotations.initMocks(this);

        when(mContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(mConnectivityMgr);
        when(mContext.getSystemService(ConnectivityManager.class)).thenReturn(mConnectivityMgr);
        when(mConnectivityMgr.getAllNetworks()).thenReturn(mAllNetworks);
        setUpIpServers();
        mPrivateAddressCoordinator = makePrivateAddressCoordinator();
    }

    private LinkAddress requestStickyDownstreamAddress(final IpServer ipServer, int scope)
            throws Exception {
        final LinkAddress address =
                mPrivateAddressCoordinator.requestStickyDownstreamAddress(
                        ipServer.interfaceType(), scope, ipServer.getIpv4PrefixRequest());
        when(ipServer.getAddress()).thenReturn(address);
        return address;
    }

    private LinkAddress requestDownstreamAddress(final IpServer ipServer) throws Exception {
        final LinkAddress address =
                mPrivateAddressCoordinator.requestDownstreamAddress(
                        ipServer.getIpv4PrefixRequest());
        when(ipServer.getAddress()).thenReturn(address);
        return address;
    }

    private void releaseDownstream(final IpServer ipServer) {
        mPrivateAddressCoordinator.releaseDownstream(ipServer.getIpv4PrefixRequest());
    }

    private void updateUpstreamPrefix(UpstreamNetworkState ns) {
        mPrivateAddressCoordinator.updateUpstreamPrefix(
                ns.linkProperties, ns.networkCapabilities, ns.network);
    }

    @Test
    public void testRequestDownstreamAddressWithoutUsingLastAddress() throws Exception {
        final IpPrefix bluetoothPrefix = asIpPrefix(mLegacyBluetoothAddress);
        final LinkAddress address = requestDownstreamAddress(mHotspotIpServer);
        final IpPrefix hotspotPrefix = asIpPrefix(address);
        assertNotBluetoothPrefixPreT(hotspotPrefix, bluetoothPrefix);

        final LinkAddress newAddress = requestDownstreamAddress(mHotspotIpServer);
        final IpPrefix newHotspotPrefix = asIpPrefix(newAddress);
        assertNotEquals(hotspotPrefix, newHotspotPrefix);
        assertNotBluetoothPrefixPreT(newHotspotPrefix, bluetoothPrefix);

        final LinkAddress usbAddress = requestDownstreamAddress(mUsbIpServer);
        final IpPrefix usbPrefix = asIpPrefix(usbAddress);
        assertNotBluetoothPrefixPreT(usbPrefix, bluetoothPrefix);
        assertNotEquals(usbPrefix, newHotspotPrefix);

        releaseDownstream(mHotspotIpServer);
        releaseDownstream(mUsbIpServer);
    }

    @Test
    public void testReservedPrefix() throws Exception {
        // - Test bluetooth prefix is reserved.
        when(mPrivateAddressCoordinator.getRandomInt()).thenReturn(
                getSubAddress(mLegacyBluetoothAddress.getAddress().getAddress()));
        final LinkAddress hotspotAddress = requestStickyDownstreamAddress(mHotspotIpServer,
                CONNECTIVITY_SCOPE_GLOBAL);
        final IpPrefix hotspotPrefix = asIpPrefix(hotspotAddress);
        assertNotBluetoothPrefixPreT(hotspotPrefix, asIpPrefix(mLegacyBluetoothAddress));
        releaseDownstream(mHotspotIpServer);

        // - Test previous enabled hotspot prefix(cached prefix) is reserved.
        when(mPrivateAddressCoordinator.getRandomInt()).thenReturn(
                getSubAddress(hotspotAddress.getAddress().getAddress()));
        final LinkAddress usbAddress = requestDownstreamAddress(mUsbIpServer);
        final IpPrefix usbPrefix = asIpPrefix(usbAddress);
        assertNotBluetoothPrefixPreT(usbPrefix, asIpPrefix(mLegacyBluetoothAddress));
        assertNotEquals(hotspotPrefix, usbPrefix);
        releaseDownstream(mUsbIpServer);

        // - Test wifi p2p prefix is reserved.
        when(mPrivateAddressCoordinator.getRandomInt()).thenReturn(
                getSubAddress(mLegacyWifiP2pAddress.getAddress().getAddress()));
        final LinkAddress etherAddress = requestDownstreamAddress(mEthernetIpServer);
        final IpPrefix etherPrefix = asIpPrefix(etherAddress);
        assertNotEquals(asIpPrefix(mLegacyWifiP2pAddress), etherPrefix);
        assertNotBluetoothPrefixPreT(etherPrefix, asIpPrefix(mLegacyBluetoothAddress));
        assertNotEquals(hotspotPrefix, etherPrefix);
        releaseDownstream(mEthernetIpServer);
    }

    @Test
    public void testRequestLastDownstreamAddress() throws Exception {
        final LinkAddress hotspotAddress =
                requestStickyDownstreamAddress(mHotspotIpServer, CONNECTIVITY_SCOPE_GLOBAL);

        final LinkAddress usbAddress =
                requestStickyDownstreamAddress(mUsbIpServer, CONNECTIVITY_SCOPE_GLOBAL);

        releaseDownstream(mHotspotIpServer);
        releaseDownstream(mUsbIpServer);

        final LinkAddress newHotspotAddress =
                requestStickyDownstreamAddress(mHotspotIpServer, CONNECTIVITY_SCOPE_GLOBAL);
        assertEquals(hotspotAddress, newHotspotAddress);
        final LinkAddress newUsbAddress =
                requestStickyDownstreamAddress(mUsbIpServer, CONNECTIVITY_SCOPE_GLOBAL);
        assertEquals(usbAddress, newUsbAddress);

        final UpstreamNetworkState wifiUpstream = buildUpstreamNetworkState(mWifiNetwork,
                new LinkAddress("192.168.88.23/16"), null,
                makeNetworkCapabilities(TRANSPORT_WIFI));
        updateUpstreamPrefix(wifiUpstream);
        verify(mHotspotIpServer).processMessage(IpServer.CMD_NOTIFY_PREFIX_CONFLICT);
        verify(mUsbIpServer).processMessage(IpServer.CMD_NOTIFY_PREFIX_CONFLICT);
    }

    private UpstreamNetworkState buildUpstreamNetworkState(final Network network,
            final LinkAddress v4Addr, final LinkAddress v6Addr, final NetworkCapabilities cap) {
        final LinkProperties prop = new LinkProperties();
        prop.setInterfaceName(TEST_IFNAME);
        if (v4Addr != null) prop.addLinkAddress(v4Addr);

        if (v6Addr != null) prop.addLinkAddress(v6Addr);

        return new UpstreamNetworkState(prop, cap, network);
    }

    private NetworkCapabilities makeNetworkCapabilities(final int transportType) {
        final NetworkCapabilities cap = new NetworkCapabilities();
        cap.addTransportType(transportType);
        if (transportType == TRANSPORT_VPN) {
            cap.removeCapability(NET_CAPABILITY_NOT_VPN);
        }

        return cap;
    }

    @Test
    public void testChooseDownstreamAddress_noUpstreamConflicts() throws Exception {
        LinkAddress address = new LinkAddress("192.168.42.42/24");
        UpstreamNetworkState ns = buildUpstreamNetworkState(mMobileNetwork, address, null, null);
        updateUpstreamPrefix(ns);
        // try to look for a /24 in upstream that does not conflict with upstream -> impossible.
        assertNull(mPrivateAddressCoordinator.chooseDownstreamAddress(asIpPrefix(address)));

        IpPrefix prefix = new IpPrefix("192.168.0.0/16");
        LinkAddress chosenAddress = mPrivateAddressCoordinator.chooseDownstreamAddress(prefix);
        assertNotNull(chosenAddress);
        assertTrue(prefix.containsPrefix(asIpPrefix(chosenAddress)));
    }

    @Test
    public void testChooseDownstreamAddress_excludesWellKnownPrefixes() throws Exception {
        IpPrefix prefix = new IpPrefix("192.168.0.0/24");
        assertNull(mPrivateAddressCoordinator.chooseDownstreamAddress(prefix));
        prefix = new IpPrefix("192.168.100.0/24");
        assertNull(mPrivateAddressCoordinator.chooseDownstreamAddress(prefix));
        prefix = new IpPrefix("10.3.0.0/16");
        assertNull(mPrivateAddressCoordinator.chooseDownstreamAddress(prefix));
    }

    private void verifyNotifyConflictAndRelease(final IpServer ipServer) throws Exception {
        verify(ipServer).processMessage(CMD_NOTIFY_PREFIX_CONFLICT);
        releaseDownstream(ipServer);
        final int interfaceType = ipServer.interfaceType();
        reset(ipServer);
        setUpIpServer(ipServer, interfaceType);
    }

    private int getSubAddress(final byte... ipv4Address) {
        assertEquals(4, ipv4Address.length);

        int subnet = Byte.toUnsignedInt(ipv4Address[2]);
        return (subnet << 8) + ipv4Address[3];
    }

    @Test
    public void testEnableSapAndLohsConcurrently() throws Exception {
        final LinkAddress hotspotAddress =
                requestStickyDownstreamAddress(mHotspotIpServer, CONNECTIVITY_SCOPE_GLOBAL);
        assertNotNull(hotspotAddress);

        final LinkAddress localHotspotAddress =
                requestStickyDownstreamAddress(mLocalHotspotIpServer, CONNECTIVITY_SCOPE_LOCAL);
        assertNotNull(localHotspotAddress);

        final IpPrefix hotspotPrefix = asIpPrefix(hotspotAddress);
        final IpPrefix localHotspotPrefix = asIpPrefix(localHotspotAddress);
        assertFalse(hotspotPrefix.containsPrefix(localHotspotPrefix));
        assertFalse(localHotspotPrefix.containsPrefix(hotspotPrefix));
    }

    @Test
    public void testStartedPrefixRange() throws Exception {
        when(mDeps.isFeatureNotChickenedOut(TETHER_FORCE_RANDOM_PREFIX_BASE_SELECTION))
                .thenReturn(true);

        startedPrefixBaseTest("192.168.0.0/16", 0);

        startedPrefixBaseTest("192.168.0.0/16", 1);

        startedPrefixBaseTest("192.168.0.0/16", 0xffff);

        startedPrefixBaseTest("172.16.0.0/12", 0x10000);

        startedPrefixBaseTest("172.16.0.0/12", 0x11111);

        startedPrefixBaseTest("172.16.0.0/12", 0xfffff);

        startedPrefixBaseTest("10.0.0.0/8", 0x100000);

        startedPrefixBaseTest("10.0.0.0/8", 0x1fffff);

        startedPrefixBaseTest("10.0.0.0/8", 0xffffff);

        startedPrefixBaseTest("192.168.0.0/16", 0x1000000);
    }

    private void startedPrefixBaseTest(final String expected, final int randomIntForPrefixBase)
            throws Exception {
        mPrivateAddressCoordinator = makePrivateAddressCoordinator();
        when(mPrivateAddressCoordinator.getRandomInt()).thenReturn(randomIntForPrefixBase);
        final LinkAddress address = requestDownstreamAddress(mHotspotIpServer);
        final IpPrefix prefixBase = new IpPrefix(expected);
        assertTrue(address + " is not part of " + prefixBase,
                prefixBase.containsPrefix(asIpPrefix(address)));

    }

    @Test
    @IgnoreAfter(Build.VERSION_CODES.S_V2)
    public void testBluetoothPrefix_legacy() throws Exception {
        mPrivateAddressCoordinator = makePrivateAddressCoordinator();
        final LinkAddress bluetoothAddress = requestStickyDownstreamAddress(mBluetoothIpServer,
                CONNECTIVITY_SCOPE_GLOBAL);
        assertEquals(mLegacyBluetoothAddress, bluetoothAddress);
    }

    @Test
    @IgnoreUpTo(Build.VERSION_CODES.S_V2)
    public void testBluetoothPrefix_randomized() throws Exception {
        mPrivateAddressCoordinator = makePrivateAddressCoordinator();
        final LinkAddress bluetoothAddress = requestStickyDownstreamAddress(mBluetoothIpServer,
                CONNECTIVITY_SCOPE_GLOBAL);
        assertNotEquals(mLegacyBluetoothAddress, bluetoothAddress);
    }

    private void assertNotBluetoothPrefixPreT(IpPrefix prefix, IpPrefix bluetoothPrefix) {
        if (!SdkLevel.isAtLeastT()) {
            assertNotEquals(prefix, bluetoothPrefix);
        }
    }
}
