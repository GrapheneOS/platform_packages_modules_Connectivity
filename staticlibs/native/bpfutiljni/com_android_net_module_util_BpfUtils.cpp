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

#include <android-base/unique_fd.h>
#include <android/file_descriptor_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/filter.h>
#include <linux/ipv6.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/ScopedLocalRef.h>
#include <nativehelper/jni_macros.h>
#include <nativehelper/scoped_utf_chars.h>
#include <net/if.h>
#include <netinet/ether.h>
#include <netinet/icmp6.h>
#include <string.h>
#include <sys/socket.h>

#include <bpf/BpfClassic.h>
#include "BpfSyscallWrappers.h"
#include "offload.h"

namespace android {
namespace bpf {

using base::unique_fd;

static jint com_android_net_module_util_BpfUtil_getProgramIdFromCgroup(JNIEnv *env,
        jclass clazz, jint type, jstring cgroupPath) {

    ScopedUtfChars dirPath(env, cgroupPath);
    unique_fd cg_fd(open(dirPath.c_str(), O_DIRECTORY | O_RDONLY | O_CLOEXEC));
    if (cg_fd == -1) {
        jniThrowExceptionFmt(env, "java/io/IOException",
                             "Failed to open the cgroup directory %s: %s",
                             dirPath.c_str(), strerror(errno));
        return -1;
    }

    int id = queryProgram(cg_fd, (bpf_attach_type) type);
    if (id < 0) {
        jniThrowExceptionFmt(env, "java/io/IOException",
                             "Failed to query bpf program %d at %s: %s",
                             type, dirPath.c_str(), strerror(errno));
        return -1;
    }
    return id;  // may return 0 meaning none
}

static void throwSocketException(JNIEnv *env, const char* msg, int error) {
    jniThrowExceptionFmt(env, "java/net/SocketException", "%s: %s", msg, strerror(error));
}

static void com_android_net_module_util_setupIcmpFilter(JNIEnv *env, jobject javaFd,
        uint32_t type) {
    sock_filter filter_code[] = {
        // Check header is ICMPv6.
        BPF_LOAD_IPV6_U8(nexthdr),
        BPF2_REJECT_IF_NOT_EQUAL(IPPROTO_ICMPV6),

        // Check ICMPv6 type.
        BPF_LOAD_NET_RELATIVE_U8(sizeof(ipv6hdr) + offsetof(icmp6_hdr, icmp6_type)),
        BPF2_REJECT_IF_NOT_EQUAL(type),

        BPF_ACCEPT,
    };

    const sock_fprog filter = {
        sizeof(filter_code) / sizeof(filter_code[0]),
        filter_code,
    };

    int fd = AFileDescriptor_getFd(env, javaFd);
    if (setsockopt(fd, SOL_SOCKET, SO_ATTACH_FILTER, &filter, sizeof(filter)) != 0) {
        throwSocketException(env, "setsockopt(SO_ATTACH_FILTER)", errno);
    }
}

static void com_android_net_module_util_setupNaSocket(JNIEnv *env, jclass clazz,
        jobject javaFd) {
    com_android_net_module_util_setupIcmpFilter(env, javaFd, ND_NEIGHBOR_ADVERT);
}

static void com_android_net_module_util_setupNsSocket(JNIEnv *env, jclass clazz,
        jobject javaFd) {
    com_android_net_module_util_setupIcmpFilter(env, javaFd, ND_NEIGHBOR_SOLICIT);
}

static void com_android_net_module_util_setupRaSocket(JNIEnv *env, jclass clazz,
        jobject javaFd, jint ifIndex) {
    static const int kLinkLocalHopLimit = 255;

    int fd = AFileDescriptor_getFd(env, javaFd);

    // Set an ICMPv6 filter that only passes Router Solicitations.
    struct icmp6_filter rs_only;
    ICMP6_FILTER_SETBLOCKALL(&rs_only);
    ICMP6_FILTER_SETPASS(ND_ROUTER_SOLICIT, &rs_only);
    socklen_t len = sizeof(rs_only);
    if (setsockopt(fd, IPPROTO_ICMPV6, ICMP6_FILTER, &rs_only, len) != 0) {
        throwSocketException(env, "setsockopt(ICMP6_FILTER)", errno);
        return;
    }

    // Set the multicast hoplimit to 255 (link-local only).
    int hops = kLinkLocalHopLimit;
    len = sizeof(hops);
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_HOPS, &hops, len) != 0) {
        throwSocketException(env, "setsockopt(IPV6_MULTICAST_HOPS)", errno);
        return;
    }

