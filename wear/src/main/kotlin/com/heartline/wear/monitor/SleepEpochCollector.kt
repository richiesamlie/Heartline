// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.heartline.logging.HLog
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepEpochAccumulator

/**
 * Low-power hardware-batched 30-second motion and passive HR collector for Phone-side Sleep ML.
 *
 * Keeps full 20 Hz accelerometer fidelity (`samplingPeriodUs = 50_000`) at any sleep hour while
 * minimizing battery and Bluetooth overhead:
 * - Arms whenever worn (disarms during charging, workouts, low-battery throttling, off-wrist
 *   staleness > [NOT_WORN_MS], or when all-day HR is off) using non-wakeup 10-minute hardware FIFO
 *   batching (`maxReportLatencyUs = 600_000_000`).
 * - All-day piggyback sync: completed 30-second epochs drain directly onto existing passive HR
 *   batches with zero extra wakeups or Bluetooth sessions, resilient to Watch process kills and
 *   providing full 24-hour data in `sleep/sleep_epochs.csv`.
 */
class SleepEpochCollector(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val accumulator = SleepEpochAccumulator(epochSec = SleepEpochAccumulator.DEFAULT_EPOCH_SEC)
    private var listener: SensorEventListener? = null
    private var missingLogged = false
    private var sensorListLogged = false

    @Volatile
    var isCollectingWindow: Boolean = false
        private set

    val isArmed: Boolean
        @Synchronized get() = listener != null

    /** Arms or disarms non-wakeup hardware-batched accelerometer collection. */
    @Synchronized
    fun sync(context: Context, active: Boolean) {
        isCollectingWindow = active
        val app = context.applicationContext
        val manager = app.getSystemService(SensorManager::class.java) ?: return
        if (!active) {
            listener?.let {
                runCatching { manager.unregisterListener(it) }
                HLog.i(TAG, "sleep epoch accel disarmed (battery=${batteryLabel(app)})")
            }
            listener = null
            return
        }
        if (listener != null) return
        if (!sensorListLogged) {
            sensorListLogged = true
            val variants = manager.getSensorList(Sensor.TYPE_ACCELEROMETER).joinToString("; ") { s ->
                "${s.name}(wake=${s.isWakeUpSensor},fifo=${s.fifoMaxEventCount}/${s.fifoReservedEventCount},delay=${s.minDelay}..${s.maxDelay}us)"
            }
            HLog.i(TAG, "accel sensors: [$variants]")
        }
        val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: run {
            if (!missingLogged) HLog.i(TAG, "no accelerometer sensor: sleep epochs will carry HR only")
            missingLogged = true
            return
        }
        val next = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                recordAccelMs2(MoveTimes.wallMs(event), event.values[0], event.values[1], event.values[2])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val registered = runCatching {
            manager.registerListener(next, accel, SAMPLING_PERIOD_US, MAX_REPORT_LATENCY_US)
        }.getOrDefault(false)
        if (registered) {
            listener = next
            HLog.i(
                TAG,
                "sleep epoch accel armed (20 Hz, maxLatency=600s, fifo=${accel.fifoMaxEventCount}, battery=${batteryLabel(app)})",
            )
        }
    }

    private fun batteryLabel(context: Context): String = PowerGuard.batteryPercent(context)?.let { "$it%" } ?: "?"

    @Synchronized
    fun recordAccelMs2(tsMs: Long, ax: Float, ay: Float, az: Float) {
        accumulator.addAccelMs2(tsMs, ax.toDouble(), ay.toDouble(), az.toDouble())
    }

    @Synchronized
    fun recordHrSamples(samples: List<HrSample>) {
        for (sample in samples) {
            accumulator.addHr(sample.tsMs, sample.bpm.toDouble())
        }
    }

    /**
     * Requests a non-blocking hardware FIFO flush if [context] is supplied and drains completed
     * 30-second epochs ending at or before [cutoffMs].
     */
    @Synchronized
    fun drainCompleted(cutoffMs: Long = clockMs(), context: Context? = null): List<SleepEpoch> {
        val currentListener = listener
        if (context != null && currentListener != null) {
            runCatching {
                context.applicationContext.getSystemService(SensorManager::class.java)?.flush(currentListener)
            }
        }
        return accumulator.drainCompleted(cutoffMs, MAX_RETAINED_BUCKETS)
    }

    companion object {
        private const val TAG = "Heartline/Sleep"
        const val SAMPLING_PERIOD_US = 50_000
        const val MAX_REPORT_LATENCY_US = 600_000_000
        const val MAX_RETAINED_BUCKETS = 720
        const val NOT_WORN_MS = 60 * 60_000L

        /**
         * Arms 20 Hz FIFO accelerometer collection at any hour whenever the watch is worn and
         * monitoring is active, disarming during charging, workouts, low-battery throttling, or
         * when passive heart rate has been absent for over [NOT_WORN_MS].
         */
        fun shouldCollect(
            hasPermission: Boolean,
            settings: MonitorSettings,
            activityChanges: List<ActivityChange>,
            charging: Boolean,
            throttled: Boolean,
            lastPassiveHrMs: Long?,
            nowMs: Long,
        ): Boolean {
            if (!hasPermission || !settings.passiveHeartRate || charging || throttled) return false
            if (lastPassiveHrMs != null && nowMs - lastPassiveHrMs > NOT_WORN_MS) return false
            return activityChanges.lastOrNull()?.activity != WatchActivity.EXERCISE
        }
    }
}
