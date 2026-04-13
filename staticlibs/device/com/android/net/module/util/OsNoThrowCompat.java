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

import android.annotation.SuppressLint;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.SocketException;

/**
 * Compatibility wrapper for OsNoThrow methods.
 *
 * It attempts to use the OsNoThrow methods. If they don't exist (i.e., if the libcore
 * module is not new enough, which can happen if the device does not support APEXes),
 * it falls back to the standard Os methods and catches the exceptions, converting
 * them into negative errno returns. It also remembers if the methods are absent to
 * avoid the overhead of NoSuchMethodError on subsequent calls.
 *
 * TODO: delete this once all devices support APEX modules and the noThrow
 * variants are guaranteed to be available everywhere.
 */
@SuppressLint("NewApi")
public final class OsNoThrowCompat {
    private static final boolean sHasNoThrowMethods;

    static {
        boolean hasNoThrow = false;
        try {
            Os.readNoThrow(new FileDescriptor(), new byte[0], 0, 0);
            hasNoThrow = true;
        } catch (Throwable t) {
            // NoSuchMethodError or some other error occurred.
            // Assume we can't safely use the noThrow methods.
        } finally {
            sHasNoThrowMethods = hasNoThrow && ModuleFlagProvider.isFeatureFlagEnabled(
                    ModuleFlagProvider.FLAG_PACKETREADER_NOTHROW);
        }
    }

    private OsNoThrowCompat() {}

    /**
     * Reads from a file descriptor without throwing ErrnoException for expected errors.
     *
     * @return the number of bytes read, or a negative errno value on error.
     */
    public static int read(FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount) {
        if (sHasNoThrowMethods) {
            return Os.readNoThrow(fd, bytes, byteOffset, byteCount);
        }
        try {
            return Os.read(fd, bytes, byteOffset, byteCount);
        } catch (ErrnoException e) {
            return -e.errno;
        } catch (InterruptedIOException e) {
            return -OsConstants.EBADF;
        }
    }

    /**
     * Receives data from a socket without throwing ErrnoException for expected errors.
     *
     * <p>If the file descriptor was closed on another thread, this method might throw
     * {@link SocketException} instead of returning -{@link OsConstants#EBADF}.
     *
     * @return the number of bytes read, or a negative errno value on error.
     */
    public static int recvfrom(FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount,
            int flags, InetSocketAddress srcAddress) throws SocketException {
        if (sHasNoThrowMethods) {
            return Os.recvfromNoThrow(fd, bytes, byteOffset, byteCount, flags, srcAddress);
        }
        try {
            return Os.recvfrom(fd, bytes, byteOffset, byteCount, flags, srcAddress);
        } catch (ErrnoException e) {
            return -e.errno;
        }
    }

    /**
     * Receives a message from a socket without throwing ErrnoException for expected errors.
     *
     * <p>Unlike {@link #read} and {@link #recvfrom}, {@link Os#recvmsg} uses NET_FAILURE_RETRY,
     * which throws {@link SocketException} if the file descriptor was closed on another thread.
     * Because {@link Os#recvmsg} throws {@link SocketException} in other cases as well, it's not
     * possible to determine if it failed due to the file descriptor being closed, and thus it's not
     * possible to correctly return -{@link OsConstants#EBADF} in that case.
     *
     * @return the number of bytes read, or a negative errno value on error.
     */
    public static int recvmsg(FileDescriptor fd, android.system.StructMsghdr msg, int flags)
            throws SocketException {
        if (sHasNoThrowMethods) {
            return Os.recvmsgNoThrow(fd, msg, flags);
        }
        try {
            return Os.recvmsg(fd, msg, flags);
        } catch (ErrnoException e) {
            return -e.errno;
        }
    }
}
