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

import static android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR;
import static android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT;

import android.os.Build;
import android.os.Handler;
import android.system.ErrnoException;
import android.util.Log;

import com.android.internal.annotations.VisibleForTesting;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * BpfRingbuf is a Java JNI wrapper class for in-kernel eBPF ring buffers.
 * It wraps a native C++ BpfRingbufWithPointer object and listens to read events on a Looper thread.
 * Delivers parsed IBlob events to the consumer.
 *
 * This class is not thread-safe. {@link #start()} and {@link #stop()} must be called from
 * the provided Handler's thread.
 *
 * @param <T> the IBlob type that stores ringbuffer events.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
public class BpfRingbuf<T extends IBlob> {
    private static final String TAG = BpfRingbuf.class.getSimpleName();

    static {
        System.loadLibrary(JniUtil.getJniLibraryName(BpfRingbuf.class.getPackage()));
    }

    // Pointer to the native C++ BpfRingbufWithPointer object.
    private final long mNativeContext;
    final Handler mHandler;
    private final Class<T> mTypeClass;
    private final Consumer<T> mCallback;
    private final T mRecycleBlob;
    // Non-owning reference to the native file descriptor owned by mNativeContext.
    // Used exclusively for registering with MessageQueue; the underlying descriptor
    // lifecycle is managed in C++ and closed via nativeFree().
    private final FileDescriptor mFd;
    private final ByteBuffer mBuffer;

    // These fields do not need to be volatile because:
    // - They are guaranteed to be visible when the constructor terminates, because they are
    //   default-initialized and never written from the constructor body.
    // - After construction, they are only read from and written to on the handler thread.
    private boolean mStarted = false;
    // Needed because mNativeContext is final and must be freed exactly once regardless of whether
    // start has been called.
    private boolean mClosed = false;

    /**
     * Create a BpfRingbuf wrapper pointing to the pinned map path.
     *
     * @param path the pinned map path of the BPF ringbuffer.
     * @param handler the Handler on which {@code callback} will be called.
     * @param typeClass the IBlob class used to store each ringbuffer event.
     * @param recycleBlob a mutable instance of type {@code typeClass}, or null. If non-null,
     *                    every ringbuffer event will overwrite this instance with the event's
     *                    contents and pass it to {@code callback}; in this case, all the
     *                    fields of {@code typeClass} must be mutable. If null, every call to
     *                    callback will pass a newly-constructed instance of {@code typeClass};
     *                    in this case the fields of {@code typeClass} may be immutable.
     * @param callback the callback consumer invoked for every event read.
     * @throws ErrnoException if JNI initialization or map retrieval fails.
     */
    public BpfRingbuf(@NonNull final String path, @NonNull final Handler handler,
            @NonNull final Class<T> typeClass, @Nullable final T recycleBlob,
            @NonNull final Consumer<T> callback) throws ErrnoException {
        Objects.requireNonNull(path);
        mHandler = Objects.requireNonNull(handler);
        mTypeClass = Objects.requireNonNull(typeClass);
        mCallback = Objects.requireNonNull(callback);
        mRecycleBlob = recycleBlob;

        mNativeContext = nativeInit(path, IBlob.getSize(typeClass));
        try {
            mFd = nativeGetFileDescriptor(mNativeContext);
            mBuffer = nativeGetBuffer(mNativeContext).asReadOnlyBuffer();
            mBuffer.order(ByteOrder.nativeOrder());
        } catch (Throwable t) {
            nativeFree(mNativeContext);
            throw t;
        }
    }

    /** Start listening to events on the Handler's looper thread. */
    public void start() {
        ensureRunningOnHandlerThread();
        if (mClosed) {
            throw new IllegalStateException("already closed");
        }
        if (mStarted) return;
        mStarted = true;
        mHandler.getLooper().getQueue().addOnFileDescriptorEventListener(mFd,
                EVENT_INPUT | EVENT_ERROR,
                (fd, events) -> {
                    if ((events & EVENT_ERROR) != 0) {
                        stop();
                        return 0;
                    }
                    consumeAll();
                    return mStarted ? (EVENT_INPUT | EVENT_ERROR) : 0;
                });
    }

    /** Stop listening to events on the looper thread. */
    public void stop() {
        ensureRunningOnHandlerThread();
        if (!mStarted) return;
        mHandler.getLooper().getQueue().removeOnFileDescriptorEventListener(mFd);
        mStarted = false;
    }

    private void consumeAll() {
        try {
            nativeConsumeAll(mNativeContext);
        } catch (ErrnoException e) {
            Log.e(TAG, "Failed to consume ringbuf events", e);
            throw new IllegalStateException("Failed to consume ringbuf events", e);
        }
    }

    // Called by JNI
    @Keep
    private void onEvent(int offset) {
        mBuffer.position(offset);
        if (mRecycleBlob != null) {
            mRecycleBlob.readFromByteBuffer(mBuffer);
            mCallback.accept(mRecycleBlob);
        } else {
            mCallback.accept(IBlob.parse(mTypeClass, mBuffer));
        }
    }

    /**
     * Discards all currently pending events in the ring buffer.
     *
     * @return true if any events were discarded, false otherwise.
     */
    public boolean discard() {
        ensureRunningOnHandlerThread();
        if (mClosed) {
            throw new IllegalStateException("already closed");
        }
        return nativeDiscard(mNativeContext);
    }

    /**
     * Closes the BpfRingbuf, stops listeners, and cleans up native mappings.
     *
     * This method is for test code only; production code has no reason to use
     * dynamic BpfRingbuf objects.
     */
    @VisibleForTesting
    public void close() {
        ensureRunningOnHandlerThread();
        if (mClosed) return;
        stop();
        // Deletes the native BpfRingbuf object, which unmaps memory and closes the
        // underlying file descriptor.
        nativeFree(mNativeContext);
        mClosed = true;
    }

    // Don't depend on HandlerUtils to avoid putting that on the bootclasspath.
    private void ensureRunningOnHandlerThread() {
        if (mHandler.getLooper().getThread() != Thread.currentThread()) {
            throw new IllegalStateException(
                    "Not running on Handler thread: " + Thread.currentThread().getName());
        }
    }

    private static native long nativeInit(String path, int valueSize) throws ErrnoException;
    private static native void nativeFree(long nativeContext);
    private static native FileDescriptor nativeGetFileDescriptor(long nativeContext);
    private static native boolean nativeDiscard(long nativeContext);
    private static native ByteBuffer nativeGetBuffer(long nativeContext);
    private native void nativeConsumeAll(long nativeContext) throws ErrnoException;
}
