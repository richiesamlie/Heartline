// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import com.heartline.logging.HLog
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import androidx.work.WorkInfo
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import androidx.core.content.ContextCompat
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.work.CoroutineWorker
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ForegroundInfo
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.heartline.shared.diag.LogLine
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.BackgroundWindow
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.MonitorState
import com.heartline.shared.hr.StepSpan
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.profile.Sex
import java.time.ZoneId
import com.heartline.shared.model.Metric
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.wear.sensor.HrSource
import com.heartline.wear.sync.SyncWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.context.GlobalContext
import java.time.Instant
import java.util.concurrent.TimeUnit
import com.heartline.wear.diag.RawCapture

/**
 * Background heart monitoring without a permanent notification:
 * - all-day heart rate (trends, high/low alerts) comes from Health Services passive monitoring,
 *   which delivers batches to [PassiveHeartRateService] with no foreground service at all;
 * - irregular rhythm needs beat-to-beat intervals, so [IrnWindowWorker] listens to the Samsung
 *   tracker for about a minute every [MonitorSettings.irnIntervalMinutes].
 */
object BackgroundMonitoring {
    private const val TAG = "Heartline/Monitor"
    private const val IRN_WORK = "heartline-irn-window"
    private const val IRN_FOLLOW_UP = "heartline-irn-follow-up"
    private const val VITALS_WORK = "heartline-vitals"
    private const val VITALS_RETRY = "heartline-vitals-retry"
    private const val VITALS_RECHECK_NOW = "heartline-vitals-recheck-now"
    private const val VITALS_RECHECK_FALLBACK = "heartline-vitals-recheck-fallback"
    private val syncLock = Mutex()
    private val powerObserverRegistered = AtomicBoolean(false)
    private const val PREFS = "monitor"
    private const val KEY_VITALS_MINUTES = "vitals_schedule_minutes"
    /** Halfway to the next regular check: an irregular window is confirmed or not sooner. */
    private const val FOLLOW_UP_MINUTES = 7L

