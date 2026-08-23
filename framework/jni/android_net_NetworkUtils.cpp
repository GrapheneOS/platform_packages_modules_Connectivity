/*
 * Copyright 2020, The Android Open Source Project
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

#define LOG_TAG "NetworkUtils"

#include <android/file_descriptor_jni.h>
#include <android/multinetwork.h>
#include <linux/filter.h>
#include <linux/tcp.h>
#include <netinet/in.h>
#include <string.h>

#include <DnsProxydProtocol.h> // NETID_USE_LOCAL_NAMESERVERS
#include <bpf/BpfClassic.h>
#include <bpf/KernelUtils.h>
#include <nativehelper/JNIPlatformHelp.h>
#include <nativehelper/ScopedPrimitiveArray.h>
#include <utils/Log.h>

#include "jni.h"

#define NETUTILS_PKG_NAME "android/net/NetworkUtils"

namespace android {

constexpr int MAXPACKETSIZE = 8 * 1024;

static jclass class_Network = nullptr;
static jmethodID method_fromNetworkHandle = nullptr;
static jclass class_DnsResponse = nullptr;
static jmethodID ctor_DnsResponse = nullptr;
static jclass class_TcpRepairWindow = nullptr;
static jmethodID ctor_TcpRepairWindow = nullptr;

static inline jclass FindClassOrDie(JNIEnv* env, const char* class_name) {
    jclass clazz = env->FindClass(class_name);
    LOG_ALWAYS_FATAL_IF(clazz == NULL, "Unable to find class %s", class_name);
    return clazz;
}

template <typename T>
static inline T MakeGlobalRefOrDie(JNIEnv* env, T in) {
    jobject res = env->NewGlobalRef(in);
    LOG_ALWAYS_FATAL_IF(res == NULL, "Unable to create global reference.");
    return static_cast<T>(res);
}

static void android_net_utils_attachDropAllBPFFilter(JNIEnv *env, jclass clazz, jobject javaFd)
{
    static struct sock_filter filter_code[] = {
        BPF_REJECT,
    };
    static const struct sock_fprog filter = {
        sizeof(filter_code) / sizeof(filter_code[0]),
        filter_code,
    };

    int fd = AFileDescriptor_getFd(env, javaFd);
    if (setsockopt(fd, SOL_SOCKET, SO_ATTACH_FILTER, &filter, sizeof(filter)) != 0) {
        jniThrowExceptionFmt(env, "java/net/SocketException",
                "setsockopt(SO_ATTACH_FILTER): %s", strerror(errno));
    }
}

static void android_net_utils_detachBPFFilter(JNIEnv *env, jclass clazz, jobject javaFd)
{
    int optval_ignored = 0;
    int fd = AFileDescriptor_getFd(env, javaFd);
    if (setsockopt(fd, SOL_SOCKET, SO_DETACH_FILTER, &optval_ignored, sizeof(optval_ignored)) !=
        0) {
        jniThrowExceptionFmt(env, "java/net/SocketException",
                "setsockopt(SO_DETACH_FILTER): %s", strerror(errno));
    }
}

static jboolean android_net_utils_bindProcessToNetworkHandle(JNIEnv *env, jclass clazz,
        jlong netHandle)
{
    return (jboolean) !android_setprocnetwork(netHandle);
}

static jlong android_net_utils_getBoundNetworkHandleForProcess(JNIEnv *env, jclass clazz)
{
    net_handle_t network;
    if (android_getprocnetwork(&network) != 0) {
        jniThrowExceptionFmt(env, "java/lang/IllegalStateException",
                "android_getprocnetwork(): %s", strerror(errno));
        return NETWORK_UNSPECIFIED;
    }
    return (jlong) network;
}

static jboolean android_net_utils_bindProcessToNetworkForHostResolutionHandle(JNIEnv *env, jclass clazz,
        jlong netHandle)
{
    return (jboolean) !android_setprocdns(netHandle);
}

static jint android_net_utils_bindSocketToNetworkHandle(JNIEnv *env, jclass clazz, jobject javaFd,
                                                  jlong netHandle) {
    return android_setsocknetwork(netHandle, AFileDescriptor_getFd(env, javaFd));
}

static jobject android_net_utils_resNetworkQuery(JNIEnv *env, jclass clazz, jlong netHandle,
        jstring dname, jint ns_class, jint ns_type, jint flags) {
    const jsize javaCharsCount = env->GetStringLength(dname);
    const jsize byteCountUTF8 = env->GetStringUTFLength(dname);

    // Only allow dname which could be simply formatted to UTF8.
    // In native layer, res_mkquery would re-format the input char array to packet.
    char queryname[byteCountUTF8 + 1];
    memset(queryname, 0, (byteCountUTF8 + 1) * sizeof(char));

    env->GetStringUTFRegion(dname, 0, javaCharsCount, queryname);
    int fd = android_res_nquery(netHandle, queryname, ns_class, ns_type, flags);

    if (fd < 0) {
        jniThrowErrnoException(env, "resNetworkQuery", -fd);
        return nullptr;
    }

    return jniCreateFileDescriptor(env, fd);
}

static jobject android_net_utils_resNetworkSend(JNIEnv *env, jclass clazz, jlong netHandle,
        jbyteArray msg, jint msgLen, jint flags) {
    ScopedByteArrayRO data(env, msg);
    if (data.get() == nullptr) {
        return nullptr;
    }
    int fd = android_res_nsend(netHandle, reinterpret_cast<const uint8_t*>(data.get()), msgLen, flags);

    if (fd < 0) {
        jniThrowErrnoException(env, "resNetworkSend", -fd);
        return nullptr;
    }

    return jniCreateFileDescriptor(env, fd);
}

static jobject android_net_utils_resNetworkResult(JNIEnv *env, jclass clazz, jobject javaFd) {
    int fd = AFileDescriptor_getFd(env, javaFd);
    int rcode;
    uint8_t buf[MAXPACKETSIZE] = {0};

    int res = android_res_nresult(fd, &rcode, buf, MAXPACKETSIZE);
    jniSetFileDescriptorOfFD(env, javaFd, -1);
    if (res < 0) {
        jniThrowErrnoException(env, "resNetworkResult", -res);
        return nullptr;
    }

    jbyteArray answer = env->NewByteArray(res);
    if (answer == nullptr) {
        jniThrowErrnoException(env, "resNetworkResult", ENOMEM);
        return nullptr;
    } else {
        env->SetByteArrayRegion(answer, 0, res, reinterpret_cast<jbyte*>(buf));
    }

    return env->NewObject(class_DnsResponse, ctor_DnsResponse, answer, rcode);
}

static void android_net_utils_resNetworkCancel(JNIEnv *env, jclass clazz, jobject javaFd) {
    int fd = AFileDescriptor_getFd(env, javaFd);
    android_res_cancel(fd);
    jniSetFileDescriptorOfFD(env, javaFd, -1);
}

static jobject android_net_utils_getDnsNetwork(JNIEnv *env, jclass clazz) {
    net_handle_t dnsNetHandle = NETWORK_UNSPECIFIED;
    if (int res = android_getprocdns(&dnsNetHandle) < 0) {
        jniThrowErrnoException(env, "getDnsNetwork", -res);
        return nullptr;
    }

    return env->CallStaticObjectMethod(class_Network, method_fromNetworkHandle,
            static_cast<jlong>(dnsNetHandle));
}

static jobject android_net_utils_getTcpRepairWindow(JNIEnv *env, jclass clazz, jobject javaFd) {
    if (javaFd == NULL) {
        jniThrowNullPointerException(env, NULL);
        return NULL;
    }

    int fd = AFileDescriptor_getFd(env, javaFd);
    struct tcp_repair_window trw = {};
    socklen_t size = sizeof(trw);

    // Obtain the parameters of the TCP repair window.
    int rc = getsockopt(fd, IPPROTO_TCP, TCP_REPAIR_WINDOW, &trw, &size);
    if (rc == -1) {
        jniThrowErrnoException(env, "getsockopt : TCP_REPAIR_WINDOW", errno);
        return NULL;
    }

    struct tcp_info tcpinfo = {};
    socklen_t tcpinfo_size = sizeof(tcp_info);

    // Obtain the window scale from the tcp info structure. This contains a scale factor that
    // should be applied to the window size.
    rc = getsockopt(fd, IPPROTO_TCP, TCP_INFO, &tcpinfo, &tcpinfo_size);
    if (rc == -1) {
        jniThrowErrnoException(env, "getsockopt : TCP_INFO", errno);
        return NULL;
    }

    return env->NewObject(class_TcpRepairWindow, ctor_TcpRepairWindow, trw.snd_wl1, trw.snd_wnd,
            trw.max_window, trw.rcv_wnd, trw.rcv_wup, tcpinfo.tcpi_rcv_wscale);
}

static void android_net_utils_setsockoptBytes(JNIEnv *env, jclass clazz, jobject javaFd,
        jint level, jint option, jbyteArray javaBytes) {
    int sock = AFileDescriptor_getFd(env, javaFd);
    ScopedByteArrayRO value(env, javaBytes);
    if (setsockopt(sock, level, option, value.get(), value.size()) != 0) {
        jniThrowErrnoException(env, "setsockoptBytes", errno);
    }
}

static jboolean android_net_utils_isKernel64Bit(JNIEnv *env, jclass clazz) {
    return bpf::isKernel64Bit();
}

static jboolean android_net_utils_isKernelX86(JNIEnv *env, jclass clazz) {
    return bpf::isX86();
}

static jlong android_net_utils_getSocketCookie(JNIEnv *env, jclass clazz,
                                               jobject javaFd) {
    int sock = AFileDescriptor_getFd(env, javaFd);
    uint64_t cookie = 0;
    socklen_t cookie_len = sizeof(cookie);
    if (getsockopt(sock, SOL_SOCKET, SO_COOKIE, &cookie, &cookie_len)) {
        // Failure is almost certainly either EBADF or ENOTSOCK
        jniThrowErrnoException(env, "getSocketCookie", errno);
    } else if (cookie_len != sizeof(cookie)) {
        // This probably cannot actually happen, but...
        jniThrowErrnoException(env, "getSocketCookie", 523); // EBADCOOKIE
    }
    return static_cast<jlong>(cookie);
}

// ----------------------------------------------------------------------------

/*
 * JNI registration.
 */
