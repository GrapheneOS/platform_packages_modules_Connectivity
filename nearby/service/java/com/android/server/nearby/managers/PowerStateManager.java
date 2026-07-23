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

package com.android.server.nearby.managers;

import android.annotation.TargetApi;
import android.bluetooth.AdapterSuspendCallback;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.nearby.PoweredOffFindingEphemeralId;
import android.util.Log;

import com.android.server.nearby.injector.Injector;

import java.io.PrintWriter;
import java.util.List;

/**
 * Handles the callback from the Bluetooth module and manages power state.
 */
@TargetApi(33) // Only enabled on platforms supporting the API
public class PowerStateManager {
    private static final String TAG = "PowerStateManager";

    private final Context mContext;
    private final Injector mInjector;
    private final BluetoothFinderManager mBluetoothFinderManager;
    private final CachedEidManager mCachedEidManager;

    private volatile boolean mAdapterSuspendCallbackRegistered = false;

    private final AdapterSuspendCallback mPoweredOffFindingSuspendCallback =
            new AdapterSuspendCallback() {
                @Override
                public void onSuspended() {
                    Log.i(TAG, "adapterSuspended callback received");
                    triggerFindingOffload(CachedEidManager.EID_REASON_ADAPTER_SUSPEND);
                }

                @Override
                public void onResumed() {
                    Log.i(TAG, "adapterResumed callback received");
                    mCachedEidManager.setSuspendMode(false);
                    mCachedEidManager.notifyPoweredOffFindingStopped();
                    mCachedEidManager.refreshEidsFromApp();
                }
            };

    private final BroadcastReceiver mShutdownReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SHUTDOWN.equals(intent.getAction())) {
                Log.i(TAG, "shutdown callback received");
                triggerFindingOffload(CachedEidManager.EID_REASON_POWER_OFF);
            }
        }
    };
    private volatile boolean mShutdownReceiverRegistered = false;

    public PowerStateManager(Context context, Injector injector,
                             BluetoothFinderManager bluetoothFinderManager,
                             CachedEidManager cachedEidManager) {
        mContext = context;
        mInjector = injector;
        mBluetoothFinderManager = bluetoothFinderManager;
        mCachedEidManager = cachedEidManager;
        mCachedEidManager.setSuspendAlarmCallback(eids -> {
            Log.i(TAG, "Suspend alarm: programming " + eids.size() + " EIDs to HAL");
            mBluetoothFinderManager.sendEids(eids);
        });
    }

    /**
     * Registers the shutdown receiver with the system.
     */
    public void registerShutdownReceiver() {
        if (mShutdownReceiverRegistered) {
            return;
        }
        try {
            mContext.registerReceiver(mShutdownReceiver, new IntentFilter(Intent.ACTION_SHUTDOWN));
            mShutdownReceiverRegistered = true;
            Log.i(TAG, "Successfully registered shutdown receiver");
        } catch (Exception e) {
            Log.e(TAG, "Failed to register shutdown receiver", e);
        }
    }

    /**
     * Unregisters the shutdown receiver from the system.
     */
    public void unregisterShutdownReceiver() {
        if (!mShutdownReceiverRegistered) {
            return;
        }
        try {
            mContext.unregisterReceiver(mShutdownReceiver);
            mShutdownReceiverRegistered = false;
            Log.i(TAG, "Successfully unregistered shutdown receiver");
        } catch (Exception e) {
            Log.e(TAG, "Failed to unregister shutdown receiver", e);
        }
    }

    /**
     * Registers the adapter suspend callback with the Bluetooth stack.
     */
    public void registerAdapterSuspendCallback() {
        if (mAdapterSuspendCallbackRegistered) {
            return;
        }
        BluetoothAdapter adapter = mInjector.getBluetoothAdapter();
        if (adapter == null) {
            Log.w(TAG, "BluetoothAdapter is null, cannot register suspend callback");
            return;
        }
        try {
            if (adapter.isAdapterSuspendSupported()) {
                adapter.registerForAdapterSuspendCallbacks(
                        mContext.getMainExecutor(), mPoweredOffFindingSuspendCallback);
                mAdapterSuspendCallbackRegistered = true;
                Log.i(TAG, "Successfully registered for adapter suspend callbacks");
            } else {
                Log.w(TAG, "Adapter suspend not supported");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to register for adapter suspend callbacks", e);
        }
    }

    /**
     * Unregisters the adapter suspend callback from the Bluetooth stack.
     */
    public void unregisterAdapterSuspendCallback() {
        if (!mAdapterSuspendCallbackRegistered) {
            return;
        }
        BluetoothAdapter adapter = mInjector.getBluetoothAdapter();
        if (adapter == null) {
            return;
        }
        try {
            adapter.unregisterForAdapterSuspendCallbacks(mPoweredOffFindingSuspendCallback);
            mAdapterSuspendCallbackRegistered = false;
            Log.i(TAG, "Successfully unregistered adapter suspend callbacks");
        } catch (Exception e) {
            Log.e(TAG, "Failed to unregister adapter suspend callbacks", e);
        }
    }

    /**
     * Clears the registered state flag for the adapter suspend callback.
     */
    public void clearAdapterSuspendCallbackState() {
        mAdapterSuspendCallbackRegistered = false;
    }

    private void triggerFindingOffload(@CachedEidManager.EidReason int reason) {
        if (reason == CachedEidManager.EID_REASON_ADAPTER_SUSPEND) {
            mCachedEidManager.setSuspendMode(true);
        }
        List<PoweredOffFindingEphemeralId> validEids = mCachedEidManager.getValidEids(reason);
        if (validEids == null || validEids.isEmpty()) {
            Log.w(TAG, "No valid EIDs to send to HAL.");
            return;
        }
        Log.i(TAG, "Programming " + validEids.size() + " valid EIDs to HAL");
        mBluetoothFinderManager.sendEids(validEids);
        mCachedEidManager.notifyPoweredOffFindingStarted();
        mCachedEidManager.cancelEidRefresh();
        if (reason == CachedEidManager.EID_REASON_ADAPTER_SUSPEND) {
            mCachedEidManager.scheduleSuspendAlarm(validEids.size());
        }
    }

    /**
     * Dumps the state of PowerStateManager.
     */
    public void dump(PrintWriter pw) {
        pw.println("  PowerStateManager:");
        pw.println("    mAdapterSuspendCallbackRegistered: " + mAdapterSuspendCallbackRegistered);
        pw.println("    mShutdownReceiverRegistered: " + mShutdownReceiverRegistered);
    }
}
