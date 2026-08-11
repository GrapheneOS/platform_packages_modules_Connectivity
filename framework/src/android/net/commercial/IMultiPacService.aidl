/**
 * Copyright (c) 2026, The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package android.net.commercial;

import android.net.commercial.PacKey;
import android.net.commercial.IPacProcessorStartedCallback;

/**
 * This service is responsible for managing and using PacProcessors in
 * a multi-proxy environment. Unlike the legacy PacService, it supports running
 * multiple PacProcessors to allow using different PAC scripts to be used based
 * on context, such as network, user, or application UID.
 *
 * This service is part of the redesigned PAC support stack, intended to provide
 * more granular proxy configuration capabilities compared to the legacy
 * solution.
 * Set the descriptor for this interface explicitly so it is not modified by jarjar.
 *
 * @hide
 */
@Descriptor(value="com.android.multipacprocessor.descriptor.IMultiPacService")
interface IMultiPacService {
    /**
     * This method is called to start a new PacProcessor.
     *
     * @param pacKey PAC instance identifier (PAC URL + network).
     * @param pacScript PAC script to be used.
     * @param callback callback to be invoked when a PacProcessor instance is started.
     */
    void startPacProcessor(
            in PacKey pacKey, String pacScript, IPacProcessorStartedCallback callback) = 1;

    /**
     * This method is called to stop an existing PacProcessor.
     *
     * @param pacKey PAC instance identifier (PAC URL + network).
     */
    void stopPacProcessor(in PacKey pacKey) = 3;

    /**
     * This method is called to resolve a URL with a PacProcessor that matches the pacKey.
     *
     * @param pacKey PAC instance identifier (PAC URL + network).
     * @param url URL to resolve the script for.
     */
    String resolvePacFile(in PacKey pacKey, String url) = 2;
}
