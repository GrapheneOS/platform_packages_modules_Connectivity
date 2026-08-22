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
#include <dlfcn.h>
#include <stdlib.h>
#include <sys/timerfd.h>

#include <android/binder_ibinder_jni.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/ScopedUtfChars.h>

#define MSEC_PER_SEC 1000
#define NSEC_PER_MSEC 1000000

namespace android {

static jint createTimerFd(JNIEnv *env, jclass clazz) {
    // For safety, the file descriptor should have O_NONBLOCK set during creation.
    // This ensures that, in the worst-case scenario, an EAGAIN error is returned when reading.
    int tfd = timerfd_create(CLOCK_BOOTTIME, TFD_NONBLOCK);
    if (tfd == -1) jniThrowErrnoException(env, "createTimerFd", errno);
    return tfd;
}

static void setTimerFdTime(JNIEnv *env, jclass clazz, jint tfd, jlong milliseconds) {
    struct itimerspec new_value = {
        // Set the interval time to 0 because it's designed for repeated timer expirations
        // after the initial expiration, which doesn't fit the current usage.
        .it_interval = {
            .tv_sec = 0,
            .tv_nsec = 0,
        },
        .it_value = {
            .tv_sec = static_cast<time_t>(milliseconds / MSEC_PER_SEC),
            .tv_nsec = static_cast<long>((milliseconds % MSEC_PER_SEC) * NSEC_PER_MSEC),
        },
    };

    int ret = timerfd_settime(tfd, 0, &new_value, NULL);
    if (ret == -1) jniThrowErrnoException(env, "setTimerFdTime", errno);
}

using waitForServiceFunc = AIBinder *(*)(const char *instance);
static waitForServiceFunc waitForServiceFn = nullptr;

static jobject waitForService(JNIEnv *env, jclass clazz, jstring serviceName) {
    if (!serviceName) return nullptr;

    ScopedUtfChars name(env, serviceName);
    if (!name.c_str()) return nullptr;

    AIBinder* binder = waitForServiceFn(name.c_str());
    if (!binder) return nullptr;

    jobject javaBinder = AIBinder_toJavaBinder(env, binder);
    AIBinder_decStrong(binder);
    return javaBinder;
}

//------------------------------------------------------------------------------

/*
 * JNI registration.
 */
static const JNINativeMethod gMethods[] = {
    /* name, signature, funcPtr */
    {"createTimerFd", "()I", (void*)createTimerFd},
    {"setTimerFdTime", "(IJ)V", (void*)setTimerFdTime},
    {"waitForService", "(Ljava/lang/String;)Landroid/os/IBinder;", (void*)waitForService},
};

int register_CommonConnectivityJni(JNIEnv *env, char const *class_name) {
    // TODO: b/376759605: system APIs currently only callable via dlsym().  When built with
    // sdk_version current, NDK stubs for "sdk" variants only include NDK (not #systemapi) APIs.
    waitForServiceFn = (waitForServiceFunc)dlsym(RTLD_DEFAULT, "AServiceManager_waitForService");
    if (!waitForServiceFn) abort();  // cannot happen on S+ (and we don't support R any more)

    return jniRegisterNativeMethods(env, class_name, gMethods, NELEM(gMethods));
}

} // namespace android
