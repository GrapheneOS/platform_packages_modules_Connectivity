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

package com.android.multipacprocessor;

import android.annotation.Hide;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import com.android.commercial.PacKey;

@Hide
public class MultiPacService extends Service {
    private static final String TAG = "MultiPacService";

    private MultiPacServiceStub mStub = new MultiPacServiceStub();

    @Override
    public void onCreate() {
        super.onCreate();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mStub;
    }

    private class MultiPacServiceStub extends IMultiPacService.Stub {

        @Override
        public void startPacProcessor(
                PacKey pacKey, String pacScript, IPacProcessorStartedCallback callback) {}
    }
}
