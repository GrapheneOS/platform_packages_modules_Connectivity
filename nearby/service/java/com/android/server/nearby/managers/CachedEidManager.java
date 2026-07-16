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

import android.annotation.IntDef;
import android.annotation.RequiresNoPermission;
import android.annotation.TargetApi;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.nearby.EidList;
import android.nearby.EidPreGenParams;
import android.nearby.IGenerateEidsCallback;
import android.nearby.IPoweredOffFindingCallback;
import android.nearby.PoweredOffFindingEphemeralId;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import java.io.PrintWriter;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Handles the lifetime of saved EIDs and refresh.
 */
@TargetApi(33) // Only enabled on platforms supporting the API
public class CachedEidManager {
    @IntDef({
            EID_REASON_POWER_OFF,
            EID_REASON_ADAPTER_SUSPEND,
    })
    @Retention(RetentionPolicy.SOURCE)
    public @interface EidReason {}

    public static final int EID_REASON_POWER_OFF = 1;
    public static final int EID_REASON_ADAPTER_SUSPEND = 2;

    private static final String TAG = "CachedEidManager";

    private static final int EID_GENERATION_TIMEOUT_MS = 2000;
    private static final String ACTION_EID_REFRESH =
            "com.android.server.nearby.ACTION_EID_REFRESH"; // Action to refresh EID

    // Default values and sysprops
    public static final int EID_SIZE_SECP160R1_BYTE = 20;
    public static final int EID_SIZE_SECP256R1_BYTE = 32;
    private static final int DEFAULT_NUM_EID_KEYS = 190; // 2D 6H with 17 min rotation
    private static final long DEFAULT_EID_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L;
    private static final int MAX_NUM_EID_KEYS = 425; // For 5 days

    private static final String PROPERTY_EID_SIZE = "bluetooth.finder.eid_size";
    private static final String PROPERTY_EID_GENERATION_TIMEOUT =
            "bluetooth.finder.eid_generation_timeout";
    private static final String PROPERTY_ADAPTER_SUSPEND_EID_COUNT =
            "bluetooth.finder.adapter_suspend_eid_count";
    private static final String PROPERTY_POWER_OFF_EID_COUNT =
            "bluetooth.finder.powered_off_eid_count";

    private final Context mContext;
    private final AlarmManager mAlarmManager;
    private final Object mLock = new Object();
    private final int mEidSize;
    private final int mAdapterSuspendEidCount;
    private final int mPowerOffEidCount;
    private final int mEidGenerationTimeout;

    private EidList mCachedEidList = null;
    private long mEidRefreshIntervalMs = DEFAULT_EID_REFRESH_INTERVAL_MS;
    private volatile IPoweredOffFindingCallback mPoweredOffFindingCallback;
    private final PendingIntent mEidRefreshPendingIntent;

