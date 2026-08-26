/*
 * Copyright (C) 2023 The Android Open Source Project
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

import static android.net.vcn.Flags.FLAG_VALIDATION_RECOVERIES;
import static android.net.vcn.VcnManager.KEY_NETWORK_SELECTION_PENALTY_TIMEOUT_MIN_INT_ARRAY;
import static android.net.vcn.util.PersistableBundleUtils.PersistableBundleWrapper;

import static com.android.server.vcn.routeselection.NetworkPriorityClassifier.PRIORITY_INVALID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.net.IpSecTransform;
import android.net.vcn.VcnGatewayConnectionConfig;
import android.platform.test.annotations.EnableFlags;
import android.platform.test.flag.junit.SetFlagsRule;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.server.vcn.routeselection.NetworkMetricMonitor.NetworkMetricMonitorCallback;
import com.android.server.vcn.routeselection.UnderlyingNetworkEvaluator.Dependencies;
import com.android.server.vcn.routeselection.UnderlyingNetworkEvaluator.NetworkEvaluatorCallback;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;

@RunWith(AndroidJUnit4.class)
@SmallTest
@EnableFlags(FLAG_VALIDATION_RECOVERIES)
public class UnderlyingNetworkEvaluatorTest extends NetworkEvaluationTestBase {
    @Rule public final SetFlagsRule mSetFlagsRule = new SetFlagsRule();

    private static final int PENALTY_TIMEOUT_MIN = 10;

    @Mock private PersistableBundleWrapper mCarrierConfig;
    @Mock private IpSecPacketLossDetector mIpSecPacketLossDetector;
    @Mock private VcnValidationMonitor mVcnValidationMonitor;
    @Mock private Dependencies mDependencies;
    @Mock private NetworkEvaluatorCallback mEvaluatorCallback;
    @Mock private NetworkMetricMonitor mMetricMonitor;

    @Captor private ArgumentCaptor<NetworkMetricMonitorCallback> mMetricMonitorCbCaptor;

    private UnderlyingNetworkEvaluator mNetworkEvaluator;

    @Before
    public void setUp() throws Exception {
        super.setUp();

        when(mDependencies.newIpSecPacketLossDetector(any(), any(), any(), any(), any()))
                .thenReturn(mIpSecPacketLossDetector);
        when(mDependencies.newVcnValidationMonitor(any(), any(), any(), any()))
                .thenReturn(mVcnValidationMonitor);

        when(mCarrierConfig.getIntArray(
                        eq(KEY_NETWORK_SELECTION_PENALTY_TIMEOUT_MIN_INT_ARRAY), any()))
                .thenReturn(new int[] {PENALTY_TIMEOUT_MIN});

        mNetworkEvaluator = newValidUnderlyingNetworkEvaluator();
    }

    private UnderlyingNetworkEvaluator newUnderlyingNetworkEvaluator() {
        return new UnderlyingNetworkEvaluator(
                mVcnContext,
                mNetwork,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig,
                mVcnMetrics,
                mEvaluatorCallback,
                mDependencies);
    }

    private UnderlyingNetworkEvaluator newValidUnderlyingNetworkEvaluator() {
        final UnderlyingNetworkEvaluator evaluator = newUnderlyingNetworkEvaluator();

        evaluator.setNetworkCapabilities(
                CELL_NETWORK_CAPABILITIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        evaluator.setLinkProperties(
                LINK_PROPERTIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        evaluator.setIsBlocked(
                false /* isBlocked */,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);

        return evaluator;
    }

    @Test
    public void testInitializedEvaluator() throws Exception {
        final UnderlyingNetworkEvaluator evaluator = newUnderlyingNetworkEvaluator();

        assertFalse(evaluator.isValid());
        assertEquals(mNetwork, evaluator.getNetwork());
        assertEquals(PRIORITY_INVALID, evaluator.getPriorityClass());

        try {
            evaluator.getNetworkRecord();
            fail("Expected to fail because evaluator is not valid");
        } catch (Exception expected) {
        }
    }

    @Test
    public void testValidEvaluator() {
        final UnderlyingNetworkEvaluator evaluator = newUnderlyingNetworkEvaluator();
        evaluator.setNetworkCapabilities(
                CELL_NETWORK_CAPABILITIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        evaluator.setLinkProperties(
                LINK_PROPERTIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        evaluator.setIsBlocked(
                false /* isBlocked */,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);

        final UnderlyingNetworkRecord expectedRecord =
                new UnderlyingNetworkRecord(
                        mNetwork,
                        CELL_NETWORK_CAPABILITIES,
                        LINK_PROPERTIES,
                        false /* isBlocked */);

        assertTrue(evaluator.isValid());
        assertEquals(mNetwork, evaluator.getNetwork());
        assertEquals(2, evaluator.getPriorityClass());
        assertEquals(expectedRecord, evaluator.getNetworkRecord());
    }

    private void checkSetSelectedNetwork(boolean isSelected) {
        mNetworkEvaluator.setIsSelected(
                isSelected,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        verify(mIpSecPacketLossDetector).setIsSelectedUnderlyingNetwork(isSelected);
    }

    @Test
    public void testSetIsSelected_selected() throws Exception {
        checkSetSelectedNetwork(true /* isSelectedExpected */);
    }

    @Test
    public void testSetIsSelected_unselected() throws Exception {
        checkSetSelectedNetwork(false /* isSelectedExpected */);
    }

    @Test
    public void testSetIpSecTransform_onSelectedNetwork() throws Exception {
        final IpSecTransform transform = makeDummyIpSecTransform();

        // Make the network selected
        mNetworkEvaluator.setIsSelected(
                true,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        mNetworkEvaluator.setInboundTransform(transform);

        verify(mIpSecPacketLossDetector).setInboundTransform(transform);
    }

    @Test
    public void testSetIpSecTransform_onUnSelectedNetwork() throws Exception {
        mNetworkEvaluator.setIsSelected(
                false,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);
        mNetworkEvaluator.setInboundTransform(makeDummyIpSecTransform());

        verify(mIpSecPacketLossDetector, never()).setInboundTransform(any());
    }

    @Test
    public void close() throws Exception {
        mNetworkEvaluator.close();

        verify(mIpSecPacketLossDetector).close();
        verify(mVcnValidationMonitor).close();
        assertNull(mTestLooper.nextMessage());
    }

    private NetworkMetricMonitorCallback getMetricMonitorCbCaptor() throws Exception {
        verify(mDependencies)
                .newIpSecPacketLossDetector(
                        any(), any(), any(), any(), mMetricMonitorCbCaptor.capture());

        return mMetricMonitorCbCaptor.getValue();
    }

    @Test
    public void testSetCarrierConfig() throws Exception {
        // Update evaluator
        mNetworkEvaluator.reevaluate(
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);

        // Verify NetworkMetricMonitor is notified
        verify(mIpSecPacketLossDetector).setCarrierConfig(any());
        verify(mVcnValidationMonitor).setCarrierConfig(any());
    }

    @Test
    public void testOnVcnValidationStatus_notifiesVcnValidationMonitor() throws Exception {
        mNetworkEvaluator.onVcnValidationStatus(true /* isValidated */);
        verify(mVcnValidationMonitor).onVcnValidationStatus(true);

        mNetworkEvaluator.onVcnValidationStatus(false /* isValidated */);
        verify(mVcnValidationMonitor).onVcnValidationStatus(false);
    }

    @Test
    public void testCompare() throws Exception {
        when(mIpSecPacketLossDetector.isPenalized()).thenReturn(true);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        final UnderlyingNetworkEvaluator penalized = mNetworkEvaluator;
        final UnderlyingNetworkEvaluator notPenalized = newValidUnderlyingNetworkEvaluator();

        assertEquals(penalized.getPriorityClass(), notPenalized.getPriorityClass());

        final int result =
                UnderlyingNetworkEvaluator.getComparator(mVcnContext)
                        .compare(penalized, notPenalized);
        assertEquals(1, result);
    }

    @Test
    public void testNotifyNetworkMetricMonitorOnNcChange() throws Exception {
        // Clear calls invoked when initializing mNetworkEvaluator
        reset(mIpSecPacketLossDetector);

        final UnderlyingNetworkEvaluator evaluator = newUnderlyingNetworkEvaluator();
        evaluator.setNetworkCapabilities(
                CELL_NETWORK_CAPABILITIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);

        verify(mIpSecPacketLossDetector).onNetworkCapabilitiesChanged(CELL_NETWORK_CAPABILITIES);
    }

    @Test
    public void testNotifyNetworkMetricMonitorOnLpChange() throws Exception {
        // Clear calls invoked when initializing mNetworkEvaluator
        reset(mIpSecPacketLossDetector);

        final UnderlyingNetworkEvaluator evaluator = newUnderlyingNetworkEvaluator();
        evaluator.setLinkProperties(
                LINK_PROPERTIES,
                VcnGatewayConnectionConfig.DEFAULT_UNDERLYING_NETWORK_TEMPLATES,
                SUB_GROUP,
                mSubscriptionSnapshot,
                mCarrierConfig);

        verify(mIpSecPacketLossDetector).onLinkPropertiesChanged(LINK_PROPERTIES);
    }

    @Test
    public void testOnIsPenalizedChanged_startPenalty() throws Exception {
        mNetworkEvaluator.addMetricMonitor(mMetricMonitor);

        assertFalse(mNetworkEvaluator.isPenalized());

        // One monitor is penalized
        when(mMetricMonitor.isPenalized()).thenReturn(true);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        assertTrue(mNetworkEvaluator.isPenalized());
        verify(mEvaluatorCallback).onEvaluationResultChanged();

        // The other monitor is penalized
        when(mIpSecPacketLossDetector.isPenalized()).thenReturn(true);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        assertTrue(mNetworkEvaluator.isPenalized());
        verify(mEvaluatorCallback).onEvaluationResultChanged();
    }

    @Test
    public void testOnIsPenalizedChanged_stopPenalty() throws Exception {
        mNetworkEvaluator.addMetricMonitor(mMetricMonitor);

        assertFalse(mNetworkEvaluator.isPenalized());

        // Both monitors are penalized
        when(mMetricMonitor.isPenalized()).thenReturn(true);
        when(mIpSecPacketLossDetector.isPenalized()).thenReturn(true);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        assertTrue(mNetworkEvaluator.isPenalized());
        verify(mEvaluatorCallback).onEvaluationResultChanged();
        reset(mEvaluatorCallback);

        // One monitor stops being penalized and the evaluator is still being penalized
        when(mMetricMonitor.isPenalized()).thenReturn(false);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        assertTrue(mNetworkEvaluator.isPenalized());
        verify(mEvaluatorCallback, never()).onEvaluationResultChanged();

        // Both monitor stops being penalized and the evaluator is not penalized
        when(mIpSecPacketLossDetector.isPenalized()).thenReturn(false);
        getMetricMonitorCbCaptor().onIsPenalizedChanged();

        assertFalse(mNetworkEvaluator.isPenalized());
        verify(mEvaluatorCallback).onEvaluationResultChanged();
    }
}