    fun canRun(context: Context): Boolean =
        PermissionPolicy.permissionsFor(Metric.HEART_RATE, Build.VERSION.SDK_INT)
            .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    /** Reading sensors while no Heartline screen is open (asked for separately, after the foreground permission). */
    val backgroundPermission: String
        get() = if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        } else {
            Manifest.permission.BODY_SENSORS_BACKGROUND
        }

    fun hasActivityPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    /** One extra rhythm check soon after an irregular one, instead of waiting for the next interval. */
    fun scheduleFollowUp(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            IRN_FOLLOW_UP,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<IrnWindowWorker>().setInitialDelay(FOLLOW_UP_MINUTES, TimeUnit.MINUTES).build(),
        )
    }

    /** One more SpO2 try [minutes] later, when the wearer was moving or a low reading wasn't confirmed. */
    suspend fun scheduleVitalsRetry(context: Context, minutes: Long = 15) {
        runCatching {
            enqueueDelayedVitals(context, VITALS_RETRY, minutes * 60_000L)
        }.onFailure { HLog.w(TAG, "vitals retry schedule failed", it) }
    }

    /** WorkManager safety net if the allow-while-idle alarm for a low-SpO2 re-check fails or is deferred. */
    suspend fun scheduleVitalsRecheckFallback(context: Context, delayMs: Long) {
        runCatching {
            enqueueDelayedVitals(context, VITALS_RECHECK_FALLBACK, delayMs)
        }.onFailure { HLog.w(TAG, "vitals recheck fallback schedule failed", it) }
    }

    /** Enqueues an immediate vitals worker run when the 2-minute low-SpO2 re-check alarm fires. */
    fun enqueueVitalsRecheckNow(context: Context) {
        runCatching {
            val work = WorkManager.getInstance(context)
            work.cancelUniqueWork(VITALS_RECHECK_FALLBACK)
            work.enqueueUniqueWork(
                VITALS_RECHECK_NOW,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<VitalsWorker>().build(),
            )
        }.onFailure { HLog.w(TAG, "vitals recheck enqueue failed", it) }
    }

    fun cancelVitalsRecheck(context: Context) {
        runCatching {
            val work = WorkManager.getInstance(context)
            work.cancelUniqueWork(VITALS_RECHECK_FALLBACK)
            work.cancelUniqueWork(VITALS_RECHECK_NOW)
        }.onFailure { HLog.w(TAG, "vitals recheck cancel failed", it) }
    }

    private suspend fun enqueueDelayedVitals(context: Context, uniqueName: String, delayMs: Long) {
        val work = WorkManager.getInstance(context)
        val infos = runCatching { work.getWorkInfosForUniqueWork(uniqueName).await() }.getOrElse { emptyList() }
        val hasRunning = infos.any { it.state == WorkInfo.State.RUNNING }
        val hasQueued = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        val policy = when {
            !hasRunning -> ExistingWorkPolicy.REPLACE
            !hasQueued -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> return
        }
        work.enqueueUniqueWork(
            uniqueName,
            policy,
            OneTimeWorkRequestBuilder<VitalsWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .build(),
        )
    }

    fun hasBackgroundPermission(context: Context) =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, backgroundPermission) == PackageManager.PERMISSION_GRANTED

    /** For the log: what the monitoring costs shows only next to the battery level. */
    private fun batteryPercent(context: Context): Int? = PowerGuard.batteryPercent(context)

    /** Applies [settings]: registers/unregisters the passive listener and schedules/cancels IRN windows. */
    suspend fun sync(context: Context, settings: MonitorSettings) {
        syncLock.withLock {
            val allowed = canRun(context)
        val passive = HealthServices.getClient(context).passiveMonitoringClient
        runCatching {
            if (allowed && settings.passiveHeartRate) {
                val activity = hasActivityPermission(context)
                val supported = runCatching { passive.getCapabilitiesAsync().await().supportedDataTypesPassiveMonitoring }.getOrNull().orEmpty()
                val types = buildSet<DataType<*, *>> {
                    add(DataType.HEART_RATE_BPM)
                    if (activity && DataType.STEPS in supported) add(DataType.STEPS)
                }
                val config = PassiveListenerConfig.builder().setDataTypes(types).setShouldUserActivityInfoBeRequested(activity).build()
                val registered = runCatching { passive.setPassiveListenerServiceAsync(PassiveHeartRateService::class.java, config).await() }
                if (registered.isFailure && activity) {
                    // Heart rate matters more than activity: never lose it because activity info was refused.
                    HLog.w(TAG, "passive listener with activity refused, retrying heart rate only", registered.exceptionOrNull())
                    val plain = PassiveListenerConfig.builder().setDataTypes(setOf(DataType.HEART_RATE_BPM)).build()
                    passive.setPassiveListenerServiceAsync(PassiveHeartRateService::class.java, plain).await()
                } else {
                    registered.getOrThrow()
                }
            } else {
                passive.clearPassiveListenerServiceAsync().await()
            }
        }.onFailure { HLog.w(TAG, "passive listener update failed", it) }

        val work = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The 75-second windows serve the rhythm checks and stress. KEEP avoids rewriting an unchanged periodic schedule on cold starts.
        if (allowed && (settings.rhythmActive || settings.stressActive)) {
            val minutes = MonitorSettings.IRN_INTERVAL_MINUTES.toLong()
            work.enqueueUniquePeriodicWork(
                IRN_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<IrnWindowWorker>(minutes, TimeUnit.MINUTES).build(),
            )
        } else {
            work.cancelUniqueWork(IRN_WORK)
            work.cancelUniqueWork(IRN_FOLLOW_UP)
        }
        if (!settings.spo2Active) {
            cancelVitalsRecheck(context)
            WindowAlarm.cancel(context, WindowAlarm.OWNER_VITALS_RECHECK)
        }
        // Blood oxygen and skin temperature: their own worker, every 30 minutes, or every 15 for SpO2 every
        // 30 minutes so each half hour gets a run (they check their own permissions).
        if (settings.spo2Active || settings.skinTempActive) {
            val minutes = if (settings.spo2Active && settings.spo2Interval == 30) 15L else 30L
            val policy = if (prefs.getLong(KEY_VITALS_MINUTES, -1L) == minutes) {
                ExistingPeriodicWorkPolicy.KEEP
            } else {
                ExistingPeriodicWorkPolicy.UPDATE
            }
            work.enqueueUniquePeriodicWork(VITALS_WORK, policy, PeriodicWorkRequestBuilder<VitalsWorker>(minutes, TimeUnit.MINUTES).build())
            prefs.edit().putLong(KEY_VITALS_MINUTES, minutes).apply()
        } else {
            work.cancelUniqueWork(VITALS_WORK)
            work.cancelUniqueWork(VITALS_RETRY)
            cancelVitalsRecheck(context)
            WindowAlarm.cancel(context, WindowAlarm.OWNER_VITALS_RECHECK)
            prefs.edit().remove(KEY_VITALS_MINUTES).apply()
        }
        // Rises after getting up: the motion sensor that starts a stand probe.
        runCatching { StandTrigger.sync(context, settings.normalized().posturalRiseActive) }.onFailure { HLog.w(TAG, "stand trigger update failed", it) }
        runCatching { syncSleepCollector(context, settings.normalized()) }.onFailure { HLog.w(TAG, "sleep collector update failed", it) }
        HLog.i(TAG, "sync allowed=$allowed monitoring=${settings.heartMonitoring} rhythm=${settings.rhythmActive} stress=${settings.stressActive} spo2=${settings.spo2Active}/${settings.spo2Interval}min temp=${settings.skinTempActive} sensitivity=${settings.alertSensitivity} stand=${settings.normalized().posturalRiseActive}/${StandTrigger.available(context)} activity=${hasActivityPermission(context)} background=${hasBackgroundPermission(context)} battery=${batteryPercent(context)}%")
        }
    }

    fun registerPowerStateObserver(context: Context) {
        if (!powerObserverRegistered.compareAndSet(false, true)) return
        val app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                onPowerStateBroadcast(app, intent.action)
            }
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    internal fun onPowerStateBroadcast(context: Context, action: String?) {
        val store = runCatching { GlobalContext.getOrNull()?.get<WatchSettingsStore>() }.getOrNull() ?: return
        val settings = store.settings.value.normalized()
        val chargingOverride = when (action) {
            Intent.ACTION_POWER_CONNECTED -> true
            Intent.ACTION_POWER_DISCONNECTED -> false
            else -> null
        }
        val throttledOverride = when (action) {
            Intent.ACTION_BATTERY_LOW -> true
            else -> null
        }
        runCatching {
            syncSleepCollector(
                context = context,
                settings = settings,
                chargingOverride = chargingOverride,
                throttledOverride = throttledOverride,
            )
        }.onFailure { HLog.w(TAG, "power state sleep collector update failed", it) }
        if (action == Intent.ACTION_POWER_CONNECTED && (HLog.segmentFiles().isNotEmpty() || RawCapture.files().isNotEmpty())) {
            runCatching { SyncWorker.enqueue(context, replace = false) }
                .onFailure { HLog.w(TAG, "charging log offload enqueue failed", it) }
        }
    }

    internal fun syncSleepCollector(
        context: Context,
        settings: MonitorSettings,
        chargingOverride: Boolean? = null,
        throttledOverride: Boolean? = null,
    ) {
        val collector = runCatching { GlobalContext.getOrNull()?.get<SleepEpochCollector>() }.getOrNull() ?: return
        val store = runCatching { GlobalContext.getOrNull()?.get<WatchSettingsStore>() }.getOrNull()
        val changes = store?.activity?.changes.orEmpty()
        val nowMs = System.currentTimeMillis()
        val hasPermission = canRun(context) && hasActivityPermission(context)
        val charging = chargingOverride ?: Charging.isCharging(context)
        val throttled = throttledOverride ?: PowerGuard.shouldThrottleActiveMonitoring(context)
        val lastPassiveHrMs = store?.lastPassiveHeartRateMs
        if (store != null) {
            if (lastPassiveHrMs != null || !hasPermission || !settings.passiveHeartRate || charging || throttled) {
                if (store.noPassiveHrSinceMs != null) store.noPassiveHrSinceMs = null
            } else {
                val since = store.noPassiveHrSinceMs
                if (since == null || nowMs < since) store.noPassiveHrSinceMs = nowMs
            }
        }
        val active = SleepEpochCollector.shouldCollect(
            hasPermission = hasPermission,
            settings = settings,
            activityChanges = changes,
            charging = charging,
            throttled = throttled,
            lastPassiveHrMs = lastPassiveHrMs,
            nowMs = nowMs,
            noHrSinceMs = store?.noPassiveHrSinceMs,
        )
        collector.sync(context, active)
    }
}

