// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.heartline.logging.HLog
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.vitals.Spo2Attempt
import com.heartline.shared.vitals.Spo2Outcome
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.Spo2Schedule
import com.heartline.shared.vitals.TempSample
import com.heartline.shared.vitals.VitalsBaseline
import com.heartline.shared.vitals.VitalsHistory
import com.heartline.shared.vitals.VitalsMonitor
import com.heartline.shared.vitals.VitalsQuality
import com.heartline.wear.link.AppForeground
import com.heartline.wear.quick.QuickSources
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.sensor.QuickEvent
import com.heartline.wear.sensor.QuickHint
import com.heartline.wear.sensor.QuickSource
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class BackgroundPreemptedException : CancellationException("preempted by foreground measurement")

private class AlarmTimeoutException : CancellationException("vitals sensor timed out (alarm)")

@Serializable
data class PendingSpo2Recheck(
    val first: Spo2Sample,
    val rechecks: List<Spo2Sample> = emptyList(),
    val missed: Int = 0,
    val waitedS: Int? = null,
    val scheduledAtMs: Long,
    val dueAtMs: Long,
    val expiresAtMs: Long,
)

/** One background measurement at a time: the sensors are shared by the rhythm and vitals workers. */
object BackgroundSensors {
    val lock = Mutex()
    private val activeLock = Any()
    private var activeJob: Job? = null
    private var preemptedFlag: AtomicBoolean? = null

