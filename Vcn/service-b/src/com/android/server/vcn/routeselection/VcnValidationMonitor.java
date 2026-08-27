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

import android.annotation.NonNull;
import android.annotation.TargetApi;
import android.net.Network;
import android.os.Build;

import com.android.server.vcn.VcnCarrierConfig;
import com.android.server.vcn.VcnContext;

/**
 * Monitor for receiving VCN network validation failures to apply penalties to underlying networks.
 *
 * <p>When the VCN network fails connectivity validation, this monitor penalizes the underlying
 * network candidate, prompting {@link UnderlyingNetworkController} to re-evaluate and switch to a
 * different candidate network if available.
 */
@TargetApi(Build.VERSION_CODES.BAKLAVA)
public class VcnValidationMonitor extends NetworkMetricMonitor {
    private boolean mIsMonitorEnabled;

    public VcnValidationMonitor(
            @NonNull VcnContext vcnContext,
            @NonNull Network network,
            @NonNull VcnCarrierConfig carrierConfig,
            @NonNull NetworkMetricMonitorCallback callback) {
        super(vcnContext, network, carrierConfig, callback);

        mIsMonitorEnabled = carrierConfig.isNwSelectVcnValidationMonitorEnabled();
    }

    /** Notifies the monitor of VCN-level validation status changes. */
    public void onVcnValidationStatus(boolean isValidated) {
        if (!mIsMonitorEnabled) {
            logInfo("VCN validation status update ignored due to monitor disabled");
            return;
        }
        onValidationResultReceivedInternal(isValidated);
    }

    @Override
    protected void onCarrierConfigUpdated(@NonNull VcnCarrierConfig carrierConfig) {
        mIsMonitorEnabled = carrierConfig.isNwSelectVcnValidationMonitorEnabled();
    }

    @Override
    protected void onSelectedUnderlyingNetworkChanged() {
        // No action needed on selection changed
    }
}
