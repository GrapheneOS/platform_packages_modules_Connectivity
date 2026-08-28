/*
 * Copyright (C) 2018 The Android Open Source Project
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

#include <string>

#include <arpa/inet.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <linux/inet_diag.h>
#include <linux/sock_diag.h>
#include <net/if.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>

#include <gtest/gtest.h>

#include <cutils/qtaguid.h>

#include "bpf/BpfMap.h"
#include "bpf/BpfUtils.h"
#include "bpf/KernelUtils.h"
#include "netd.h"
#include <android-base/stringprintf.h>
#include <android-base/unique_fd.h>

using android::base::Result;
using android::base::unique_fd;

#define IGNORE_BEFORE_26Q2                                                                         \
    do {                                                                                           \
        if (!android::bpf::isAtLeast26Q2) GTEST_SKIP() << "Test requires 26Q2";                    \
    } while (0)

#define REQUIRE_KERNEL_6_1                                                                         \
    do {                                                                                           \
        if (!isAtLeastKernelVersion(6, 1)) GTEST_SKIP() << "Test requires kernel 6.1+";            \
    } while (0)

#define EXPECT_BETWEEN(lower, x, upper)                                                            \
    EXPECT_LE((lower), (x)) << (x) << " not between " << (lower) << " and " << (upper);            \
    EXPECT_LE((x), (upper)) << (x) << " not between " << (lower) << " and " << (upper);

namespace android {
namespace bpf {

// Use the upper limit of uid to avoid conflict with real app uids. We can't use UID_MAX because
// it's -1, which is INVALID_UID.
constexpr uid_t TEST_UID = UID_MAX - 1;
constexpr uint32_t TEST_TAG = 42;
constexpr uint64_t kMillisInNanos = 1'000'000ULL;
constexpr uint64_t kSecsInNanos = 1'000'000'000ULL;

uint64_t getBootTimeNanos() {
    struct timespec ts = {};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return ts.tv_sec * kSecsInNanos + ts.tv_nsec;
}

class BpfBasicTest : public ::testing::Test {
  protected:
    BpfBasicTest() {}
};

TEST_F(BpfBasicTest, TestTagSocket) {
    BpfMapRO<uint64_t, UidTagValue> cookieTagMap(COOKIE_TAG_MAP_PATH);
    ASSERT_TRUE(cookieTagMap.isValid());
    int sock = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
    ASSERT_LE(0, sock);
    uint64_t cookie = getSocketCookie(sock);
    ASSERT_NE(NONEXISTENT_COOKIE, cookie);
    ASSERT_EQ(0, qtaguid_tagSocket(sock, TEST_TAG, TEST_UID));
    Result<UidTagValue> tagResult = cookieTagMap.readValue(cookie);
    ASSERT_RESULT_OK(tagResult);
    ASSERT_EQ(TEST_UID, tagResult.value().uid);
    ASSERT_EQ(TEST_TAG, tagResult.value().tag);
    ASSERT_EQ(0, qtaguid_untagSocket(sock));
    tagResult = cookieTagMap.readValue(cookie);
    ASSERT_FALSE(tagResult.ok());
    ASSERT_EQ(ENOENT, tagResult.error().code());
}

TEST_F(BpfBasicTest, TestCloseSocketWithoutUntag) {
    BpfMapRO<uint64_t, UidTagValue> cookieTagMap(COOKIE_TAG_MAP_PATH);
    ASSERT_TRUE(cookieTagMap.isValid());
    int sock = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
    ASSERT_LE(0, sock);
    uint64_t cookie = getSocketCookie(sock);
    ASSERT_NE(NONEXISTENT_COOKIE, cookie);
    ASSERT_EQ(0, qtaguid_tagSocket(sock, TEST_TAG, TEST_UID));
    Result<UidTagValue> tagResult = cookieTagMap.readValue(cookie);
    ASSERT_RESULT_OK(tagResult);
    ASSERT_EQ(TEST_UID, tagResult.value().uid);
    ASSERT_EQ(TEST_TAG, tagResult.value().tag);
    ASSERT_EQ(0, close(sock));
    // Check map periodically until sk destroy handler have done its job.
    for (int i = 0; i < 1000; i++) {
        usleep(5000);  // 5ms
        tagResult = cookieTagMap.readValue(cookie);
        if (!tagResult.ok()) {
            ASSERT_EQ(ENOENT, tagResult.error().code());
            return;
        }
    }
    FAIL() << "socket tag still exist after 5s";
}

TEST_F(BpfBasicTest, TestTcpConnectTimestamps) {
    IGNORE_BEFORE_26Q2;
    REQUIRE_KERNEL_6_1;

    BpfMapRO<int, SkStorageValue> skStorageMap(BPF_NETD_PATH "map_netd_sk_storage");
    ASSERT_TRUE(skStorageMap.isValid());

    // 1. Create clientSock1 and check that BPF socket storage timestamps are zero-initialized.
    unique_fd clientSock1(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, clientSock1.get());

    Result<SkStorageValue> skv = skStorageMap.readValue(clientSock1.get());
    ASSERT_RESULT_OK(skv);
    EXPECT_EQ(0ULL, skv.value().tcp_syn_sent_timestamp_ns);
    EXPECT_EQ(0ULL, skv.value().tcp_connect_duration_ns);

    // 2. Create and bind server socket without calling listen() to ensure
    // ECONNREFUSED on that port.
    unique_fd serverSock(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, serverSock.get());

    struct sockaddr_in6 addr = {
        .sin6_family = AF_INET6,
        .sin6_port = 0,
        .sin6_addr = in6addr_loopback,
    };
    ASSERT_EQ(0, bind(serverSock.get(), (struct sockaddr *)&addr, sizeof(addr)));

    socklen_t len = sizeof(addr);
    ASSERT_EQ(0, getsockname(serverSock.get(), (struct sockaddr *)&addr, &len));

    // 3. Connect clientSock1 to the server port, expecting ECONNREFUSED.
    uint64_t before_ns = getBootTimeNanos();
    int ret = connect(clientSock1.get(), (struct sockaddr *)&addr, sizeof(addr));
    uint64_t after_ns = getBootTimeNanos();
    ASSERT_EQ(-1, ret);
    ASSERT_EQ(ECONNREFUSED, errno);

    // 4. Check clientSock1 socket storage has valid syn_sent timestamp and connect duration.
    skv = skStorageMap.readValue(clientSock1.get());
    ASSERT_RESULT_OK(skv);
    EXPECT_BETWEEN(before_ns, skv.value().tcp_syn_sent_timestamp_ns, after_ns);
    EXPECT_BETWEEN(0ULL, skv.value().tcp_connect_duration_ns, kMillisInNanos);

    // 5. Start listening on the server socket to allow successful connect.
    ASSERT_EQ(0, listen(serverSock.get(), 1));

    // 6. Create new clientSock2.
    unique_fd clientSock2(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, clientSock2.get());

    // 7. Connect clientSock2 to server port (expect success).
    before_ns = getBootTimeNanos();
    ret = connect(clientSock2.get(), (struct sockaddr *)&addr, sizeof(addr));
    after_ns = getBootTimeNanos();
    ASSERT_EQ(0, ret);

    // 8. Accept incoming connection on server side.
    unique_fd acceptedSock(accept(serverSock.get(), nullptr, nullptr));
    ASSERT_NE(-1, acceptedSock.get());

    // 9. Check clientSock2 socket storage connect timings.
    skv = skStorageMap.readValue(clientSock2.get());
    ASSERT_RESULT_OK(skv);
    EXPECT_BETWEEN(before_ns, skv.value().tcp_syn_sent_timestamp_ns, after_ns);
    EXPECT_BETWEEN(0ULL, skv.value().tcp_connect_duration_ns, kMillisInNanos);

    // 10. Check accepted server socket storage.
    skv = skStorageMap.readValue(acceptedSock.get());
    ASSERT_RESULT_OK(skv);
    EXPECT_NE(0ULL, skv.value().cookie);
    EXPECT_EQ((uint32_t)getuid(), skv.value().uid);
    EXPECT_EQ((uint32_t)getgid(), skv.value().gid);
    EXPECT_EQ((uint32_t)getpid(), skv.value().tgid);
    EXPECT_EQ(0ULL, skv.value().tcp_syn_sent_timestamp_ns);
    EXPECT_EQ(0ULL, skv.value().tcp_connect_duration_ns);
    EXPECT_TRUE(skv.value().l4s.enabled);
}

TEST_F(BpfBasicTest, TestTcpMultipleAcceptedSockets) {
    IGNORE_BEFORE_26Q2;
    REQUIRE_KERNEL_6_1;

    BpfMapRO<int, SkStorageValue> skStorageMap(BPF_NETD_PATH "map_netd_sk_storage");
    ASSERT_TRUE(skStorageMap.isValid());

    // Server socket listening on IPv6 loopback.
    unique_fd serverSock(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, serverSock.get());

    Result<SkStorageValue> srvSkv = skStorageMap.readValue(serverSock.get());
    ASSERT_RESULT_OK(srvSkv);
    EXPECT_NE(0ULL, srvSkv.value().cookie);

    struct sockaddr_in6 addr = {
        .sin6_family = AF_INET6,
        .sin6_port = 0,
        .sin6_addr = in6addr_loopback,
    };
    ASSERT_EQ(0, bind(serverSock.get(), (struct sockaddr *)&addr, sizeof(addr)));
    socklen_t len = sizeof(addr);
    ASSERT_EQ(0, getsockname(serverSock.get(), (struct sockaddr *)&addr, &len));
    ASSERT_EQ(0, listen(serverSock.get(), 10));

    // Connect client 1.
    unique_fd client1(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, client1.get());
    Result<SkStorageValue> cli1Skv = skStorageMap.readValue(client1.get());
    ASSERT_RESULT_OK(cli1Skv);
    EXPECT_NE(0ULL, cli1Skv.value().cookie);
    EXPECT_NE(srvSkv.value().cookie, cli1Skv.value().cookie);
    ASSERT_EQ(0, connect(client1.get(), (struct sockaddr *)&addr, sizeof(addr)));
    unique_fd accepted1(accept(serverSock.get(), nullptr, nullptr));
    ASSERT_NE(-1, accepted1.get());

    // Connect client 2.
    unique_fd client2(socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0));
    ASSERT_NE(-1, client2.get());
    Result<SkStorageValue> cli2Skv = skStorageMap.readValue(client2.get());
    ASSERT_RESULT_OK(cli2Skv);
    EXPECT_NE(0ULL, cli2Skv.value().cookie);
    EXPECT_NE(srvSkv.value().cookie, cli2Skv.value().cookie);
    ASSERT_EQ(0, connect(client2.get(), (struct sockaddr *)&addr, sizeof(addr)));
    unique_fd accepted2(accept(serverSock.get(), nullptr, nullptr));
    ASSERT_NE(-1, accepted2.get());

    Result<SkStorageValue> acc1Skv = skStorageMap.readValue(accepted1.get());
    ASSERT_RESULT_OK(acc1Skv);
    EXPECT_NE(0ULL, acc1Skv.value().cookie);
    EXPECT_NE(srvSkv.value().cookie, acc1Skv.value().cookie);
    EXPECT_EQ((uint32_t)getuid(), acc1Skv.value().uid);
    EXPECT_EQ(0ULL, acc1Skv.value().tcp_syn_sent_timestamp_ns);
    EXPECT_EQ(0ULL, acc1Skv.value().tcp_connect_duration_ns);
    EXPECT_TRUE(acc1Skv.value().l4s.enabled);

    Result<SkStorageValue> acc2Skv = skStorageMap.readValue(accepted2.get());
    ASSERT_RESULT_OK(acc2Skv);
    EXPECT_NE(0ULL, acc2Skv.value().cookie);
    EXPECT_NE(srvSkv.value().cookie, acc2Skv.value().cookie);
    EXPECT_EQ((uint32_t)getuid(), acc2Skv.value().uid);
    EXPECT_EQ(0ULL, acc2Skv.value().tcp_syn_sent_timestamp_ns);
    EXPECT_EQ(0ULL, acc2Skv.value().tcp_connect_duration_ns);
    EXPECT_TRUE(acc2Skv.value().l4s.enabled);

    // Each accepted connection must have its own unique cookie.
    EXPECT_NE(acc1Skv.value().cookie, acc2Skv.value().cookie);
    EXPECT_NE(acc1Skv.value().cookie, cli2Skv.value().cookie);
    EXPECT_NE(cli1Skv.value().cookie, acc2Skv.value().cookie);
    EXPECT_NE(cli1Skv.value().cookie, cli2Skv.value().cookie);
}
}
}
