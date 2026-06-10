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

#pragma once

#include <android-base/result.h>
#include <android-base/unique_fd.h>
#include <linux/bpf.h>
#include <poll.h>
#include <sys/epoll.h>
#include <sys/mman.h>
#include <android/log.h>

#include "BpfSyscallWrappers.h"
#include "bpf/KernelUtils.h"

#include <atomic>

namespace android {
namespace bpf {

using android::base::ErrnoError;
using android::base::Result;
using android::base::unique_fd;

#if defined(__LP64__)
// 64-bit userspace: implies 64-bit kernel, thus mask is known at compile time,
// and masking with this value (which has all bits set) should thus entirely compile out.
constexpr
#endif
// unsigned long on a 64-bit kernel is 64-bits, while on a 32-bit one is 32-bits,
// using this mask allows unconditionally treating consumer/producer as 64-bit,
// provided we mask with it for any equality comparisons
const static inline uint64_t kernel_ulong_mask = isKernel64Bit() ? ~0uLL : 0xFFFFFFFFuLL;

static inline bool kernel_ulong_unequal(const uint64_t a, const uint64_t b) {
  return (a ^ b) & kernel_ulong_mask;
}

static inline bool kernel_ulong_equal(const uint64_t a, const uint64_t b) {
  return !kernel_ulong_unequal(a, b);
}

// BpfRingbufBase contains the non-templated functionality of BPF ring buffers.
class BpfRingbufBase {
 public:
  virtual ~BpfRingbufBase() {
    if (mConsumerPtr) munmap(mConsumerPtr, sizeof(*mConsumerPtr));
    if (mProducerPtr) munmap(const_cast<std::atomic_uint64_t*>(mProducerPtr), sizeof(*mProducerPtr));
    if (mDataPtr) munmap(mDataPtr, dataSize());
    mConsumerPtr = nullptr;
    mProducerPtr = nullptr;
    mDataPtr = nullptr;
  }

  bool isEmpty(void);
  bool discard(void);

  // returns !isEmpty() for convenience
  bool wait(int timeout_ms = -1);

  size_t maxCapacityBytes() const { return maxEntries(); }

  int epoll_ctl_add(int epfd, struct epoll_event *event) {
    return epoll_ctl(epfd, EPOLL_CTL_ADD, mRingFd.get(), event);
  }

  int epoll_ctl_mod(int epfd, struct epoll_event *event) {
    return epoll_ctl(epfd, EPOLL_CTL_MOD, mRingFd.get(), event);
  }

  int epoll_ctl_del(int epfd) {
    return epoll_ctl(epfd, EPOLL_CTL_DEL, mRingFd.get(), NULL);
  }

 protected:
  // Non-initializing constructor, used by Create.
  BpfRingbufBase(size_t value_size) : mValueSize(value_size) {}

  // Full construction that aborts on error (use Create/Init to handle errors).
  BpfRingbufBase(const char *path, size_t value_size)
    : mValueSize(value_size) {
    if (auto status = Init(path); !status.has_value()) {
      __android_log_print(ANDROID_LOG_ERROR, "BpfRingbuf", "BpfRingbuf init failed: %s",
                          status.error().message().c_str());
      abort();
    }
  }

  // Delete copy constructor (class owns raw pointers).
  BpfRingbufBase(const BpfRingbufBase&) = delete;

  // Initialize the base ringbuffer components. Must be called exactly once.
  Result<void> Init(const char *path);

  // Consumes all messages from the ring buffer, passing them to the callback.
  Result<int> ConsumeAll(
      const std::function<void(const void*)>& callback);

  // Replicates c-style void* "byte-wise" pointer addition.
  template <typename Ptr>
  static Ptr pointerAddBytes(void *base, ssize_t offset_bytes) {
    return reinterpret_cast<Ptr>(reinterpret_cast<char*>(base) + offset_bytes);
  }

  // Rounds len by clearing bitmask, adding header, and aligning to 8 bytes.
  static uint32_t roundLength(uint32_t len) {
    len &= ~(BPF_RINGBUF_BUSY_BIT | BPF_RINGBUF_DISCARD_BIT);
    len += BPF_RINGBUF_HDR_SZ;
    return (len + 7) & ~7;
  }

  const size_t mValueSize;

  inline static const size_t mPageSize = isX86() ? 4096 : getpagesize();
  unsigned long mPosMask = -1uL;  // == max_entries - 1
  size_t maxEntries() const { return mPosMask + 1; }
  const void *dataPtr() const { return mDataPtr; }
  size_t dataSize() const { return 2 * maxCapacityBytes(); }
  unique_fd mRingFd;

