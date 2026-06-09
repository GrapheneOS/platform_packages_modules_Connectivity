/*
 * Copyright (C) 2018, The Android Open Source Project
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

package com.android.server.connectivity;

import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_DEFAULT_MODE;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OFF;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_SPECIFIER;
import static android.net.NetworkCapabilities.MAX_TRANSPORT;
import static android.net.NetworkCapabilities.MIN_TRANSPORT;
import static android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED;
import static android.net.NetworkCapabilities.TRANSPORT_VPN;
import static android.net.NetworkCapabilities.TRANSPORT_WIFI;
import static android.net.resolv.aidl.IDnsResolverUnsolicitedEventListener.VALIDATION_RESULT_FAILURE;
import static android.net.resolv.aidl.IDnsResolverUnsolicitedEventListener.VALIDATION_RESULT_SUCCESS;

import static com.android.testutils.MiscAsserts.assertFieldCountEquals;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.annotation.Nullable;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivitySettingsManager;
import android.net.IDnsResolver;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ResolverOptionsParcel;
import android.net.ResolverParamsParcel;
import android.net.RouteInfo;
import android.net.resolv.aidl.DohParamsParcel;
import android.net.resolv.unstable.IDnsResolverUnstable;
import android.net.resolv.unstable.IDnsResolverUnstableCallback;
import android.net.shared.PrivateDnsConfig;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.test.mock.MockContentResolver;
import android.util.SparseArray;

import androidx.test.filters.SmallTest;

import com.android.internal.util.MessageUtils;
import com.android.internal.util.test.FakeSettingsProvider;
import com.android.testutils.DevSdkIgnoreRule;
import com.android.testutils.DevSdkIgnoreRunner;

import libcore.net.InetAddressUtils;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.net.InetAddress;
import java.util.Arrays;

/**
 * Tests for {@link DnsManager}.
 *
 * Build, install and run with:
 *  runtest frameworks-net -c com.android.server.connectivity.DnsManagerTest
 */
@RunWith(DevSdkIgnoreRunner.class)
@SmallTest
@DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.R)
public class DnsManagerTest {
    static final String TEST_IFACENAME = "test_wlan0";
    static final int TEST_NETID = 100;
    static final int TEST_NETID_ALTERNATE = 101;
    static final int TEST_NETID_UNTRACKED = 102;
    static final int TEST_DEFAULT_SAMPLE_VALIDITY_SECONDS = 1800;
    static final int TEST_DEFAULT_SUCCESS_THRESHOLD_PERCENT = 25;
    static final int TEST_DEFAULT_MIN_SAMPLES = 8;
    static final int TEST_DEFAULT_MAX_SAMPLES = 64;
    static final int[] TEST_TRANSPORT_TYPES = {TRANSPORT_WIFI, TRANSPORT_VPN};
    static final int DNS_RESOLVER_BASE_TIMEOUT_MSEC = 3000;
    private static final int DNS_RESOLVER_RETRY_COUNT = 2;

    DnsManager mDnsManager;
    MockContentResolver mContentResolver;

    @Mock Context mCtx;
    @Mock IDnsResolver mMockDnsResolver;
    @Mock IDnsResolverUnstable mMockDnsResolverUnstable;
    @Mock DnsManager.Dependencies mDnsManagerDependencies;
    IDnsResolverUnstableCallback mDnsResolverUnstableCallback;

    private void assertResolverOptionsEquals(
            @Nullable ResolverOptionsParcel actual,
            @Nullable ResolverOptionsParcel expected) {
        if (actual == null) {
            assertNull(expected);
            return;
        } else {
            assertNotNull(expected);
        }
        assertEquals(actual.hosts, expected.hosts);
        assertEquals(actual.tcMode, expected.tcMode);
        assertEquals(actual.enforceDnsUid, expected.enforceDnsUid);
        assertFieldCountEquals(3, ResolverOptionsParcel.class);
    }

