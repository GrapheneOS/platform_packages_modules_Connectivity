/*
 * Copyright 2023 The Android Open Source Project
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

package android.remoteauth;

import android.annotation.Hide;
import android.app.SystemServiceRegistry;
import android.content.Context;

/**
 * Class for initializing RemoteAuth service.
 */
@Hide
// The plan to expose this class as a SystemApi was abandoned, so it remains hidden.
// See b/290092977 for context.
public final class RemoteAuthFrameworkInitializer {
    private RemoteAuthFrameworkInitializer() {}

    /**
     * Called by {@link SystemServiceRegistry}'s static initializer and registers all Nearby
     * services to {@link Context}, so that {@link Context#getSystemService} can return them.
     *
     * @throws IllegalStateException if this is called from anywhere besides {@link
     *     SystemServiceRegistry}
     */
    public static void registerServiceWrappers() {
        // This continues to use RemoteAuthManager.REMOTE_AUTH_SERVICE instead of
        // Context.REMOTE_AUTH_SERVICE as the plan to expose these APIs was abandoned.
        // See b/290092977 for context.
        SystemServiceRegistry.registerContextAwareService(
                RemoteAuthManager.REMOTE_AUTH_SERVICE,
                RemoteAuthManager.class,
                (context, serviceBinder) -> {
                    IRemoteAuthService service = IRemoteAuthService.Stub.asInterface(serviceBinder);
                    return new RemoteAuthManager(context, service);
                });
    }
}