    private final BroadcastReceiver mEidRefreshReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_EID_REFRESH.equals(intent.getAction())) {
                Log.i(TAG, "EID refresh timer fired");
                refreshEidsFromApp();
            }
        }
    };

    public CachedEidManager(Context context, AlarmManager alarmManager) {
        mContext = context;
        mAlarmManager = alarmManager;

        // Read and validate EID size
        int eidSize = SystemProperties.getInt(PROPERTY_EID_SIZE, EID_SIZE_SECP160R1_BYTE);
        if (eidSize != EID_SIZE_SECP160R1_BYTE && eidSize != EID_SIZE_SECP256R1_BYTE) {
            Log.w(TAG, "Invalid EID size: " + eidSize
                    + ", using default: " + EID_SIZE_SECP160R1_BYTE);
            eidSize = EID_SIZE_SECP160R1_BYTE;
        }
        mEidSize = eidSize;

        mEidGenerationTimeout = SystemProperties.getInt(PROPERTY_EID_GENERATION_TIMEOUT,
                EID_GENERATION_TIMEOUT_MS);

        // Read and validate suspend EID count
        int suspendCount = SystemProperties.getInt(PROPERTY_ADAPTER_SUSPEND_EID_COUNT,
                DEFAULT_NUM_EID_KEYS);
        if (suspendCount <= 0 || suspendCount > MAX_NUM_EID_KEYS) {
            Log.w(TAG, "Invalid suspend EID count: " + suspendCount
                    + ", using default: " + DEFAULT_NUM_EID_KEYS);
            suspendCount = DEFAULT_NUM_EID_KEYS;
        }
        mAdapterSuspendEidCount = suspendCount;

        // Read and validate power off EID count
        int powerOffCount = SystemProperties.getInt(PROPERTY_POWER_OFF_EID_COUNT,
                DEFAULT_NUM_EID_KEYS);
        if (powerOffCount <= 0 || powerOffCount > MAX_NUM_EID_KEYS) {
            Log.w(TAG, "Invalid power off EID count: " + powerOffCount
                    + ", using default: " + DEFAULT_NUM_EID_KEYS);
            powerOffCount = DEFAULT_NUM_EID_KEYS;
        }
        mPowerOffEidCount = powerOffCount;

        mContext.registerReceiver(mEidRefreshReceiver, new IntentFilter(ACTION_EID_REFRESH),
                        Context.RECEIVER_NOT_EXPORTED);
        Intent intent = new Intent(ACTION_EID_REFRESH);
        intent.setPackage(mContext.getPackageName());
        mEidRefreshPendingIntent = PendingIntent.getBroadcast(mContext, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    public void setPoweredOffFindingCallback(IPoweredOffFindingCallback callback) {
        mPoweredOffFindingCallback = callback;
    }

    /**
     * Notifies the callback that offload is starting.
     */
    public void notifyOffloadStarted() {
        IPoweredOffFindingCallback callback = mPoweredOffFindingCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.onOffloadStarted();
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to call onOffloadStarted", e);
        }
    }

    /**
     * Notifies the callback that offload has stopped.
     */
    public void notifyOffloadStopped() {
        IPoweredOffFindingCallback callback = mPoweredOffFindingCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.onOffloadStopped();
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to call onOffloadStopped", e);
        }
    }

    /**
     * Clears all cached EIDs and stops refresh alarm.
     */
    public void clear() {
        synchronized (mLock) {
            mCachedEidList = null;
        }
    }

    /**
     * Schedules the EID refresh alarm.
     */
    public void scheduleEidRefresh() {
        if (mAlarmManager != null && mEidRefreshPendingIntent != null) {
            long refreshIntervalMs;
            synchronized (mLock) {
                refreshIntervalMs = mEidRefreshIntervalMs;
            }
            mAlarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + refreshIntervalMs,
                    mEidRefreshPendingIntent);
        }
    }

    /**
     * Cancels the EID refresh alarm.
     */
    public void cancelEidRefresh() {
        if (mAlarmManager != null && mEidRefreshPendingIntent != null) {
            mAlarmManager.cancel(mEidRefreshPendingIntent);
        }
    }

    /**
     * Refreshes the EIDs from the app.
     */
    public void refreshEidsFromApp() {
        IPoweredOffFindingCallback callback = mPoweredOffFindingCallback;
        if (callback == null) {
            Log.w(TAG, "No powered off finding callbacks registered");
            return;
        }
        int numKeys = Math.max(mAdapterSuspendEidCount, mPowerOffEidCount);
        EidPreGenParams params = new EidPreGenParams(mEidSize, numKeys);

        Log.i(TAG, "Requesting EIDs from client callbacks...");
        CompletableFuture<EidList> future = new CompletableFuture<>();
        try {
            callback.generateEids(params, new IGenerateEidsCallback.Stub() {
                @RequiresNoPermission
                @Override
                public void onSuccess(EidList eidList) {
                    future.complete(eidList);
                }

                @RequiresNoPermission
                @Override
                public void onError(String message) {
                    future.completeExceptionally(new Exception(message));
                }
            });
        } catch (RemoteException e) {
            Log.e(TAG, "RemoteException calling generateEids", e);
            future.complete(null);
        }

        future.orTimeout(mEidGenerationTimeout, TimeUnit.MILLISECONDS)
                .thenAcceptAsync(eidList -> {
                    if (eidList != null && eidList.getEids() != null
                            && !eidList.getEids().isEmpty()) {
                        int rotationExponent = eidList.getRotationExponent();
                        if (rotationExponent >= 0 && rotationExponent <= 30) {
                            List<PoweredOffFindingEphemeralId> validEids = new ArrayList<>();
                            for (PoweredOffFindingEphemeralId eid : eidList.getEids()) {
                                if (eid == null) {
                                    Log.w(TAG, "Ignore invalid EID: null");
                                    continue;
                                }
                                byte[] eidBytes = eid.getBytes();
                                if (eidBytes != null && eidBytes.length == mEidSize) {
                                    validEids.add(eid);
                                } else {
                                    Log.w(TAG, "Ignore invalid EID: "
                                            + Arrays.toString(eidBytes));
                                }
                            }
                            if (!validEids.isEmpty()) {
                                Log.i(TAG, "Received " + validEids.size()
                                                       + " EIDs. Caching them.");
                                long durationMs = (1L << rotationExponent) * 1000L;
                                synchronized (mLock) {
                                    mCachedEidList = new EidList(eidList.getFirstEidTimestamp(),
                                                                 rotationExponent,
                                                                 validEids);
                                    mEidRefreshIntervalMs =
                                            Math.max(1, validEids.size() / 4) * durationMs;
                                }
                            } else {
                                Log.w(TAG, "No valid EIDs returned from client");
                            }
                        } else {
                            Log.w(TAG, "Ignore EIDs with invalid rotation exponent: "
                                    + rotationExponent);
                        }
                    } else {
                        Log.w(TAG, "Client returned empty or null EIDs");
                    }
                    scheduleEidRefresh();
                }, mContext.getMainExecutor())
                .exceptionally(throwable -> {
                    Log.e(TAG, "Exception waiting for generateEids", throwable);
                    scheduleEidRefresh();
                    return null;
                });
    }

    /**
     * Gets the valid ephemeral IDs based on the reason.
     *
     * @param reason the reason for retrieving EIDs (power off or suspend)
     * @return A list of valid EIDs, or null if empty
     */
    public List<PoweredOffFindingEphemeralId> getValidEids(@EidReason int reason) {
        int maxCount = (reason == EID_REASON_ADAPTER_SUSPEND)
                ? mAdapterSuspendEidCount : mPowerOffEidCount;
        synchronized (mLock) {
            if (mCachedEidList == null || mCachedEidList.getEids().isEmpty()) {
                return null;
            }

            long currentTimeMs = System.currentTimeMillis();
            long durationMs = (1L << mCachedEidList.getRotationExponent()) * 1000L;
            long elapsedMs = currentTimeMs - mCachedEidList.getFirstEidTimestamp();

            List<PoweredOffFindingEphemeralId> eids = mCachedEidList.getEids();
            int expiredCount = 0;
            if (elapsedMs > 0 && durationMs > 0) {
                long expiredCountLong = elapsedMs / durationMs;
                if (expiredCountLong < 0 || expiredCountLong >= eids.size()) {
                    return null;
                }
                expiredCount = (int) expiredCountLong;
            }
            int toIndex = Math.min(eids.size(), expiredCount + maxCount);
            return new ArrayList<>(eids.subList(expiredCount, toIndex));
        }
    }

    public int getEidSize() {
        return mEidSize;
    }

    public int getAdapterSuspendEidCount() {
        return mAdapterSuspendEidCount;
    }

    public int getPowerOffEidCount() {
        return mPowerOffEidCount;
    }

    /**
     * Dumps the state of CachedEidManager.
     */
    public void dump(PrintWriter pw) {
        pw.println("  CachedEidManager:");
        pw.println("    mEidSize: " + mEidSize);
        pw.println("    mEidGenerationTimeout[ms]: " + mEidGenerationTimeout);
        pw.println("    mAdapterSuspendEidCount: " + mAdapterSuspendEidCount);
        pw.println("    mPowerOffEidCount: " + mPowerOffEidCount);
        synchronized (mLock) {
            pw.println("    mCachedEidList is null: " + (mCachedEidList == null));
            if (mCachedEidList != null) {
                String readableTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(ZoneId.systemDefault())
                        .format(Instant.ofEpochMilli(mCachedEidList.getFirstEidTimestamp()));
                pw.println("      mCachedEidList timestamp: " + readableTime
                        + " (" + mCachedEidList.getFirstEidTimestamp() + ")");
                pw.println("      mCachedEidList rotation exponent: "
                        + mCachedEidList.getRotationExponent());
                pw.println("      mCachedEidList size: " + mCachedEidList.getEids().size());
            }
            pw.println("    mEidRefreshIntervalMs: " + mEidRefreshIntervalMs);
        }
        pw.println("    mPoweredOffFindingCallback is null: "
                + (mPoweredOffFindingCallback == null));
    }
}