  void *mDataPtr = nullptr;
  // The kernel uses an "unsigned long" type for both (userspace) consumer
  // and (kernel) producer position, these are both page aligned -- see kernel/bpf/ringbuf.c
  //
  // Additionally producer is directly followed by 2 more ulongs: pending & overwrite positions.
  //
  // Unsigned long is a 4 byte value on a 32-bit kernel, and an 8 byte value on a 64-bit kernel.
  //
  // Thus, assuming little endian (note: Android does not support big endian), when running as
  // 32-bit userspace on a 32-bit kernel, we need to mask out the top 32-bits.
  // Otherwise reading the producer position would provide the pending position in the top 32-bits.
  std::atomic_uint64_t *mConsumerPtr = nullptr;
  const std::atomic_uint64_t *mProducerPtr = nullptr;
  std::atomic_uint32_t *mLength = nullptr;

  // In order to guarantee atomic access in a 32 bit userspace environment, atomic_uint64_t is used
  // in addition to std::atomic<T>::is_always_lock_free that guarantees that read / write operations
  // are indeed atomic.
  // Since std::atomic does not support wrapping preallocated memory, an additional static assert on
  // the size of the atomic and the underlying type is added to ensure a reinterpret_cast from type
  // to its atomic version is safe (is_always_lock_free being true should provide additional
  // confidence).
  static_assert(std::atomic_uint64_t::is_always_lock_free);
  static_assert(std::atomic_uint32_t::is_always_lock_free);
  static_assert(sizeof(std::atomic_uint64_t) == sizeof(uint64_t));
  static_assert(sizeof(std::atomic_uint32_t) == sizeof(uint32_t));
};

// This is a class wrapper for eBPF ring buffers. An eBPF ring buffer is a
// special type of eBPF map used for sending messages from eBPF to userspace.
// The implementation relies on fast shared memory and atomics for the producer
// and consumer management. Ring buffers are a faster alternative to eBPF perf
// buffers.
//
// This class is thread compatible, but not thread safe.
//
// Note: A kernel eBPF ring buffer may be accessed by both kernel and userspace
// processes at the same time. However, the userspace consumers of a given ring
// buffer all share a single read pointer. There is no guarantee which readers
// will read which messages.
template <typename Value>
class BpfRingbuf : public BpfRingbufBase {
 public:
  using MessageCallback = std::function<void(const Value&)>;

  // Creates a ringbuffer wrapper from a pinned path. This initialization will
  // abort on error. To handle errors, initialize with Create instead.
  BpfRingbuf(const char *path) : BpfRingbufBase(path, sizeof(Value)) {}

  // Creates a ringbuffer wrapper from a pinned path. There are no guarantees
  // that the ringbuf outputs messaged of type `Value`, only that they are the
  // same size. Size is only checked in ConsumeAll.
  static Result<std::unique_ptr<BpfRingbuf<Value>>> Create(const char *path);

  // Consumes all messages from the ring buffer, passing them to the callback.
  // Returns the number of messages consumed or a non-ok result on error. If the
  // ring buffer has no pending messages an OK result with count 0 is returned.
  Result<int> ConsumeAll(const MessageCallback& callback);