    // Set the unicast hoplimit to 255 (link-local only).
    hops = kLinkLocalHopLimit;
    len = sizeof(hops);
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, &hops, len) != 0) {
        throwSocketException(env, "setsockopt(IPV6_UNICAST_HOPS)", errno);
        return;
    }

    // Explicitly disable multicast loopback.
    int off = 0;
    len = sizeof(off);
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_LOOP, &off, len) != 0) {
        throwSocketException(env, "setsockopt(IPV6_MULTICAST_LOOP)", errno);
        return;
    }

    // Specify the IPv6 interface to use for outbound multicast.
    len = sizeof(ifIndex);
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_IF, &ifIndex, len) != 0) {
        throwSocketException(env, "setsockopt(IPV6_MULTICAST_IF)", errno);
        return;
    }

    // Bind to [::].
    const struct sockaddr_in6 sin6 = {
            .sin6_family = AF_INET6,
            .sin6_port = 0,
            .sin6_flowinfo = 0,
            .sin6_addr = IN6ADDR_ANY_INIT,
            .sin6_scope_id = 0,
    };
    auto sa = reinterpret_cast<const struct sockaddr *>(&sin6);
    len = sizeof(sin6);
    if (bind(fd, sa, len) != 0) {
        throwSocketException(env, "bind(IN6ADDR_ANY)", errno);
        return;
    }

    // Join the all-routers multicast group, ff02::2%index.
    struct ipv6_mreq all_rtrs = {
        .ipv6mr_multiaddr = {{{0xff,2,0,0,0,0,0,0,0,0,0,0,0,0,0,2}}},
        .ipv6mr_interface = ifIndex,
    };
    len = sizeof(all_rtrs);
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_JOIN_GROUP, &all_rtrs, len) != 0) {
        throwSocketException(env, "setsockopt(IPV6_JOIN_GROUP)", errno);
        return;
    }
}

static jobjectArray com_android_net_module_util_getBpfCounterNames(JNIEnv *env, jclass clazz) {
    size_t size = BPF_TETHER_ERR__MAX;
    jobjectArray ret = env->NewObjectArray(size, env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < size; i++) {
        env->SetObjectArrayElement(ret, i, env->NewStringUTF(bpf_tether_errors[i]));
    }
    return ret;
}

/*
 * JNI registration.
 */
static const JNINativeMethod gMethods[] = {
    /* name, signature, funcPtr */
    MAKE_JNI_NATIVE_METHOD_AUTOSIG(
            "native_getProgramIdFromCgroup",
            com_android_net_module_util_BpfUtil_getProgramIdFromCgroup),
    MAKE_JNI_NATIVE_METHOD(
            "setupNaSocket", "(Ljava/io/FileDescriptor;)V",
            com_android_net_module_util_setupNaSocket),
    MAKE_JNI_NATIVE_METHOD(
            "setupNsSocket", "(Ljava/io/FileDescriptor;)V",
            com_android_net_module_util_setupNsSocket),
    MAKE_JNI_NATIVE_METHOD(
            "setupRaSocket", "(Ljava/io/FileDescriptor;I)V",
            com_android_net_module_util_setupRaSocket),
    MAKE_JNI_NATIVE_METHOD(
            "getBpfCounterNames", "()[Ljava/lang/String;",
            com_android_net_module_util_getBpfCounterNames),
};

int register_com_android_net_module_util_BpfUtils(JNIEnv* env, char const* class_name) {
    return jniRegisterNativeMethods(env,
            class_name,
            gMethods, NELEM(gMethods));
}

}; // namespace bpf
}; // namespace android
