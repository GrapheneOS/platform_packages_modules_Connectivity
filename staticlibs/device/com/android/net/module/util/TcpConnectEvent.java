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

import java.net.InetAddress;

/**
 * LINT.IfChange(match_type)
 * Matches TcpConnectEvent struct in bpf_progs/netd.h
 */
public class TcpConnectEvent extends Struct {
    @Field(order = 0, type = Type.IpAddress)
    public InetAddress daddr;

    @Field(order = 1, type = Type.U32)
    public long uid;

    @Field(order = 2, type = Type.U32)
    public long latencyMs;

    @Field(order = 3, type = Type.U32)
    public long fwmark;

    @Field(order = 4, type = Type.U16)
    public int port;

    @Field(order = 5, type = Type.S16)
    public short error;
}
// LINT.ThenChange(../../../../../../../bpf/progs/netd.h)
