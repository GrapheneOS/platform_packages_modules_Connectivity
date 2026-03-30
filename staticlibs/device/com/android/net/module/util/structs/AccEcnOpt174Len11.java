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

package com.android.net.module.util.structs;

import com.android.net.module.util.Struct;

/**
 * Accurate ECN Option (AccECN1) as per
 * https://www.ietf.org/archive/id/draft-ietf-tcpm-accurate-ecn-34.html#name-the-accecn-option
 *
 *  0                   1                   2                   3
 *  0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 * |  Kind = 174   |  Length = 11  |          EE1B field           |
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 * | EE1B (cont'd) |           ECEB field                          |
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 * |                  EE0B field                   |
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 */
public class AccEcnOpt174Len11 extends Struct {
    @Field(order = 0, type = Type.U8)
    public final short kind;
    @Field(order = 1, type = Type.S8)
    public final byte length;
    @Field(order = 2, type = Type.ByteArray, arraysize = 3)
    public final byte[] ee1b;
    @Field(order = 3, type = Type.ByteArray, arraysize = 3)
    public final byte[] eceb;
    @Field(order = 4, type = Type.ByteArray, arraysize = 3)
    public final byte[] ee0b;

    public AccEcnOpt174Len11(final short kind, final byte length, final byte[] ee1b,
            final byte[] eceb, final byte[] ee0b) {
        this.kind = kind;
        this.length = length;
        this.ee1b = ee1b;
        this.eceb = eceb;
        this.ee0b = ee0b;
    }
}