    @Before
    public void setUp() throws Exception {
        MockitoAnnotations.initMocks(this);
        mContentResolver = new MockContentResolver();
        mContentResolver.addProvider(Settings.AUTHORITY,
                new FakeSettingsProvider());
        when(mCtx.getContentResolver()).thenReturn(mContentResolver);
        when(mDnsManagerDependencies.shouldSetBaseTimeout()).thenReturn(true);

        IBinder resUnstableIBinder = mock(IBinder.class);
        doReturn(resUnstableIBinder).when(mMockDnsResolver).getUnstableInterface();
        doReturn(mMockDnsResolverUnstable)
                .when(resUnstableIBinder).queryLocalInterface(anyString());

        mDnsManager = new DnsManager(mCtx, mMockDnsResolver, mDnsManagerDependencies);

        verify(mMockDnsResolver).getUnstableInterface();
        ArgumentCaptor<IDnsResolverUnstableCallback> dnsResolverUnstableCallback =
                ArgumentCaptor.forClass(IDnsResolverUnstableCallback.class);
        verify(mMockDnsResolverUnstable).setDnsResolverUnstableCallback(
                dnsResolverUnstableCallback.capture());
        mDnsResolverUnstableCallback = dnsResolverUnstableCallback.getValue();

        // Clear the private DNS settings
        Settings.Global.putString(mContentResolver, PRIVATE_DNS_DEFAULT_MODE, "");
        Settings.Global.putString(mContentResolver, PRIVATE_DNS_MODE, "");
        Settings.Global.putString(mContentResolver, PRIVATE_DNS_SPECIFIER, "");
    }

