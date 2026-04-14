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

package com.android.net.module.util;

import static android.system.OsConstants.AF_INET6;
import static android.system.OsConstants.AF_UNIX;
import static android.system.OsConstants.EAGAIN;
import static android.system.OsConstants.EBADF;
import static android.system.OsConstants.IPPROTO_UDP;
import static android.system.OsConstants.SOCK_DGRAM;
import static android.system.OsConstants.SOCK_NONBLOCK;
import static android.system.OsConstants.SOCK_STREAM;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.net.util.SocketUtils;
import android.system.Os;
import android.system.StructCmsghdr;
import android.system.StructMsghdr;
import android.util.Log;

import androidx.test.filters.SmallTest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.FileDescriptor;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

@RunWith(Parameterized.class)
@SmallTest
public class OsNoThrowCompatTest {
    private static final String TAG = "OsNoThrowCompatTest";

    @Parameterized.Parameter
    public boolean mUseNoThrowFlag;

    @Parameterized.Parameters(name = "useNoThrowFlag={0}")
    public static Collection<Object[]> data() {
        return Arrays.asList(new Object[][] {
                { true },
                { false }
        });
    }

    @Before
    public void setUp() {
        ModuleFlagProvider.resetForTest();
        ModuleFlagProvider.setFlagProvider(featureName -> mUseNoThrowFlag
                && ModuleFlagProvider.FLAG_PACKETREADER_NOTHROW.equals(featureName));
    }

    @After
    public void tearDown() {
        ModuleFlagProvider.resetForTest();
    }

    @Test
    public void testRead_success() throws Exception {
        FileDescriptor fd0 = new FileDescriptor();
        FileDescriptor fd1 = new FileDescriptor();
        Os.socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, fd0, fd1);

        byte[] writeData = new byte[] { 1, 2, 3, 4, 5 };
        Os.write(fd1, writeData, 0, writeData.length);

        byte[] readData = new byte[10];
        int bytesRead = OsNoThrowCompat.read(fd0, readData, 0, readData.length);

        assertEquals(writeData.length, bytesRead);
        assertArrayEquals(writeData, Arrays.copyOf(readData, bytesRead));

