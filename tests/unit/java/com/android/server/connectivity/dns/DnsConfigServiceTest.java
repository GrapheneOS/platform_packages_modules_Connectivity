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

import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OFF;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_OPPORTUNISTIC;
import static android.net.ConnectivitySettingsManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.net.ConnectivitySettingsManager;
import android.net.IDnsResolver;

import com.android.testutils.HandlerUtils;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.resolv.unstable.ConfigPriority;
import android.net.resolv.unstable.IDnsResolverUnstable;
import android.net.resolv.unstable.QueryParamsAssignmentParcel;
import android.net.resolv.unstable.QueryParamsParcel;
import android.net.resolv.unstable.ResolverParamsParcel;
import android.net.shared.PrivateDnsConfig;
import android.os.HandlerThread;
import android.os.IBinder;
import android.provider.Settings;
import android.testing.AndroidTestingRunner;
import android.test.mock.MockContentResolver;

import androidx.test.filters.SmallTest;

import com.android.internal.util.test.FakeSettingsProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockitoAnnotations;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

@RunWith(AndroidTestingRunner.class)
@SmallTest
public class DnsConfigServiceTest {
    private static final int TEST_NETID = 100;
    private static final String TEST_IFACENAME = "wlan0";
    private static final String[] TEST_SERVERS = new String[] {"8.8.8.8", "8.8.4.4"};

    private Context mContext;
    private MockContentResolver mContentResolver;
    private DnsConfigService.Callbacks mCallbacks;
    private IDnsResolver mMockDnsResolver;
    private IDnsResolverUnstable mMockDnsResolverUnstable;
    private DnsConfigService.Dependencies mDeps;
    private HandlerThread mHandlerThread;
    private DnsConfigService mService;

    @Before
    public void setUp() throws Exception {
        MockitoAnnotations.initMocks(this);
        mContext = mock(Context.class);
        mContentResolver = new MockContentResolver();
        mContentResolver.addProvider(Settings.AUTHORITY, new FakeSettingsProvider());
        when(mContext.getContentResolver()).thenReturn(mContentResolver);

        mCallbacks = mock(DnsConfigService.Callbacks.class);
        mMockDnsResolver = mock(IDnsResolver.class);
        mMockDnsResolverUnstable = mock(IDnsResolverUnstable.class);
        IBinder binder = mock(IBinder.class);
        doReturn(binder).when(mMockDnsResolver).getUnstableInterface();
        doReturn(mMockDnsResolverUnstable).when(binder).queryLocalInterface(anyString());

        mDeps = mock(DnsConfigService.Dependencies.class);
        when(mDeps.shouldSetBaseTimeout()).thenReturn(true);

        mHandlerThread = new HandlerThread("DnsConfigServiceTest");
        mHandlerThread.start();
    }

    @After
    public void tearDown() throws Exception {
        if (mHandlerThread != null) {
            mHandlerThread.quitSafely();
            mHandlerThread.join();
        }
    }

    private DnsConfigService createService() {
        DnsConfigService service = new DnsConfigService(
                mContext, mCallbacks, mHandlerThread.getLooper(), mMockDnsResolver, mDeps);
        service.initializeDnsResolverUnstable(mMockDnsResolver, "");
        HandlerUtils.waitForIdle(mHandlerThread, 200);
        return service;
    }

    @Test
    public void testEmptyMethods_DoesNotCrash() throws Exception {
        DnsConfigService service = createService();
        Network network = new Network(TEST_NETID);
        LinkProperties lp = new LinkProperties();
        NetworkCapabilities nc = new NetworkCapabilities();

        service.getPrivateDnsConfig(network);
        service.removeNetwork(network);
        service.onCapabilitiesChanged(TEST_NETID, nc);
        service.onLinkPropertiesChanged(TEST_NETID, lp);
        service.updatePrivateDnsStatus(TEST_NETID, lp, 1000 /* uid */);
        service.forceRestartPrivateDnsValidation(TEST_NETID);
    }

