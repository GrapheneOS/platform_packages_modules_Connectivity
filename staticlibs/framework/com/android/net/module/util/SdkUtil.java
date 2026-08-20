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

package com.android.net.module.util;

import android.annotation.Hide;
import android.annotation.Nullable;
import android.annotation.SuppressLint;
import android.os.Build;

import androidx.annotation.ChecksSdkIntAtLeast;

import java.util.Objects;

/**
 * Utilities to deal with multiple SDKs in a single mainline module.
 */
@Hide
public class SdkUtil {

    /**
     * Holder class taking advantage of erasure to avoid reflection running into class not found
     * exceptions.
     *
     * This is useful to store a reference to a class that might not be present at runtime when
     * fields are examined through reflection. An example is the MessageUtils class, which tries
     * to get all fields in a class and therefore will try to load any class for which there
     * is a member. Another example would be arguments or return values of methods in tests,
     * when the testing framework uses reflection to list methods and their arguments.
     *
     * In these cases, LateSdk<T> can be used to hide type T from reflection, since it's erased
     * and it becomes a vanilla LateSdk in Java bytecode. The T still can't be instantiated at
     * runtime of course, but runtime tests will avoid that.
     *
     * @param <T> The held type
     */
    @Hide
    public static class LateSdk<T> {
        @Nullable public final T value;
        public LateSdk(@Nullable final T value) {
            this.value = value;
        }
    }

    /** Checks if the device is running on a release version of Android 16 QPR2 / 25Q4 or newer */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.BAKLAVA)
    public static boolean isAtLeast25Q4() {
        return Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1;
    }

    /** Checks if the device is running on a release version of Android 17 or newer */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN)
    @SuppressLint("AndroidFrameworkCompatChange")
    public static boolean isAtLeast26Q2() {
        return Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN;
    }

    /** Checks if the device is running on a release version of Android 17 QPR1 / 26Q3 or newer */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN)
    public static boolean isAtLeast26Q3() {
        return Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_1;
    }

    /**
     * Checks if the full SDK version is at most the given version.
     */
    public static boolean isFullSdkVersionAtMost(int vers) {
        if (vers == Build.VERSION.SDK_INT_FULL && !Objects.equals(Build.VERSION.CODENAME, "REL")) {
            return false;
        }
        return Build.VERSION.SDK_INT_FULL <= vers;
    }

    /** Checks if the device is running on a release version of Android 17 QPR2 / 26Q4 or newer */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN)
    public static boolean isAtLeast26Q4() {
        return !isFullSdkVersionAtMost(Build.VERSION_CODES_FULL.CINNAMON_BUN_1);
    }

    /** Checks if the device is running on a release version of Android 17 QPR3 / 27Q1 or newer */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN)
    public static boolean isAtLeast27Q1() {
        return !isFullSdkVersionAtMost(Build.VERSION_CODES_FULL.CINNAMON_BUN_2);
    }

}
