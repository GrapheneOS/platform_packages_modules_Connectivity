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

package com.android.net.module.util;

import static android.system.OsConstants.AF_INET6;
import static android.system.OsConstants.ENOPROTOOPT;
import static android.system.OsConstants.ENOSPC;
import static android.system.OsConstants.SOCK_DGRAM;
import static android.system.OsConstants.SOL_SOCKET;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

import android.os.Handler;
import android.os.HandlerThread;
import android.system.ErrnoException;
import android.system.Os;

import androidx.annotation.Nullable;
import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

@RunWith(AndroidJUnit4.class)
@SmallTest
public final class BpfRingbufTest {

    private static final int SO_ANDROID_TEST = 0xAD01D00 + 2;

    public static class MutableS32 extends Struct {
        @Field(order = 0, type = Type.S32)
        public int val;

        public MutableS32() {
            this.val = 0;
        }

        public MutableS32(int val) {
            this.val = val;
        }
    }

    private BpfRingbuf<?> mRingbuf;

    private <T extends Struct> BpfRingbuf<T> makeTestRingbuf(
            final Class<T> type, @Nullable final T recycleStruct, final Consumer<T> callback,
            final boolean start) throws Exception {
        if (mRingbuf != null) {
            throw new IllegalStateException(
                    "makeTestRingbuf called without releasing previous ringbuf");
        }
        final HandlerThread thread = new HandlerThread("BpfRingbufTestThread");
        thread.start();
        final Handler handler = new Handler(thread.getLooper());
        final String path = "/sys/fs/bpf/netd_shared/map_netd_test_ringbuf";
        final BpfRingbuf<T> ringBuf = new BpfRingbuf<>(path, handler, type, recycleStruct,
                callback);
        mRingbuf = ringBuf;

        runOnHandler(handler, ringBuf::discard);

        if (start) {
            runOnHandler(handler, ringBuf::start);
        }

        return ringBuf;
    }

    private void releaseRingbuf(BpfRingbuf<?> ringBuf) {
        ringBuf.close();
        final Thread thread = ringBuf.mHandler.getLooper().getThread();
        ringBuf.mHandler.getLooper().quitSafely();
        try {
            // Ensure resources are released, logs are flushed, etc. before starting a new test
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Before
    public void setUp() throws Exception {
        assumeTestSocketOptionSupported();
    }

    private void assumeTestSocketOptionSupported() throws Exception {
        try {
            setTestSocketOption(0);
        } catch (ErrnoException e) {
            if (e.errno == ENOPROTOOPT) {
                assumeNoException("SO_ANDROID_TEST socket option not supported", e);
            }
            throw e;
        }
    }

    @After
    public void tearDown() {
        if (mRingbuf != null) {
            releaseRingbuf(mRingbuf);
        }
    }

    private void setTestSocketOption(int testVal) throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, 0);
        try {
            Os.setsockoptInt(fd, SOL_SOCKET, SO_ANDROID_TEST, testVal);
        } finally {
            Os.close(fd);
        }
    }

    private void setTestSocketOption(FileDescriptor fd, int testVal) throws Exception {
        Os.setsockoptInt(fd, SOL_SOCKET, SO_ANDROID_TEST, testVal);
    }

    private <T extends Struct> void doTestBpfRingbufEvent(
            final boolean recycle, final Class<T> type, final Function<T, Integer> valueExtractor)
            throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Integer> receivedEvent = new AtomicReference<>();
        final T recycleStruct;
        if (recycle) {
            try {
                recycleStruct = type.getDeclaredConstructor().newInstance();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        } else {
            recycleStruct = null;
        }
        final BpfRingbuf<T> ringBuf = makeTestRingbuf(type, recycleStruct, event -> {
            receivedEvent.set(valueExtractor.apply(event));
            latch.countDown();
        }, true /* start */);

        final int testVal = new Random().nextInt();
        setTestSocketOption(testVal);

        assertTrue("Timed out waiting for BPF ringbuffer event",
                latch.await(5, TimeUnit.SECONDS));

        final Integer event = receivedEvent.get();
        assertNotNull(event);
        assertEquals(Integer.valueOf(testVal), event);
    }

