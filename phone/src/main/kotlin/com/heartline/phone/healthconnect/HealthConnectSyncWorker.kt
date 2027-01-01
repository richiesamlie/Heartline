// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.heartline.logging.HLog
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Runs durable background sync jobs to Android Health Connect when the user has opted in. */
class HealthConnectSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params),
    KoinComponent {
    private val sync: HealthConnectSyncManager by inject()

    override suspend fun doWork(): Result {
        val mode = inputData.getString(KEY_MODE) ?: return Result.success()
        return try {
            when (mode) {
                MODE_ALL -> sync.syncAll(importProfile = inputData.getBoolean(KEY_IMPORT_PROFILE, false))
                MODE_RECORD -> inputData.getString(KEY_RECORD_ID)?.let { sync.syncRecord(it) }
                MODE_RECENT -> sync.syncRecentBackground()
                MODE_SLEEP_DAY -> {
                    val day = inputData.getLong(KEY_SLEEP_DAY, Long.MIN_VALUE)
                    if (day != Long.MIN_VALUE) sync.syncSleepDay(day)
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            HLog.w(TAG, "health connect worker failed (mode=$mode)", t)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "Heartline/HC"
        const val WORK_TAG = "heartline-health-connect"
        private const val WORK_ALL = "heartline-hc-all"
        private const val WORK_RECENT = "heartline-hc-recent"
        private const val WORK_RECORD_PREFIX = "heartline-hc-rec-"
        private const val WORK_SLEEP_PREFIX = "heartline-hc-sleep-"

        private const val KEY_MODE = "mode"
        private const val KEY_RECORD_ID = "record_id"
        private const val KEY_SLEEP_DAY = "sleep_day"
        private const val KEY_IMPORT_PROFILE = "import_profile"

        private const val MODE_ALL = "all"
        private const val MODE_RECORD = "record"
        private const val MODE_RECENT = "recent"
        private const val MODE_SLEEP_DAY = "sleep_day"
        private const val MAX_RETRIES = 3

        fun enqueueAll(context: Context, importProfile: Boolean = false) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_ALL)
                .putBoolean(KEY_IMPORT_PROFILE, importProfile)
                .build()
            val req = OneTimeWorkRequestBuilder<HealthConnectSyncWorker>()
                .setInputData(data)
                .addTag(WORK_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_ALL, ExistingWorkPolicy.REPLACE, req)
        }

        fun enqueueRecord(context: Context, recordId: String) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_RECORD)
                .putString(KEY_RECORD_ID, recordId)
                .build()
            val req = OneTimeWorkRequestBuilder<HealthConnectSyncWorker>()
                .setInputData(data)
                .addTag(WORK_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$WORK_RECORD_PREFIX$recordId", ExistingWorkPolicy.REPLACE, req)
        }

        fun enqueueRecent(context: Context) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_RECENT)
                .build()
            val req = OneTimeWorkRequestBuilder<HealthConnectSyncWorker>()
                .setInputData(data)
                .addTag(WORK_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_RECENT, ExistingWorkPolicy.REPLACE, req)
        }

        fun enqueueSleepDay(context: Context, dayEpoch: Long) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_SLEEP_DAY)
                .putLong(KEY_SLEEP_DAY, dayEpoch)
                .build()
            val req = OneTimeWorkRequestBuilder<HealthConnectSyncWorker>()
                .setInputData(data)
                .addTag(WORK_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$WORK_SLEEP_PREFIX$dayEpoch", ExistingWorkPolicy.REPLACE, req)
        }

        fun cancelRecord(context: Context, recordId: String) {
            WorkManager.getInstance(context).cancelUniqueWork("$WORK_RECORD_PREFIX$recordId")
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG)
        }
    }
}
