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

package com.android.server.connectivity.mdns;

import static com.android.net.module.util.HandlerUtils.ensureRunningOnHandlerThread;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.RequiresApi;
import android.net.LinkAddress;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.ArrayMap;
import android.util.Log;

import com.android.net.module.util.CollectionUtils;
import com.android.net.module.util.SharedLog;
import com.android.server.connectivity.mdns.util.MdnsUtils;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.util.List;

/**
 * The {@link MdnsMultinetworkSocketClient} manages the multinetwork socket for mDns
 *
 *  * <p>This class is not thread safe.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
public class MdnsMultinetworkSocketClient implements MdnsSocketClientBase {
    private static final String TAG = MdnsMultinetworkSocketClient.class.getSimpleName();
    private static final boolean DBG = MdnsDiscoveryManager.DBG;

    @NonNull private final Handler mHandler;
    @NonNull private final MdnsSocketProvider mSocketProvider;
    @NonNull private final SharedLog mSharedLog;
    @NonNull private final MdnsFeatureFlags mMdnsFeatureFlags;

    private final ArrayMap<MdnsServiceBrowserListener, InterfaceSocketCallback> mSocketRequests =
            new ArrayMap<>();
    private final ArrayMap<SocketKey, ReadPacketHandler> mSocketPacketHandlers = new ArrayMap<>();
    private MdnsSocketClientBase.Callback mCallback = null;
    private int mReceivedPacketNumber = 0;
    private final ArrayMap<String, Integer> mOffloadCallbackCountPerInterface = new ArrayMap<>();

    public MdnsMultinetworkSocketClient(@NonNull Looper looper,
            @NonNull MdnsSocketProvider provider, @NonNull SharedLog sharedLog,
            @NonNull MdnsFeatureFlags mdnsFeatureFlags) {
        mHandler = new Handler(looper);
        mSocketProvider = provider;
        mSharedLog = sharedLog;
        mMdnsFeatureFlags = mdnsFeatureFlags;
    }

    private class InterfaceSocketCallback implements MdnsSocketProvider.SocketCallback {
        @NonNull
        private final SocketCreationCallback mSocketCreationCallback;
        @NonNull
        private final ArrayMap<SocketKey, MdnsInterfaceSocket> mActiveSocketKeys = new ArrayMap<>();

        InterfaceSocketCallback(SocketCreationCallback socketCreationCallback) {
            mSocketCreationCallback = socketCreationCallback;
        }

        private boolean isOffloadActive(@NonNull SocketKey socketKey) {
            return mOffloadCallbackCountPerInterface.getOrDefault(
                    socketKey.getInterfaceName(), 0
            ) > 0;
        }

        @Override
        public void onSocketCreated(@NonNull SocketKey socketKey,
                @NonNull MdnsInterfaceSocket socket, @NonNull List<LinkAddress> addresses) {
            // The socket may be already created by other request before, try to get the stored
            // ReadPacketHandler.
            ReadPacketHandler handler = mSocketPacketHandlers.get(socketKey);
            if (handler == null) {
                // First request to create this socket. Initial a ReadPacketHandler for this socket.
                handler = new ReadPacketHandler(socketKey);
                mSocketPacketHandlers.put(socketKey, handler);
            }
            socket.addPacketHandler(handler);
            mActiveSocketKeys.put(socketKey, socket);
            mSocketCreationCallback.onSocketCreated(socketKey);
        }

        @Override
        public void onNoSocketCreated(@NonNull SocketKey socketKey) {
            mActiveSocketKeys.put(socketKey, null);
            if (isOffloadActive(socketKey)) {
                mSocketCreationCallback.onNoSocketCreated(socketKey);
            }
        }

        @Override
        public void onNetworkWithNoSocketDestroyed(@NonNull SocketKey socketKey) {
            mActiveSocketKeys.remove(socketKey);
            if (isOffloadActive(socketKey)) {
                mSocketCreationCallback.onSocketDestroyed(socketKey);
            }
        }

        @Override
        public void onInterfaceDestroyed(@NonNull SocketKey socketKey,
                @NonNull MdnsInterfaceSocket socket) {
            mActiveSocketKeys.remove(socketKey);
            mSocketCreationCallback.onSocketDestroyed(socketKey);
            maybeCleanupPacketHandler(socketKey, socket);
        }

        private void handleSocketUnrequested(@NonNull SocketKey socketKey) {
            // If the key is not in the map, there's nothing to do.
            if (!mActiveSocketKeys.containsKey(socketKey)) {
                return;
            }

            MdnsInterfaceSocket socket = mActiveSocketKeys.remove(socketKey);

            // Determine if the callback should be triggered based on the state of the removed
            // socket.
            boolean shouldNotify = !isSocketKeyActive(socketKey)
                    && (socket != null || isOffloadActive(socketKey));
            if (shouldNotify) {
                mSocketCreationCallback.onSocketDestroyed(socketKey);
            }
        }

        void onNetworkUnrequested() {
            for (int i = mActiveSocketKeys.size() - 1; i >= 0; i--) {
                // Iterate from the end so the socket can be removed
                final SocketKey socketKey = mActiveSocketKeys.keyAt(i);
                final MdnsInterfaceSocket socket = mActiveSocketKeys.valueAt(i);
                handleSocketUnrequested(socketKey);
                if (socket != null) {
                    maybeCleanupPacketHandler(socketKey, socket);
                }
            }
        }
    }

    private boolean isSocketKeyActive(@NonNull SocketKey socketKey) {
        for (int i = 0; i < mSocketRequests.size(); i++) {
            final InterfaceSocketCallback ifaceSocketCallback = mSocketRequests.valueAt(i);
            if (ifaceSocketCallback.mActiveSocketKeys.containsKey(socketKey)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private MdnsInterfaceSocket getTargetSocket(@NonNull SocketKey targetSocketKey) {
        for (int i = 0; i < mSocketRequests.size(); i++) {
            final InterfaceSocketCallback ifaceSocketCallback = mSocketRequests.valueAt(i);
            final int index = ifaceSocketCallback.mActiveSocketKeys.indexOfKey(targetSocketKey);
            if (index >= 0) {
                return ifaceSocketCallback.mActiveSocketKeys.valueAt(index);
            }
        }
        return null;
    }

    private void maybeCleanupPacketHandler(@NonNull SocketKey socketKey,
            @NonNull MdnsInterfaceSocket socket) {
        if (isSocketKeyActive(socketKey)) return;
        final ReadPacketHandler handler = mSocketPacketHandlers.remove(socketKey);
        if (handler != null) {
            socket.removePacketHandler(handler);
        }
    }

    private class ReadPacketHandler implements MulticastPacketReader.PacketHandler {
        @NonNull private final SocketKey mSocketKey;

        ReadPacketHandler(@NonNull SocketKey socketKey) {
            mSocketKey = socketKey;
        }

        @Override
        public void handlePacket(byte[] recvbuf, int length, InetSocketAddress src) {
            processResponsePacket(recvbuf, length, mSocketKey);
        }
    }

    /*** Set callback for receiving mDns response */
    @Override
    public void setCallback(@Nullable MdnsSocketClientBase.Callback callback) {
        ensureRunningOnHandlerThread(mHandler);
        mCallback = callback;
    }

    /***
     * Notify that the given network is requested for mdns discovery / resolution
     *
     * @param listener the listener for discovery.
     * @param network the target network for discovery. Null means discovery on all possible
     *                interfaces.
     * @param socketCreationCallback the callback to notify socket creation.
     */
    @Override
    public void notifyNetworkRequested(@NonNull MdnsServiceBrowserListener listener,
            @Nullable Network network, @NonNull SocketCreationCallback socketCreationCallback) {
        ensureRunningOnHandlerThread(mHandler);
        InterfaceSocketCallback callback = mSocketRequests.get(listener);
        if (callback != null) {
            throw new IllegalArgumentException("Can not register duplicated listener");
        }

        if (DBG) mSharedLog.v("notifyNetworkRequested: network=" + network);
        callback = new InterfaceSocketCallback(socketCreationCallback);
        mSocketRequests.put(listener, callback);
        mSocketProvider.requestSocket(network, callback);
    }

    /*** Notify that the network is unrequested */
    @Override
    public void notifyNetworkUnrequested(@NonNull MdnsServiceBrowserListener listener) {
        ensureRunningOnHandlerThread(mHandler);
        final InterfaceSocketCallback callback = mSocketRequests.get(listener);
        if (callback == null) {
            mSharedLog.e("Can not be unrequested with unknown listener=" + listener);
            return;
        }
        callback.onNetworkUnrequested();
        // onNetworkUnrequested does cleanups based on mSocketRequests, only remove afterwards
        mSocketRequests.remove(listener);
        mSocketProvider.unrequestSocket(callback);
    }

    @Override
    public Looper getLooper() {
        return mHandler.getLooper();
    }

    @Override
    public boolean supportsRequestingSpecificNetworks() {
        return true;
    }

    @Override
    public void notifyOffloadStart(String interfaceName) {
        Integer prevCnt = mOffloadCallbackCountPerInterface.getOrDefault(
                interfaceName,
                0
        );
        mOffloadCallbackCountPerInterface.put(interfaceName, prevCnt + 1);
        if (prevCnt == 0) {
            // loop through mSocketRequests
            mSocketRequests.forEach((serviceListener, socketCallback) -> {
                socketCallback.mActiveSocketKeys.forEach((socketKey, socket) ->  {
                    if (socket == null
                            && socketKey.getInterfaceName().equals(interfaceName)) {
                        socketCallback.mSocketCreationCallback.onNoSocketCreated(socketKey);
                    }
                });
            });
        }
    }

    @Override
    public void notifyOffloadStop(String interfaceName) {
        Integer prevCnt = mOffloadCallbackCountPerInterface.getOrDefault(
                interfaceName,
                0
        );
        mOffloadCallbackCountPerInterface.put(interfaceName, prevCnt - 1);
        if (prevCnt == 1) {
            mOffloadCallbackCountPerInterface.remove(interfaceName);
            mSocketRequests.forEach((serviceListener, socketCallback) -> {
                socketCallback.mActiveSocketKeys.forEach((socketKey, socket) ->  {
                    if (socket == null
                            && socketKey.getInterfaceName().equals(interfaceName)) {
                        socketCallback.mSocketCreationCallback.onSocketDestroyed(socketKey);
                    }
                });
            });
        }
    }

    private void sendMdnsPackets(@NonNull List<DatagramPacket> packets,
            @NonNull SocketKey targetSocketKey, boolean onlyUseIpv6OnIpv6OnlyNetworks) {
        final MdnsInterfaceSocket socket = getTargetSocket(targetSocketKey);
        if (socket == null) {
            mSharedLog.e("No socket matches targetSocketKey=" + targetSocketKey);
            return;
        }
        if (packets.isEmpty()) {
            Log.wtf(TAG, "No mDns packets to send");
            return;
        }
        // Check all packets with the same address
        if (!MdnsUtils.checkAllPacketsWithSameAddress(packets)) {
            Log.wtf(TAG, "Some mDNS packets have a different target address. addresses="
                    + CollectionUtils.map(packets, DatagramPacket::getSocketAddress));
            return;
        }

        final boolean isIpv6 = ((InetSocketAddress) packets.get(0).getSocketAddress())
                .getAddress() instanceof Inet6Address;
        final boolean isIpv4 = ((InetSocketAddress) packets.get(0).getSocketAddress())
                .getAddress() instanceof Inet4Address;
        final boolean shouldQueryIpv6 = !onlyUseIpv6OnIpv6OnlyNetworks || !socket.hasJoinedIpv4();
        // Check ip capability and network before sending packet
        if ((isIpv6 && socket.hasJoinedIpv6() && shouldQueryIpv6)
                || (isIpv4 && socket.hasJoinedIpv4())) {
            try {
                for (DatagramPacket packet : packets) {
                    socket.send(packet);
                }
            } catch (IOException e) {
                mSharedLog.e("Failed to send a mDNS packet.", e);
            }
        }
    }

    private void processResponsePacket(byte[] recvbuf, int length, @NonNull SocketKey socketKey) {
        int packetNumber = ++mReceivedPacketNumber;

        final MdnsPacket response;
        try {
            final MdnsPacketReader packetReader = new MdnsPacketReader(
                    recvbuf, length, mMdnsFeatureFlags);
            response = MdnsPacket.parse(packetReader, /* responseOnly= */true);
            if (response == null) {
                return;
            }
            if (response.answers.isEmpty()) {
                throw new MdnsPacket.ParseException(
                        MdnsResponseErrorCode.ERROR_NO_ANSWERS, "Response has no answers",
                        null);
            }
        } catch (MdnsPacket.ParseException e) {
            mSharedLog.e(e.getMessage(), e);
            if (mCallback != null) {
                mCallback.onFailedToParseMdnsResponse(packetNumber, e.code, socketKey);
            }
            return;
        }

        if (mCallback != null) {
            mCallback.onResponseReceived(response, socketKey);
        }
    }

    /**
     * Send mDNS request packets via given socket key that asks for multicast response.
     */
    public void sendPacketRequestingMulticastResponse(@NonNull List<DatagramPacket> packets,
            @NonNull SocketKey socketKey, boolean onlyUseIpv6OnIpv6OnlyNetworks) {
        mHandler.post(() -> sendMdnsPackets(packets, socketKey, onlyUseIpv6OnIpv6OnlyNetworks));
    }

    @Override
    public void sendPacketRequestingMulticastResponse(
            @NonNull List<DatagramPacket> packets, boolean onlyUseIpv6OnIpv6OnlyNetworks) {
        throw new UnsupportedOperationException("This socket client need to specify the socket to"
                + "send packet");
    }

    /**
     * Send mDNS request packets via given socket key that asks for unicast response.
     *
     * <p>The socket client may use a null network to identify some or all interfaces, in which case
     * passing null sends the packet to these.
     */
    public void sendPacketRequestingUnicastResponse(@NonNull List<DatagramPacket> packets,
            @NonNull SocketKey socketKey, boolean onlyUseIpv6OnIpv6OnlyNetworks) {
        mHandler.post(() -> sendMdnsPackets(packets, socketKey, onlyUseIpv6OnIpv6OnlyNetworks));
    }

    @Override
    public void sendPacketRequestingUnicastResponse(
            @NonNull List<DatagramPacket> packets, boolean onlyUseIpv6OnIpv6OnlyNetworks) {
        throw new UnsupportedOperationException("This socket client need to specify the socket to"
                + "send packet");
    }
}