 protected:
  // Empty ctor for use by Create.
  BpfRingbuf() : BpfRingbufBase(sizeof(Value)) {}
};


inline Result<void> BpfRingbufBase::Init(const char *path) {
  mRingFd.reset(mapRetrieveExclusiveRW(path));
  if (!mRingFd.ok()) return ErrnoError() << "failed to retrieve ringbuffer at " << path;

  int map_type = android::bpf::bpfGetFdMapType(mRingFd);
  if (map_type != BPF_MAP_TYPE_RINGBUF) {
    errno = EINVAL;
    return ErrnoError()
           << "bpf map has wrong type: want BPF_MAP_TYPE_RINGBUF ("
           << BPF_MAP_TYPE_RINGBUF << ") got " << map_type;
  }

  int max_entries = android::bpf::bpfGetFdMaxEntries(mRingFd);
  if (max_entries < 0) return ErrnoError() << "failed to read max_entries from ringbuf";
  if (max_entries == 0) {
    errno = EINVAL;
    return ErrnoError() << "max_entries must be non-zero";
  }

  mPosMask = max_entries - 1;

  {
    void *ptr = mmap(NULL, sizeof(*mConsumerPtr), PROT_READ | PROT_WRITE, MAP_SHARED, mRingFd, 0);
    if (ptr == MAP_FAILED) return ErrnoError() << "failed to mmap ringbuf consumer page";
    mConsumerPtr = reinterpret_cast<decltype(mConsumerPtr)>(ptr);
  }

  {
    void *ptr = mmap(NULL, sizeof(*mProducerPtr), PROT_READ, MAP_SHARED, mRingFd, mPageSize);
    if (ptr == MAP_FAILED) return ErrnoError() << "failed to mmap ringbuf producer page";
    mProducerPtr = reinterpret_cast<decltype(mProducerPtr)>(ptr);
  }

  {
    void *ptr = mmap(NULL, dataSize(), PROT_READ, MAP_SHARED, mRingFd, mPageSize * 2);
    if (ptr == MAP_FAILED) return ErrnoError() << "failed to mmap ringbuf data pages";
    mDataPtr = reinterpret_cast<void*>(ptr);
  }

  return {};
}

inline bool BpfRingbufBase::isEmpty(void) {
  uint64_t prod_pos = mProducerPtr->load(std::memory_order_relaxed);
  uint64_t cons_pos = mConsumerPtr->load(std::memory_order_relaxed);
  return kernel_ulong_equal(prod_pos, cons_pos);
}

// returns true if anything was discarded
inline bool BpfRingbufBase::discard(void) {
  uint64_t prod_pos = mProducerPtr->load(std::memory_order_acquire);
  uint64_t cons_pos = mConsumerPtr->load(std::memory_order_relaxed);
  mConsumerPtr->store(prod_pos, std::memory_order_release);
  return kernel_ulong_unequal(prod_pos, cons_pos);
}

inline bool BpfRingbufBase::wait(int timeout_ms) {
  // possible optimization: if (!isEmpty()) return true;
  struct pollfd pfd = {  // 1-element array
    .fd = mRingFd.get(),
    .events = POLLIN,
  };
  (void)poll(&pfd, 1, timeout_ms);  // 'best effort' poll
  return !isEmpty();
}

inline Result<int> BpfRingbufBase::ConsumeAll(const std::function<void(const void*)>& callback) {
  int64_t count = 0;
  uint64_t prod_pos = mProducerPtr->load(std::memory_order_acquire);
  // Only userspace writes to mConsumerPtr, so no need to use std::memory_order_acquire
  uint64_t cons_pos = mConsumerPtr->load(std::memory_order_relaxed);
  while (kernel_ulong_unequal(cons_pos, prod_pos)) {
    // Find the start of the entry for this read (wrapping is done here).
    void *start_ptr = pointerAddBytes<void*>(mDataPtr, cons_pos & mPosMask);

    // The entry has an 8 byte header containing the sample length.
    // struct bpf_ringbuf_hdr {
    //   u32 len;
    //   u32 pg_off;
    // };
    mLength = reinterpret_cast<decltype(mLength)>(start_ptr);
    uint32_t length = mLength->load(std::memory_order_acquire);

    // If the sample isn't committed, we're caught up with the producer.
    if (length & BPF_RINGBUF_BUSY_BIT) return count;

    cons_pos += roundLength(length);

    if ((length & BPF_RINGBUF_DISCARD_BIT) == 0) {
      if (length != mValueSize) {
        mConsumerPtr->store(cons_pos, std::memory_order_release);
        errno = EMSGSIZE;
        return ErrnoError()
               << "BPF ring buffer message has unexpected size (want "
               << mValueSize << " bytes, got " << length << " bytes)";
      }
      callback(pointerAddBytes<const void*>(start_ptr, BPF_RINGBUF_HDR_SZ));
      count++;
    }

    mConsumerPtr->store(cons_pos, std::memory_order_release);
  }

  return count;
}

template <typename Value>
inline Result<std::unique_ptr<BpfRingbuf<Value>>> BpfRingbuf<Value>::Create(const char *path) {
  auto rb = std::unique_ptr<BpfRingbuf>(new BpfRingbuf);
  if (auto status = rb->Init(path); !status.has_value()) return status.error();
  return rb;
}

template <typename Value>
inline Result<int> BpfRingbuf<Value>::ConsumeAll(const MessageCallback& callback) {
  return BpfRingbufBase::ConsumeAll([&](const void *value) {
    callback(*reinterpret_cast<const Value*>(value));
  });
}

class BpfRingbufSized : public BpfRingbufBase {
 public:
  using MessageCallback = std::function<void(const void*)>;

  // Creates a ringbuffer wrapper from a pinned path. This initialization will
  // abort on error. To handle errors, initialize with Create instead.
  BpfRingbufSized(const char* path, size_t value_size) : BpfRingbufBase(path, value_size) {}

  // Creates a ringbuffer wrapper from a pinned path. There are no guarantees
  // that the ringbuf outputs messaged of type `Value`, only that they are the
  // same size. Size is only checked in ConsumeAll.
  static base::Result<std::unique_ptr<BpfRingbufSized>> Create(const char* path, size_t value_size);

  // Consumes all messages from the ring buffer, passing them to the callback.
  // Returns the number of messages consumed or a non-ok result on error. If the
  // ring buffer has no pending messages an OK result with count 0 is returned.
  base::Result<int> ConsumeAll(const MessageCallback& callback);

 protected:
  // Empty ctor for use by Create.
  BpfRingbufSized(size_t value_size) : BpfRingbufBase(value_size) {}
};

inline base::Result<std::unique_ptr<BpfRingbufSized>>
BpfRingbufSized::Create(const char* path, size_t value_size) {
  auto rb = std::unique_ptr<BpfRingbufSized>(new BpfRingbufSized(value_size));
  if (auto status = rb->Init(path); !status.has_value()) return status.error();
  return rb;
}

inline base::Result<int> BpfRingbufSized::ConsumeAll(const MessageCallback& callback) {
  return BpfRingbufBase::ConsumeAll([&](const void* value) {
    callback(value);
  });
}

}  // namespace bpf
}  // namespace android
