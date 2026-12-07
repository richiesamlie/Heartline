// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor.sdk

import com.heartline.logging.HLog
import com.heartline.shared.body.BodyCompositionCheck
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.vitals.VitalsQuality
import com.heartline.shared.profile.Sex
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sensor.TrackerKind
import com.heartline.wear.sensor.GatewayState
import com.heartline.wear.sensor.QuickEvent
import com.heartline.wear.sensor.QuickHint
import com.heartline.wear.sensor.QuickSource
import com.heartline.wear.sensor.SensorException
import com.heartline.wear.sensor.SensorProblem
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.TrackerUserProfile
import com.samsung.android.service.health.tracking.data.ValueKey
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared plumbing for on-demand SDK trackers: connect, check capability, attach a listener,
 * run a progress ticker, and translate each batch of DataPoints with [onData].
 *
 * While [RunState.problem] is set (fingers off the keys, wrist contact…) the ticker pauses and keeps
 * showing that hint, so the screen neither counts down without a signal nor flickers between
 * "Measuring" and the hint. When the tracker reports its own progress ([RunState.sdkProgress]), that
 * drives the ring. Without a result after [timeoutSeconds], the measurement ends with the hint.
 */
abstract class SdkQuickSource(
    private val gateway: SdkSensorGateway,
    private val tracker: TrackerKind,
    override val metric: Metric,
    override val kind: RecordKind,
    override val seconds: Int,
    private val timeoutSeconds: Int = seconds * 4,
) : QuickSource {
    internal var tickIntervalMs: Long = 250L
    internal var trackerOverride: ((UserProfile?) -> SdkTrackerHandle?)? = null

    protected open class RunState {
        @Volatile var problem: QuickHint? = null

        @Volatile var sdkProgress: Float? = null

        /** Quarter seconds measured without a hint, by the ticker (the progress when the sensor gives none). */
        @Volatile var good: Int = 0

        /** When the hint was last confirmed by the sensor; it clears itself [HINT_CLEAR_MS] later. */
        @Volatile var hintAtMs: Long = 0L

        /** The progress now, for events sent between ticks. */
        fun currentFraction(seconds: Int): Float = (sdkProgress ?: (good / (seconds * 4f))).coerceIn(0f, 0.98f)
    }

    protected fun RunState.currentFraction(): Float = currentFraction(seconds)

    protected open fun createState(profile: UserProfile?): RunState = RunState()

    protected abstract fun create(profile: UserProfile?): HealthTracker?

    /** True when the sensor only reports a hint while it lasts (SpO2), not when it ends. */
    protected open val clearsItself: Boolean = false

    protected open fun onStop(state: RunState) = Unit

    /** @return the terminal [QuickEvent.Result] or [QuickEvent.Failed] when finished, or null while continuing. */
    protected abstract fun ProducerScope<QuickEvent>.onData(state: RunState, points: List<DataPoint>): QuickEvent?

    override fun measure(profile: UserProfile?): Flow<QuickEvent> = callbackFlow {
        val state = gateway.awaitConnected(10_000L) ?: throw SensorException(SensorProblem.NOT_SUPPORTED)
        if (state is GatewayState.Failed) throw SensorException(state.problem)
        if (tracker !in (state as GatewayState.Connected).trackers) throw SensorException(SensorProblem.NOT_SUPPORTED)
        val run = createState(profile)
        gateway.acquireLease()
        val healthTracker = try {
            (trackerOverride?.invoke(profile) ?: create(profile)?.let(::AndroidSdkTrackerHandle))
                ?: throw SensorException(SensorProblem.NOT_SUPPORTED)
        } catch (e: Throwable) {
            gateway.releaseLease()
            throw e
        }
        val terminated = AtomicBoolean(false)
        var ticker: Job? = null
        fun ProducerScope<QuickEvent>.finishWith(event: QuickEvent) {
            if (!terminated.compareAndSet(false, true)) return
            ticker?.cancel()
            if (trySend(event).isSuccess) {
                close()
            } else {
                launch {
                    runCatching { send(event) }
                    close()
                }
            }
        }
        val disconnectWatcher = launch {
            val dropped = gateway.state.first { it !is GatewayState.Connected }
            HLog.w(SdkSensorGateway.TAG, "$tracker: gateway disconnected ($dropped)")
            if (terminated.compareAndSet(false, true)) {
                ticker?.cancel()
                val problem = (dropped as? GatewayState.Failed)?.problem ?: SensorProblem.NOT_SUPPORTED
                close(SensorException(problem))
            }
        }
        ticker = launch {
            for (tick in 1..timeoutSeconds * 4) {
                delay(tickIntervalMs)
                if (terminated.get()) return@launch
                // A hint the sensor stopped repeating (the wrist is still again) doesn't hold the
                // progress until the sensor's next point, which can be seconds away.
                if (clearsItself && run.problem != null && System.currentTimeMillis() - run.hintAtMs > HINT_CLEAR_MS) {
                    run.problem = null
                }
                val hint = run.problem
                if (hint == null) run.good++
                trySend(QuickEvent.Progress(run.currentFraction(), hint))
            }
            HLog.w(SdkSensorGateway.TAG, "$tracker: no result after $timeoutSeconds s (hint=${run.problem})")
            finishWith(QuickEvent.Failed(null, run.problem ?: QuickHint.LOW_SIGNAL))
        }
        try {
            healthTracker.setEventListener(
                object : HealthTracker.TrackerEventListener {
                    override fun onDataReceived(points: List<DataPoint>) {
                        if (points.isEmpty() || terminated.get()) return
                        SdkRawCapture.sdk(tracker.name, points)
                        val terminal = onData(run, points)
                        if (terminal != null) finishWith(terminal)
                    }

                    override fun onFlushCompleted() = Unit

                    override fun onError(error: HealthTracker.TrackerError) {
                        HLog.w(SdkSensorGateway.TAG, "$tracker error: $error")
                        if (terminated.compareAndSet(false, true)) {
                            ticker.cancel()
                            close(SensorException(SdkSensorGateway.mapError(error)))
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            terminated.set(true)
            disconnectWatcher.cancel()
            ticker.cancel()
            onStop(run)
            gateway.releaseLease()
            throw e
        }
        awaitClose {
            terminated.set(true)
            disconnectWatcher.cancel()
            ticker.cancel()
            runCatching { healthTracker.unsetEventListener() }
            onStop(run)
            gateway.releaseLease()
        }
    }
}

/** A hint the sensor stopped repeating clears itself after this long. */
internal const val HINT_CLEAR_MS = 2_500L

/** Raw values of every point from the quick trackers (SpO2, skin temperature), for device debugging. */
private const val QUICK_RAW_TAG = "Heartline/QuickRaw"

/** The hint an SPO2_ON_DEMAND status gives at once: -4, the wrist moved. */
object Spo2Status {
    fun hint(status: Int?): QuickHint? = if (status == -4) QuickHint.HOLD_STILL else null
}

/** SPO2_ON_DEMAND: status 0 calculating, 2 complete, -4 moved, -5 low signal, -6 timeout (both near 25–30 s). */
class SdkSpo2Source(private val gateway: SdkSensorGateway) :
    SdkQuickSource(gateway, TrackerKind.SPO2_ON_DEMAND, Metric.SPO2, RecordKind.SPO2, 30) {
    private class Spo2State : RunState() {
        /** The sensor's time of its last "hold still" in this measurement, ms, or null. */
        @Volatile var lastHoldStillMs: Long? = null
    }

    override fun createState(profile: UserProfile?): RunState = Spo2State()

    override fun create(profile: UserProfile?) = gateway.tracker(TrackerKind.SPO2_ON_DEMAND)

    override val clearsItself = true

    override fun ProducerScope<QuickEvent>.onData(state: RunState, points: List<DataPoint>): QuickEvent? {
        val spo2State = state as Spo2State
        points.forEach {
            HLog.i(
                QUICK_RAW_TAG,
                "SpO2 status=${it.getOrNull(ValueKey.SpO2Set.STATUS)} spo2=${it.getOrNull(ValueKey.SpO2Set.SPO2)} " +
                    "hr=${it.getOrNull(ValueKey.SpO2Set.HEART_RATE)} t=${it.timestamp}",
            )
        }
        for (p in points) {
            when (p.getOrNull(ValueKey.SpO2Set.STATUS)) {
                2 -> {
                    val percent = p.getOrNull(ValueKey.SpO2Set.SPO2)?.takeIf { it in 1..100 }
                        ?: return QuickEvent.Failed(null, QuickHint.LOW_SIGNAL)
                    val low = VitalsQuality.spo2MovedBeforeResult(spo2State.lastHoldStillMs?.let { p.timestamp - it })
                    return QuickEvent.Result(RecordSummary.Spo2(percent, p.getOrNull(ValueKey.SpO2Set.HEART_RATE), low))
                }
                -4 -> {
                    spo2State.lastHoldStillMs = p.timestamp
                    val hint = Spo2Status.hint(-4)
                    state.problem = hint
                    state.hintAtMs = System.currentTimeMillis()
                    // Right away, not from the progress ticker: its timers stand still while the watch
                    // sleeps, and background tries then logged moved=false for a wrist the sensor saw move.
                    // With the progress so far: the measurement waits, it doesn't start over.
                    trySend(QuickEvent.Progress(state.currentFraction(), hint))
                }
                0 -> {
                    state.problem = null
                    // Still calculating: the heart rate is already known, show it live.
                    p.getOrNull(ValueKey.SpO2Set.HEART_RATE)?.takeIf { it > 0 }?.let { trySend(QuickEvent.Live(it)) }
                }
                -5 -> return QuickEvent.Failed(null, QuickHint.LOW_SIGNAL)
                -6 -> {
                    // The sensor's own time ran out (about 30 s, usually after the wrist moved early on):
                    // it was shown as "wear your watch", which sent users to fix a fit that was fine.
                    return QuickEvent.Failed(null, QuickHint.TIMED_OUT)
                }
            }
        }
        return null
    }
}

/** SKIN_TEMPERATURE_ON_DEMAND: status 0 normal, -1 error. */
class SdkSkinTempSource(private val gateway: SdkSensorGateway) :
    SdkQuickSource(gateway, TrackerKind.SKIN_TEMPERATURE_ON_DEMAND, Metric.SKIN_TEMPERATURE, RecordKind.SKIN_TEMPERATURE, 10) {
    override fun create(profile: UserProfile?) = gateway.tracker(TrackerKind.SKIN_TEMPERATURE_ON_DEMAND)

    override fun ProducerScope<QuickEvent>.onData(state: RunState, points: List<DataPoint>): QuickEvent? {
        points.forEach {
            HLog.i(
                QUICK_RAW_TAG,
                "SkinTemp status=${it.getOrNull(ValueKey.SkinTemperatureSet.STATUS)} " +
                    "object=${it.getOrNull(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE)} " +
                    "ambient=${it.getOrNull(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE)} t=${it.timestamp}",
            )
        }
        val valid = points.asReversed().firstNotNullOfOrNull { p ->
            if (p.getOrNull(ValueKey.SkinTemperatureSet.STATUS) != 0) {
                null
            } else {
                sanitizeSkinTemp(
                    p.getOrNull(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE),
                    p.getOrNull(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE),
                )
            }
        }
        return valid?.let { QuickEvent.Result(it) } ?: QuickEvent.Failed(null, QuickHint.WRIST_CONTACT)
    }
}

/**
 * BIA_ON_DEMAND with the user profile (TrackerUserProfile: gender 1 = male, 0 = female).
 * Status (ValueKey.BiaSet): 0 success, 4 wrist electrode detached, 7/8 a finger off the 2 or
 * 4 o'clock key, 9 both fingers off, 10 wrist loose, 11 dry skin, 13 impedance out of range,
 * 14 hands touching, 15 fingers on the metal frame, 17 unstable impedance, 18 body fat out of
 * range for the profile.
 */
class SdkBiaSource(private val gateway: SdkSensorGateway) :
    SdkQuickSource(gateway, TrackerKind.BIA_ON_DEMAND, Metric.BODY_COMPOSITION, RecordKind.BODY_COMPOSITION, 15) {
    private class BiaState(val measuredWith: UserProfile?) : RunState() {
        /** Every STATUS the sensor reported in this measurement and how often (logged at the end). */
        val statuses = mutableMapOf<Int?, Int>()
    }

    override fun createState(profile: UserProfile?): RunState = BiaState(profile)

    override fun create(profile: UserProfile?): HealthTracker? {
        val p = profile ?: return null
        val sex = p.calcSex ?: return null
        val age = p.age()?.takeIf { it in 0..200 } ?: return null
        if (p.heightCm !in 20f..300f || p.weightKg !in 2f..500f) {
            HLog.w(SdkSensorGateway.TAG, "BIA profile out of SDK bounds: h=${p.heightCm} w=${p.weightKg} age=$age")
            return null
        }
        HLog.i(RAW_TAG, "bia tracker prepared")
        val sdkProfile = TrackerUserProfile.Builder()
            .setAge(age)
            .setGender(if (sex == Sex.MALE) 1 else 0)
            .setHeight(p.heightCm)
            .setWeight(p.weightKg)
            .build()
        return gateway.trackerWithProfile(TrackerKind.BIA_ON_DEMAND, sdkProfile)
    }

    override fun onStop(state: RunState) {
        val bia = state as BiaState
        val snapshot = synchronized(bia.statuses) { bia.statuses.toMap() }
        HLog.i(SdkSensorGateway.TAG, "BIA statuses seen: $snapshot")
    }

    override fun ProducerScope<QuickEvent>.onData(state: RunState, points: List<DataPoint>): QuickEvent? {
        val bia = state as BiaState
        points.forEach { point ->
            synchronized(bia.statuses) { bia.statuses.merge(point.getOrNull(ValueKey.BiaSet.STATUS), 1, Int::plus) }
            HLog.i(RAW_TAG, rawBia(point))
        }
        for (p in points) {
            val status = p.getOrNull(ValueKey.BiaSet.STATUS)
            val fraction = biaFraction(p.getOrNull(ValueKey.BiaSet.PROGRESS))
            when (status) {
                0 -> {
                    val fat = p.getOrNull(ValueKey.BiaSet.BODY_FAT_RATIO)
                    if (fraction < 1f || fat == null) {
                        // Still measuring (or finished without values yet: wait for the next point).
                        state.problem = null
                        state.sdkProgress = fraction
                    } else if (BodyCompositionCheck.atSensorFloor(p.getOrNull(ValueKey.BiaSet.BODY_FAT_MASS))) {
                        // The sensor's lowest fat mass: the profile doesn't fit the body (143 cm / 30 kg typed by
                        // mistake gave exactly 2.0 kg twice, then status 18). Not kept: the profile is checked first.
                        HLog.i(SdkSensorGateway.TAG, "BIA fat mass at the sensor's floor: check the profile")
                        return QuickEvent.Failed(null, QuickHint.CHECK_PROFILE)
                    } else {
                        val summary = sanitizeBia(
                            fatPercent = fat,
                            muscleKg = p.getOrNull(ValueKey.BiaSet.SKELETAL_MUSCLE_MASS),
                            waterKg = p.getOrNull(ValueKey.BiaSet.TOTAL_BODY_WATER),
                            bmrKcal = p.getOrNull(ValueKey.BiaSet.BASAL_METABOLIC_RATE)?.takeIf { it.isFinite() }?.toInt(),
                            weightKg = bia.measuredWith?.weightKg?.takeIf { it > 0 },
                            heightCm = bia.measuredWith?.heightCm?.takeIf { it > 0 },
                            fatMassKg = p.getOrNull(ValueKey.BiaSet.BODY_FAT_MASS),
                            musclePercent = p.getOrNull(ValueKey.BiaSet.SKELETAL_MUSCLE_RATIO),
                            fatFreeKg = p.getOrNull(ValueKey.BiaSet.FAT_FREE_MASS),
                            fatFreePercent = p.getOrNull(ValueKey.BiaSet.FAT_FREE_RATIO),
                            impedanceOhm = p.getOrNull(ValueKey.BiaSet.BODY_IMPEDANCE_MAGNITUDE),
                            phaseAngleDeg = p.getOrNull(ValueKey.BiaSet.BODY_IMPEDANCE_DEGREE),
                        )
                        return if (summary == null) {
                            HLog.w(SdkSensorGateway.TAG, "BIA result rejected as non-physiological: fat%=$fat")
                            QuickEvent.Failed(null, QuickHint.CHECK_PROFILE)
                        } else {
                            QuickEvent.Result(summary)
                        }
                    }
                }
                18 -> {
                    // Final: the profile doesn't match the body (e.g. age or weight wrong).
                    return QuickEvent.Failed(null, QuickHint.CHECK_PROFILE)
                }
                else -> {
                    // Contact problems: the watch restarts the measurement once they're fixed.
                    state.problem = biaHint(status)
                    state.sdkProgress = 0f
                }
            }
        }
        return null
    }

    private fun rawBia(p: DataPoint) = "status=${p.getOrNull(ValueKey.BiaSet.STATUS)} progress=${p.getOrNull(ValueKey.BiaSet.PROGRESS)} " +
        "fat%=${p.getOrNull(ValueKey.BiaSet.BODY_FAT_RATIO)} fatKg=${p.getOrNull(ValueKey.BiaSet.BODY_FAT_MASS)} " +
        "muscleKg=${p.getOrNull(ValueKey.BiaSet.SKELETAL_MUSCLE_MASS)} muscle%=${p.getOrNull(ValueKey.BiaSet.SKELETAL_MUSCLE_RATIO)} " +
        "waterL=${p.getOrNull(ValueKey.BiaSet.TOTAL_BODY_WATER)} bmr=${p.getOrNull(ValueKey.BiaSet.BASAL_METABOLIC_RATE)} " +
        "fatFreeKg=${p.getOrNull(ValueKey.BiaSet.FAT_FREE_MASS)} fatFree%=${p.getOrNull(ValueKey.BiaSet.FAT_FREE_RATIO)} " +
        "impedance=${p.getOrNull(ValueKey.BiaSet.BODY_IMPEDANCE_MAGNITUDE)} phase=${p.getOrNull(ValueKey.BiaSet.BODY_IMPEDANCE_DEGREE)} " +
        "t=${p.timestamp}"

    private companion object {
        const val RAW_TAG = "Heartline/BiaRaw"
    }
}

internal fun sanitizeSkinTemp(skinC: Float?, ambientC: Float?): RecordSummary.SkinTemperature? {
    val skin = skinC?.takeIf { it.isFinite() && it in 20f..45f } ?: return null
    val ambient = ambientC?.takeIf { it.isFinite() && it in -20f..70f }
    return RecordSummary.SkinTemperature(skin, ambient)
}

internal fun sanitizeBia(
    fatPercent: Float?,
    muscleKg: Float? = null,
    waterKg: Float? = null,
    bmrKcal: Int? = null,
    weightKg: Float? = null,
    heightCm: Float? = null,
    fatMassKg: Float? = null,
    musclePercent: Float? = null,
    fatFreeKg: Float? = null,
    fatFreePercent: Float? = null,
    impedanceOhm: Float? = null,
    phaseAngleDeg: Float? = null,
): RecordSummary.BodyComposition? {
    val fat = fatPercent?.takeIf { it.isFinite() && it in 2f..75f } ?: return null
    return RecordSummary.BodyComposition(
        bodyFatPercent = fat,
        skeletalMuscleKg = muscleKg?.takeIf { it.isFinite() && it in 2f..120f },
        bodyWaterKg = waterKg?.takeIf { it.isFinite() && it in 5f..150f },
        bmrKcal = bmrKcal?.takeIf { it in 400..6000 },
        weightKg = weightKg?.takeIf { it.isFinite() && it > 0f },
        heightCm = heightCm?.takeIf { it.isFinite() && it > 0f },
        bodyFatMassKg = fatMassKg?.takeIf { it.isFinite() && it > 0f && it <= 300f },
        skeletalMusclePercent = musclePercent?.takeIf { it.isFinite() && it in 5f..80f },
        fatFreeMassKg = fatFreeKg?.takeIf { it.isFinite() && it in 5f..300f },
        fatFreePercent = fatFreePercent?.takeIf { it.isFinite() && it in 20f..98f },
        impedanceOhm = impedanceOhm?.takeIf { it.isFinite() && it in 100f..1500f },
        phaseAngleDeg = phaseAngleDeg?.takeIf { it.isFinite() && kotlin.math.abs(it) in 0.5f..25f },
    )
}

/**
 * BIA progress as a 0–1 fraction. The Galaxy Watch8 reports 0–1 (1.0 = done, seen in a
 * device logcat); a 0–100 value is accepted too.
 */
internal fun biaFraction(progress: Float?): Float = when {
    progress == null || !progress.isFinite() -> 0f
    progress > 1.5f -> (progress / 100f).coerceAtMost(1f)
    else -> progress.coerceIn(0f, 1f)
}

internal fun biaHint(status: Int?): QuickHint = when (status) {
    7 -> QuickHint.TOP_KEY
    8 -> QuickHint.BOTTOM_KEY
    9 -> QuickHint.TOUCH_KEYS
    11 -> QuickHint.DRY_SKIN
    14 -> QuickHint.HANDS_APART
    15 -> QuickHint.KEYS_ONLY
    13, 17 -> QuickHint.HOLD_STILL
    else -> QuickHint.WRIST_CONTACT // 4, 10 and anything undocumented
}

private val edaFlushExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "heartline-eda-flush").apply { isDaemon = true }
}
private val edaFlushing = AtomicBoolean(false)

/** Average skin conductance (µS) over [seconds] from EDA_CONTINUOUS (Watch8+), or null. */
suspend fun SdkSensorGateway.readSkinConductance(seconds: Int = 10): Float? =
    readSkinConductanceWithHandle(seconds)

internal suspend fun SdkSensorGateway.readSkinConductanceWithHandle(
    seconds: Int = 10,
    openTracker: () -> SdkTrackerHandle? = { tracker(TrackerKind.EDA_CONTINUOUS)?.let(::AndroidSdkTrackerHandle) },
    flushWaitMs: Long = 1_500L,
    sampleDurationMs: Long = seconds * 1000L,
): Float? = withContext(Dispatchers.IO) {
    val connected = awaitConnected(10_000L) as? GatewayState.Connected ?: return@withContext null
    if (TrackerKind.EDA_CONTINUOUS !in connected.trackers) return@withContext null
    acquireLease()
    val values = mutableListOf<Float>()
    try {
        val tracker = openTracker() ?: return@withContext null
        withTimeoutOrNull(sampleDurationMs + flushWaitMs + 1_000L) {
            callbackFlow<Float> {
                val disconnectWatcher = launch {
                    val dropped = state.first { it !is GatewayState.Connected }
                    HLog.w(SdkSensorGateway.TAG, "EDA gateway disconnected ($dropped)")
                    close()
                }
                val flushDone = CompletableDeferred<Unit>()
                try {
                    tracker.setEventListener(
                        object : HealthTracker.TrackerEventListener {
                            override fun onDataReceived(points: List<DataPoint>) {
                                SdkRawCapture.sdk(TrackerKind.EDA_CONTINUOUS.name, points)
                                points.filter { it.getOrNull(ValueKey.EdaSet.STATUS) == 0 }
                                    .mapNotNull { it.getOrNull(ValueKey.EdaSet.SKIN_CONDUCTANCE)?.takeIf { v -> v.isFinite() } }
                                    .forEach { trySend(it) }
                            }

                            override fun onFlushCompleted() {
                                flushDone.complete(Unit)
                            }

                            override fun onError(error: HealthTracker.TrackerError) {
                                HLog.w(SdkSensorGateway.TAG, "EDA tracker error: $error")
                                close()
                            }
                        },
                    )
                } catch (e: Throwable) {
                    disconnectWatcher.cancel()
                    throw e
                }
                val stopper = launch {
                    delay(sampleDurationMs)
                    if (edaFlushing.compareAndSet(false, true)) {
                        edaFlushExecutor.execute {
                            try {
                                runCatching { tracker.flush() }
                            } finally {
                                edaFlushing.set(false)
                            }
                        }
                    }
                    withTimeoutOrNull(flushWaitMs) { flushDone.await() }
                    close()
                }
                awaitClose {
                    disconnectWatcher.cancel()
                    stopper.cancel()
                    runCatching { tracker.unsetEventListener() }
                }
            }.collect { values += it }
        }
        values.takeIf { it.isNotEmpty() }?.average()?.toFloat()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        HLog.w(SdkSensorGateway.TAG, "EDA skin conductance read failed", e)
        values.takeIf { it.isNotEmpty() }?.average()?.toFloat()
    } finally {
        releaseLease()
    }
}