    suspend fun <T> runPreemptible(block: suspend () -> T): T? {
        val flag = AtomicBoolean(false)
        return try {
            coroutineScope {
                val child = async { block() }
                synchronized(activeLock) {
                    if (!child.isCompleted) {
                        activeJob = child
                        preemptedFlag = flag
                    }
                }
                try {
                    child.await()
                } finally {
                    synchronized(activeLock) {
                        if (activeJob === child) {
                            activeJob = null
                            preemptedFlag = null
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            if (flag.get() && currentCoroutineContext().isActive) null else throw e
        }
    }

    fun preempt(reason: String = "foreground measurement") {
        val (job, flag) = synchronized(activeLock) { activeJob to preemptedFlag }
        if (job != null && job.isActive) {
            HLog.i("Heartline/Monitor", "preempting background sensor work ($reason)")
            flag?.set(true)
            job.cancel(BackgroundPreemptedException())
        }
    }
}

/** Runs one on-demand measurement to its end: the result, and whether the wearer moved meanwhile. */
object VitalsMeasurer {
    /** [failure]: why there is no result ("hold still", "low signal", "timed out"), for the log. */
    data class Reading(val summary: RecordSummary?, val moved: Boolean, val failure: String? = null, val tookMs: Long = 0)

    /** [stopOnMove]: end at the first "hold still" (background tries: the light needn't stay on for nothing). */
    suspend fun measure(source: QuickSource, timeoutMs: Long = (source.seconds + 25) * 1_000L, stopOnMove: Boolean = false): Reading {
        var moved = false
        var lastHint: QuickHint? = null
        val startNs = System.nanoTime()
        val end = withTimeoutOrNull(timeoutMs) {
            source.measure(null)
                .onEach {
                    if (it is QuickEvent.Progress) it.hint?.let { h -> lastHint = h }
                    if (it is QuickEvent.Progress && it.hint == QuickHint.HOLD_STILL) moved = true
                }
                .first { it is QuickEvent.Result || it is QuickEvent.Failed || (stopOnMove && it is QuickEvent.Progress && it.hint == QuickHint.HOLD_STILL) }
        }
        val failure = when (end) {
            is QuickEvent.Result -> null
            is QuickEvent.Failed -> "failed: ${end.problem ?: end.hint ?: "unknown"}"
            is QuickEvent.Progress -> STOPPED_MOVED
            else -> "timed out" + (lastHint?.let { " ($it)" } ?: "")
        }
        return Reading((end as? QuickEvent.Result)?.summary, moved, failure, (System.nanoTime() - startNs) / 1_000_000L)
    }

    const val STOPPED_MOVED = "moved"
}

/**
 * Background blood oxygen and skin temperature (docs/algorithms/VITALS_MONITORING.md). Every 30
 * minutes: skin temperature in sleep (hourly by day), SpO2 every hour awake and asleep, only while
 * the watch is worn and the wearer still ([Spo2Schedule]: a moving wearer is tried again 10
 * minutes later, up to four times an hour). A low SpO2 reading is checked again 2 minutes later,
 * twice at most; a normal re-check overrides it, no re-check result leaves it as it is, and three
 * low in a row notify (not when all three are low confidence).
 */
class VitalsWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params),
    KoinComponent {
    private val sources: QuickSources by inject()
    private val store: WatchSettingsStore by inject()
    private val output: WatchMonitorOutput by inject()
    private val profile: WatchProfileStore by inject()
    private val notifier: WatchNotifier by inject()
    private val measurements: com.heartline.wear.remote.RemoteMeasureCoordinator by inject()

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ForegroundInfo(WatchNotifier.MONITOR_ID, notifier.monitoring(), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
    } else {
        ForegroundInfo(WatchNotifier.MONITOR_ID, notifier.monitoring())
    }

    private class Spo2AttemptBox(val sample: Spo2Sample?)

    private fun blockedForSensors(): Boolean =
        AppForeground.resumed || measurements.busy || Charging.isCharging(applicationContext) || PowerGuard.isPowerSaveMode(applicationContext)

    private fun blockReason(): Spo2Outcome? = when {
        Charging.isCharging(applicationContext) -> Spo2Outcome.CHARGING
        PowerGuard.isPowerSaveMode(applicationContext) -> Spo2Outcome.LOW_BATTERY
        AppForeground.resumed || measurements.busy -> Spo2Outcome.APP_OPEN
        else -> null
    }

    override suspend fun doWork(): Result {
        val settings = store.settings.value.normalized()
        val startNow = clock()
        val monitor = VitalsMonitor { UUID.randomUUID().toString() }
        val spo2Samples = mutableListOf<Spo2Sample>()
        val temps = mutableListOf<TempSample>()
        val alerts = mutableListOf<HealthAlert>()
        val attempts = mutableListOf<Spo2Attempt>()

        var pending = store.pendingSpo2Recheck
        if (!settings.spo2Active && !settings.skinTempActive) {
            if (pending != null) {
                HLog.i(TAG, "finalizing pending SpO2 re-check (monitoring disabled)")
                finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
                emitOutputs(monitor, settings, clock(), HrContext.REST, spo2Samples, temps, attempts, alerts)
            }
            return Result.success()
        }

        val spo2Allowed = allowed(Metric.SPO2)
        val tempAllowed = allowed(Metric.SKIN_TEMPERATURE)
        if (pending != null) {
            val invalidReason = when {
                !settings.spo2Active -> "disabled"
                !spo2Allowed -> "permission revoked"
                startNow < pending.scheduledAtMs - CLOCK_STEP_BACK_GRACE_MS -> "clock stepped back"
                startNow > pending.expiresAtMs || startNow > pending.first.tsMs + MAX_RECHECK_CHAIN_MS -> "expired"
                else -> null
            }
            if (invalidReason != null) {
                HLog.i(TAG, "finalizing pending SpO2 re-check ($invalidReason)")
                finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
                pending = null
            }
        }

        val lastWorn = store.lastPassiveHeartRateMs
        // Unknown right after an update or install: then the off-body sensor below decides.
        if (settings.passiveHeartRate && lastWorn != null && startNow - lastWorn > NOT_WORN_MS) {
            if (pending != null) finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
            emitOutputs(monitor, settings, startNow, HrContext.REST, spo2Samples, temps, attempts, alerts)
            HLog.i(TAG, "vitals skipped: not worn")
            return Result.success()
        }
        // Whether a SpO2 try is due now: then the phone hears why it didn't happen, if it doesn't.
        val spo2CoolingDown = isSpo2RetryCoolingDown(startNow)
        val spo2Due = settings.spo2Active && spo2Allowed && pending == null &&
            !spo2CoolingDown && startNow - store.lastSpo2Ms >= (settings.spo2Interval - 5) * MINUTE
        // On the charger the watch is off the wrist: no red light, no temperature reading.
        if (Charging.isCharging(applicationContext)) {
            if (pending != null) finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
            if (spo2Due) attempts += Spo2Attempt(startNow, Spo2Outcome.CHARGING)
            emitOutputs(monitor, settings, startNow, HrContext.REST, spo2Samples, temps, attempts, alerts)
            HLog.i(TAG, "vitals skipped: charging")
            return Result.success()
        }
        // Under Power Saver active background vitals step back so essential watch functions keep running.
        if (PowerGuard.isPowerSaveMode(applicationContext)) {
            if (pending != null) finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
            if (spo2Due) attempts += Spo2Attempt(startNow, Spo2Outcome.LOW_BATTERY)
            emitOutputs(monitor, settings, startNow, HrContext.REST, spo2Samples, temps, attempts, alerts)
            HLog.i(TAG, "vitals skipped: power saver")
            return Result.success()
        }

        val minute = startNow / MINUTE * MINUTE
        val context = store.activityAt(minute) ?: HrContext.REST
        val asleep = context == HrContext.SLEEP
        val tempDue = settings.skinTempActive && startNow - store.lastTempMs >= if (asleep) 25 * MINUTE else 55 * MINUTE

        // A Heartline screen is open or a measurement is running: the on-screen measurement and this one would
        // take each other's tracker. Try again in 15 minutes when permitted work is actually due.
        if (AppForeground.resumed || measurements.busy) {
            if (pending != null && startNow >= pending.dueAtMs - RECHECK_EARLY_GRACE_MS) {
                finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
            }
            if (spo2Due || (tempDue && tempAllowed)) BackgroundMonitoring.scheduleVitalsRetry(applicationContext)
            if (spo2Due) attempts += Spo2Attempt(startNow, Spo2Outcome.APP_OPEN, retryAtMs = startNow + 15 * MINUTE)
            emitOutputs(monitor, settings, startNow, context, spo2Samples, temps, attempts, alerts)
            HLog.i(TAG, "vitals put off: measurement or app active")
            return Result.success()
        }
        if (context == HrContext.EXERCISE) {
            if (pending != null && startNow >= pending.dueAtMs - RECHECK_EARLY_GRACE_MS) {
                finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
            }
            emitOutputs(monitor, settings, startNow, context, spo2Samples, temps, attempts, alerts)
            return Result.success()
        }

        // Steps over the last minutes (awake, even a few spoil a blood-oxygen reading).
        val steps = (0 until Spo2Schedule.STEP_MINUTES).maxOf { store.activity.stepsPerMinute(minute - it * MINUTE) }
        val every = settings.spo2Interval
        fun decide(atMs: Long, armMoved: Boolean): Spo2Schedule.Decision {
            val retries = Spo2Schedule.retriesNow(store.spo2RetrySlot, store.spo2Retries, atMs, every)
            return Spo2Schedule.decide(
                atMs, store.lastSpo2Ms, every, asleep, settings.spo2InSleep, battery(), steps,
                context == HrContext.ACTIVE, armMoved, retries,
            )
        }

        val tempCanRun = tempDue && tempAllowed && (asleep || battery() >= PowerGuard.LOW_BATTERY)
        if (tempDue && tempAllowed && !asleep && battery() < PowerGuard.LOW_BATTERY) {
            HLog.i(TAG, "temperature skipped: low battery (${battery()} %)")
        }

        val duePending = pending?.takeIf { startNow >= it.dueAtMs - RECHECK_EARLY_GRACE_MS }
        var decision = if (pending != null || spo2CoolingDown) Spo2Schedule.Decision.Skip("not due") else decide(startNow, armMoved = false)
        val spo2WillMeasure = settings.spo2Active && spo2Allowed && decision == Spo2Schedule.Decision.Measure
        val needSensors = tempCanRun || spo2WillMeasure || duePending != null

        if (settings.spo2Active && spo2Allowed && pending == null && !spo2WillMeasure) {
            handleNonMeasureSpo2Decision(decision, startNow, every, waitedS = null, attempts = attempts)
        }

        if (needSensors) BackgroundSensors.lock.withLock {
            val lockNow = clock()
            val lockTempCanRun = tempCanRun && (lockNow - store.lastTempMs >= if (asleep) 25 * MINUTE else 55 * MINUTE)
            val currentPending = store.pendingSpo2Recheck
            val lockDuePending = duePending?.let { expected ->
                currentPending?.takeIf { cur ->
                    cur.scheduledAtMs == expected.scheduledAtMs &&
                        cur.dueAtMs == expected.dueAtMs &&
                        lockNow >= cur.dueAtMs - RECHECK_EARLY_GRACE_MS
                }
            }
            val lockSpo2AlreadyHandled = currentPending != null ||
                isSpo2RetryCoolingDown(lockNow) ||
                lockNow - store.lastSpo2Ms < (every - 5) * MINUTE
            val lockSpo2WillMeasure = spo2WillMeasure && !lockSpo2AlreadyHandled
            if (!lockTempCanRun && !lockSpo2WillMeasure && lockDuePending == null) {
                HLog.i(TAG, "vitals skipped: already handled while waiting for sensor lock")
                return@withLock
            }
            val wakeLock = acquireSensorWakeLock()
            try {
                val reason = blockReason()
                if (reason != null) {
                    if (lockDuePending != null) {
                        HLog.i(TAG, "SpO2 re-check skipped before sensor start: $reason")
                        finalizePendingRecheck(lockDuePending, monitor, settings, spo2Samples, attempts, alerts)
                    }
                    if (lockSpo2WillMeasure) {
                        if (reason == Spo2Outcome.APP_OPEN) BackgroundMonitoring.scheduleVitalsRetry(applicationContext)
                        attempts += Spo2Attempt(
                            lockNow, reason,
                            retryAtMs = if (reason == Spo2Outcome.APP_OPEN) lockNow + 15 * MINUTE else null,
                        )
                    }
                    return@withLock
                }

                val wrist = WristState(applicationContext, turns = false, motion = false).also { it.start() }
                try {
                    delay(1_500)
                    if (wrist.offBody) {
                        HLog.i(TAG, "vitals skipped: off the wrist")
                        if (lockDuePending != null) {
                            handleMissedRecheck(lockDuePending, monitor, settings, spo2Samples, attempts, alerts)
                        }
                        if (lockSpo2WillMeasure) attempts += Spo2Attempt(clock(), Spo2Outcome.OFF_WRIST)
                        return@withLock
                    }
                    // Without the background sensor permission Android needs a (silent) foreground service.
                    if (!BackgroundMonitoring.hasBackgroundPermission(applicationContext)) {
                        runCatching { setForeground(foregroundInfo()) }.onFailure { HLog.w(TAG, "foreground refused", it) }
                    }
                    // Skin temperature: every 30 minutes asleep, hourly by day (skipped by day under low battery).
                    if (lockTempCanRun && !blockedForSensors()) {
                        sources[Metric.SKIN_TEMPERATURE]?.let { source ->
                            val reading = BackgroundSensors.runPreemptible { measureWithAlarm(source) }
                            val sampleAt = clock()
                            if (reading == null) {
                                HLog.i(TAG, "temperature preempted by active measurement")
                            } else {
                                val r = reading.summary as? RecordSummary.SkinTemperature
                                if (r == null) HLog.i(TAG, "temperature no result: ${reading.failure}")
                                if (r != null && !VitalsQuality.temperature(r.skinCelsius, r.ambientCelsius, store.lastAmbientC)) {
                                    HLog.i(TAG, "temperature ${r.skinCelsius} rejected (air ${r.ambientCelsius}, before ${store.lastAmbientC})")
                                }
                                if (r != null && VitalsQuality.temperature(r.skinCelsius, r.ambientCelsius, store.lastAmbientC)) {
                                    val since = store.asleepSince(sampleAt)
                                    val counted = asleep && since != null && sampleAt - since >= HOUR
                                    val sample = TempSample(sampleAt, r.skinCelsius, r.ambientCelsius, context, counted)
                                    temps += sample
                                    store.updateVitals { current -> monitor.onTemp(current, sample) }
                                    r.ambientCelsius?.let { store.lastAmbientC = it }
                                }
                                store.lastTempMs = sampleAt
                            }
                        }
                    }

                    // Persisted 2-minute low-SpO2 confirmation step (survives worker exit and CPU deep sleep).
                    if (lockDuePending != null) {
                        val source = sources[Metric.SPO2]
                        val blocked = blockReason()
                        if (source == null || blocked != null) {
                            HLog.i(TAG, "SpO2 re-check skipped: ${blocked ?: "no sensor"}")
                            finalizePendingRecheck(lockDuePending, monitor, settings, spo2Samples, attempts, alerts)
                        } else {
                            val attempt = BackgroundSensors.runPreemptible {
                                Spo2AttemptBox(spo2(source, lockDuePending.first.context, confirmation = true))
                            }
                            if (attempt == null) {
                                HLog.i(TAG, "SpO2 re-check preempted by active measurement")
                                finalizePendingRecheck(lockDuePending, monitor, settings, spo2Samples, attempts, alerts)
                            } else {
                                val nextSample = attempt.sample
                                if (nextSample == null) {
                                    handleMissedRecheck(lockDuePending, monitor, settings, spo2Samples, attempts, alerts)
                                } else {
                                    val updated = lockDuePending.copy(rechecks = lockDuePending.rechecks + nextSample, missed = 0)
                                    val currentVitals = store.vitals
                                    val needsMore = updated.rechecks.size < VitalsMonitor.RECHECKS &&
                                        monitor.needsRecheck(nextSample.percent, settings, currentVitals, nextSample.tsMs)
                                    val stepNow = clock()
                                    if (needsMore && stepNow + RECHECK_DELAY_MS <= lockDuePending.first.tsMs + MAX_RECHECK_CHAIN_MS) {
                                        scheduleNextRecheck(
                                            updated.copy(
                                                scheduledAtMs = stepNow,
                                                dueAtMs = stepNow + RECHECK_DELAY_MS,
                                                expiresAtMs = stepNow + MAX_RECHECK_ELAPSED_MS,
                                            ),
                                        )
                                        HLog.i(TAG, "SpO2 ${nextSample.percent} still low: scheduled re-check ${updated.rechecks.size + 1}")
                                    } else {
                                        finalizePendingRecheck(updated, monitor, settings, spo2Samples, attempts, alerts)
                                    }
                                }
                            }
                        }
                        return@withLock
                    }

                    // Blood oxygen: once per interval, awake and asleep, by the rules of Spo2Schedule.
                    // Awake: wait for a still arm (within 2 minutes in all) rather than giving up at the first movement.
                    var waitedS: Int? = null
                    if (lockSpo2WillMeasure && !asleep && !blockedForSensors()) {
                        val still = BackgroundSensors.runPreemptible { waitForStillArm { waitedS = it } }
                        if (still == null) {
                            val preemptNow = clock()
                            BackgroundMonitoring.scheduleVitalsRetry(applicationContext)
                            attempts += Spo2Attempt(preemptNow, Spo2Outcome.APP_OPEN, retryAtMs = preemptNow + 15 * MINUTE, waitedS = waitedS)
                            HLog.i(TAG, "SpO2 still-arm wait preempted by active measurement")
                            return@withLock
                        }
                        if (!still) decision = decide(clock(), armMoved = true)
                        HLog.i(TAG, if (still) "SpO2 start 1/${Spo2Schedule.MAX_STARTS} after ${waitedS}s still" else "SpO2: no still moment in ${waitedS}s")
                    }
                    if (lockSpo2WillMeasure) when (val d = decision) {
                        is Spo2Schedule.Decision.Skip, is Spo2Schedule.Decision.PutOff -> {
                            handleNonMeasureSpo2Decision(d, clock(), every, waitedS, attempts)
                        }
                        Spo2Schedule.Decision.Measure -> {
                            val blocked = blockReason()
                            if (blocked != null) {
                                val blockedNow = clock()
                                if (blocked == Spo2Outcome.APP_OPEN) BackgroundMonitoring.scheduleVitalsRetry(applicationContext)
                                attempts += Spo2Attempt(
                                    blockedNow,
                                    blocked,
                                    retryAtMs = if (blocked == Spo2Outcome.APP_OPEN) blockedNow + 15 * MINUTE else null,
                                    waitedS = waitedS,
                                )
                                HLog.i(TAG, "SpO2 skipped right before sensor start: $blocked")
                            } else {
                                sources[Metric.SPO2]?.let { source ->
                                    // The sensor pauses on a movement and finishes by itself: no stopping on movement.
                                    val attempt = BackgroundSensors.runPreemptible {
                                        Spo2AttemptBox(spo2(source, context, confirmation = false))
                                    }
                                    val attemptNow = clock()
                                    if (attempt == null) {
                                        BackgroundMonitoring.scheduleVitalsRetry(applicationContext)
                                        attempts += Spo2Attempt(
                                            attemptNow,
                                            Spo2Outcome.APP_OPEN,
                                            retryAtMs = attemptNow + 15 * MINUTE,
                                            waitedS = waitedS,
                                        )
                                        HLog.i(TAG, "SpO2 preempted by active measurement")
                                        return@withLock
                                    }
                                    val first = attempt.sample
                                    if (first == null) {
                                        val retriesNow = Spo2Schedule.retriesNow(store.spo2RetrySlot, store.spo2Retries, attemptNow, every)
                                        val again = lastFailure in RETRY_OUTCOMES && retriesNow < MAX_REJECTED_RETRIES
                                        attempts += Spo2Attempt(
                                            attemptNow,
                                            lastFailure,
                                            retryAtMs = if (again) attemptNow + Spo2Schedule.RETRY_MINUTES * MINUTE else null,
                                            waitedS = waitedS,
                                        )
                                        if (again) {
                                            store.spo2NextRetryAtMs = attemptNow + Spo2Schedule.RETRY_MINUTES * MINUTE
                                            store.spo2RetrySlot = Spo2Schedule.slot(attemptNow, every)
                                            store.spo2Retries = retriesNow + 1
                                            BackgroundMonitoring.scheduleVitalsRetry(applicationContext, Spo2Schedule.RETRY_MINUTES.toLong())
                                            HLog.i(TAG, "SpO2 trying again in ${Spo2Schedule.RETRY_MINUTES} min")
                                        } else {
                                            store.lastSpo2Ms = attemptNow
                                            store.spo2Retries = 0
                                            store.spo2NextRetryAtMs = 0L
                                        }
                                    } else {
                                        store.lastSpo2Ms = first.tsMs
                                        store.spo2Retries = 0
                                        store.spo2NextRetryAtMs = 0L
                                        val initial = PendingSpo2Recheck(
                                            first = first,
                                            waitedS = waitedS,
                                            scheduledAtMs = first.tsMs,
                                            dueAtMs = first.tsMs + RECHECK_DELAY_MS,
                                            expiresAtMs = first.tsMs + MAX_RECHECK_ELAPSED_MS,
                                        )
                                        if (monitor.needsRecheck(first.percent, settings, store.vitals, first.tsMs)) {
                                            scheduleNextRecheck(initial)
                                            HLog.i(TAG, "SpO2 ${first.percent} low: scheduled re-check in 2 min")
                                        } else {
                                            finalizePendingRecheck(initial, monitor, settings, spo2Samples, attempts, alerts)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    wrist.stop()
                }
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            }
        }

        emitOutputs(monitor, settings, clock(), context, spo2Samples, temps, attempts, alerts)
        return Result.success()
    }

    private suspend fun handleNonMeasureSpo2Decision(
        decision: Spo2Schedule.Decision,
        atMs: Long,
        every: Int,
        waitedS: Int?,
        attempts: MutableList<Spo2Attempt>,
    ) {
        when (decision) {
            is Spo2Schedule.Decision.Skip -> if (decision.reason != "not due") {
                HLog.i(TAG, "SpO2 not measured: ${decision.reason}")
                val outcome = when {
                    decision.reason.startsWith("battery") -> Spo2Outcome.LOW_BATTERY
                    decision.reason == "off in sleep" -> Spo2Outcome.OFF_IN_SLEEP
                    else -> Spo2Outcome.MOVING
                }
                attempts += Spo2Attempt(atMs, outcome, waitedS = waitedS)
            }
            is Spo2Schedule.Decision.PutOff -> {
                val retries = Spo2Schedule.retriesNow(store.spo2RetrySlot, store.spo2Retries, atMs, every)
                store.spo2RetrySlot = Spo2Schedule.slot(atMs, every)
                store.spo2Retries = retries + 1
                store.spo2NextRetryAtMs = atMs + decision.retryMinutes * MINUTE
                BackgroundMonitoring.scheduleVitalsRetry(applicationContext, decision.retryMinutes.toLong())
                HLog.i(TAG, "SpO2 put off: ${decision.reason} (try ${retries + 1})")
                attempts += Spo2Attempt(atMs, Spo2Outcome.MOVING, retryAtMs = atMs + decision.retryMinutes * MINUTE, waitedS = waitedS)
            }
            Spo2Schedule.Decision.Measure -> Unit
        }
    }

    private suspend fun handleMissedRecheck(
        pending: PendingSpo2Recheck,
        monitor: VitalsMonitor,
        settings: MonitorSettings,
        spo2Samples: MutableList<Spo2Sample>,
        attempts: MutableList<Spo2Attempt>,
        alerts: MutableList<HealthAlert>,
    ) {
        val nextMissed = pending.missed + 1
        val stepNow = clock()
        // One re-check without a result gets one more go: low readings were dropped unconfirmed.
        if (nextMissed <= 1 && stepNow + RECHECK_DELAY_MS <= pending.first.tsMs + MAX_RECHECK_CHAIN_MS) {
            scheduleNextRecheck(
                pending.copy(
                    missed = nextMissed,
                    scheduledAtMs = stepNow,
                    dueAtMs = stepNow + RECHECK_DELAY_MS,
                    expiresAtMs = stepNow + MAX_RECHECK_ELAPSED_MS,
                ),
            )
            HLog.i(TAG, "SpO2 re-check gave no result: trying again in 2 min")
        } else {
            finalizePendingRecheck(pending, monitor, settings, spo2Samples, attempts, alerts)
        }
    }

    private fun finalizePendingRecheck(
        pending: PendingSpo2Recheck,
        monitor: VitalsMonitor,
        settings: MonitorSettings,
        spo2Samples: MutableList<Spo2Sample>,
        attempts: MutableList<Spo2Attempt>,
        alerts: MutableList<HealthAlert>,
    ) {
        store.pendingSpo2Recheck = null
        BackgroundMonitoring.cancelVitalsRecheck(applicationContext)
        WindowAlarm.cancel(applicationContext, WindowAlarm.OWNER_VITALS_RECHECK)
        val currentVitals = store.vitals
        val kept = Spo2Schedule.confirmed(pending.first, pending.rechecks) {
            monitor.needsRecheck(it, settings, currentVitals, pending.first.tsMs)
        }
        if (pending.rechecks.isEmpty() && monitor.needsRecheck(pending.first.percent, settings, currentVitals, pending.first.tsMs)) {
            HLog.i(TAG, "SpO2 ${pending.first.percent} low, no re-check result: kept as it is")
        }
        spo2Samples += kept
        attempts += Spo2Attempt(pending.first.tsMs, Spo2Outcome.MEASURED, percent = kept.last().percent, waitedS = pending.waitedS)
        var spo2Alert: HealthAlert? = null
        store.updateVitals { latest ->
            val res = monitor.onSpo2(latest, kept.first(), kept.drop(1), settings)
            spo2Alert = res.second
            res.first
        }
        spo2Alert?.let { alerts += it }
    }

    private suspend fun scheduleNextRecheck(next: PendingSpo2Recheck) {
        store.pendingSpo2Recheck = next
        val delayMs = (next.dueAtMs - clock()).coerceAtLeast(1_000L)
        WindowAlarm.schedule(applicationContext, delayMs, WindowAlarm.OWNER_VITALS_RECHECK)
        BackgroundMonitoring.scheduleVitalsRecheckFallback(applicationContext, delayMs + RECHECK_FALLBACK_EXTRA_MS)
    }

    private suspend fun emitOutputs(
        monitor: VitalsMonitor,
        settings: MonitorSettings,
        batchAtMs: Long,
        context: HrContext,
        spo2Samples: List<Spo2Sample>,
        temps: List<TempSample>,
        attempts: List<Spo2Attempt>,
        alerts: MutableList<HealthAlert>,
    ) {
        val (history, nightAlerts) = runAfterNight(monitor, settings, batchAtMs)
        alerts += nightAlerts
        if (spo2Samples.isNotEmpty() || temps.isNotEmpty() || attempts.isNotEmpty() || nightAlerts.isNotEmpty()) {
            val today = VitalsBaseline.dayOf(batchAtMs, HrContext.REST, java.time.ZoneId.systemDefault())
            val limits = VitalsBaseline.limits(history, today, settings.alertSensitivity, profile.profile.value?.age(), settings.health.lung)
            output.enqueueBatch(HrBatch(UUID.randomUUID().toString(), emptyList(), spo2 = spo2Samples, skinTemp = temps, vitals = limits, spo2Attempts = attempts))
        }
        alerts.forEach {
            output.enqueueAlert(it)
            output.notify(it)
        }
        if (spo2Samples.isNotEmpty() || temps.isNotEmpty() || alerts.isNotEmpty()) {
            HLog.i(TAG, "vitals: context=$context spo2=${spo2Samples.map { it.percent }} temp=${temps.map { it.skinC }} alerts=${alerts.map { it.vital }}")
        }
    }

    private suspend fun runAfterNight(monitor: VitalsMonitor, settings: MonitorSettings, nowMs: Long): Pair<VitalsHistory, List<HealthAlert>> {
        val local = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault())
        val today = local.toLocalDate().toEpochDay()
        val current = store.vitals
        if (local.hour < VitalsMonitor.CHECK_HOUR || current.lastNightCheck == today) {
            return current to emptyList()
        }
        var nightAlerts: List<HealthAlert> = emptyList()
        val history = store.updateVitals { latest ->
            val res = monitor.afterNight(
                latest,
                store.monitorState.history,
                settings,
                nowMs,
                profile.profile.value?.age()
            )
            nightAlerts = res.second
            res.first
        }
        if (nightAlerts.any { it.vital == VitalAlert.COMBINED }) {
            val today = VitalsBaseline.dayOf(nowMs, HrContext.REST, java.time.ZoneId.systemDefault())
            store.updateMonitorState { it.copy(history = it.history.markUnusual(listOf(today))) }
        }
        return history to nightAlerts
    }

    private fun acquireSensorWakeLock(): PowerManager.WakeLock? = runCatching {
        applicationContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:sensors")
            ?.apply {
                setReferenceCounted(false)
                acquire(MAX_SENSOR_SESSION_MS + 10_000L)
            }
    }.getOrNull()

    private suspend fun <T> withSensorAlarm(alarmDelayMs: Long, block: suspend () -> T): T? {
        val alarmStop = CompletableDeferred<String>()
        WindowAlarm.begin(alarmStop, OWNER_SENSOR)
        WindowAlarm.schedule(applicationContext, alarmDelayMs, OWNER_SENSOR)
        return try {
            coroutineScope {
                val work = async { block() }
                val stopper = launch {
                    alarmStop.await()
                    work.cancel(AlarmTimeoutException())
                }
                try {
                    work.await()
                } catch (e: AlarmTimeoutException) {
                    if (currentCoroutineContext().isActive) null else throw e
                } finally {
                    stopper.cancel()
                }
            }
        } finally {
            WindowAlarm.end(alarmStop, OWNER_SENSOR)
            WindowAlarm.cancel(applicationContext, OWNER_SENSOR)
        }
    }

    private suspend fun measureWithAlarm(source: QuickSource, stopOnMove: Boolean = false): VitalsMeasurer.Reading {
        val timeoutMs = (source.seconds + 25) * 1_000L
        return withSensorAlarm(timeoutMs + SENSOR_ALARM_GRACE_MS) {
            VitalsMeasurer.measure(source, timeoutMs = timeoutMs, stopOnMove = stopOnMove)
        } ?: VitalsMeasurer.Reading(null, moved = false, failure = "timed out (alarm)")
    }

    /** Why the last [spo2] call gave nothing (for the phone's "today" card). */
    private var lastFailure = Spo2Outcome.NO_SIGNAL

    /**
     * One SpO2 measurement. The sensor's own judgement of movement decides (its "hold still"
     * hint): the wrist's accelerometer used to reject readings the sensor had accepted.
     */
    private suspend fun spo2(source: QuickSource, context: HrContext, confirmation: Boolean, stopOnMove: Boolean = false): Spo2Sample? {
        val reading = measureWithAlarm(source, stopOnMove = stopOnMove)
        val measuredAt = clock()
        val r = reading.summary as? RecordSummary.Spo2 ?: run {
            HLog.i(TAG, "SpO2 no result after ${reading.tookMs / 1_000} s: ${reading.failure} (moved=${reading.moved})")
            lastFailure = if (reading.moved) Spo2Outcome.MOVING else Spo2Outcome.NO_SIGNAL
            return null
        }
        val recent = Spo2Schedule.recentBpm(store.latestHeartRate, store.lastPassiveHeartRateMs, measuredAt)
        // The source marks a value the wrist moved just before (it hadn't settled); a movement earlier on doesn't count.
        val movedBefore = r.lowConfidence
        val quality = VitalsQuality.spo2Quality(r.percent, r.heartRate, recent, movedBefore)
        if (quality == VitalsQuality.Spo2Quality.REJECT) {
            HLog.i(TAG, "SpO2 ${r.percent} rejected (moved just before=$movedBefore hr=${r.heartRate}/${recent ?: "-"})")
            lastFailure = if (movedBefore) Spo2Outcome.MOVING else Spo2Outcome.REJECTED
            return null
        }
        val unsure = quality == VitalsQuality.Spo2Quality.LOW_CONFIDENCE
        if (unsure) HLog.i(TAG, "SpO2 ${r.percent} kept, low confidence (hr=${r.heartRate}/$recent)")
        return Spo2Sample(measuredAt, r.percent, context, confirmation, lowConfidence = unsure)
    }

    private suspend fun waitForStillArm(onDone: (Int) -> Unit): Boolean {
        val waitStart = SystemClock.elapsedRealtime()
        val stillSince = clock()
        // With the gyroscope: a turning wrist spoils a blood-oxygen reading too; stopped right after waiting.
        val arm = WristState(applicationContext, turns = true, motion = true).also { it.start() }
        return try {
            withSensorAlarm(STILL_WAIT_ALARM_GRACE_MS + Spo2Schedule.STILL_WAIT_MS) {
                var settled: Boolean? = null
                while (settled == null) {
                    val waited = SystemClock.elapsedRealtime() - waitStart
                    if (blockedForSensors()) {
                        onDone((waited / 1_000).toInt())
                        settled = false
                    } else {
                        val step = Spo2Schedule.stillWait(arm.stillFor(clock(), stillSince), waited)
                        if (step == Spo2Schedule.Wait.KEEP_WAITING) {
                            delay(1_000)
                        } else {
                            onDone((waited / 1_000).toInt())
                            settled = step == Spo2Schedule.Wait.MEASURE
                        }
                    }
                }
                settled
            } ?: run {
                onDone(((SystemClock.elapsedRealtime() - waitStart) / 1_000).toInt())
                false
            }
        } finally {
            arm.stop()
        }
    }

    private fun isSpo2RetryCoolingDown(nowMs: Long): Boolean {
        val nextRetry = store.spo2NextRetryAtMs
        return nextRetry > nowMs + RETRY_EARLY_GRACE_MS && nextRetry - nowMs <= MAX_RETRY_COOLDOWN_MS
    }

    private fun allowed(metric: Metric) = PermissionPolicy.permissionsFor(metric, Build.VERSION.SDK_INT)
        .all { ContextCompat.checkSelfPermission(applicationContext, it) == PackageManager.PERMISSION_GRANTED }

    private fun battery(): Int = PowerGuard.batteryPercent(applicationContext) ?: 100

    companion object {
        const val TAG = "Heartline/Vitals"
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val NOT_WORN_MS = 60 * MINUTE
        const val RECHECK_DELAY_MS = 2 * MINUTE
        const val MAX_RECHECK_ELAPSED_MS = 6 * MINUTE
        const val RETRY_EARLY_GRACE_MS = 1 * MINUTE
        const val MAX_RETRY_COOLDOWN_MS = 60 * MINUTE
        const val OWNER_SENSOR = "vitals-sensor"
        const val MAX_SENSOR_SESSION_MS = 240_000L
        const val SENSOR_ALARM_GRACE_MS = 5_000L
        const val STILL_WAIT_ALARM_GRACE_MS = 10_000L
        const val RECHECK_EARLY_GRACE_MS = 15_000L
        const val RECHECK_FALLBACK_EXTRA_MS = 60_000L
        const val MAX_RECHECK_CHAIN_MS = 15 * MINUTE
        const val CLOCK_STEP_BACK_GRACE_MS = 60_000L

        internal var clock: () -> Long = System::currentTimeMillis

        /** Rejected readings tried again within one slot (put-offs count too). */
        const val MAX_REJECTED_RETRIES = 2
        val RETRY_OUTCOMES = setOf(Spo2Outcome.REJECTED, Spo2Outcome.MOVING, Spo2Outcome.NO_SIGNAL)
    }
}
