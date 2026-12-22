// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.heartline.logging.HLog
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepEpochAccumulator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Low-power hardware-batched 30-second motion and passive HR collector for Phone-side Sleep ML.
 *
 * Keeps full 20 Hz accelerometer fidelity (`samplingPeriodUs = 50_000`) at any sleep hour while
 * minimizing battery and Bluetooth overhead:
 * - Arms whenever worn (disarms during charging, workouts, low-battery throttling, off-wrist
 *   staleness > [NOT_WORN_MS], absence of initial passive HR beyond [NULL_HR_GRACE_MS], or when
 *   all-day HR is off) using non-wakeup 10-minute hardware FIFO batching
 *   (`maxReportLatencyUs = 600_000_000`) on a background [HandlerThread].
 * - All-day piggyback sync: completed 30-second epochs drain directly onto existing passive HR
 *   batches with zero extra wakeups or Bluetooth sessions, resilient to Watch process kills and
 *   providing full 24-hour data in `sleep/sleep_epochs.csv`.
 */
class SleepEpochCollector(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val stateLock = Any()
    private val accLock = Any()

    private val accumulator = SleepEpochAccumulator(
        epochSec = SleepEpochAccumulator.DEFAULT_EPOCH_SEC,
        maxRetainedBuckets = MAX_RETAINED_BUCKETS,
    )
    private var listener: SensorEventListener2? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private val pendingFlushes = mutableListOf<CompletableDeferred<Unit>>()
    private var missingLogged = false
    private var sensorListLogged = false

    @Volatile
    var isCollectingWindow: Boolean = false
        private set

    val isArmed: Boolean
        get() = synchronized(stateLock) { listener != null }

    /** Arms or disarms non-wakeup hardware-batched accelerometer collection. */
    fun sync(context: Context, active: Boolean) {
        isCollectingWindow = active
        val app = context.applicationContext
        val manager = app.getSystemService(SensorManager::class.java) ?: return
        if (!active) {
            val prevListener: SensorEventListener2?
            val prevThread: HandlerThread?
            synchronized(stateLock) {
                prevListener = listener
                prevThread = sensorThread
                listener = null
                sensorThread = null
                sensorHandler = null
                completePendingFlushesLocked()
            }
            if (prevListener != null) {
                runCatching { manager.unregisterListener(prevListener) }
                HLog.i(TAG, "sleep epoch accel disarmed (battery=${batteryLabel(app)})")
            }
            prevThread?.quitSafely()
            return
        }

        val accel = synchronized(stateLock) {
            if (listener != null) return
            if (!sensorListLogged) {
                sensorListLogged = true
                val variants = manager.getSensorList(Sensor.TYPE_ACCELEROMETER).joinToString("; ") { s ->
                    "${s.name}(wake=${s.isWakeUpSensor},fifo=${s.fifoMaxEventCount}/${s.fifoReservedEventCount},delay=${s.minDelay}..${s.maxDelay}us)"
                }
                HLog.i(TAG, "accel sensors: [$variants]")
            }
            manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } ?: run {
            synchronized(stateLock) {
                if (!missingLogged) {
                    HLog.i(TAG, "no accelerometer sensor: sleep epochs will carry HR only")
                    missingLogged = true
                }
            }
            return
        }

        val next = object : SensorEventListener2 {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                recordAccelMs2(MoveTimes.wallMs(event), event.values[0], event.values[1], event.values[2])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

            override fun onFlushCompleted(sensor: Sensor?) {
                onFlushCompleted()
            }
        }
        val thread = HandlerThread("Heartline-SleepAccel", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val handler = Handler(thread.looper)
        val registered = runCatching {
            manager.registerListener(next, accel, SAMPLING_PERIOD_US, MAX_REPORT_LATENCY_US, handler)
        }.getOrDefault(false)
        if (!registered) {
            thread.quitSafely()
            return
        }
        var duplicate = false
        synchronized(stateLock) {
            if (listener != null || !isCollectingWindow) {
                duplicate = true
            } else {
                listener = next
                sensorThread = thread
                sensorHandler = handler
            }
        }
        if (duplicate) {
            runCatching { manager.unregisterListener(next) }
            thread.quitSafely()
        } else {
            HLog.i(
                TAG,
                "sleep epoch accel armed (20 Hz, maxLatency=600s, fifo=${accel.fifoMaxEventCount}, battery=${batteryLabel(app)})",
            )
        }
    }

    internal fun onFlushCompleted() {
        synchronized(stateLock) {
            completePendingFlushesLocked()
        }
    }

    private fun completePendingFlushesLocked() {
        if (pendingFlushes.isEmpty()) return
        for (waiter in pendingFlushes) waiter.complete(Unit)
        pendingFlushes.clear()
    }

    private fun batteryLabel(context: Context): String = PowerGuard.batteryPercent(context)?.let { "$it%" } ?: "?"

    fun recordAccelMs2(tsMs: Long, ax: Float, ay: Float, az: Float) {
        synchronized(accLock) {
            accumulator.addAccelMs2(tsMs, ax.toDouble(), ay.toDouble(), az.toDouble())
        }
    }

    fun recordHrSamples(samples: List<HrSample>) {
        if (samples.isEmpty()) return
        synchronized(accLock) {
            for (sample in samples) {
                accumulator.addHr(sample.tsMs, sample.bpm.toDouble())
            }
        }
    }

    /** Records passive HR samples with full floating-point BPM precision from Health Services. */
    fun recordHrValues(samples: List<Pair<Long, Double>>) {
        if (samples.isEmpty()) return
        synchronized(accLock) {
            for ((tsMs, bpm) in samples) {
                accumulator.addHr(tsMs, bpm)
            }
        }
    }

    /**
     * Requests a hardware FIFO flush and awaits `onFlushCompleted` (bounded by [flushTimeoutMs])
     * without holding [accLock], then drains completed 30-second epochs ending at or before [cutoffMs].
     */
    suspend fun flushAndDrain(
        cutoffMs: Long = clockMs(),
        context: Context? = null,
        flushTimeoutMs: Long = FLUSH_TIMEOUT_MS,
    ): List<SleepEpoch> {
        val currentListener: SensorEventListener2?
        val waiter: CompletableDeferred<Unit>?
        synchronized(stateLock) {
            currentListener = listener
            waiter = if (context != null && currentListener != null) {
                CompletableDeferred<Unit>().also { pendingFlushes += it }
            } else {
                null
            }
        }
        if (context != null && currentListener != null && waiter != null) {
            val requested = runCatching {
                context.applicationContext.getSystemService(SensorManager::class.java)?.flush(currentListener) == true
            }.getOrDefault(false)
            if (requested) {
                try {
                    withTimeoutOrNull(flushTimeoutMs) { waiter.await() }
                } finally {
                    synchronized(stateLock) { pendingFlushes.remove(waiter) }
                }
            } else {
                synchronized(stateLock) { pendingFlushes.remove(waiter) }
            }
        }
        return synchronized(accLock) {
            accumulator.drainCompleted(cutoffMs, MAX_RETAINED_BUCKETS)
        }
    }

    /**
     * Requests a non-blocking hardware FIFO flush if [context] is supplied and drains completed
     * 30-second epochs ending at or before [cutoffMs].
     */
    fun drainCompleted(cutoffMs: Long = clockMs(), context: Context? = null): List<SleepEpoch> {
        val currentListener = synchronized(stateLock) { listener }
        if (context != null && currentListener != null) {
            runCatching {
                context.applicationContext.getSystemService(SensorManager::class.java)?.flush(currentListener)
            }
        }
        return synchronized(accLock) {
            accumulator.drainCompleted(cutoffMs, MAX_RETAINED_BUCKETS)
        }
    }

    /** Discards all in-memory accumulated sleep epoch buckets (used by privacy erasure). */
    fun clear() {
        synchronized(accLock) {
            accumulator.clear()
        }
    }

    companion object {
        private const val TAG = "Heartline/Sleep"
        const val SAMPLING_PERIOD_US = 50_000
        const val MAX_REPORT_LATENCY_US = 600_000_000
        const val MAX_RETAINED_BUCKETS = 720
        const val NOT_WORN_MS = 60 * 60_000L
        const val NULL_HR_GRACE_MS = 30 * 60_000L
        const val FLUSH_TIMEOUT_MS = 1_500L

        /**
         * Arms 20 Hz FIFO accelerometer collection at any hour whenever the watch is worn and
         * monitoring is active, disarming during charging, workouts, low-battery throttling,
         * when passive heart rate has been absent for over [NOT_WORN_MS], or when initial passive
         * HR has never arrived within [NULL_HR_GRACE_MS].
         */
        fun shouldCollect(
            hasPermission: Boolean,
            settings: MonitorSettings,
            activityChanges: List<ActivityChange>,
            charging: Boolean,
            throttled: Boolean,
            lastPassiveHrMs: Long?,
            nowMs: Long,
            noHrSinceMs: Long? = null,
        ): Boolean {
            if (!hasPermission || !settings.passiveHeartRate || charging || throttled) return false
            if (lastPassiveHrMs != null) {
                if (nowMs - lastPassiveHrMs > NOT_WORN_MS) return false
            } else if (noHrSinceMs != null && nowMs - noHrSinceMs > NULL_HR_GRACE_MS) {
                return false
            }
            return activityChanges.lastOrNull()?.activity != WatchActivity.EXERCISE
        }
    }
}
