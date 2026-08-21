/*
 * Copyright (C) 2020 The Android Open Source Project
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

#include <errno.h>
#include <stdint.h>
#include <sys/socket.h>
#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/JNIPlatformHelp.h>
#include <nativehelper/ScopedLocalRef.h>
#include <nativehelper/jni_macros.h>

#include "nativehelper/scoped_primitive_array.h"
#include "nativehelper/scoped_utf_chars.h"

#include <android-base/unique_fd.h>
#include <android/log.h>

#include "BpfSyscallWrappers.h"
#include "bpf/BpfRingbuf.h"
#include "bpf/KernelUtils.h"

#define TAG "bpfmapjni"

namespace android {
namespace bpf {

static jclass bpfRingbufClass;
static jmethodID onEventMethodID;

using ::android::base::unique_fd;
using ::android::base::Result;

static jint com_android_net_module_util_BpfMap_nativeBpfFdGet(JNIEnv *env, jclass clazz,
        jstring path, jint mode, jint keySize, jint valueSize) {
    ScopedUtfChars pathname(env, path);

    unique_fd fd;
    switch (mode) {
      case 0:
        fd.reset(mapRetrieveRW(pathname.c_str()));
        break;
      case BPF_F_RDONLY:
        fd.reset(mapRetrieveRO(pathname.c_str()));
        break;
      case BPF_F_WRONLY:
        fd.reset(mapRetrieveWO(pathname.c_str()));
        break;
      case BPF_F_RDONLY|BPF_F_WRONLY:
        fd.reset(mapRetrieveExclusiveRW(pathname.c_str()));
        break;
      default:
        errno = EINVAL;
        break;
    }

    if (!fd.ok()) {
        jniThrowErrnoException(env, "nativeBpfFdGet", errno);
        return -1;
    }

    if (isAtLeastKernelVersion(4, 14)) {
        // These likely fail with -1 and set errno to EINVAL on <4.14
        if (bpfGetFdKeySize(fd) != keySize) {
            jniThrowErrnoException(env, "nativeBpfFdGet KeySize", EBADFD);
            return -1;
        }
        if (bpfGetFdValueSize(fd) != valueSize) {
            jniThrowErrnoException(env, "nativeBpfFdGet ValueSize", EBADFD);
            return -1;
        }
    }

    return fd.release();
}

// magic value for jni consumption, invalid from kernel point of view
constexpr int BPF_INSERT_OR_REPLACE = 3;

static jboolean com_android_net_module_util_BpfMap_nativeWriteToMapEntry(JNIEnv *env, jobject self,
        jint fd, jbyteArray key, jbyteArray value, jint flags) {
    ScopedByteArrayRO keyRO(env, key);
    ScopedByteArrayRO valueRO(env, value);

    if (flags == BPF_INSERT_OR_REPLACE) {
        int ret = writeToMapEntry(static_cast<int>(fd), keyRO.get(), valueRO.get(), BPF_NOEXIST);
        if (ret == 0) return true;   // insert succeeded
        if (errno != EEXIST) {
            jniThrowErrnoException(env, "nativeWriteToMapEntry", errno);
            return false;
        }
        ret = writeToMapEntry(static_cast<int>(fd), keyRO.get(), valueRO.get(), BPF_EXIST);
        if (ret == 0) return false;  // replace succeeded
        if (errno != ENOENT) {
            jniThrowErrnoException(env, "nativeWriteToMapEntry", errno);
            return false;
        }
        return false;  // pretend replace succeeded (delete race)
    }

    int ret = writeToMapEntry(static_cast<int>(fd), keyRO.get(), valueRO.get(),
            static_cast<int>(flags));

    if (ret == 0) return true;

    if (flags == BPF_NOEXIST && errno == EEXIST) return false;
    if (flags == BPF_EXIST && errno == ENOENT) return false;

    jniThrowErrnoException(env, "nativeWriteToMapEntry", errno);
    return false;
}

static jboolean throwIfNotEnoent(JNIEnv *env, const char* functionName, int ret, int err) {
    if (ret == 0) return true;

    if (err != ENOENT) jniThrowErrnoException(env, functionName, err);
    return false;
}

static jboolean com_android_net_module_util_BpfMap_nativeDeleteMapEntry(JNIEnv *env, jobject self,
        jint fd, jbyteArray key) {
    ScopedByteArrayRO keyRO(env, key);

    // On success, zero is returned.  If the element is not found, -1 is returned and errno is set
    // to ENOENT.
    int ret = deleteMapEntry(static_cast<int>(fd), keyRO.get());

    return throwIfNotEnoent(env, "nativeDeleteMapEntry", ret, errno);
}

static jboolean com_android_net_module_util_BpfMap_nativeGetNextMapKey(JNIEnv *env, jobject self,
        jint fd, jbyteArray key, jbyteArray nextKey) {
    // If key is found, the operation returns zero and sets the next key pointer to the key of the
    // next element.  If key is not found, the operation returns zero and sets the next key pointer
    // to the key of the first element.  If key is the last element, -1 is returned and errno is
    // set to ENOENT.  Other possible errno values are ENOMEM, EFAULT, EPERM, and EINVAL.
    ScopedByteArrayRW nextKeyRW(env, nextKey);
    int ret;
    if (key == nullptr) {
        // Called by getFirstKey. Find the first key in the map.
        ret = getNextMapKey(static_cast<int>(fd), nullptr, nextKeyRW.get());
    } else {
        ScopedByteArrayRO keyRO(env, key);
        ret = getNextMapKey(static_cast<int>(fd), keyRO.get(), nextKeyRW.get());
    }

    return throwIfNotEnoent(env, "nativeGetNextMapKey", ret, errno);
}

static jboolean com_android_net_module_util_BpfMap_nativeFindMapEntry(JNIEnv *env, jobject self,
        jint fd, jbyteArray key, jbyteArray value) {
    ScopedByteArrayRO keyRO(env, key);
    ScopedByteArrayRW valueRW(env, value);

    // If an element is found, the operation returns zero and stores the element's value into
    // "value".  If no element is found, the operation returns -1 and sets errno to ENOENT.
    int ret = findMapEntry(static_cast<int>(fd), keyRO.get(), valueRW.get());

    return throwIfNotEnoent(env, "nativeFindMapEntry", ret, errno);
}

static jint com_android_net_module_util_BpfMap_nativeSynchronizeKernelRCU(JNIEnv *env,
                                                                          jclass clazz) {
    return synchronizeKernelRCU();
}

static jint com_android_net_module_util_BpfBitmap_nativeGet(jint fd, jint index) {
    if (index < 0) return -EINVAL;

    const uint32_t key = index >> 6;
    const uint32_t subkey = index & 63;
    uint64_t value = 0;

    // findMapEntry returns 0 on success, -1 on error.
    // If the entry does not exist, it's not an error, the value is just 0.
    if (findMapEntry(fd, &key, &value) && errno != ENOENT) return -errno;

    return (value >> subkey) & 1;
}

static jint com_android_net_module_util_BpfBitmap_nativeSet(jint fd, jint index, jboolean set) {
    if (index < 0) return -EINVAL;

    const uint32_t key = index >> 6;
    const uint32_t subkey = index & 63;
    uint64_t value = 0;

    // Read the existing value. It's okay if it doesn't exist, value will be 0.
    if (findMapEntry(fd, &key, &value) && errno != ENOENT) return -errno;

    const uint64_t mask = 1uLL << subkey;
    if (set) {
        value |= mask;
    } else {
        value &= ~mask;
    }

    // Write the updated value back. BPF_ANY will create or update as needed.
    if (writeToMapEntry(fd, &key, &value, BPF_ANY)) return -errno;

    return 0;
}

/*
 * JNI registration.
 */
