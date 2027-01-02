// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.heartline.datalayer.DataLayerTransport
import com.heartline.logging.HLog
import com.heartline.shared.diag.LogOffload
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.SyncMessageQueue
import com.heartline.shared.sync.WatchSyncEngine
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.di.APP_SCOPE
import com.heartline.wear.diag.RawCapture
import com.heartline.wear.monitor.Charging
import com.heartline.wear.monitor.PowerGuard
import com.heartline.wear.monitor.WatchMonitorOutput
import com.heartline.wear.monitor.WatchSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit

/** Pushes the outbox to the phone; retried with backoff until everything is acked. */
class SyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params),
    KoinComponent {
    private val engine: WatchSyncEngine by inject()
    private val store: WatchRecordStore by inject()
    private val logs: LogOffload by inject()

    override suspend fun doWork(): Result {
        val runId = synchronized(stateLock) {
            if (activeRunId != 0L) {
                rerun = true
                return Result.success()
            }
            val id = ++nextRunId
            activeRunId = id
            id
        }
        val isDeferred = inputData.getBoolean(KEY_DEFERRED, false)
        var waiting = false
        var stalled = false
        try {
            while (true) {
                val sent = engine.flush()
                if (sent > 0) awaitAcks()
                // Log segments and raw sensor sessions piggyback on charging or wait for the local buffer threshold.
                val throttledOffCharger = PowerGuard.shouldThrottleActiveMonitoring(applicationContext) &&
                    !Charging.isCharging(applicationContext)
                val offloadAllowed = shouldOffloadLogs(applicationContext)
                if (offloadAllowed) {
                    logs.run()
                } else if (throttledOffCharger) {
                    HLog.i("Heartline/Sync", "log offload deferred: power saver or low battery")
                }
                // Heart-rate batches and alerts wait in the outbox too: retried like records, not left for the next delivery.
                waiting = hasPendingOutbox(store)
                stalled = offloadAllowed && logs.stalled
                val loop = synchronized(stateLock) {
                    if (activeRunId != runId) {
                        false
                    } else if (rerun && !isStopped) {
                        rerun = false
                        true
                    } else {
                        activeRunId = 0L
                        false
                    }
                }
                if (!loop) break
            }
        } finally {
            synchronized(stateLock) {
                if (activeRunId == runId) activeRunId = 0L
            }
        }
        val needsRetry = waiting || stalled
        if (isDeferred && needsRetry) {
            enqueue(applicationContext, replace = false, initialDelayMs = RETRY_HANDOFF_DELAY_MS)
            return Result.success()
        }
        if (!needsRetry && !isDeferred) {
            runCatching { WorkManager.getInstance(applicationContext).cancelUniqueWork(DEFERRED_NAME) }
        }
        return if (!needsRetry) Result.success() else Result.retry()
    }

    private suspend fun awaitAcks() {
        if (!hasPendingOutbox(store)) return
        withTimeoutOrNull(ackWaitMs) {
            store.deliveries
                .onStart { emit(Unit) }
                .first { !hasPendingOutbox(store) }
        }
    }

    companion object {
        internal const val NAME = "heartline-sync"
        internal const val DEFERRED_NAME = "heartline-sync-deferred"
        internal const val KEY_DEFERRED = "deferred"
        const val DEFAULT_DEFERRED_DELAY_MS = 10 * 60_000L
        private const val RETRY_HANDOFF_DELAY_MS = 30_000L
        const val RAW_OFFLOAD_THRESHOLD_BYTES = 10L * 1024 * 1024
        const val LOG_OFFLOAD_THRESHOLD_BYTES = 5L * 1024 * 1024
        const val MAX_DEFERRED_LOG_FILES = 50
        private const val DEFAULT_ACK_WAIT_MS = 2_000L

        internal var ackWaitMs: Long = DEFAULT_ACK_WAIT_MS

        private val stateLock = Any()
        private var activeRunId = 0L
        private var nextRunId = 0L
        private var rerun = false

        internal suspend fun hasPendingOutbox(store: WatchRecordStore): Boolean = store.hasPending()

        internal fun logOffloadAllowed(
            charging: Boolean,
            throttled: Boolean,
            logBytes: Long,
            rawBytes: Long,
            pendingFiles: Int,
        ): Boolean = when {
            charging -> true
            throttled -> false
            else -> rawBytes >= RAW_OFFLOAD_THRESHOLD_BYTES ||
                logBytes >= LOG_OFFLOAD_THRESHOLD_BYTES ||
                pendingFiles >= MAX_DEFERRED_LOG_FILES
        }

        internal fun shouldOffloadLogs(
            context: Context,
            pendingFiles: Int = HLog.segmentFiles().size + RawCapture.files().size,
        ): Boolean = logOffloadAllowed(
            charging = Charging.isCharging(context),
            throttled = PowerGuard.shouldThrottleActiveMonitoring(context),
            logBytes = HLog.sizeBytes(),
            rawBytes = RawCapture.sizeBytes(),
            pendingFiles = pendingFiles,
        )

        suspend fun hasPendingWork(context: Context, store: WatchRecordStore): Boolean {
            if (hasPendingOutbox(store)) return true
            val pendingFiles = HLog.segmentFiles().size + RawCapture.files().size
            return pendingFiles > 0 && shouldOffloadLogs(context, pendingFiles = pendingFiles)
        }

        internal suspend fun enqueueAfterInbound(context: Context, store: WatchRecordStore) {
            if (hasPendingOutbox(store)) {
                enqueue(context, replace = true)
            } else if (hasPendingWork(context, store)) {
                enqueue(context, replace = false)
            }
        }

        fun enqueue(context: Context, replace: Boolean = true, initialDelayMs: Long = 0L) {
            val shouldEnqueue = synchronized(stateLock) {
                if (activeRunId != 0L) {
                    // Never cancel an active worker mid-flight (doing so cancels CapabilityClient /
                    // ChannelClient awaits and triggers backoff); ask it to run another pass instead.
                    if (replace) rerun = true
                    false
                } else {
                    true
                }
            }
            if (!shouldEnqueue) return
            val work = WorkManager.getInstance(context)
            if (initialDelayMs <= 0L) {
                work.cancelUniqueWork(DEFERRED_NAME)
            }
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .apply {
                    if (initialDelayMs > 0L) setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                }
                .build()
            val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            work.enqueueUniqueWork(NAME, policy, request)
        }

        fun enqueueDeferred(context: Context, delayMs: Long = DEFAULT_DEFERRED_DELAY_MS) {
            val shouldEnqueue = synchronized(stateLock) {
                if (activeRunId != 0L) {
                    rerun = true
                    false
                } else {
                    true
                }
            }
            if (!shouldEnqueue) return
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_DEFERRED to true))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(DEFERRED_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/** Receives acks and delete requests from the phone. */
class WatchSyncService : WearableListenerService() {
    private val engine: WatchSyncEngine by inject()
    private val transport: DataLayerTransport by inject()
    private val store: WatchRecordStore by inject()
    private val messageQueue: SyncMessageQueue by inject()
    private val scope: CoroutineScope by inject(APP_SCOPE)
    private val settings: WatchSettingsStore by inject()
    private val output: WatchMonitorOutput by inject()
    private val help: com.heartline.wear.help.WatchHelpStore by inject()
    private val watchPosition: com.heartline.wear.help.WatchPosition by inject()

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == Protocol.LINK_PING) {
            transport.noteInbound()
            val token = event.data
            if (token.size == 36) {
                scope.launch {
                    runCatching { transport.sendToOne(Protocol.LINK_PONG, token) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            HLog.w("Heartline/Sync", "link ping echo failed", e)
                        }
                }
            }
            return
        }
        if (event.path == com.heartline.wear.help.WatchPosition.GPS_REQUEST_PATH) {
            transport.noteInbound()
            if (com.heartline.wear.BuildConfig.WATCH_GPS && event.data.size <= 256) {
                watchPosition.request(event.sourceNodeId, event.data.decodeToString())
            }
            return
        }
        if (event.path == com.heartline.wear.help.WatchHelpStore.HELP_PATH) {
            transport.noteInbound()
            if (event.data.size > 512) return
            val payload = event.data.decodeToString()
            scope.launch {
                runCatching { help.receive(payload) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        HLog.w("Heartline/Sync", "help message failed", e)
                    }
            }
            return
        }
        val envelope = Envelope(event.path, event.data)
        val handleTask: suspend () -> Unit = {
            runCatching {
                transport.deliver(envelope)
                engine.handle(envelope)
                if (event.path != Protocol.RECORD_ACK && event.path != Protocol.LOGS_ARCHIVE_ACK) {
                    SyncWorker.enqueueAfterInbound(this@WatchSyncService, store)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                HLog.w("Heartline/Sync", "message ${event.path} failed", e)
            }
        }
        if (event.path == Protocol.MEASURE_CANCEL) {
            scope.launch { handleTask() }
        } else {
            messageQueue.submit(handleTask)
        }
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name != Protocol.CAPABILITY_PHONE || capabilityInfo.nodes.isEmpty()) return
        HLog.i("Heartline/Sync", "capability '${capabilityInfo.name}' reachable: ${capabilityInfo.nodes.joinToString { it.id }}")
        transport.onPeerReachable()
        scope.launch {
            runCatching {
                val resend = settings.reconnectActivitiesToSend()
                if (resend.isNotEmpty()) {
                    output.enqueueActivities(resend)
                } else {
                    settings.requestActivityResend()
                }
                SyncWorker.enqueueAfterInbound(this@WatchSyncService, store)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                HLog.w("Heartline/Sync", "capability wakeup failed", e)
            }
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        scope.launch {
            runCatching {
                val data = transport.readChannel(channel)
                messageQueue.submit {
                    runCatching {
                        engine.handle(Envelope(channel.path, data))
                        SyncWorker.enqueueAfterInbound(this@WatchSyncService, store)
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        HLog.w("Heartline/Sync", "channel ${channel.path} handle failed", e)
                    }
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                HLog.w("Heartline/Sync", "channel ${channel.path} failed", e)
            }
        }
    }
}
