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
import android.nearby.EphemeralIdGenerateParams;
import android.nearby.EphemeralIdList;
import android.nearby.IGenerateEphemeralIdsCallback;
import android.nearby.IPoweredOffFindingCallback;
import android.nearby.PoweredOffFindingEphemeralId;
import android.os.PowerManager;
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
    private static final int WAKE_LOCK_TIMEOUT_MS = 3000;
    private static final String ACTION_EID_REFRESH =
            "com.android.server.nearby.ACTION_EID_REFRESH"; // Action to refresh EID
    private static final String ACTION_EID_SUSPEND_ALARM =
            "com.android.server.nearby.ACTION_EID_SUSPEND_ALARM";

    // Default values and sysprops
    public static final int EID_SIZE_SECP160R1_BYTE = 20;
    public static final int EID_SIZE_SECP256R1_BYTE = 32;
    private static final int DEFAULT_NUM_EID_KEYS = 190; // 2D 6H with 17 min rotation
    private static final long DEFAULT_EID_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L;
    private static final int MAX_NUM_EID_KEYS = 425; // For 5 days
    private static final int MAX_SUSPEND_RETRIES = 2;
    private static final int SUSPEND_RETRY_INTERVAL_MINUTES = 5;
    private static final long SUSPEND_RETRY_INTERVAL_MS =
            SUSPEND_RETRY_INTERVAL_MINUTES * 60 * 1000L;

    private static final String PROPERTY_EID_SIZE = "bluetooth.finder.eid_size";
    private static final String PROPERTY_EID_GENERATION_TIMEOUT =
            "bluetooth.finder.eid_generation_timeout";
    private static final String PROPERTY_CACHED_EID_COUNT =
            "bluetooth.finder.cached_eid_count";
    private static final String PROPERTY_ADAPTER_SUSPEND_EID_COUNT =
            "bluetooth.finder.adapter_suspend_eid_count";
    private static final String PROPERTY_POWER_OFF_EID_COUNT =
            "bluetooth.finder.powered_off_eid_count";

    /**
     * Callback interface to send EIDs during suspend alarm.
     */
    public interface SuspendAlarmCallback {
        /**
         * Called when the suspend alarm fires and new EIDs need to be sent to the controller.
         */
        void onSendSuspendEids(List<PoweredOffFindingEphemeralId> eids);
    }

    private final Context mContext;
    private final AlarmManager mAlarmManager;
    private final Object mLock = new Object();
    private final int mEidSize;
    private final int mCachedEidCount;
    private final int mAdapterSuspendEidCount;
    private final int mPowerOffEidCount;
    private final int mEidGenerationTimeout;

    private EphemeralIdList mCachedEphemeralIdList = null;
    private long mEidRefreshIntervalMs = DEFAULT_EID_REFRESH_INTERVAL_MS;
    private volatile IPoweredOffFindingCallback mPoweredOffFindingCallback;
    private final PendingIntent mEidRefreshPendingIntent;
    private final PendingIntent mEidSuspendAlarmPendingIntent;
    private boolean mIsSuspendMode = false;
    private int mSuspendRetryCount = 0;
    private SuspendAlarmCallback mSuspendAlarmCallback = null;
    private PowerManager.WakeLock mWakeLock = null;

    private final BroadcastReceiver mEidAlarmReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_EID_REFRESH.equals(intent.getAction())) {
                Log.i(TAG, "EID refresh timer fired");
                refreshEidsFromApp();
            } else if (ACTION_EID_SUSPEND_ALARM.equals(intent.getAction())) {
                Log.i(TAG, "EID suspend alarm fired");
                handleSuspendAlarm();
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

        // Read and validate cached EID count
        int cachedCount = SystemProperties.getInt(PROPERTY_CACHED_EID_COUNT,
                DEFAULT_NUM_EID_KEYS);
        if (cachedCount <= 0 || cachedCount > MAX_NUM_EID_KEYS) {
            Log.w(TAG, "Invalid cached EID count: " + cachedCount
                    + ", using default: " + DEFAULT_NUM_EID_KEYS);
            cachedCount = DEFAULT_NUM_EID_KEYS;
        }
        mCachedEidCount = Math.max(cachedCount, Math.max(mAdapterSuspendEidCount,
                                                         mPowerOffEidCount));

        PowerManager pm = mContext.getSystemService(PowerManager.class);
        if (pm != null) {
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nearby:CachedEidManager");
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_EID_REFRESH);
        filter.addAction(ACTION_EID_SUSPEND_ALARM);
        mContext.registerReceiver(mEidAlarmReceiver, filter,
                        Context.RECEIVER_NOT_EXPORTED);

        Intent intent = new Intent(ACTION_EID_REFRESH);
        intent.setPackage(mContext.getPackageName());
        mEidRefreshPendingIntent = PendingIntent.getBroadcast(mContext, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent suspendIntent = new Intent(ACTION_EID_SUSPEND_ALARM);
        suspendIntent.setPackage(mContext.getPackageName());
        mEidSuspendAlarmPendingIntent = PendingIntent.getBroadcast(mContext, 0, suspendIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    public void setPoweredOffFindingCallback(IPoweredOffFindingCallback callback) {
        mPoweredOffFindingCallback = callback;
    }

    /**
     * Notifies the callback that powered off finding is starting.
     */
    public void notifyPoweredOffFindingStarted() {
        IPoweredOffFindingCallback callback = mPoweredOffFindingCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.onPoweredOffFindingStarted();
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to call onPoweredOffFindingStarted", e);
        }
    }

    /**
     * Notifies the callback that powered off finding has stopped.
     */
    public void notifyPoweredOffFindingStopped() {
        IPoweredOffFindingCallback callback = mPoweredOffFindingCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.onPoweredOffFindingStopped();
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to call onPoweredOffFindingStopped", e);
        }
    }

    /**
     * Clears all cached EIDs and stops refresh alarm.
     */
    public void clear() {
        synchronized (mLock) {
            mCachedEphemeralIdList = null;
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
        int numKeys = mCachedEidCount;
        EphemeralIdGenerateParams params = new EphemeralIdGenerateParams(mEidSize, numKeys);

        synchronized (mLock) {
            if (mIsSuspendMode && mWakeLock != null) {
                Log.i(TAG, "Acquiring wake lock for EID refresh during suspend");
                mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            }
        }
        Log.i(TAG, "Requesting EIDs from client callbacks...");
        CompletableFuture<EphemeralIdList> future = new CompletableFuture<>();
        try {
            callback.generateEphemeralIds(params, new IGenerateEphemeralIdsCallback.Stub() {
                @RequiresNoPermission
                @Override
                public void onSuccess(EphemeralIdList ephemeralIdList) {
                    future.complete(ephemeralIdList);
                }

                @RequiresNoPermission
                @Override
                public void onError(String message) {
                    future.completeExceptionally(new Exception(message));
                }
            });
        } catch (RemoteException e) {
            Log.e(TAG, "RemoteException calling generateEphemeralIds", e);
            future.complete(null);
        }

        future.orTimeout(mEidGenerationTimeout, TimeUnit.MILLISECONDS)
                .thenAcceptAsync(ephemeralIdList -> {
                    boolean refreshSucceeded = false;
                    if (ephemeralIdList != null && ephemeralIdList.getEphemeralIds() != null
                            && !ephemeralIdList.getEphemeralIds().isEmpty()) {
                        int rotationExponent = ephemeralIdList.getRotationExponent();
                        if (rotationExponent >= 0 && rotationExponent <= 30) {
                            List<PoweredOffFindingEphemeralId> validEids = new ArrayList<>();
                            for (PoweredOffFindingEphemeralId eid :
                                    ephemeralIdList.getEphemeralIds()) {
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
                                    mCachedEphemeralIdList = new EphemeralIdList(
                                            ephemeralIdList.getFirstEphemeralIdTimestamp(),
                                            rotationExponent,
                                            validEids);
                                    mEidRefreshIntervalMs =
                                            Math.max(1, validEids.size() / 4) * durationMs;
                                }
                                refreshSucceeded = true;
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
                    synchronized (mLock) {
                        if (mIsSuspendMode) {
                            if (refreshSucceeded) {
                                sendSuspendEidsAndScheduleAlarmLocked();
                            } else {
                                handleSuspendRefreshFailureLocked();
                            }
                        } else {
                            scheduleEidRefresh();
                        }
                        if (mWakeLock != null && mWakeLock.isHeld()) {
                            try {
                                mWakeLock.release();
                            } catch (RuntimeException e) {
                                Log.e(TAG, "WakeLock already released", e);
                            }
                        }
                    }
                }, mContext.getMainExecutor())
                .exceptionally(throwable -> {
                    Log.e(TAG, "Exception waiting for generateEids", throwable);
                    synchronized (mLock) {
                        if (mIsSuspendMode) {
                            handleSuspendRefreshFailureLocked();
                        } else {
                            scheduleEidRefresh();
                        }
                        if (mWakeLock != null && mWakeLock.isHeld()) {
                            try {
                                mWakeLock.release();
                            } catch (RuntimeException e) {
                                Log.e(TAG, "WakeLock already released", e);
                            }
                        }
                    }
                    return null;
                });
    }

    /**
     * Calculates the number of EIDs that have expired based on the current time.
     *
     * @return The number of expired EIDs, or -1 if the EID list is invalid or all EIDs have
     *         expired. Returns 0 if no EIDs have expired yet.
     */
    private int getExpiredEidCountLocked() {
        if (mCachedEphemeralIdList == null || mCachedEphemeralIdList.getEphemeralIds().isEmpty()) {
            return -1;
        }

        long currentTimeMs = System.currentTimeMillis();
        long durationMs = (1L << mCachedEphemeralIdList.getRotationExponent()) * 1000L;
        long elapsedMs = currentTimeMs - mCachedEphemeralIdList.getFirstEphemeralIdTimestamp();

        if (elapsedMs <= 0 || durationMs <= 0) {
            // No time has elapsed or duration is invalid, so no EIDs have expired.
            return 0;
        }

        long expiredCountLong = elapsedMs / durationMs;
        if (expiredCountLong >= mCachedEphemeralIdList.getEphemeralIds().size()) {
            // All EIDs have expired.
            return -1;
        }
        return (int) expiredCountLong;
    }


    /**
     * Gets the valid ephemeral IDs based on the reason.
     *
     * @param reason the reason for retrieving EIDs (power off or suspend)
     * @return A list of valid EIDs, or null if empty
     */
    public List<PoweredOffFindingEphemeralId> getValidEids(@EidReason int reason) {
        synchronized (mLock) {
            return getValidEidsLocked(reason);
        }
    }

    private List<PoweredOffFindingEphemeralId> getValidEidsLocked(@EidReason int reason) {
        int maxCount = (reason == EID_REASON_ADAPTER_SUSPEND)
                ? mAdapterSuspendEidCount : mPowerOffEidCount;
        int expiredCount = getExpiredEidCountLocked();
        if (expiredCount == -1) {
            return null;
        }
        List<PoweredOffFindingEphemeralId> eids = mCachedEphemeralIdList.getEphemeralIds();
        int toIndex = Math.min(eids.size(), expiredCount + maxCount);
        return new ArrayList<>(eids.subList(expiredCount, toIndex));
    }

    /**
     * Sets whether the manager is in suspend mode.
     *
     * @param suspendMode true to enable suspend mode, false to disable.
     */
    public void setSuspendMode(boolean suspendMode) {
        synchronized (mLock) {
            mIsSuspendMode = suspendMode;
            mSuspendRetryCount = 0;
            if (!suspendMode) {
                cancelSuspendAlarmLocked();
            }
        }
    }

    /**
     * Cancels the scheduled suspend alarm.
     */
    public void cancelSuspendAlarm() {
        synchronized (mLock) {
            cancelSuspendAlarmLocked();
        }
    }

    private void cancelSuspendAlarmLocked() {
        if (mAlarmManager != null && mEidSuspendAlarmPendingIntent != null) {
            Log.i(TAG, "Cancelling suspend alarm");
            mAlarmManager.cancel(mEidSuspendAlarmPendingIntent);
        }
    }

    /**
     * Schedules the suspend alarm based on the number of keys sent to the controller.
     *
     * @param numKeysSent the number of keys sent.
     */
    public void scheduleSuspendAlarm(int numKeysSent) {
        synchronized (mLock) {
            scheduleSuspendAlarmLocked(numKeysSent);
        }
    }

    private void scheduleSuspendAlarmLocked(int numKeysSent) {
        if (mAlarmManager == null
                || mEidSuspendAlarmPendingIntent == null
                || mCachedEphemeralIdList == null
                || mCachedEphemeralIdList.getEphemeralIds().isEmpty()) {
            return;
        }

        int expiredCount = getExpiredEidCountLocked();
        if (expiredCount == -1) {
            Log.w(TAG, "Cannot schedule suspend alarm, all EIDs expired.");
            return;
        }
        long currentTimeMs = System.currentTimeMillis();
        long durationMs = (1L << mCachedEphemeralIdList.getRotationExponent()) * 1000L;
        int toIndex = expiredCount + numKeysSent;
        long expireTimeMs =
                mCachedEphemeralIdList.getFirstEphemeralIdTimestamp() + toIndex * durationMs;
        long remainingTimeMs = expireTimeMs - currentTimeMs;
        if (remainingTimeMs <= 0) {
            Log.w(TAG, "Remaining time for suspend EIDs is non-positive: " + remainingTimeMs);
            return;
        }

        Log.i(TAG, "Scheduling suspend alarm in " + remainingTimeMs + " ms");
        mAlarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + remainingTimeMs,
                mEidSuspendAlarmPendingIntent);
    }

    private void scheduleSuspendAlarmDelayLocked(long delayMs) {
        if (mAlarmManager == null || mEidSuspendAlarmPendingIntent == null) {
            return;
        }
        Log.i(TAG, "Scheduling suspend alarm in " + delayMs + " ms (delay)");
        mAlarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                mEidSuspendAlarmPendingIntent);
    }

    /**
     * Checks if there are enough cached EIDs for suspend mode.
     *
     * @return true if there are enough EIDs, false otherwise.
     */
    public boolean hasEnoughAdapterSuspendEids() {
        synchronized (mLock) {
            return hasEnoughAdapterSuspendEidsLocked();
        }
    }

    private boolean hasEnoughAdapterSuspendEidsLocked() {
        int expiredCount = getExpiredEidCountLocked();
        if (expiredCount == -1) {
            return false;
        }

        List<PoweredOffFindingEphemeralId> eids = mCachedEphemeralIdList.getEphemeralIds();
        int remainingCount = eids.size() - expiredCount;
        return remainingCount >= mAdapterSuspendEidCount;
    }

    private void handleSuspendAlarm() {
        synchronized (mLock) {
            if (!mIsSuspendMode) {
                Log.w(TAG, "Suspend alarm fired but we are not in suspend mode anymore. Ignoring.");
                return;
            }
            if (hasEnoughAdapterSuspendEidsLocked()) {
                Log.i(TAG, "Suspend alarm fired, we have enough cached EIDs. "
                        + "Sending to controller.");
                sendSuspendEidsAndScheduleAlarmLocked();
            } else {
                Log.i(TAG, "Suspend alarm fired, not enough EIDs. Refreshing from app.");
                refreshEidsFromApp();
            }
        }
    }

    private void sendSuspendEidsAndScheduleAlarmLocked() {
        List<PoweredOffFindingEphemeralId> validEids =
                getValidEidsLocked(EID_REASON_ADAPTER_SUSPEND);
        if (validEids == null || validEids.isEmpty()) {
            Log.wtf(TAG, "No valid EIDs to send during suspend alarm.");
            handleSuspendRefreshFailureLocked();
            return;
        }
        if (mSuspendAlarmCallback != null) {
            mSuspendAlarmCallback.onSendSuspendEids(validEids);
        }
        mSuspendRetryCount = 0;
        scheduleSuspendAlarmLocked(validEids.size());
    }

    private void handleSuspendRefreshFailureLocked() {
        if (mSuspendRetryCount < MAX_SUSPEND_RETRIES) {
            mSuspendRetryCount++;
            Log.w(TAG, "Suspend EID refresh failed. Scheduling retry "
                    + mSuspendRetryCount + "/" + MAX_SUSPEND_RETRIES + " in "
                    + SUSPEND_RETRY_INTERVAL_MINUTES + " minutes.");
            scheduleSuspendAlarmDelayLocked(SUSPEND_RETRY_INTERVAL_MS);
        } else {
            Log.e(TAG, "Suspend EID refresh failed. Reached max retries ("
                    + MAX_SUSPEND_RETRIES + "). Stopping retries.");
        }
    }

    /**
     * Sets the callback to be invoked when the suspend alarm fires and new EIDs need to be sent.
     *
     * @param callback the callback to set.
     */
    public void setSuspendAlarmCallback(SuspendAlarmCallback callback) {
        synchronized (mLock) {
            mSuspendAlarmCallback = callback;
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
        pw.println("    mCachedEidCount: " + mCachedEidCount);
        pw.println("    mAdapterSuspendEidCount: " + mAdapterSuspendEidCount);
        pw.println("    mPowerOffEidCount: " + mPowerOffEidCount);
        synchronized (mLock) {
            pw.println("    mCachedEphemeralIdList is null: " + (mCachedEphemeralIdList == null));
            if (mCachedEphemeralIdList != null) {
                String readableTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(ZoneId.systemDefault())
                        .format(Instant.ofEpochMilli(
                                mCachedEphemeralIdList.getFirstEphemeralIdTimestamp()));
                pw.println("      mCachedEphemeralIdList timestamp: " + readableTime
                        + " (" + mCachedEphemeralIdList.getFirstEphemeralIdTimestamp() + ")");
                pw.println("      mCachedEphemeralIdList rotation exponent: "
                        + mCachedEphemeralIdList.getRotationExponent());
                pw.println("      mCachedEphemeralIdList size: "
                        + mCachedEphemeralIdList.getEphemeralIds().size());
            }
            pw.println("    mEidRefreshIntervalMs: " + mEidRefreshIntervalMs);
        }
        pw.println("    mPoweredOffFindingCallback is null: "
                + (mPoweredOffFindingCallback == null));
    }
}
