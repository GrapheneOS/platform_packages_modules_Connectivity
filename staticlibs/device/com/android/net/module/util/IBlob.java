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

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Interface representing a fixed-size binary data structure (blob).
 * <p>
 * Implementing classes MUST either extend {@link Struct} or declare a
 * {@code public static final int BLOB_SIZE} field specifying the byte size of the type.
 */
public interface IBlob {
    /** Returns the byte size of this blob. */
    int getSize();

    /** Converts this object into a native-byte-order byte array. */
    @NonNull
    default byte[] toByteArray() {
        final byte[] bytes = new byte[getSize()];
        writeToByteArray(bytes);
        return bytes;
    }

    /** Write the object to a ByteBuffer. */
    void writeToByteBuffer(@NonNull final ByteBuffer output);

    /**
     * Writes this object to a byte array starting at the specified offset with native byte order.
     */
    default void writeToByteArray(@NonNull final byte[] output, final int offset) {
        final ByteBuffer buffer = ByteBuffer.wrap(output, offset, output.length - offset);
        buffer.order(ByteOrder.nativeOrder());
        writeToByteBuffer(buffer);
    }

    /**
     * Writes this object to a byte array with native byte order.
     */
    default void writeToByteArray(@NonNull final byte[] output) {
        writeToByteArray(output, 0);
    }

    /** Reads the object from a ByteBuffer. */
    void readFromByteBuffer(@NonNull final ByteBuffer input);

    /**
     * Reads this object from a byte array starting at the specified offset with native byte order.
     */
    default void readFromByteArray(@NonNull final byte[] input, final int offset) {
        final ByteBuffer buffer = ByteBuffer.wrap(input, offset, input.length - offset);
        buffer.order(ByteOrder.nativeOrder());
        readFromByteBuffer(buffer);
    }

    /**
     * Reads this object from a byte array with native byte order.
     */
    default void readFromByteArray(@NonNull final byte[] input) {
        readFromByteArray(input, 0);
    }

    /**
     * Get the size in bytes of an IBlob class object.
     * <p>
     * The class must either define a {@code public static final int BLOB_SIZE} field
     * or extend {@link Struct}.
     */
    static <T extends IBlob> int getSize(@NonNull final Class<T> clazz) {
        try {
            return clazz.getField("BLOB_SIZE").getInt(null);
        } catch (ReflectiveOperationException ignored) {
            if (Struct.class.isAssignableFrom(clazz)) {
                return Struct.getSize((Class<? extends Struct>) clazz);
            }
            throw new IllegalArgumentException("Unsupported IBlob class: " + clazz.getName()
                    + " (must extend Struct or define public static final int BLOB_SIZE)");
        }
    }

    /**
     * Parse raw data from ByteBuffer and return the IBlob object.
     * <p>
     * For now, this just calls {@link Struct#parse(Class, ByteBuffer)}.
     */
    @NonNull
    static <T extends IBlob> T parse(@NonNull final Class<T> clazz, @NonNull final ByteBuffer buf) {
        return Struct.parse(clazz, buf);
    }

    /**
     * Parse raw data from a byte array starting at offset and return the IBlob object.
     * This assumes the raw data has the same byte order as the native order.
     * <p>
     * For now, this just calls {@link Struct#parse(Class, byte[], int)}.
     */
    @NonNull
    static <T extends IBlob> T parse(@NonNull final Class<T> clazz, @NonNull final byte[] bytes,
            final int offset) {
        return Struct.parse(clazz, bytes, offset);
    }

    /**
     * Parse raw data from a byte array and return the IBlob object.
     * This assumes the raw data has the same byte order as the native order.
     * <p>
     * For now, this just calls {@link #parse(Class, byte[], int)}.
     */
    @NonNull
    static <T extends IBlob> T parse(@NonNull final Class<T> clazz, @NonNull final byte[] bytes) {
        return parse(clazz, bytes, 0);
    }
}
