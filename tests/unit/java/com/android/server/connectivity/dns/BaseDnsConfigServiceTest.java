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

import static com.android.server.connectivity.dns.BaseDnsConfigService.DOH_LIB_NAME;
import static com.android.server.connectivity.dns.BaseDnsConfigService.DOH_LIB_Q24_NAME;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.annotation.NonNull;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.IDnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.resolv.unstable.IDnsResolverUnstable;
import android.net.resolv.unstable.IDnsResolverUnstableCallback;
import android.net.shared.PrivateDnsConfig;
import android.os.IBinder;
import android.os.RemoteException;
import android.testing.AndroidTestingRunner;

import androidx.test.filters.SmallTest;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;

@RunWith(AndroidTestingRunner.class)
@SmallTest
public class BaseDnsConfigServiceTest {

    private static class TestDnsConfigService extends BaseDnsConfigService {
        TestDnsConfigService(Context context) {
            super(context);
        }

        @Override
        public void removeNetwork(@NonNull Network network) {}

        @Override
        public void onCapabilitiesChanged(int netId, @NonNull NetworkCapabilities nc) {}

        @Override
        public void onLinkPropertiesChanged(int netId, @NonNull LinkProperties lp) {}

        @Override
        public void updatePrivateDnsStatus(int netId, @NonNull LinkProperties lp, int uid) {}

        @Override
        public void forceRestartPrivateDnsValidation(int netId) {}

        @Override
        @NonNull
        public PrivateDnsConfig getPrivateDnsConfig(@NonNull Network network) {
            return new PrivateDnsConfig(false);
        }
    }

    @Test
    public void testInitializeDnsResolverUnstableCallback() throws Exception {
        Context context = mock(Context.class);
        IDnsResolver dnsResolver = mock(IDnsResolver.class);
        IBinder unstableBinder = mock(IBinder.class);
        IDnsResolverUnstable unstableResolver = mock(IDnsResolverUnstable.class);
        doReturn(unstableBinder).when(dnsResolver).getUnstableInterface();
        doReturn(unstableResolver).when(unstableBinder).queryLocalInterface(anyString());

        ArgumentCaptor<IDnsResolverUnstableCallback> captor =
                ArgumentCaptor.forClass(IDnsResolverUnstableCallback.class);

        TestDnsConfigService service = new TestDnsConfigService(context);
        service.initializeDnsResolverUnstable(dnsResolver, DOH_LIB_NAME, false);

        verify(unstableResolver).initialize(captor.capture(), eq(DOH_LIB_NAME), eq(false));
        IDnsResolverUnstableCallback callback = captor.getValue();

        when(context.checkPermission("grantedpermission", 10123, 29942))
                .thenReturn(PackageManager.PERMISSION_GRANTED);
        when(context.checkPermission("deniedpermission", 10123, 29942))
                .thenReturn(PackageManager.PERMISSION_DENIED);

        assertTrue(callback.checkPermission("grantedpermission", 10123, 29942));
        assertFalse(callback.checkPermission("deniedpermission", 10123, 29942));
    }

    @Test
    public void testInitializeDnsResolverUnstable_quiche024() throws Exception {
        Context context = mock(Context.class);
        IDnsResolver dnsResolver = mock(IDnsResolver.class);
        IBinder unstableBinder = mock(IBinder.class);
        IDnsResolverUnstable unstableResolver = mock(IDnsResolverUnstable.class);
        doReturn(unstableBinder).when(dnsResolver).getUnstableInterface();
        doReturn(unstableResolver).when(unstableBinder).queryLocalInterface(anyString());

        TestDnsConfigService service = new TestDnsConfigService(context);
        service.initializeDnsResolverUnstable(dnsResolver, DOH_LIB_Q24_NAME, false);

        verify(unstableResolver).initialize(any(), eq(DOH_LIB_Q24_NAME), eq(false));
    }

    @Test
    public void testInitializeDnsResolverUnstable_RemoteException() throws Exception {
        Context context = mock(Context.class);
        IDnsResolver dnsResolver = mock(IDnsResolver.class);
        IBinder unstableBinder = mock(IBinder.class);
        IDnsResolverUnstable unstableResolver = mock(IDnsResolverUnstable.class);
        doReturn(unstableBinder).when(dnsResolver).getUnstableInterface();
        doReturn(unstableResolver).when(unstableBinder).queryLocalInterface(anyString());
        doThrow(new RemoteException("test exception")).when(unstableResolver)
                .initialize(any(), anyString(), anyBoolean());

        TestDnsConfigService service = new TestDnsConfigService(context);
        assertThrows(IllegalStateException.class,
                () -> service.initializeDnsResolverUnstable(dnsResolver, DOH_LIB_NAME, false));
    }
}