private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
    addListener({
        runCatching { get() }.onSuccess { cont.resume(it) }.onFailure { cont.resumeWithException(it.cause ?: it) }
    }, Runnable::run)
}

/**
 * Heart logic for background data: one [HeartMonitor] for trends and high/low alerts (fed by passive
 * samples), and one for irregular-rhythm windows. Both label minutes with [activity]; the rhythm
 * windows' minutes go to the phone too, since only they carry beat-to-beat intervals (HRV).
 */
class BackgroundHeart(
    output: MonitorOutput,
    activity: (minuteStartMs: Long) -> HrContext? = { null },
    age: () -> Int? = { null },
    sex: () -> Sex? = { null },
    zone: ZoneId? = null,
    steps: (minuteStartMs: Long) -> Int? = { null },
    settings: () -> MonitorSettings,
) {
    private val lock = Mutex()

    val trends = HeartMonitor(output, { false }, { settings().normalized().copy(irregularRhythmEnabled = false) }, activity, age, sex, zone, steps = steps)

    /**
     * Rhythm windows keep no alert history of their own (their heart-rate alerts are off). Their
     * limits come from that empty history, so their batches carry none: the personal limits are
     * the all-day monitor's alone.
     */
    private val irnOutput = object : MonitorOutput by output {
        override suspend fun loadMonitorState() = MonitorState()

        override suspend fun saveMonitorState(state: MonitorState) = Unit

        override suspend fun updatePersistedMonitorState(transform: (MonitorState) -> MonitorState): MonitorState =
            transform(MonitorState())

        override fun latestMinute(bpm: Int) = Unit

        override suspend fun enqueueBatch(batch: HrBatch) = output.enqueueBatch(batch.copy(limits = null))
    }

    /** Each window is a fresh check: no spacing inside the monitor, the worker does the scheduling. */
    val irn = HeartMonitor(irnOutput, { false }, { settings().normalized().copy(heartRateAlertsEnabled = false) }, activity, age, sex, zone, windowEveryMs = 0, steps = steps)

    suspend fun clearHistory(clearStore: () -> Unit) = lock.withLock {
        trends.clearHistory()
        irn.clearHistory()
        clearStore()
    }

    suspend fun onPassive(samples: List<HrSample>) = lock.withLock {
        samples.sortedBy { it.tsMs }.forEach { trends.onSample(it) }
        // Close the last minute too: the next delivery may be minutes away, or in a new process.
        trends.closeOpenMinutes()
        trends.flushBatch()
    }

    /**
     * A finished rhythm window: [all] its readings become minutes (with HRV) for the phone, and
     * [picked] is judged for the rhythm.
     */
    suspend fun onIrnWindow(all: List<HrSample>, picked: List<HrSample>?) = lock.withLock {
        irn.onWindow(all, picked)
        irn.closeOpenMinutes()
        irn.flushBatch()
    }
}