static const JNINativeMethod gBpfMapMethods[] = {
    /* name, signature, funcPtr */
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeBpfFdGet", com_android_net_module_util_BpfMap_nativeBpfFdGet),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeWriteToMapEntry", com_android_net_module_util_BpfMap_nativeWriteToMapEntry),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeDeleteMapEntry", com_android_net_module_util_BpfMap_nativeDeleteMapEntry),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeGetNextMapKey", com_android_net_module_util_BpfMap_nativeGetNextMapKey),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeFindMapEntry", com_android_net_module_util_BpfMap_nativeFindMapEntry),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeSynchronizeKernelRCU",
            com_android_net_module_util_BpfMap_nativeSynchronizeKernelRCU),
};

int register_com_android_net_module_util_BpfMap(JNIEnv* env, char const* class_name) {
    return jniRegisterNativeMethods(env, class_name, gBpfMapMethods, NELEM(gBpfMapMethods));
}

static const JNINativeMethod gBpfBitmapMethods[] = {
    /* name, signature, funcPtr */
    MAKE_JNI_CRITICAL_NATIVE_METHOD_AUTOSIG(
            "nativeGet", com_android_net_module_util_BpfBitmap_nativeGet),
    MAKE_JNI_CRITICAL_NATIVE_METHOD_AUTOSIG(
            "nativeSet", com_android_net_module_util_BpfBitmap_nativeSet),
};

int register_com_android_net_module_util_BpfBitmap(JNIEnv* env, char const* class_name) {
    return jniRegisterNativeMethods(env, class_name, gBpfBitmapMethods, NELEM(gBpfBitmapMethods));
}

// BpfRingbufWithPointer extends BpfRingbufSized to publicly expose direct
// access to the mmap'd ring buffer data pointer, buffer size, and underlying
// file descriptor. This is primarily used by JNI wrappers (e.g. BpfRingbuf.java)
// and low-level consumers requiring zero-copy buffer access or looper integration.
class BpfRingbufWithPointer : public BpfRingbufSizedTemplate<BpfRingbufWithPointer> {
  friend class BpfRingbufSizedTemplate<BpfRingbufWithPointer>;

 public:
  BpfRingbufWithPointer(const char* path, size_t value_size)
      : BpfRingbufSizedTemplate(path, value_size) {}

  using BpfRingbufSizedTemplate::dataPtr;
  using BpfRingbufSizedTemplate::dataSize;