    @Test
    public void testGetPrivateDnsConfig_offMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_OFF);
        DnsConfigService service = createService();
        PrivateDnsConfig cfg = service.getPrivateDnsConfig();
        assertNotNull(cfg);
        assertEquals(PRIVATE_DNS_MODE_OFF, cfg.mode);
    }

    @Test
    public void testGetPrivateDnsConfig_automaticMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_OPPORTUNISTIC);
        DnsConfigService service = createService();
        PrivateDnsConfig cfg = service.getPrivateDnsConfig();
        assertNotNull(cfg);
        assertEquals(PRIVATE_DNS_MODE_OPPORTUNISTIC, cfg.mode);
    }

    @Test
    public void testGetPrivateDnsConfig_strictMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME);
        ConnectivitySettingsManager.setPrivateDnsHostname(mContext, "strict.example.com");
        DnsConfigService service = createService();
        PrivateDnsConfig cfg = service.getPrivateDnsConfig();
        assertNotNull(cfg);
        assertEquals(PRIVATE_DNS_MODE_PROVIDER_HOSTNAME, cfg.mode);
        assertEquals("strict.example.com", cfg.hostname);
    }

    private void doTestSendDnsConfiguration(
            int expectedQueryParamsCount, int expectedAssignmentsCount, String expectedHostname)
            throws Exception {
        DnsConfigService service = createService();

        LinkProperties lp = new LinkProperties();
        lp.setInterfaceName(TEST_IFACENAME);
        for (String server : TEST_SERVERS) {
            lp.addDnsServer(InetAddress.getByName(server));
        }
        NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(new int[] {NetworkCapabilities.TRANSPORT_WIFI});

        service.onCapabilitiesChanged(TEST_NETID, nc);
        service.onLinkPropertiesChanged(TEST_NETID, lp);

        ArgumentCaptor<ResolverParamsParcel> resolverParamsCaptor =
                ArgumentCaptor.forClass(ResolverParamsParcel.class);
        ArgumentCaptor<QueryParamsParcel[]> queryParamsListCaptor =
                ArgumentCaptor.forClass(QueryParamsParcel[].class);
        ArgumentCaptor<QueryParamsAssignmentParcel[]> assignmentsCaptor =
                ArgumentCaptor.forClass(QueryParamsAssignmentParcel[].class);

        verify(mMockDnsResolverUnstable, times(1))
                .setQueryParamsListForNetwork(
                        eq(TEST_NETID),
                        resolverParamsCaptor.capture(),
                        queryParamsListCaptor.capture());
        verify(mMockDnsResolverUnstable, times(1))
                .setQueryParamsAssignmentsForNetwork(eq(TEST_NETID), assignmentsCaptor.capture());

        ResolverParamsParcel resolverParams = resolverParamsCaptor.getValue();
        assertArrayEquals(new String[] {TEST_IFACENAME}, resolverParams.interfaceNames);

        QueryParamsParcel[] queryParamsList = queryParamsListCaptor.getValue();
        assertEquals(expectedQueryParamsCount, queryParamsList.length);

        QueryParamsAssignmentParcel[] assignments = assignmentsCaptor.getValue();
        assertEquals(expectedAssignmentsCount, assignments.length);

        Set<Integer> configIds = new HashSet<>();
        for (QueryParamsParcel qp : queryParamsList) {
            configIds.add(qp.configId);
            if (qp.configId == DnsConfigService.CONFIG_ID_CLEARTEXT) {
                assertArrayEquals(TEST_SERVERS, qp.ips);
                assertEquals("", qp.serverName);
            } else {
                assertArrayEquals(new String[0], qp.ips);
                assertEquals(expectedHostname, qp.serverName);
            }
        }
        assertEquals(expectedQueryParamsCount, configIds.size());

        for (QueryParamsAssignmentParcel assignment : assignments) {
            assertEquals(1, assignment.startUid);
            assertEquals(Integer.MAX_VALUE, assignment.endUid);
            assertEquals(ConfigPriority.PRIORITY_DEVICE, assignment.priority);
            assertTrue(configIds.contains(assignment.configId));
        }
    }

    @Test
    public void testSendDnsConfiguration_offMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_OFF);
        doTestSendDnsConfiguration(1, 1, "");
    }

    @Test
    public void testSendDnsConfiguration_automaticMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_OPPORTUNISTIC);
        doTestSendDnsConfiguration(2, 2, "");
    }

    @Test
    public void testSendDnsConfiguration_strictMode() throws Exception {
        ConnectivitySettingsManager.setPrivateDnsMode(mContext, PRIVATE_DNS_MODE_PROVIDER_HOSTNAME);
        ConnectivitySettingsManager.setPrivateDnsHostname(mContext, "strict.example.com");
        doTestSendDnsConfiguration(2, 1, "strict.example.com");
    }

    @Test
    public void testOnPrivateDnsConfigChanged_usesStoredLinkProperties() throws Exception {
        DnsConfigService service = createService();
        Network network = new Network(TEST_NETID);
        LinkProperties storedLp = new LinkProperties();
        storedLp.setInterfaceName(TEST_IFACENAME);
        storedLp.addDnsServer(InetAddress.getByName(TEST_SERVERS[0]));
        NetworkCapabilities nc = new NetworkCapabilities();
        nc.setTransportTypes(new int[] {NetworkCapabilities.TRANSPORT_WIFI});

        service.onCapabilitiesChanged(TEST_NETID, nc);
        // 1. Calling onPrivateDnsConfigChanged before onLinkPropertiesChanged
        // should NOT send config.
        service.onPrivateDnsConfigChanged(TEST_NETID);
        verify(mMockDnsResolverUnstable, never())
                .setQueryParamsListForNetwork(anyInt(), any(), any());

        // 2. Calling onLinkPropertiesChanged stores storedLp and triggers config send.
        service.onLinkPropertiesChanged(TEST_NETID, storedLp);
        verify(mMockDnsResolverUnstable, times(1))
                .setQueryParamsListForNetwork(eq(TEST_NETID), any(), any());

        // 3. Modifying storedLp and calling onPrivateDnsConfigChanged(netId)
        // should use storedLp (which has TEST_SERVERS and TEST_IFACENAME).
        clearInvocations(mMockDnsResolverUnstable);
        storedLp.addDnsServer(InetAddress.getByName(TEST_SERVERS[1]));
        service.onPrivateDnsConfigChanged(TEST_NETID);
        ArgumentCaptor<ResolverParamsParcel> resolverParamsCaptor =
                ArgumentCaptor.forClass(ResolverParamsParcel.class);
        verify(mMockDnsResolverUnstable, times(1))
                .setQueryParamsListForNetwork(
                        eq(TEST_NETID), resolverParamsCaptor.capture(), any());
        assertArrayEquals(
                new String[] {TEST_IFACENAME}, resolverParamsCaptor.getValue().interfaceNames);

        // 4. Calling removeNetwork removes stored LinkProperties so subsequent
        // onPrivateDnsConfigChanged does not send config.
        clearInvocations(mMockDnsResolverUnstable);
        service.removeNetwork(network);
        service.onPrivateDnsConfigChanged(TEST_NETID);
        verify(mMockDnsResolverUnstable, never())
                .setQueryParamsListForNetwork(anyInt(), any(), any());
    }
}
