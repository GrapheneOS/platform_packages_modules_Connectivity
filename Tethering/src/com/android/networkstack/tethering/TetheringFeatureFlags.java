/*
 * Copyright (C) 2025 The Android Open Source Project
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

import android.annotation.Hide;

import com.android.net.module.util.DeviceConfigUtils;

/**
 * The class that contains Tethering feature flags;
 */
@Hide
public class TetheringFeatureFlags {
    /**
     * A feature flag to control whether the automatic forced choosing upstreams is enabled.
     *
     * This setting is intended to help force-enable the feature on OEM devices that disabled it
     * via resource overlays, and later noticed issues. To that end, it overrides
     * config_tether_upstream_automatic when set to true.
     *
     * This flag is enabled if !=0 and less than the module APEX version: see
     * {@link DeviceConfigUtils#isTetheringFeatureEnabled}. It is also ignored after R, as later
     * devices should just set config_tether_upstream_automatic to true instead.
     */
    public static final String TETHER_FORCE_UPSTREAM_AUTOMATIC_VERSION =
            "tether_force_upstream_automatic_version";

    /**
     * A feature flag to control whether the TETHERING_WEAR is enabled.
     */
    public static final String TETHER_ENABLE_WEAR_TETHERING = "tether_enable_wear_tethering";

    /**
     * A feature flag to control whether the force random prefix base selection is enabled.
     */
    public static final String TETHER_FORCE_RANDOM_PREFIX_BASE_SELECTION =
            "tether_force_random_prefix_base_selection";

    /**
     * A feature flag to control whether the active sessions metrics should be enabled.
     * Disabled by default.
     */
    public static final String TETHER_ACTIVE_SESSIONS_METRICS = "tether_active_sessions_metrics";

    /**
     * A kill switch to control whether the TETHERING_AND_P2P_GO_LOCAL_AGENT is enabled.
     */
    public static final String TETHERING_AND_P2P_GO_LOCAL_AGENT =
            "tethering_and_p2p_go_local_agent";

    /**
     * A feature flag to control whether the new DNS proxy is enabled.
     */
    public static final String USE_NEW_DNS_PROXY = "use_new_dns_proxy";
}