    @Test
    public void testTrackedValidationUpdates() throws Exception {
        LinkProperties lp = new LinkProperties();
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID), lp,
                mDnsManager.getPrivateDnsConfig());
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID_ALTERNATE), lp,
                mDnsManager.getPrivateDnsConfig());
        lp.setInterfaceName(TEST_IFACENAME);
        lp.addDnsServer(InetAddress.getByName("3.3.3.3"));
        lp.addDnsServer(InetAddress.getByName("4.4.4.4"));

        // Send a validation event that is tracked on the alternate netId
        final NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(TEST_TRANSPORT_TYPES);
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();
        mDnsManager.onCapabilitiesChanged(TEST_NETID_ALTERNATE, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID_ALTERNATE, lp);
        mDnsManager.flushVmDnsCache();
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID_ALTERNATE,
                        InetAddress.parseNumericAddress("4.4.4.4"), "",
                        VALIDATION_RESULT_SUCCESS));
        LinkProperties fixedLp = new LinkProperties(lp);
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, fixedLp);
        assertFalse(fixedLp.isPrivateDnsActive());
        assertNull(fixedLp.getPrivateDnsServerName());
        fixedLp = new LinkProperties(lp);
        mDnsManager.updatePrivateDnsStatus(TEST_NETID_ALTERNATE, fixedLp);
        assertTrue(fixedLp.isPrivateDnsActive());
        assertNull(fixedLp.getPrivateDnsServerName());
        assertEquals(Arrays.asList(InetAddress.getByName("4.4.4.4")),
                fixedLp.getValidatedPrivateDnsServers());

        // Set up addresses for strict mode and switch to it.
        lp.addLinkAddress(new LinkAddress("192.0.2.4/24"));
        lp.addRoute(new RouteInfo((IpPrefix) null, InetAddress.getByName("192.0.2.4"),
                TEST_IFACENAME));
        lp.addLinkAddress(new LinkAddress("2001:db8:1::1/64"));
        lp.addRoute(new RouteInfo((IpPrefix) null, InetAddress.getByName("2001:db8:1::1"),
                TEST_IFACENAME));

        ConnectivitySettingsManager.setPrivateDnsMode(mCtx, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME);
        ConnectivitySettingsManager.setPrivateDnsHostname(mCtx, "strictmode.com");
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID), lp,
                new PrivateDnsConfig("strictmode.com", new InetAddress[] {
                    InetAddress.parseNumericAddress("6.6.6.6"),
                    InetAddress.parseNumericAddress("2001:db8:66:66::1")
                    }));
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();
        fixedLp = new LinkProperties(lp);
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, fixedLp);
        assertTrue(fixedLp.isPrivateDnsActive());
        assertEquals("strictmode.com", fixedLp.getPrivateDnsServerName());
        // No validation events yet.
        assertEquals(Arrays.asList(new InetAddress[0]), fixedLp.getValidatedPrivateDnsServers());
        // Validate one.
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("6.6.6.6"), "strictmode.com",
                        VALIDATION_RESULT_SUCCESS));
        fixedLp = new LinkProperties(lp);
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, fixedLp);
        assertEquals(Arrays.asList(InetAddress.parseNumericAddress("6.6.6.6")),
                fixedLp.getValidatedPrivateDnsServers());
        // Validate the 2nd one.
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("2001:db8:66:66::1"), "strictmode.com",
                        VALIDATION_RESULT_SUCCESS));
        fixedLp = new LinkProperties(lp);
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, fixedLp);
        assertEquals(Arrays.asList(
                        InetAddress.parseNumericAddress("2001:db8:66:66::1"),
                        InetAddress.parseNumericAddress("6.6.6.6")),
                fixedLp.getValidatedPrivateDnsServers());
    }

    @Test
    public void testIgnoreUntrackedValidationUpdates() throws Exception {
        // The PrivateDnsConfig map is empty, so no validation events will
        // be tracked.
        LinkProperties lp = new LinkProperties();
        lp.addDnsServer(InetAddress.getByName("3.3.3.3"));
        final NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(TEST_TRANSPORT_TYPES);
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("3.3.3.3"), "",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Validation event has untracked netId
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID), lp,
                mDnsManager.getPrivateDnsConfig());
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID_UNTRACKED,
                        InetAddress.parseNumericAddress("3.3.3.3"), "",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Validation event has untracked ipAddress
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("4.4.4.4"), "",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Validation event has untracked hostname
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("3.3.3.3"), "hostname",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Validation event failed
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("3.3.3.3"), "",
                        VALIDATION_RESULT_FAILURE));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Network removed
        mDnsManager.removeNetwork(new Network(TEST_NETID));
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("3.3.3.3"), "", VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());

        // Turn private DNS mode off
        ConnectivitySettingsManager.setPrivateDnsMode(mCtx, PRIVATE_DNS_MODE_OFF);
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID), lp,
                mDnsManager.getPrivateDnsConfig());
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID,
                        InetAddress.parseNumericAddress("3.3.3.3"), "",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        assertFalse(lp.isPrivateDnsActive());
        assertNull(lp.getPrivateDnsServerName());
    }

    @Test
    public void testOverrideDefaultMode() throws Exception {
        // Hard-coded default is opportunistic mode.
        final PrivateDnsConfig cfgAuto = DnsManager.getPrivateDnsConfig(mCtx);
        assertEquals(PRIVATE_DNS_MODE_OPPORTUNISTIC, cfgAuto.mode);
        assertEquals("", cfgAuto.hostname);
        assertEquals(new InetAddress[0], cfgAuto.ips);

        // Pretend a gservices push sets the default to "off".
        ConnectivitySettingsManager.setPrivateDnsDefaultMode(mCtx, PRIVATE_DNS_MODE_OFF);
        final PrivateDnsConfig cfgOff = DnsManager.getPrivateDnsConfig(mCtx);
        assertEquals(PRIVATE_DNS_MODE_OFF, cfgOff.mode);
        assertEquals("", cfgOff.hostname);
        assertEquals(new InetAddress[0], cfgOff.ips);

        // Strict mode still works.
        ConnectivitySettingsManager.setPrivateDnsMode(mCtx, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME);
        ConnectivitySettingsManager.setPrivateDnsHostname(mCtx, "strictmode.com");
        final PrivateDnsConfig cfgStrict = DnsManager.getPrivateDnsConfig(mCtx);
        assertEquals(PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, cfgStrict.mode);
        assertEquals("strictmode.com", cfgStrict.hostname);
        assertEquals(new InetAddress[0], cfgStrict.ips);
    }

    private void doTestSendDnsConfiguration(
            PrivateDnsConfig cfg, DohParamsParcel expectedDohParams, boolean shouldSetBaseTimeout)
            throws Exception {
        reset(mMockDnsResolver);
        final LinkProperties lp = new LinkProperties();
        mDnsManager.onPrivateDnsConfigChanged(new Network(TEST_NETID), lp, cfg);
        lp.setInterfaceName(TEST_IFACENAME);
        lp.addDnsServer(InetAddress.getByName("3.3.3.3"));
        lp.addDnsServer(InetAddress.getByName("4.4.4.4"));
        final NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(TEST_TRANSPORT_TYPES);
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.flushVmDnsCache();

        final ResolverParamsParcel expectedParams = new ResolverParamsParcel();
        expectedParams.netId = TEST_NETID;
        expectedParams.sampleValiditySeconds = TEST_DEFAULT_SAMPLE_VALIDITY_SECONDS;
        expectedParams.successThreshold = TEST_DEFAULT_SUCCESS_THRESHOLD_PERCENT;
        expectedParams.minSamples = TEST_DEFAULT_MIN_SAMPLES;
        expectedParams.maxSamples = TEST_DEFAULT_MAX_SAMPLES;
        expectedParams.servers = new String[]{"3.3.3.3", "4.4.4.4"};
        expectedParams.domains = new String[]{};
        expectedParams.tlsName = "";
        expectedParams.tlsServers = new String[]{"3.3.3.3", "4.4.4.4"};
        expectedParams.transportTypes = TEST_TRANSPORT_TYPES;
        expectedParams.resolverOptions = null;
        expectedParams.meteredNetwork = true;
        expectedParams.dohParams = expectedDohParams;
        expectedParams.interfaceNames = new String[]{TEST_IFACENAME};
        if (shouldSetBaseTimeout) {
            expectedParams.baseTimeoutMsec = DNS_RESOLVER_BASE_TIMEOUT_MSEC;
            expectedParams.retryCount = DNS_RESOLVER_RETRY_COUNT;
        } else {
            expectedParams.baseTimeoutMsec = 0;
            expectedParams.retryCount = 0;
        }
        verify(mMockDnsResolver, times(1)).setResolverConfiguration(eq(expectedParams));
    }

    @Test
    public void testSendDnsConfiguration_ddrDisabled() throws Exception {
        final PrivateDnsConfig cfg = new PrivateDnsConfig(
                PRIVATE_DNS_MODE_OPPORTUNISTIC /* mode */,
                null /* hostname */,
                null /* ips */,
                false /* ddrEnabled */,
                null /* dohName */,
                null /* dohIps */,
                null /* dohPath */,
                -1 /* dohPort */);
        doTestSendDnsConfiguration(
                cfg, null /* expectedDohParams */, true /* shouldSetBaseTimeout */);
    }

    @Test
    public void testSendDnsConfiguration_ddrEnabledEmpty() throws Exception {
        final PrivateDnsConfig cfg = new PrivateDnsConfig(
                PRIVATE_DNS_MODE_OPPORTUNISTIC /* mode */,
                null /* hostname */,
                null /* ips */,
                true /* ddrEnabled */,
                null /* dohName */,
                null /* dohIps */,
                null /* dohPath */,
                -1 /* dohPort */);

        final DohParamsParcel params = new DohParamsParcel.Builder().build();
        doTestSendDnsConfiguration(cfg, params, true /* shouldSetBaseTimeout */);
    }

    @Test
    public void testSendDnsConfiguration_ddrEnabled() throws Exception {
        final PrivateDnsConfig cfg = new PrivateDnsConfig(
                PRIVATE_DNS_MODE_OPPORTUNISTIC /* mode */,
                null /* hostname */,
                null /* ips */,
                true /* ddrEnabled */,
                "doh.com" /* dohName */,
                null /* dohIps */,
                "/some-path{?dns}" /* dohPath */,
                5353 /* dohPort */);

        final DohParamsParcel params = new DohParamsParcel.Builder()
                .setName("doh.com")
                .setDohpath("/some-path{?dns}")
                .setPort(5353)
                .build();

        doTestSendDnsConfiguration(cfg, params, true /* shouldSetBaseTimeout */);
    }

    @Test
    public void testSendDnsConfiguration_baseTimeoutDisabled() throws Exception {
        when(mDnsManagerDependencies.shouldSetBaseTimeout()).thenReturn(false);
        final PrivateDnsConfig cfg = new PrivateDnsConfig(
                PRIVATE_DNS_MODE_OPPORTUNISTIC /* mode */,
                null /* hostname */,
                null /* ips */,
                true /* ddrEnabled */,
                "doh.com" /* dohName */,
                null /* dohIps */,
                "/some-path{?dns}" /* dohPath */,
                5353 /* dohPort */);

        final DohParamsParcel params = new DohParamsParcel.Builder()
                .setName("doh.com")
                .setDohpath("/some-path{?dns}")
                .setPort(5353)
                .build();

        doTestSendDnsConfiguration(cfg, params, false /* shouldSetBaseTimeout */);
    }

    @Test
    public void testTransportTypesEqual() throws Exception {
        SparseArray<String> ncTransTypes = MessageUtils.findMessageNames(
                new Class[] { NetworkCapabilities.class }, new String[]{ "TRANSPORT_" });
        SparseArray<String> dnsTransTypes = MessageUtils.findMessageNames(
                new Class[] { IDnsResolver.class }, new String[]{ "TRANSPORT_" });
        assertEquals(0, MIN_TRANSPORT);
        assertEquals(MAX_TRANSPORT + 1, ncTransTypes.size());
        // TRANSPORT_UNKNOWN in IDnsResolver is defined to -1 and only for resolver.
        assertEquals("TRANSPORT_UNKNOWN", dnsTransTypes.get(-1));
        assertEquals(ncTransTypes.size(), dnsTransTypes.size() - 1);
        for (int i = MIN_TRANSPORT; i < MAX_TRANSPORT; i++) {
            String name = ncTransTypes.get(i, null);
            assertNotNull("Could not find NetworkCapabilies.TRANSPORT_* constant equal to "
                    + i, name);
            assertEquals(name, dnsTransTypes.get(i));
        }
    }

    @Test
    public void testGetPrivateDnsConfigForNetwork() throws Exception {
        final Network network = new Network(TEST_NETID);
        final InetAddress dnsAddr = InetAddressUtils.parseNumericAddress("3.3.3.3");
        final InetAddress[] tlsAddrs = new InetAddress[]{
            InetAddressUtils.parseNumericAddress("6.6.6.6"),
            InetAddressUtils.parseNumericAddress("2001:db8:66:66::1")
        };
        final String tlsName = "strictmode.com";
        LinkProperties lp = new LinkProperties();
        lp.addDnsServer(dnsAddr);

        // The PrivateDnsConfig map is empty, so the default PRIVATE_DNS_OFF is returned.
        PrivateDnsConfig privateDnsCfg = mDnsManager.getPrivateDnsConfig(network);
        assertEquals(PRIVATE_DNS_MODE_OFF, privateDnsCfg.mode);
        assertEquals("", privateDnsCfg.hostname);
        assertEquals(new InetAddress[0], privateDnsCfg.ips);

        // An entry with default PrivateDnsConfig is added to the PrivateDnsConfig map.
        mDnsManager.onPrivateDnsConfigChanged(
                network, lp, mDnsManager.getPrivateDnsConfig());
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        mDnsManager.onPrivateDnsValidationUpdated(
                new DnsManager.PrivateDnsValidationUpdate(TEST_NETID, dnsAddr, "",
                        VALIDATION_RESULT_SUCCESS));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        privateDnsCfg = mDnsManager.getPrivateDnsConfig(network);
        assertEquals(PRIVATE_DNS_MODE_OPPORTUNISTIC, privateDnsCfg.mode);
        assertEquals("", privateDnsCfg.hostname);
        assertEquals(new InetAddress[0], privateDnsCfg.ips);

        // The original entry is overwritten by a new PrivateDnsConfig.
        mDnsManager.onPrivateDnsConfigChanged(network, lp, new PrivateDnsConfig(tlsName, tlsAddrs));
        mDnsManager.updatePrivateDnsStatus(TEST_NETID, lp);
        privateDnsCfg = mDnsManager.getPrivateDnsConfig(network);
        assertEquals(PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, privateDnsCfg.mode);
        assertEquals(tlsName, privateDnsCfg.hostname);
        assertEquals(tlsAddrs, privateDnsCfg.ips);

        // The network is removed, so the PrivateDnsConfig map becomes empty again.
        mDnsManager.removeNetwork(network);
        privateDnsCfg = mDnsManager.getPrivateDnsConfig(network);
        assertEquals(PRIVATE_DNS_MODE_OFF, privateDnsCfg.mode);
        assertEquals("", privateDnsCfg.hostname);
        assertEquals(new InetAddress[0], privateDnsCfg.ips);
    }

    @Test
    public void testUpdateDeduplication() throws Exception {
        final Network network = new Network(TEST_NETID);
        final LinkProperties lp = new LinkProperties();
        lp.setInterfaceName(TEST_IFACENAME);
        lp.addDnsServer(InetAddress.getByName("2001:db8::123"));
        final NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(new int[] { TRANSPORT_WIFI });
        final InOrder inOrder = inOrder(mMockDnsResolver);

        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        inOrder.verify(mMockDnsResolver).setResolverConfiguration(any());

        mDnsManager.onPrivateDnsConfigChanged(network, lp, mDnsManager.getPrivateDnsConfig());
        inOrder.verify(mMockDnsResolver).setResolverConfiguration(any());

        // Redundant LP update
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp);
        inOrder.verify(mMockDnsResolver, never()).setResolverConfiguration(any());

        // LP update with different DNS servers
        final LinkProperties lp2 = new LinkProperties(lp);
        lp2.addDnsServer(InetAddress.getByName("4.4.4.4"));
        mDnsManager.onLinkPropertiesChanged(TEST_NETID, lp2);
        inOrder.verify(mMockDnsResolver).setResolverConfiguration(any());

        // Redundant NC update
        mDnsManager.onCapabilitiesChanged(TEST_NETID, nc);
        inOrder.verify(mMockDnsResolver, never()).setResolverConfiguration(any());

        // NC update with different meteredness
        final NetworkCapabilities meteredNc = new NetworkCapabilities(nc);
        meteredNc.setCapability(NET_CAPABILITY_NOT_METERED, true);
        mDnsManager.onCapabilitiesChanged(TEST_NETID, meteredNc);
        inOrder.verify(mMockDnsResolver).setResolverConfiguration(any());

        // NC update with different transport types
        final NetworkCapabilities vpnNc = new NetworkCapabilities(nc);
        vpnNc.setTransportTypes(new int[] { TRANSPORT_VPN });
        mDnsManager.onCapabilitiesChanged(TEST_NETID, vpnNc);
        inOrder.verify(mMockDnsResolver).setResolverConfiguration(any());
    }

    @Test
    public void testDnsResolverUnstableCallback() throws Exception {
        mDnsResolverUnstableCallback.checkPermission("mypermission", 123, 456);
        verify(mCtx).checkPermission("mypermission", 123, 456);

        when(mCtx.checkPermission(eq("grantedpermission"), anyInt(), anyInt()))
                .thenReturn(PackageManager.PERMISSION_GRANTED);
        when(mCtx.checkPermission(eq("deniedpermission"), anyInt(), anyInt()))
                .thenReturn(PackageManager.PERMISSION_DENIED);

        assertTrue(mDnsResolverUnstableCallback.checkPermission("grantedpermission", 10123, 29942));
        assertFalse(mDnsResolverUnstableCallback.checkPermission("deniedpermission", 10123, 29942));
    }
}
