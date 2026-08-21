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

#pragma once

#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <optional>
#include <span>
#include <vector>

#include <android-base/unique_fd.h>
#include <log/log.h>

namespace android {
namespace bpf {

using android::base::unique_fd;
using std::optional;
using std::span;
using std::vector;

class ElfObject {
    void* base;
    size_t size;
    const Elf64_Ehdr* eh;
    span<const char> bytes;
    span<const Elf64_Shdr> sh;
    span<const char> strtab;
    span<const Elf64_Sym> symtab;
    vector<Elf64_Sym> sortedSymtab;

  public:
    const char * const path;

    ElfObject(const char* elfPath, bool sameDevice = true) : base(MAP_FAILED), size(0), eh(nullptr), path(elfPath) {
        unique_fd fd(open(path, O_RDONLY | O_CLOEXEC));
        if (fd < 0) {
            ALOGE("open(%s) failed: %s", path, strerror(errno));
            abort();
        }
        struct stat st;
        if (fstat(fd, &st) < 0) {
            ALOGE("fstat(%s) failed: %s", path, strerror(errno));
            abort();
        }

        if (sameDevice) {
            static const dev_t self_dev = []() {
                struct stat self_st;
                if (stat("/proc/self/exe", &self_st) < 0) {
                    ALOGE("stat(/proc/self/exe) failed: %s", strerror(errno));
                    abort();
                }
                return self_st.st_dev;
            }();

            if (st.st_dev != self_dev) {
                ALOGE("file %s is on device %llu, while we are on device %llu",
                      path, (unsigned long long)st.st_dev, (unsigned long long)self_dev);
                abort();
            }
        }

        size = static_cast<size_t>(st.st_size);
        if (size < sizeof(Elf64_Ehdr)) {
            ALOGE("file %s too small: %zu", path, size);
            abort();
        }
        base = mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0);
        if (base == MAP_FAILED) {
            ALOGE("mmap(%s) failed: %s", path, strerror(errno));
            abort();
        }
        eh = (const Elf64_Ehdr*)base;
        bytes = {(const char*)base, size};

        if (eh->e_shoff + eh->e_shnum * eh->e_shentsize > size) {
            ALOGE("file %s shdr table beyond file size", path);
            abort();
        }
        if (eh->e_shentsize != sizeof(Elf64_Shdr)) {
            ALOGE("file %s shdr entry size mismatch", path);
            abort();
        }
        sh = {(const Elf64_Shdr*)((char*)base + eh->e_shoff), eh->e_shnum};
        strtab = getSectionByIdx(eh->e_shstrndx);
        if (!readSectionByType(SHT_SYMTAB, symtab)) {
            ALOGE("file %s symtab not found", path);
            abort();
        }
        sortedSymtab.assign(symtab.begin(), symtab.end());
        std::sort(sortedSymtab.begin(), sortedSymtab.end(), symCompare);
    }

    ~ElfObject() {
        if (base != MAP_FAILED) munmap(base, size);
    }

    const Elf64_Ehdr & EH() const { return *eh; }

    auto SHsize() const { return sh.size(); }

    // UB if idx > SHsize()
    const Elf64_Shdr & SH(unsigned idx) const { return sh[idx]; }

    // Get a span pointing to a section by its index
    template <typename T = char>
    span<const T> getSectionByIdx(unsigned id) const {
        if (id >= sh.size()) return {};
        const auto& s = sh[id];
        if (s.sh_offset > size || s.sh_size > size - s.sh_offset) return {};
        if (s.sh_size % sizeof(T)) abort();
        return {reinterpret_cast<const T*>(bytes.data() + s.sh_offset),
                static_cast<size_t>(s.sh_size / sizeof(T))};
    }

    // Get string from offset in strtab.
    // This is safe because ELF string tables are null-terminated, and we have
    // verified above that the ELF file is a trusted file from our own filesystem.
    const char* getStr(unsigned off) const {
        if (off >= strtab.size()) return nullptr;
        return strtab.data() + off;
    }

    // Reads a full section by name - example to get the GPL license
    template <typename T>
    bool readSectionByName(const char* name, span<const T>& data) const {
        for (unsigned i = 0; i < sh.size(); i++) {
            const char* secname = getStr(sh[i].sh_name);
            if (!secname) continue;

            if (!strcmp(secname, name)) {
                data = getSectionByIdx<T>(i);
                if (data.empty() && sh[i].sh_size > 0) return false;
                return true;
            }
        }
        data = {};
        return true;
    }

    template <typename T>
    bool readSectionByType(unsigned type, span<const T>& data) const {
        for (unsigned i = 0; i < sh.size(); i++) {
            if (sh[i].sh_type != type) continue;

            data = getSectionByIdx<T>(i);
            if (data.empty() && sh[i].sh_size > 0) return false;
            return true;
        }
        return false;
    }

    static bool symCompare(Elf64_Sym a, Elf64_Sym b) {
        return (a.st_value < b.st_value);
    }

    bool getSectionSymNames(const char* const sectionName, vector<const char*>& names,
                           optional<unsigned> symbolType = std::nullopt) const {
        // Get index of section
        int sec_idx = -1;
        for (unsigned i = 0; i < sh.size(); i++) {
            const char* name = getStr(sh[i].sh_name);
            if (!name) return false;

            if (!strcmp(sectionName, name)) {
                sec_idx = i;
                break;
            }
        }

        // No section found with matching name
        if (sec_idx == -1) {
            ALOGW("No %s section could be found in elf object", sectionName);
            return false;
        }

        for (unsigned i = 0; i < sortedSymtab.size(); i++) {
            if (symbolType.has_value() && ELF_ST_TYPE(sortedSymtab[i].st_info) != symbolType) continue;

            if (sortedSymtab[i].st_shndx == sec_idx) {
                const char* s = getStr(sortedSymtab[i].st_name);
                if (!s) return false;
                names.push_back(s);
            }
        }

        return true;
    }

    const char* getSymNameByIdx(unsigned index) const {
        if (index >= symtab.size()) return nullptr;
        return getStr(symtab[index].st_name);
    }

    // sym.st_value is an Elf64_Addr (u64), however we don't need to support huge ELF objects
    int getSymOffsetByName(const char *name) const {
        for (const auto& sym : symtab) {
            const char* s = getStr(sym.st_name);
            if (!s) continue;
            if (!strcmp(s, name)) return sym.st_value;
        }
        return -1;  // not found
    }
};

}  // namespace bpf
}  // namespace android
