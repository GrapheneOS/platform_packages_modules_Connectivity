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

package com.android.server.connectivity.proxy;

/** Stores the PAC script content and the processing state of the script. */
class PacData {
    public enum State {
        INIT,
        // This state indicates that the PAC script is downloading. This is the state initially
        // assigned to an entry in PAC data.
        DOWNLOADING_SCRIPT,
        // This state indicates that the PAC script is downloaded and a PacProcessor for this
        // script is starting.
        STARTING_PAC_PROCESSOR,
        // This is the terminal state of the PAC script. It's set when the listener of the script
        // has been notified.
        DONE,
    }

    private State mState;
    private String mPacScript;

    PacData() {
        mState = State.INIT;
    }

    State getState() {
        return mState;
    }

    void setState(State state) {
        mState = state;
    }

    String getPacScript() {
        return mPacScript;
    }

    void setPacScript(String script) {
        mPacScript = script;
    }
}