    @Test
    public void testBpfRingbufEventMutable() throws Exception {
        doTestBpfRingbufEvent(true /* recycle */, MutableS32.class, event -> event.val);
    }

    @Test
    public void testBpfRingbufEventImmutable() throws Exception {
        doTestBpfRingbufEvent(false /* recycle */, S32.class, event -> event.val);
    }

    @Test
    public void testBufferEventsWhenStopped() throws Exception {
        final AtomicReference<Consumer<S32>> delegatingCallback = new AtomicReference<>();
        final BpfRingbuf<S32> ringBuf = makeTestRingbuf(
                S32.class, null /* recycleStruct */,
                event -> {
                    Consumer<S32> cb = delegatingCallback.get();
                    if (cb != null) cb.accept(event);
                }, false /* start */);

        final int startVal = new Random().nextInt();
        int val = startVal;
        int successCount = 0;

        while (true) {
            try {
                setTestSocketOption(val);
                successCount++;
                val++;
            } catch (ErrnoException e) {
                if (e.errno == ENOSPC) {
                    break;
                }
                throw e;
            }
        }

        assertTrue("Expected at least some successful writes before ENOSPC", successCount > 0);

        final CountDownLatch latch = new CountDownLatch(successCount);
        final List<Integer> receivedEvents = new ArrayList<>();
        delegatingCallback.set(event -> {
            receivedEvents.add(event.val);
            latch.countDown();
        });

        runOnHandler(ringBuf.mHandler, ringBuf::start);

        assertTrue("Timed out waiting for buffered events", latch.await(5, TimeUnit.SECONDS));

        assertEquals(successCount, receivedEvents.size());
        for (int i = 0; i < successCount; i++) {
            assertEquals(Integer.valueOf(startVal + i), receivedEvents.get(i));
        }
    }

    @Test
    public void testDiscard() throws Exception {
        final List<Integer> receivedEvents = new ArrayList<>();
        final CountDownLatch latch = new CountDownLatch(1);
        final BpfRingbuf<S32> ringBuf = makeTestRingbuf(
                S32.class, null /* recycleStruct */,
                event -> {
                    receivedEvents.add(event.val);
                    latch.countDown();
                }, false /* start */);

        assertFalse("Expected discard on empty buffer to return false", discard(ringBuf));

        final int val1 = 1111;
        final int val2 = 2222;

        setTestSocketOption(val1);
        assertTrue("Expected discard to return true (events discarded)", discard(ringBuf));
        setTestSocketOption(val2);

        runOnHandler(ringBuf.mHandler, ringBuf::start);

        assertTrue("Timed out waiting for BPF ringbuffer event",
                latch.await(5, TimeUnit.SECONDS));

        assertEquals(1, receivedEvents.size());
        assertEquals(Integer.valueOf(val2), receivedEvents.get(0));
    }

    @Test
    public void testBenchmark() throws Exception {
        // This timeout is intentionally large enough that the test will never fail. Lower it to
        // benchmark.
        doTestBenchmark(3000);
    }

    private void doTestBenchmark(int targetMs) throws Exception {
        final int numEvents = 10000;
        final CountDownLatch latch = new CountDownLatch(numEvents);
        final AtomicLong startTime = new AtomicLong(0);
        final AtomicLong endTime = new AtomicLong(0);

        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(),
                event -> {
                    startTime.compareAndSet(0, System.nanoTime());
                    if (latch.getCount() == 1) {
                        endTime.set(System.nanoTime());
                    }
                    latch.countDown();
                },
                true /* start */);

