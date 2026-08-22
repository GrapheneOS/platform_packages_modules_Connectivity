/*
 * Copyright (C) 2022 The Android Open Source Project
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

#define LOG_TAG "FrameworkConnectivityJNI"

#include <android/file_descriptor_jni.h>
#include <android/log.h>
#include <android/multinetwork.h>
#include <nativehelper/JNIHelp.h>

namespace android {

static jint tagSocketFd(JNIEnv* env, jclass, jobject fileDescriptor, jint tag, jint uid) {
  int fd = AFileDescriptor_getFd(env, fileDescriptor);
  if (fd == -1) return -EBADF;
  return android_tag_socket_with_uid(fd, tag, uid);
}

static jint untagSocketFd(JNIEnv* env, jclass, jobject fileDescriptor) {
  int fd = AFileDescriptor_getFd(env, fileDescriptor);
  if (fd == -1) return -EBADF;
  return android_untag_socket(fd);
}

static const JNINativeMethod gMethods[] = {
    /* name, signature, funcPtr */
    { "native_tagSocketFd", "(Ljava/io/FileDescriptor;II)I", (void*) tagSocketFd },
    { "native_untagSocketFd", "(Ljava/io/FileDescriptor;)I", (void*) untagSocketFd },
};

extern "C" jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv *env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "ERROR: GetEnv failed");
        return JNI_ERR;
    }

    if (jniRegisterNativeMethods(env, "android/net/TrafficStats", gMethods, NELEM(gMethods)) < 0) {
        return JNI_ERR;
    }

    return JNI_VERSION_1_6;
}

};  // namespace android

