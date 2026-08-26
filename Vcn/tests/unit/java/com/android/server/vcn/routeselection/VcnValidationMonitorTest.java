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

package com.android.server.vcn.routeselection;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.server.vcn.VcnCarrierConfig;
import com.android.server.vcn.routeselection.NetworkMetricMonitor.NetworkMetricMonitorCallback;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;

import java.util.Arrays;

@RunWith(AndroidJUnit4.class)
@SmallTest
public class VcnValidationMonitorTest extends NetworkEvaluationTestBase {
    @Mock private VcnCarrierConfig mCarrierConfig;
    @Mock private NetworkMetricMonitorCallback mCallback;

    private VcnValidationMonitor mVcnValidationMonitor;

    @Before
    public void setUp() throws Exception {
        super.setUp();

        when(mCarrierConfig.getNwSelectPenaltyTimeoutMillis())
                .thenReturn(Arrays.asList(1000L));
        when(mCarrierConfig.isNwSelectVcnValidationMonitorEnabled()).thenReturn(true);

        mVcnValidationMonitor =
                new VcnValidationMonitor(mVcnContext, mNetwork, mCarrierConfig, mCallback);
    }

    @Test
    public void testValidationFailed_monitorEnabled_appliesPenalty() {
        mVcnValidationMonitor.onVcnValidationStatus(false /* isValidated */);

        assertTrue(mVcnValidationMonitor.isPenalized());
        verify(mCallback).onIsPenalizedChanged();
    }

    @Test
    public void testValidationFailed_monitorDisabled_ignoresUpdate() {
        when(mCarrierConfig.isNwSelectVcnValidationMonitorEnabled()).thenReturn(false);
        final VcnValidationMonitor monitor =
                new VcnValidationMonitor(mVcnContext, mNetwork, mCarrierConfig, mCallback);

        monitor.onVcnValidationStatus(false /* isValidated */);

        assertFalse(monitor.isPenalized());
        verify(mCallback, never()).onIsPenalizedChanged();
    }

    @Test
    public void testValidationPassed_clearsPenalty() {
        mVcnValidationMonitor.onVcnValidationStatus(false /* isValidated */);
        assertTrue(mVcnValidationMonitor.isPenalized());

        mVcnValidationMonitor.onVcnValidationStatus(true /* isValidated */);
        assertFalse(mVcnValidationMonitor.isPenalized());
    }

    @Test
    public void testOnCarrierConfigUpdated() {
        final VcnCarrierConfig newCarrierConfig = mock(VcnCarrierConfig.class);
        when(newCarrierConfig.getNwSelectPenaltyTimeoutMillis())
                .thenReturn(Arrays.asList(1000L));
        when(newCarrierConfig.isNwSelectVcnValidationMonitorEnabled()).thenReturn(false);

        mVcnValidationMonitor.setCarrierConfig(newCarrierConfig);

        mVcnValidationMonitor.onVcnValidationStatus(false /* isValidated */);
        assertFalse(mVcnValidationMonitor.isPenalized());
        verify(mCallback, never()).onIsPenalizedChanged();
    }
}
