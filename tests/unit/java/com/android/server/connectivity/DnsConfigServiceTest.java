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

package com.android.server.connectivity;

import static org.mockito.Mockito.mock;

import android.content.Context;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.HandlerThread;
import android.testing.AndroidTestingRunner;

import androidx.test.filters.SmallTest;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidTestingRunner.class)
@SmallTest
public class DnsConfigServiceTest {

    @Test
    public void testEmptyMethods_DoesNotCrash() throws Exception {
        Context context = mock(Context.class);
        DnsConfigService.Callbacks callbacks = mock(DnsConfigService.Callbacks.class);
        HandlerThread thread = new HandlerThread("DnsConfigServiceTest");
        thread.start();

        DnsConfigService service = new DnsConfigService(context, callbacks, thread.getLooper());

        Network network = new Network(100);
        LinkProperties lp = new LinkProperties();
        NetworkCapabilities nc = new NetworkCapabilities();

        service.getPrivateDnsConfig(network);
        service.removeNetwork(network);
        service.onCapabilitiesChanged(100, nc);
        service.onLinkPropertiesChanged(100, lp);
        service.updatePrivateDnsStatus(100, lp, 1000 /* uid */);
        service.forceRestartPrivateDnsValidation(100);

        thread.quitSafely();
        thread.join();
    }
}