/** Receives Health Services passive heart rate, steps and activity (no foreground service, no notification). */
class PassiveHeartRateService :
    PassiveListenerService(),
    KoinComponent {
    private val heart: BackgroundHeart by inject()
    private val store: WatchSettingsStore by inject()
    private val output: WatchMonitorOutput by inject()
    private val sleepCollector: SleepEpochCollector by inject()

    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        val receivedAtMs = System.currentTimeMillis()
        val boot = Instant.ofEpochMilli(receivedAtMs - SystemClock.elapsedRealtime())
        val steps = dataPoints.getData(DataType.STEPS).map {
            StepSpan(it.getStartInstant(boot).toEpochMilli(), it.getEndInstant(boot).toEpochMilli(), it.value)
        }
        val rawHr = dataPoints.getData(DataType.HEART_RATE_BPM).mapNotNull { point ->
            val bpm = sanitizePassiveBpmDouble(point.value) ?: return@mapNotNull null
            point.getTimeInstant(boot).toEpochMilli() to bpm
        }
        val samples = rawHr.map { (tsMs, bpm) ->
            HrSample(tsMs = tsMs, bpm = kotlin.math.round(bpm).toInt(), ibiMs = emptyList(), onBody = true)
        }
        val app = applicationContext
        submit(app) { processDataPoints(app, steps, samples, rawHr, receivedAtMs) }
    }

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        val activity = when (info.userActivityState) {
            UserActivityState.USER_ACTIVITY_EXERCISE -> WatchActivity.EXERCISE
            UserActivityState.USER_ACTIVITY_ASLEEP -> WatchActivity.ASLEEP
            UserActivityState.USER_ACTIVITY_PASSIVE -> WatchActivity.PASSIVE
            else -> WatchActivity.UNKNOWN
        }
        val stateChangeMs = info.stateChangeTime.toEpochMilli()
        val app = applicationContext
        submit(app) { processUserActivity(app, activity, stateChangeMs) }
    }

    private suspend fun processDataPoints(
        app: Context,
        steps: List<StepSpan>,
        samples: List<HrSample>,
        rawHr: List<Pair<Long, Double>>,
        receivedAtMs: Long,
    ) {
        if (steps.isNotEmpty()) store.recordSteps(steps)
        if (samples.isNotEmpty()) {
            val newestSampleMs = samples.maxOf { it.tsMs }
            store.lastPassiveHeartRateMs = maxOf(store.lastPassiveHeartRateMs ?: Long.MIN_VALUE, newestSampleMs)
        }
        // A new process forgets the motion sensor's trigger: arm it again on every delivery.
        StandTrigger.sync(app)
        BackgroundMonitoring.syncSleepCollector(app, store.settings.value.normalized())
        if (steps.isNotEmpty()) StandTrigger.onSteps(app, receivedAtMs)
        val battery = PowerGuard.batteryPercent(app)?.let { "$it%" } ?: "?"
        HLog.i("Heartline/Monitor", "passive HR: ${samples.size} samples, steps: ${steps.sumOf { it.steps }}, battery=$battery")
        RawCapture.values("healthServices.HEART_RATE_BPM", listOf("bpm"), rawHr.map { it.first to floatArrayOf(it.second.toFloat()) })
        if (samples.isNotEmpty()) {
            if (sleepCollector.isCollectingWindow) sleepCollector.recordHrValues(rawHr)
            heart.onPassive(samples)
        }
    }

    private suspend fun processUserActivity(app: Context, activity: WatchActivity, stateChangeMs: Long) {
        val prev = store.activity.changes.lastOrNull()?.activity
        val battery = PowerGuard.batteryPercent(app)?.let { "$it%" } ?: "?"
        HLog.i("Heartline/Monitor", "activity: $activity since ${LogLine.at(stateChangeMs)}, battery=$battery")
        store.recordActivity(ActivityChange(stateChangeMs, activity))
        BackgroundMonitoring.syncSleepCollector(app, store.settings.value.normalized())
        if (activity == WatchActivity.ASLEEP || prev == WatchActivity.ASLEEP) {
            output.enqueueActivities(store.activity.changes)
        }
    }

    internal companion object {
        val VALID_BPM = 25..230
        private const val PASSIVE_WAKE_MS = 30_000L
        private val workQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            workScope.launch {
                for (task in workQueue) {
                    runCatching { task() }.onFailure { e ->
                        if (e is CancellationException) throw e
                        HLog.w("Heartline/Monitor", "passive delivery work failed", e)
                    }
                }
            }
        }

        internal fun submit(context: Context, block: suspend () -> Unit) {
            val wake = context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "heartline:passive-hr")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(PASSIVE_WAKE_MS)
                }
            val queued = workQueue.trySend {
                try {
                    block()
                } finally {
                    runCatching { wake?.takeIf { it.isHeld }?.release() }
                }
            }
            if (!queued.isSuccess) {
                runCatching { wake?.takeIf { it.isHeld }?.release() }
            }
        }

        internal suspend fun awaitIdle() {
            val done = CompletableDeferred<Unit>()
            if (workQueue.trySend { done.complete(Unit) }.isSuccess) {
                done.await()
            }
        }

        internal fun sanitizePassiveBpm(value: Double): Int? = value.toInt().takeIf { it in VALID_BPM }

        internal fun sanitizePassiveBpmDouble(value: Double): Double? =
            value.takeIf { it.isFinite() && it >= VALID_BPM.first && it <= VALID_BPM.last }
    }
}

