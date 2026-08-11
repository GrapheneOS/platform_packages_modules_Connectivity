/*
 * Copyright (C) 2017 The Android Open Source Project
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

#pragma once

#include <errno.h>
#include <linux/if_ether.h>
#include <net/if.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/system_properties.h>
#include <sys/utsname.h>

#include <algorithm>
#include <log/log.h>

#include "KernelUtils.h"

namespace android {
namespace bpf {

static inline bool getIsCuttlefish() {
    char value[PROP_VALUE_MAX] = {};
    if (__system_property_get("ro.product.board", value) < 1) return false;
    return !strcmp(value, "cutf");
}

const bool isCuttlefish = getIsCuttlefish();

static inline bool getIsDesktop() {
    char value[PROP_VALUE_MAX] = {};
    if (__system_property_get("ro.boot.hardware", value) < 1) return false;
    return !strcmp(value, "android-desktop");
}

const bool isDesktop = getIsDesktop();

static inline bool hasGSM() {
    static char ph[PROP_VALUE_MAX] = {};
    static bool gsm = (__system_property_get("gsm.current.phone-type", ph) > 0) && (ph[0] != '\0');
    static bool logged = false;
    if (!logged) {
        logged = true;
        ALOGI("hasGSM(gsm.current.phone-type='%s'): %s", ph, gsm ? "true" : "false");
    }
    return gsm;
}

static inline bool isTV() {
    if (hasGSM()) return false;  // TVs don't do GSM

    static char key[PROP_VALUE_MAX] = {};
    static bool tv = (__system_property_get("ro.oem.key1", key) >= 5) && !strncmp(key, "ATV00", 5);
    static bool logged = false;
    if (!logged) {
        logged = true;
        ALOGI("isTV(ro.oem.key1='%s'): %s.", key, tv ? "true" : "false");
    }
    return tv;
}

static inline bool isWear() {
    static char wearSdkStr[PROP_VALUE_MAX] = {};
    static int wearSdkInt = (__system_property_get("ro.cw_build.wear_sdk.version", wearSdkStr) > 0)
                                    ? atoi(wearSdkStr)
                                    : 0;
    static char buildChars[PROP_VALUE_MAX] = {};
    static bool watch = []() {
        if (__system_property_get("ro.build.characteristics", buildChars) > 0) {
            char buf[PROP_VALUE_MAX] = {};
            memcpy(buf, buildChars, sizeof(buf));
            char* saveptr = nullptr;
            for (char* tok = strtok_r(buf, ",", &saveptr); tok;
                 tok = strtok_r(nullptr, ",", &saveptr)) {
                if (!strcmp(tok, "watch")) return true;
            }
        }
        return false;
    }();
    static bool wear = (wearSdkInt > 0) || watch;
    static bool logged = false;
    if (!logged) {
        logged = true;
        ALOGI("isWear(ro.cw_build.wear_sdk.version=%d[%s] ro.build.characteristics='%s'): %s",
              wearSdkInt, wearSdkStr, buildChars, wear ? "true" : "false");
    }
    return wear;
}

static inline int get_api_level_full() {
    // This fetches/parses 'ro.build.version.sdk' system property.
    const int api_level = android_get_device_api_level();
    // Before Baklava/25Q2 there is no 'sdk_full'
    if (api_level < 36) return api_level * 100;  // 3x -> 3x00

    // Fetch and parse the 'sdk_full' system property.
    char value[PROP_VALUE_MAX] = {};
    if (__system_property_get("ro.build.version.sdk_full", value) < 1) abort();
    int major, minor;
    if (sscanf(value, "%d.%d", &major, &minor) != 2) abort();
    if (major < 36 || minor < 0 || minor > 9) abort();
    const int api_level_full = major * 100 + minor * 10;  // 3x.y -> 3xy0

    // Fetch and parse our platform provided .rc file - this provides quarterly info as well
    FILE * f = fopen("/system/etc/init/netbpfload.rc", "re");
    if (!f) abort();
    int y, q, a, b, c;
    if (fscanf(f, "# %d %d %d %d %d #", &y, &q, &a, &b, &c) != 5) abort();
    if (a < 36 || b < 0 || b > 9 || c < 0 || c > 4) abort();
    fclose(f);
    const int api_level_fuller = a * 100 + b * 10 + c * 2;  // 3x.y.z -> 3xy[2z]

    char codename[PROP_VALUE_MAX] = {};
    const bool unreleased = (__system_property_get("ro.build.version.codename", codename) > 0) &&
                            strcmp(codename, "REL") != 0;
    int rv = std::max(api_level_fuller, api_level_full) + unreleased;

    // no extra magic on RELeased builds
    if (!unreleased) return rv;

    // this should return one of user/userdebug/eng, if not return what we already have
    if (__system_property_get("ro.build.type", value) < 1) return rv;

    // no extra magic on user builds, besides they don't include the symlink anyway
    if (!strcmp(value, "user")) return rv;

    // OK, we know we have an unreleased !user (ie. debuggable, userdebug/eng) build
    char src_apex[16] = {};
    // man readlink: Upon success, readlink() returns count of bytes placed in the buffer.
    // Otherwise, it shall return a value of -1, leave buffer unchanged, and set errno.
    int res = readlink("/system/etc/source_apex_version", src_apex, sizeof(src_apex) - 1);
    if (res < 0) return rv;  // symlink missing?
    src_apex[res] = 0; // forcibly NUL terminate, safe since sizeof-1 above

    // to continue version must match current value from netbpfload.rc + unreleased flag.
    if (rv != 3721) return rv;  // 3721 is 37.2.0 unreleased

    int val = atoi(src_apex);
    if (val % 100000 != 99999) return rv;  // builds from source end in five 9s
    val /= 100000;  // leaves us with the first 4 digits
    if (val >= 4000) return rv;  // ignore ridiculously large values

    // platform/system reported value of RELEASE_DEFAULT_UPDATABLE_MODULE_VERSION at build time
    // (based on observation, starts at major sdk * 100 + 3, and goes up by 5 per month)
    if (val >= 3800) return 3801; // 27Q2 - Android 18,      D
    if (val >= 3743) return 3723; // 27Q1 - Android 17 QPR3, C2+, Feb QPR
    // (val >= 3728) return 3721; // 26Q4 - Android 17 QPR2, C2,  Nov QPR
    // (val >= 3718) return 3711; // 26Q3 - Android 17 QPR1, C1,  Sep QPR
    // (val >= 3703) return 3701; // 26Q2 - Android 17,      C,   Jun

    return rv;
}

const int api_level_full = get_api_level_full();

const bool isAtLeastS    = (api_level_full >= 3100);  // 31
                                                      // 32 is Sv2
const bool isAtLeastT    = (api_level_full >= 3300);  // 33
const bool isAtLeastU    = (api_level_full >= 3400);  // 34
const bool isAtLeastV    = (api_level_full >= 3500);  // 35
const bool isAtLeast25Q2 = (api_level_full >= 3600);  // 36.0
const bool isAtLeast25Q4 = (api_level_full >= 3610);  // 36.1
const bool isAtLeast26Q2 = (api_level_full >= 3700);  // 37.0
const bool isAtLeast26Q3 = (api_level_full >= 3710);  // 37.1
const bool isAtLeast26Q4 = (api_level_full >= 3720);  // 37.2
const bool isAtLeast27Q1 = (api_level_full >= 3722);  // 37.2+
const bool isAtLeast27Q2 = (api_level_full >= 3800);  // 38.0

// See kernel's net/core/sock_diag.c __sock_gen_cookie()
// the implementation of which guarantees 0 will never be returned,
// primarily because 0 is used to mean not yet initialized,
// and socket cookies are only assigned on first fetch.
constexpr const uint64_t NONEXISTENT_COOKIE = 0;

static inline uint64_t getSocketCookie(int sockFd) {
    uint64_t sock_cookie;
    socklen_t cookie_len = sizeof(sock_cookie);
    if (getsockopt(sockFd, SOL_SOCKET, SO_COOKIE, &sock_cookie, &cookie_len)) {
        // Failure is almost certainly either EBADF or ENOTSOCK
        const int err = errno;
        ALOGE("Failed to get socket cookie: %s\n", strerror(err));
        errno = err;
        return NONEXISTENT_COOKIE;
    }
    if (cookie_len != sizeof(sock_cookie)) {
        // This probably cannot actually happen, but...
        ALOGE("Failed to get socket cookie: len %d != 8\n", (int)cookie_len);
        errno = 523; // EBADCOOKIE: kernel internal, seems reasonable enough...
        return NONEXISTENT_COOKIE;
    }
    return sock_cookie;
}

static inline int setrlimitForTest() {
    // Set the memory rlimit for the test process if the default MEMLOCK rlimit is not enough.
    struct rlimit limit = {
            .rlim_cur = 1073741824,  // 1 GiB
            .rlim_max = 1073741824,  // 1 GiB
    };
    const int res = setrlimit(RLIMIT_MEMLOCK, &limit);
    if (res) ALOGE("Failed to set the default MEMLOCK rlimit: %s", strerror(errno));
    return res;
}

}  // namespace bpf
}  // namespace android