// clang-format off
static const JNINativeMethod gNetworkUtilMethods[] = {
    /* name, signature, funcPtr */
    { "bindProcessToNetworkHandle", "(J)Z", (void*) android_net_utils_bindProcessToNetworkHandle },
    { "getBoundNetworkHandleForProcess", "()J", (void*) android_net_utils_getBoundNetworkHandleForProcess },
    { "bindProcessToNetworkForHostResolutionHandle", "(J)Z", (void*) android_net_utils_bindProcessToNetworkForHostResolutionHandle },
    { "bindSocketToNetworkHandle", "(Ljava/io/FileDescriptor;J)I", (void*) android_net_utils_bindSocketToNetworkHandle },
    { "attachDropAllBPFFilter", "(Ljava/io/FileDescriptor;)V", (void*) android_net_utils_attachDropAllBPFFilter },
    { "detachBPFFilter", "(Ljava/io/FileDescriptor;)V", (void*) android_net_utils_detachBPFFilter },
    { "getTcpRepairWindow", "(Ljava/io/FileDescriptor;)Landroid/net/connectivity/android/net/TcpRepairWindow;", (void*) android_net_utils_getTcpRepairWindow },
    { "resNetworkSend", "(J[BII)Ljava/io/FileDescriptor;", (void*) android_net_utils_resNetworkSend },
    { "resNetworkQuery", "(JLjava/lang/String;III)Ljava/io/FileDescriptor;", (void*) android_net_utils_resNetworkQuery },
    { "resNetworkResult", "(Ljava/io/FileDescriptor;)Landroid/net/DnsResolver$DnsResponse;", (void*) android_net_utils_resNetworkResult },
    { "resNetworkCancel", "(Ljava/io/FileDescriptor;)V", (void*) android_net_utils_resNetworkCancel },
    { "getDnsNetwork", "()Landroid/net/Network;", (void*) android_net_utils_getDnsNetwork },
    { "setsockoptBytes", "(Ljava/io/FileDescriptor;II[B)V",
    (void*) android_net_utils_setsockoptBytes},
    { "isKernel64Bit", "()Z", (void*) android_net_utils_isKernel64Bit },
    { "isKernelX86", "()Z", (void*) android_net_utils_isKernelX86 },
    { "getSocketCookie", "(Ljava/io/FileDescriptor;)J", (void*) android_net_utils_getSocketCookie },
};
// clang-format on