/**
 * One irregular-rhythm window: ~70 s of the Samsung heart-rate tracker (beat-to-beat intervals).
 * With the background sensor permission it runs invisibly; without it Android requires a
 * foreground service, so a silent notification shows for that minute only.
 */
class IrnWindowWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params),
    KoinComponent {
    private val source: HrSource by inject()
    private val heart: BackgroundHeart by inject()
    private val notifier: WatchNotifier by inject()

    private val store: WatchSettingsStore by inject()
    private val output: WatchMonitorOutput by inject()
    private val measurements: com.heartline.wear.remote.RemoteMeasureCoordinator by inject()

    override suspend fun doWork(): Result {
        if (!BackgroundMonitoring.canRun(applicationContext)) return Result.success()
        val settings = store.settings.value.normalized()
        BackgroundMonitoring.syncSleepCollector(applicationContext, settings)
        if (!settings.rhythmActive && !settings.stressActive) return Result.success()
        // A measurement on screen (started on the watch or from the phone) has the sensors: a
        // window now would share its heart-rate tracker. The next window comes in 15 minutes.
        if (measurements.busy) {
            HLog.i(TAG, "IRN window skipped: a measurement is running")
            return Result.success()
        }
        StandTrigger.sync(applicationContext)
        // A stand probe has the tracker for a few minutes; the next window comes in 15.
        if (StandProbeWorker.running) {
            HLog.i(TAG, "IRN window skipped: a stand probe is running")
            return Result.success()
        }
        // On the charger the watch is off the wrist: no sensor at all (the off-body sensor below
        // can be late to report, and a real log had three windows light the sensor there).
        if (Charging.isCharging(applicationContext)) {
            HLog.i(TAG, "IRN window skipped: charging")
            return Result.success()
        }
        if (PowerGuard.shouldThrottleActiveMonitoring(applicationContext)) {
            HLog.i(TAG, "IRN window skipped: power saver or low battery")
            return Result.success()
        }
        // No recent background heart rate means the watch is very likely not being worn: don't listen
        // to a sensor on a table or charger, whose noise looks like an irregular rhythm. None at all
        // (just installed, or passive heart rate unavailable) leaves it to the off-body sensor below,
        // as for blood oxygen: otherwise rhythm and stress would never run on such a watch.
        val lastWorn = store.lastPassiveHeartRateMs
        if (settings.passiveHeartRate && lastWorn != null && System.currentTimeMillis() - lastWorn > NOT_WORN_MS) {
            HLog.i(TAG, "IRN window skipped: no background heart rate since ${LogLine.at(lastWorn)}")
            return Result.success()
        }
        val currentAct = store.activityAt(System.currentTimeMillis() / 60_000 * 60_000)
        if (currentAct == HrContext.EXERCISE || currentAct == HrContext.ACTIVE) {
            HLog.i(TAG, "IRN window skipped: pre-window activity $currentAct")
            return Result.success()
        }
        // One background measurement at a time (blood oxygen and temperature use the sensors too).
        return BackgroundSensors.lock.withLock {
            if (measurements.busy || Charging.isCharging(applicationContext) || PowerGuard.shouldThrottleActiveMonitoring(applicationContext)) {
                HLog.i(TAG, "IRN window skipped: watch state changed before start")
                return@withLock Result.success()
            }
            val wrist = WristState(applicationContext).also { it.start() }
            try {
                // The off-body sensor reports its current state shortly after it is switched on.
                delay(1_500)
                if (wrist.offBody) {
                    HLog.i(TAG, "IRN window skipped: watch off the wrist")
                    return@withLock Result.success()
                }
                if (measurements.busy || Charging.isCharging(applicationContext) || PowerGuard.shouldThrottleActiveMonitoring(applicationContext)) {
                    HLog.i(TAG, "IRN window skipped: watch state changed after wrist check")
                    return@withLock Result.success()
                }
                if (!wrist.offBodyReported) HLog.i(TAG, "IRN window: off-body sensor no reading yet, the tracker's own status decides")
                if (!BackgroundMonitoring.hasBackgroundPermission(applicationContext)) {
                    runCatching { setForeground(foregroundInfo()) }.onFailure { HLog.w(TAG, "foreground window refused", it) }
                }
                window(settings, wrist)
            } finally {
                wrist.stop()
            }
        }
    }

    /**
     * Listens until the readings cover [BackgroundWindow.LISTEN_MS] by their own time (or another
     * [BackgroundWindow.endReason]), then asks the tracker for the readings it still holds (it sends
     * them in batches, minutes late while the screen is off) and judges every reading by its own
     * time: the rhythm on the best 60 s stretch, stress on the trusted beat pairs
     * (docs/algorithms/HEART_MONITORING.md, "Background windows").
     */
    private suspend fun window(settings: com.heartline.shared.hr.MonitorSettings, wrist: WristState): Result {
        val motion = StepMotionMonitor(applicationContext).also { it.start() }
        heart.irn.resetWindow()
        val samples = mutableListOf<com.heartline.shared.hr.HrSample>()
        val lateMs = mutableListOf<Long>()
        var flushed = false
        var flushMs = -1L
        // A background session of its own, unless a measurement is running (then it records there).
        val raw = RawCapture.begin("irn_window", background = true)
        val opened = SystemClock.elapsedRealtime()
        val openedAwake = SystemClock.uptimeMillis()
        val startMs = System.currentTimeMillis()
        // Completed by the readings themselves: coroutine timers stand still while the watch sleeps.
        val stop = CompletableDeferred<String>()
        var ended = "listened"
        var charging = false
        var chargingCheckedAt = Long.MIN_VALUE
        // The watch can sleep through the wake lock below: an alarm wakes it at the window's end.
        WindowAlarm.begin(stop, OWNER_ALARM)
        WindowAlarm.schedule(applicationContext, BackgroundWindow.LISTEN_MS, OWNER_ALARM)
        // Keeps the processor awake for the timers: without it a window once ran 13 minutes.
        val wake = applicationContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "heartline:rhythm-window")
            ?.apply {
                setReferenceCounted(false)
                acquire(BackgroundWindow.MAX_MS + 10_000)
            }
        try {
            val ran = BackgroundSensors.runPreemptible {
                withTimeoutOrNull(BackgroundWindow.MAX_MS) {
                    coroutineScope {
                        val listening = launch {
                            source.stream()
                                .catch { HLog.w(TAG, "IRN window stream failed", it) }
                                .collect { sample ->
                                    val now = System.currentTimeMillis()
                                    lateMs += now - sample.tsMs
                                    val from = sample.tsMs - MOTION_LOOKBACK_MS
                                    val activity = store.activityAt(sample.tsMs / 60_000 * 60_000)
                                    samples += sample.copy(
                                        moving = sample.moving || motion.movedBetween(from, sample.tsMs) || wrist.movedBetween(from, sample.tsMs) ||
                                            activity == HrContext.ACTIVE || activity == HrContext.EXERCISE,
                                        onBody = sample.onBody && !wrist.offBody,
                                    )
                                    val elapsed = SystemClock.elapsedRealtime() - opened
                                    if (elapsed - chargingCheckedAt >= CHARGING_CHECK_MS) {
                                        charging = Charging.isCharging(applicationContext)
                                        chargingCheckedAt = elapsed
                                    }
                                    BackgroundWindow.endReason(samples, startMs, elapsed, charging, wrist.offBody)?.let { stop.complete(it) }
                                }
                        }
                        withTimeoutOrNull(BackgroundWindow.LISTEN_MS) { stop.await() }?.let { ended = it }
                        val asked = SystemClock.elapsedRealtime()
                        flushed = withTimeoutOrNull(FLUSH_TIMEOUT_MS) { source.flush() } ?: false
                        flushMs = SystemClock.elapsedRealtime() - asked
                        // Readings sent with the flush are still being handed over.
                        delay(1_000)
                        listening.cancel()
                    }
                }
            }
            if (ran == null) ended = "preempted"
        } finally {
            WindowAlarm.end(stop, OWNER_ALARM)
            WindowAlarm.cancel(applicationContext, OWNER_ALARM)
            motion.stop()
            RawCapture.end(raw, mapOf("samples" to samples.size.toDouble()))
            runCatching { wake?.takeIf { it.isHeld }?.release() }
        }
        val tookS = (SystemClock.elapsedRealtime() - opened) / 1_000
        // Less awake than elapsed: the processor slept during the window (timers stood still).
        val awakeS = (SystemClock.uptimeMillis() - openedAwake) / 1_000
        val rhythm = BackgroundWindow.rhythm(samples)
        heart.onIrnWindow(samples, rhythm.samples)
        val irregular = heart.irn.lastWindowIrregular
        // Stress from the same readings (a window judged irregular is not read as stress).
        val stress = if (irregular == true) {
            "skipped (irregular)"
        } else {
            runCatching { StressWindows.onWindow(samples, settings, store, output) }.getOrElse {
                HLog.w(TAG, "stress window failed", it)
                "failed"
            }
        }
        val late = lateMs.sorted().let { if (it.isEmpty()) "-" else "${it[it.size / 2] / 1_000}/${it.last() / 1_000} s" }
        val read = rhythm.samples?.let { "read ${(it.last().tsMs - it.first().tsMs) / 1_000} s from ${clock(it.first().tsMs)}, irregular=$irregular" }
            ?: "not read: ${heart.irn.lastSkipReason ?: rhythm.reason}"
        val reason = if (rhythm.samples != null && irregular == null) " (${heart.irn.lastSkipReason})" else ""
        val battery = PowerGuard.batteryPercent(applicationContext)?.let { "$it%" } ?: "?"
        HLog.i(
            TAG,
            "IRN window done in $tookS s (awake $awakeS s, ended=$ended): ${BackgroundWindow.statusMix(samples)}, trusted beats ${BackgroundWindow.trustedShare(samples)} %, " +
                "late median/max $late, flush=$flushed in ${flushMs / 1_000} s; rhythm $read$reason; stress $stress; battery=$battery",
        )
        if (irregular == true) BackgroundMonitoring.scheduleFollowUp(applicationContext)
        return Result.success()
    }

    private fun clock(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withNano(0).toString()

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ForegroundInfo(WatchNotifier.MONITOR_ID, notifier.monitoring(), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
    } else {
        ForegroundInfo(WatchNotifier.MONITOR_ID, notifier.monitoring())
    }

    private companion object {
        const val TAG = "Heartline/Monitor"
        const val OWNER_ALARM = "irn"
        /** How often a window looks whether the watch was put on its charger. */
        const val CHARGING_CHECK_MS = 10_000L

        /** A reading counts as moving if the arm moved in the 30 seconds before it. */
        const val MOTION_LOOKBACK_MS = 30_000L

        /** Passive heart rate arrives every few minutes while the watch is worn; an hour without any means it isn't. */
        const val NOT_WORN_MS = 60 * 60_000L

        /** Guard around tracker flush so a stuck binder call doesn't outlive the wake lock. */
        const val FLUSH_TIMEOUT_MS = 10_000L
    }
}