        int yieldCount = 0;
        final FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, 0);
        try {
            for (int i = 0; i < numEvents; i++) {
                while (true) {
                    try {
                        setTestSocketOption(fd, i);
                        break;
                    } catch (ErrnoException e) {
                        if (e.errno == ENOSPC) {
                            yieldCount++;
                            Thread.yield();
                            continue;
                        }
                        throw e;
                    }
                }
            }
        } finally {
            Os.close(fd);
        }

        final boolean success = latch.await(targetMs * 2L, TimeUnit.MILLISECONDS);
        final long end = endTime.get();
        final long start = startTime.get();
        final long durationMs = (end - start) / 1_000_000;

        assertTrue("Timed out waiting for events. Processed: " + (numEvents - latch.getCount()),
                success);
        assertTrue("Benchmark took too long: " + durationMs + "ms (limit: "
                + targetMs + "ms), yields: " + yieldCount, durationMs < targetMs);
    }

    @Test
    public void testSetSocketOptionBenchmark() throws Exception {
        // This timeout is intentionally large enough that the test will never fail. Lower it to
        // benchmark.
        doTestSetSocketOptionBenchmark(3000);
    }

    private void doTestSetSocketOptionBenchmark(int targetMs) throws Exception {
        final int iterations = 10000;
        final AtomicLong startTime = new AtomicLong(0);
        final AtomicLong endTime = new AtomicLong(0);

        // Start a reader in background to drain events and avoid ENOSPC
        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(), event -> {}, true /* start */);

        final FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, 0);
        try {
            startTime.compareAndSet(0, System.nanoTime());
            for (int i = 0; i < iterations; i++) {
                while (true) {
                    try {
                        setTestSocketOption(fd, i);
                        break;
                    } catch (ErrnoException e) {
                        if (e.errno == ENOSPC) {
                            Thread.yield();
                            continue;
                        }
                        throw e;
                    }
                }
            }
            endTime.set(System.nanoTime());
        } finally {
            Os.close(fd);
        }
        final long end = endTime.get();
        final long start = startTime.get();
        final long durationMs = (end - start) / 1_000_000;
        assertTrue("Setting socket option " + iterations + " times took " + durationMs
                + "ms, expected < " + targetMs + "ms", durationMs < targetMs);
    }

    @Test
    public void testStartTwiceFails() throws Exception {
        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(), event -> {}, true /* start */);
        assertThrows(IllegalStateException.class, () ->
                runOnHandler(ringBuf.mHandler, ringBuf::start));
    }

    @Test
    public void testStartFromWrongThreadFails() throws Exception {
        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(), event -> {}, false /* start */);
        assertThrows(IllegalStateException.class, () -> ringBuf.start());
    }

    @Test
    public void testRestartAllowed() throws Exception {
        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(), event -> {}, true /* start */);
        runOnHandler(ringBuf.mHandler, () -> {
            ringBuf.stop();
            ringBuf.start();
            ringBuf.stop();
        });
    }

    @Test
    public void testStopWhenNotStartedFails() throws Exception {
        final BpfRingbuf<MutableS32> ringBuf = makeTestRingbuf(
                MutableS32.class, new MutableS32(), event -> {}, false /* start */);
        // stop() before start() is invalid
        runOnHandler(ringBuf.mHandler, () -> {
            assertThrows(IllegalStateException.class, ringBuf::stop);
        });

        // stop() after stop() is invalid
        runOnHandler(ringBuf.mHandler, ringBuf::start);
        runOnHandler(ringBuf.mHandler, ringBuf::stop);
        runOnHandler(ringBuf.mHandler, () -> {
            assertThrows(IllegalStateException.class, ringBuf::stop);
        });
    }

    private void runOnHandler(Handler h, Runnable r) {
        // Use runWithScissorsForDump because it catches exceptions thrown on the handler thread
        // and re-throws them on the test thread so they appear as a test failure instead of just
        // a test crash.
        assertTrue("handler post timed out", HandlerUtils.runWithScissorsForDump(h, r, 5000));
    }

    private boolean discard(BpfRingbuf<?> ringBuf) {
        final AtomicReference<Boolean> result = new AtomicReference<>();
        runOnHandler(ringBuf.mHandler, () -> result.set(ringBuf.discard()));
        return result.get();
    }

}
