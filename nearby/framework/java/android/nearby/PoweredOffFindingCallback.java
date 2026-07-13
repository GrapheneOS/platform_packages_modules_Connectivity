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

package android.nearby;

import android.annotation.FlaggedApi;
import android.annotation.NonNull;
import android.annotation.SuppressLint;
import android.annotation.SystemApi;

import com.android.nearby.flags.Flags;

/**
 * Callbacks to request the Finder client to generate ephemeral IDs for
 * Powered Off Finding and notify the offload status.
 */
@SystemApi
@SuppressLint("SingularCallback")
@FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
public interface PoweredOffFindingCallback {
    /**
     * Generate some number of keys for Powered Off finding offload.
     *
     * @param params parameters for generating ephemeral IDs
     * @return a list of generated ephemeral IDs
     */
    @NonNull
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    EidList onGenerateEids(@NonNull EidPreGenParams params);

    /**
     * Called when Powered Off Finding offload has started.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    default void onOffloadStarted() {}

    /**
     * Called when Powered Off Finding offload has stopped.
     */
    @FlaggedApi(Flags.FLAG_POWERED_OFF_FINDING_CALLBACKS)
    default void onOffloadStopped() {}
}
