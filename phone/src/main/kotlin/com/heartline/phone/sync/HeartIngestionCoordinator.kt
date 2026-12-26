// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sync

import com.heartline.logging.HLog
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.heart.PosturalAlertEvaluator
import com.heartline.phone.sleep.SleepMlEvaluator
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.describe
import com.heartline.shared.sleep.SleepEpochAccumulator
import com.heartline.shared.stress.StressLimits
import com.heartline.shared.sync.HeartDataSink
import com.heartline.shared.vitals.VitalsLimits
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates incoming heart batches and watch alerts from [PhoneSyncEngine]: persists data in
 * [HeartRepository], updates synced limits, evaluates phone-side postural patterns and sleep ML
 * staging, and notifies on fresh alerts.
 */
class HeartIngestionCoordinator(
    private val heart: HeartRepository,
    private val evaluator: PosturalAlertEvaluator? = null,
    private val sleepEvaluator: SleepMlEvaluator? = null,
    private val onLimits: suspend (HeartLimits) -> Unit = {},
    private val onVitalsLimits: suspend (VitalsLimits) -> Unit = {},
    private val onStressLimits: suspend (StressLimits) -> Unit = {},
    private val watchVersion: suspend () -> String? = { null },
    private val posturalScope: CoroutineScope? = null,
    private val onAlert: suspend (HealthAlert) -> Unit = {},
    private val onAlertId: ((String) -> Unit)? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val onBatchStored: (suspend (HrBatch) -> Unit)? = null,
) : HeartDataSink {
    private data class PendingSleep(val refMs: Long, val epochSpan: LongRange?)

    private val posturalRunning = AtomicBoolean(false)
    private val pendingPosturalMs = AtomicLong(Long.MIN_VALUE)
    private val sleepRunning = AtomicBoolean(false)
    private val pendingSleep = AtomicReference<PendingSleep?>(null)
    private val batchLock = Mutex()
    private val seenBatchIds = LinkedHashSet<String>()

    override suspend fun saveBatch(batch: HrBatch) {
        if (batch.id.startsWith("demo-", ignoreCase = true)) {
            HLog.w("Heartline/Sync", "rejected synthetic heart batch id=${batch.id}")
            return
        }
        val newest = batchLock.withLock {
            val id = batch.id.takeIf { it.isNotBlank() }
            if (id != null && id in seenBatchIds) {
                HLog.i("Heartline/Sync", "duplicate heart batch id=$id, skipped")
                return
            }
            heart.storeBatch(batch).also {
                if (id != null) {
                    if (seenBatchIds.size >= MAX_SEEN_BATCHES) {
                        val oldest = seenBatchIds.iterator()
                        oldest.next()
                        oldest.remove()
                    }
                    seenBatchIds.add(id)
                }
            }
        }
        batch.limits?.let { onLimits(it) }
        batch.vitals?.let { onVitalsLimits(it) }
        batch.stressLimits?.let { onStressLimits(it) }
        if (newest != null) {
            val eval = evaluator
            val scope = posturalScope
            if (eval != null && scope == null) {
                eval.evaluateIfDue(newest)?.let { alert -> onAlertId?.invoke(alert.id) ?: onAlert(alert) }
            } else if (eval != null && scope != null) {
                schedulePostural(scope, eval, newest)
            }
        }
        val sleepEval = sleepEvaluator
        val hasSleepMinutes = batch.minutes.any { it.activity == HrContext.SLEEP }
        if (sleepEval != null && (batch.sleepEpochs.isNotEmpty() || batch.activities.isNotEmpty() || hasSleepMinutes)) {
            val epochMs = SleepEpochAccumulator.DEFAULT_EPOCH_SEC * 1_000L
            val refMs = listOfNotNull(
                newest,
                batch.sleepEpochs.maxOfOrNull { it.epochStartMs + epochMs },
                batch.activities.maxOfOrNull { it.atMs },
            ).maxOrNull()
            if (refMs != null) {
                val incomingSpan = if (hasSleepMinutes || batch.sleepEpochs.isEmpty()) {
                    null
                } else {
                    val minStart = batch.sleepEpochs.minOf { it.epochStartMs }
                    val maxStart = batch.sleepEpochs.maxOf { it.epochStartMs }
                    minStart..(maxStart + epochMs - 1L)
                }
                val scope = posturalScope
                if (scope == null) {
                    sleepEval.evaluateRecentIfNeeded(refMs, incomingSpan)
                } else {
                    scheduleSleep(scope, sleepEval, refMs, incomingSpan)
                }
            }
        }
        onBatchStored?.let { hook ->
            runCatching { hook(batch) }.onFailure {
                if (it is CancellationException) throw it
                HLog.w("Heartline/HC", "batch sync enqueue failed for ${batch.id}", it)
            }
        }
    }

    private fun schedulePostural(scope: CoroutineScope, eval: PosturalAlertEvaluator, newest: Long) {
        pendingPosturalMs.accumulateAndGet(newest) { cur, n -> if (cur == Long.MIN_VALUE) n else maxOf(cur, n) }
        if (posturalRunning.compareAndSet(false, true)) launchPosturalDrain(scope, eval)
    }

    private fun launchPosturalDrain(scope: CoroutineScope, eval: PosturalAlertEvaluator) {
        scope.launch {
            var cancelled = false
            try {
                while (true) {
                    val target = pendingPosturalMs.getAndSet(Long.MIN_VALUE)
                    if (target == Long.MIN_VALUE) break
                    try {
                        eval.evaluateIfDue(target)?.let { alert -> onAlertId?.invoke(alert.id) ?: onAlert(alert) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        HLog.w("Heartline/Alert", "postural evaluation failed", t)
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                posturalRunning.set(false)
                if (!cancelled && pendingPosturalMs.get() != Long.MIN_VALUE && posturalRunning.compareAndSet(false, true)) {
                    launchPosturalDrain(scope, eval)
                }
            }
        }
    }

    private fun scheduleSleep(scope: CoroutineScope, eval: SleepMlEvaluator, refMs: Long, epochSpan: LongRange?) {
        val next = PendingSleep(refMs, epochSpan)
        pendingSleep.accumulateAndGet(next) { cur, n ->
            if (cur == null) {
                n
            } else if (n == null) {
                cur
            } else {
                val mergedSpan = if (cur.epochSpan == null || n.epochSpan == null) {
                    null
                } else {
                    minOf(cur.epochSpan.first, n.epochSpan.first)..maxOf(cur.epochSpan.last, n.epochSpan.last)
                }
                PendingSleep(maxOf(cur.refMs, n.refMs), mergedSpan)
            }
        }
        if (sleepRunning.compareAndSet(false, true)) launchSleepDrain(scope, eval)
    }

    private fun launchSleepDrain(scope: CoroutineScope, eval: SleepMlEvaluator) {
        scope.launch {
            var cancelled = false
            try {
                while (true) {
                    val target = pendingSleep.getAndSet(null) ?: break
                    try {
                        eval.evaluateRecentIfNeeded(target.refMs, target.epochSpan)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        HLog.w("Heartline/Sleep", "sleep ML evaluation failed", t)
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                sleepRunning.set(false)
                if (!cancelled && pendingSleep.get() != null && sleepRunning.compareAndSet(false, true)) {
                    launchSleepDrain(scope, eval)
                }
            }
        }
    }

    override suspend fun saveAlert(alert: HealthAlert) {
        if (alert.id.startsWith("demo-", ignoreCase = true)) {
            HLog.w("Heartline/Sync", "rejected synthetic alert id=${alert.id}")
            return
        }
        val from = watchVersion()
        val fresh = heart.storeAlert(alert, watchVersion = from, pendingSinceMs = if (onAlertId != null) now() else null)
        val shouldDispatch = fresh && alert.watchPosted != true
        HLog.i(
            "Heartline/Alert",
            "received ${alert.describe()} watch=${from ?: "unknown"} " +
                if (shouldDispatch) "dispatching" else if (fresh) "already posted on watch" else "duplicate, not notified",
        )
        if (shouldDispatch) onAlertId?.invoke(alert.id) ?: onAlert(alert)
    }

    private companion object {
        const val MAX_SEEN_BATCHES = 512
    }
}