        SocketUtils.closeSocket(fd0);
        SocketUtils.closeSocket(fd1);
    }

    @Test
    public void testRead_eagain() throws Exception {
        FileDescriptor fd0 = new FileDescriptor();
        FileDescriptor fd1 = new FileDescriptor();
        Os.socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, fd0, fd1);

        byte[] readData = new byte[10];
        int bytesRead = OsNoThrowCompat.read(fd0, readData, 0, readData.length);

        assertEquals(-EAGAIN, bytesRead);

        SocketUtils.closeSocket(fd0);
        SocketUtils.closeSocket(fd1);
    }

    @Test
    public void testRecvfrom_success() throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, IPPROTO_UDP);
        Os.bind(fd, new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0));
        InetSocketAddress localAddr = (InetSocketAddress) Os.getsockname(fd);

        byte[] writeData = new byte[] { 6, 7, 8 };
        Os.sendto(fd, writeData, 0, writeData.length, 0, localAddr);

        byte[] readData = new byte[10];
        InetSocketAddress srcAddr = new InetSocketAddress(0);
        int bytesRead = OsNoThrowCompat.recvfrom(fd, readData, 0, readData.length, 0, srcAddr);

        assertEquals(writeData.length, bytesRead);
        assertArrayEquals(writeData, Arrays.copyOf(readData, bytesRead));
        assertEquals(localAddr.getPort(), srcAddr.getPort());

        SocketUtils.closeSocket(fd);
    }

    @Test
    public void testRecvfrom_eagain() throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM | SOCK_NONBLOCK, IPPROTO_UDP);
        Os.bind(fd, new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0));

        byte[] readData = new byte[10];
        InetSocketAddress srcAddr = new InetSocketAddress(0);
        int bytesRead = OsNoThrowCompat.recvfrom(fd, readData, 0, readData.length, 0, srcAddr);

        assertEquals(-EAGAIN, bytesRead);

        SocketUtils.closeSocket(fd);
    }

    @Test
    public void testRead_ebadf() throws Exception {
        FileDescriptor fd = new FileDescriptor(); // Invalid FD
        int bytesRead = OsNoThrowCompat.read(fd, new byte[10], 0, 10);
        assertEquals(-EBADF, bytesRead);
    }

    @Test
    public void testRecvfrom_ebadf() throws Exception {
        FileDescriptor fd = new FileDescriptor(); // Invalid FD
        int bytesRead = OsNoThrowCompat.recvfrom(
                fd, new byte[10], 0, 10, 0, new InetSocketAddress(0));
        assertEquals(-EBADF, bytesRead);
    }

    @Test
    public void testRecvfrom_nullAddress() throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, IPPROTO_UDP);
        Os.bind(fd, new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0));
        InetSocketAddress localAddr = (InetSocketAddress) Os.getsockname(fd);

        byte[] writeData = new byte[] { 1, 2, 3 };
        Os.sendto(fd, writeData, 0, writeData.length, 0, localAddr);

        byte[] readData = new byte[10];
        int bytesRead = OsNoThrowCompat.recvfrom(fd, readData, 0, readData.length, 0, null);

        assertEquals(writeData.length, bytesRead);
        assertArrayEquals(writeData, Arrays.copyOf(readData, bytesRead));

        SocketUtils.closeSocket(fd);
    }

    @Test
    public void testRecvmsg_success() throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM, IPPROTO_UDP);
        Os.bind(fd, new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0));
        InetSocketAddress localAddr = (InetSocketAddress) Os.getsockname(fd);

        byte[] writeData = new byte[] { 6, 7, 8 };
        Os.sendto(fd, writeData, 0, writeData.length, 0, localAddr);

        byte[] readData = new byte[10];
        StructMsghdr msg = new StructMsghdr(
            new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0),
            new ByteBuffer[]{ByteBuffer.wrap(readData)},
            new StructCmsghdr[0],
            0
        );
        int bytesRead = OsNoThrowCompat.recvmsg(fd, msg, 0);

        assertEquals(writeData.length, bytesRead);
        assertArrayEquals(writeData, Arrays.copyOf(readData, bytesRead));

        SocketUtils.closeSocket(fd);
    }

    @Test
    public void testRecvmsg_eagain() throws Exception {
        FileDescriptor fd = Os.socket(AF_INET6, SOCK_DGRAM | SOCK_NONBLOCK, IPPROTO_UDP);
        Os.bind(fd, new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0));

        byte[] readData = new byte[10];
        StructMsghdr msg = new StructMsghdr(
            new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0),
            new ByteBuffer[]{ByteBuffer.wrap(readData)},
            new StructCmsghdr[0],
            0
        );
        int bytesRead = OsNoThrowCompat.recvmsg(fd, msg, 0);

        assertEquals(-EAGAIN, bytesRead);

        SocketUtils.closeSocket(fd);
    }

    @Test
    public void testRecvmsg_ebadf() throws Exception {
        FileDescriptor fd = new FileDescriptor(); // Invalid FD
        StructMsghdr msg = new StructMsghdr(
            new InetSocketAddress(Inet6Address.getLoopbackAddress(), 0),
            new ByteBuffer[0],
            new StructCmsghdr[0],
            0
        );
        int bytesRead = OsNoThrowCompat.recvmsg(fd, msg, 0);
        assertEquals(-EBADF, bytesRead);
    }

    @Test
    public void testRead_asyncClose() throws Exception {
        runAsyncCloseTest("read");
    }

    @Test
    public void testRecvfrom_asyncClose() throws Exception {
        runAsyncCloseTest("recvfrom");
    }

    @Test
    public void testRecvmsg_asyncClose() throws Exception {
        runAsyncCloseTest("recvmsg");
    }

    private void runAsyncCloseTest(String methodName) throws Exception {
        Log.i(TAG, "Starting async close test: "
                + methodName + " (useNoThrowFlag=" + mUseNoThrowFlag + ")");

        FileDescriptor fd1 = new FileDescriptor();
        FileDescriptor fd2 = new FileDescriptor();
        Os.socketpair(AF_UNIX, SOCK_STREAM, 0, fd1, fd2);

        final CompletableFuture<Integer> resultFuture = new CompletableFuture<>();
        final CountDownLatch threadStarted = new CountDownLatch(1);

        Thread t = new Thread(() -> {
            try {
                int result = 0;
                threadStarted.countDown();
                if ("read".equals(methodName)) {
                    result = OsNoThrowCompat.read(fd1, new byte[10], 0, 10);
                } else if ("recvfrom".equals(methodName)) {
                    result = OsNoThrowCompat.recvfrom(
                            fd1, new byte[10], 0, 10, 0, new InetSocketAddress(0));
                } else {
                    StructMsghdr msg = new StructMsghdr(
                            null, new ByteBuffer[]{ByteBuffer.allocate(10)},
                            null, 0);
                    result = OsNoThrowCompat.recvmsg(fd1, msg, 0);
                }
                resultFuture.complete(result);
            } catch (Throwable e) {
                resultFuture.completeExceptionally(e);
            }
        });

        t.start();

        // Wait for the thread to start
        threadStarted.await(10, TimeUnit.SECONDS);

        // Wait a bit to increase the chance that the method actually blocks
        // before the socket is closed. If we don't wait, the socket might
        // be closed before the method is even called, in which case the
        // method will just return -EBADF immediately without exercising
        // the InterruptedIOException / socket closing signal logic.
        Thread.sleep(100);

        // Close the FD.
        SocketUtils.closeSocket(fd1);

        try {
            int result = resultFuture.get(10, TimeUnit.SECONDS);
            assertEquals("Method " + methodName + " should return -EBADF after close",
                    -EBADF, result);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if ("read".equals(methodName)) {
                fail("read() should have returned -EBADF but threw " + cause);
            }
            assertTrue(methodName + " should throw SocketException after close, but threw " + cause,
                    cause instanceof SocketException);
        } catch (Exception e) {
            fail("Thread did not complete for " + methodName + ": " + e);
        } finally {
            SocketUtils.closeSocket(fd2);
        }
    }
}