extern "C" jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv *env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        ALOGE("GetEnv failed");
        return JNI_ERR;
    }

    if (jniRegisterNativeMethods(env, NETUTILS_PKG_NAME, gNetworkUtilMethods,
                                 NELEM(gNetworkUtilMethods)) < 0) {
        return JNI_ERR;
    }

    class_Network = MakeGlobalRefOrDie(env, FindClassOrDie(env, "android/net/Network"));
    method_fromNetworkHandle = env->GetStaticMethodID(class_Network, "fromNetworkHandle",
            "(J)Landroid/net/Network;");
    LOG_ALWAYS_FATAL_IF(method_fromNetworkHandle == nullptr,
            "Unable to find static method fromNetworkHandle in android/net/Network");

    class_DnsResponse = MakeGlobalRefOrDie(env, FindClassOrDie(env, "android/net/DnsResolver$DnsResponse"));
    ctor_DnsResponse = env->GetMethodID(class_DnsResponse, "<init>", "([BI)V");
    LOG_ALWAYS_FATAL_IF(ctor_DnsResponse == nullptr,
            "Unable to find constructor in android/net/DnsResolver$DnsResponse");

    class_TcpRepairWindow = MakeGlobalRefOrDie(
            env, FindClassOrDie(env, "android/net/connectivity/android/net/TcpRepairWindow"));
    ctor_TcpRepairWindow = env->GetMethodID(class_TcpRepairWindow, "<init>", "(IIIIII)V");
    LOG_ALWAYS_FATAL_IF(ctor_TcpRepairWindow == nullptr,
            "Unable to find constructor in android/net/connectivity/android/net/TcpRepairWindow");

    return JNI_VERSION_1_6;
}

}; // namespace android