  int getRingFd() const { return mRingFd.get(); }

 protected:
  explicit BpfRingbufWithPointer(size_t value_size) : BpfRingbufSizedTemplate(value_size) {}
};

static jlong com_android_net_module_util_BpfRingbuf_nativeInit(JNIEnv *env, jclass clazz,
                                                               jstring path, jint valueSize) {
    ScopedUtfChars pathname(env, path);

    auto result = BpfRingbufWithPointer::Create(pathname.c_str(), valueSize);
    if (!result.ok()) {
        jniThrowErrnoException(env, "BpfRingbufWithPointer::Create", result.error().code());
        return 0;
    }

    return reinterpret_cast<jlong>(result.value().release());
}

static void com_android_net_module_util_BpfRingbuf_nativeFree(JNIEnv *env, jclass clazz,
                                                              jlong nativeContext) {
    delete reinterpret_cast<BpfRingbufWithPointer *>(nativeContext);
}

// Returns a non-owning java.io.FileDescriptor referencing the underlying ring buffer FD.
// Ownership of the descriptor remains with the native BpfRingbufWithPointer (unique_fd),
// which will close it when deleted in nativeFree().
static jobject com_android_net_module_util_BpfRingbuf_nativeGetFileDescriptor(JNIEnv *env,
                                                                              jclass clazz,
                                                                              jlong nativeContext) {
    return jniCreateFileDescriptor(
            env, reinterpret_cast<BpfRingbufWithPointer *>(nativeContext)->getRingFd());
}

static void com_android_net_module_util_BpfRingbuf_nativeConsumeAll(JNIEnv *env, jobject thiz,
                                                                    jlong nativeContext) {
    BpfRingbufWithPointer *rb = reinterpret_cast<BpfRingbufWithPointer *>(nativeContext);
    const uint8_t *dataBase = reinterpret_cast<const uint8_t *>(rb->dataPtr());

    auto callback = [&](const void *data) {
        if (env->ExceptionCheck()) return;

        uint64_t offset = reinterpret_cast<const uint8_t *>(data) - dataBase;
        if (offset > INT32_MAX) {
            jniThrowException(env, "java/lang/IndexOutOfBoundsException",
                              "ring buffer offset exceeds INT32_MAX");
            return;
        }
        env->CallVoidMethod(thiz, onEventMethodID, static_cast<jint>(offset));
    };

    auto result = rb->ConsumeAll(callback);
    if (env->ExceptionCheck()) return;

    if (!result.ok()) {
        jniThrowErrnoException(env, "ConsumeAll", result.error().code());
    }
}

static jobject com_android_net_module_util_BpfRingbuf_nativeGetBuffer(JNIEnv *env, jobject thiz,
                                                                      jlong nativeContext) {
    BpfRingbufWithPointer *rb = reinterpret_cast<BpfRingbufWithPointer *>(nativeContext);

    // const_cast because dataPtr is const, but JNI cannot create read-only ByteBuffers.
    // The buffer we create here is immediately turned into a readonly buffer by the caller.
    return env->NewDirectByteBuffer(const_cast<void *>(rb->dataPtr()), rb->dataSize());
}

static jboolean com_android_net_module_util_BpfRingbuf_nativeDiscard(JNIEnv *env, jclass clazz,
                                                                     jlong nativeContext) {
    return reinterpret_cast<BpfRingbufWithPointer *>(nativeContext)->discard();
}

static const JNINativeMethod gBpfRingbufMethods[] = {
    /* name, signature, funcPtr */
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeInit", com_android_net_module_util_BpfRingbuf_nativeInit),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeFree", com_android_net_module_util_BpfRingbuf_nativeFree),
    MAKE_JNI_NATIVE_METHOD(
            "nativeGetFileDescriptor", "(J)Ljava/io/FileDescriptor;",
            com_android_net_module_util_BpfRingbuf_nativeGetFileDescriptor),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeDiscard", com_android_net_module_util_BpfRingbuf_nativeDiscard),
    MAKE_JNI_NATIVE_METHOD(
            "nativeGetBuffer", "(J)Ljava/nio/ByteBuffer;",
            com_android_net_module_util_BpfRingbuf_nativeGetBuffer),
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "nativeConsumeAll", com_android_net_module_util_BpfRingbuf_nativeConsumeAll),
};

int register_com_android_net_module_util_BpfRingbuf(JNIEnv *env, char const *class_name) {
    jclass clazz = env->FindClass(class_name);
    if (!clazz) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "%s: could not find %s", __func__, class_name);
        return JNI_ERR;
    }
    bpfRingbufClass = reinterpret_cast<jclass>(env->NewGlobalRef(clazz));

    onEventMethodID = env->GetMethodID(bpfRingbufClass, "onEvent", "(I)V");
    if (!onEventMethodID) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "%s: could not find %s.%s", __func__,
                            class_name, "onEvent");
        return JNI_ERR;
    }

    return jniRegisterNativeMethods(env, class_name, gBpfRingbufMethods, NELEM(gBpfRingbufMethods));
}

}; // namespace bpf
}; // namespace android
