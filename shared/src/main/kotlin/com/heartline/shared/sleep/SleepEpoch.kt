// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/**
 * 30-second motion and heart-rate epoch summary aligned 1-for-1 with the Python Track 2
 * preprocessing schema (`tools/ml/sleep-ml/preprocess.py`). Missing streams leave `nMot == 0` /
 * `nHr == 0` and `null` metrics so JSON serialization (without NaN) and downstream normalization
 * mask them cleanly.
 */
@Serializable
data class SleepEpoch(
    val epochStartMs: Long,
    val nMot: Int = 0,
    val enmoMean: Float? = null,
    val enmoStd: Float? = null,
    val enmoP90: Float? = null,
    val enmoMax: Float? = null,
    val vmStd: Float? = null,
    val madVm: Float? = null,
    val axisStdSum: Float? = null,
    val anglezMean: Float? = null,
    val anglezStd: Float? = null,
    val nHr: Int = 0,
    val hrMean: Float? = null,
    val hrStd: Float? = null,
    val hrMin: Float? = null,
    val hrMax: Float? = null,
    val hrRmssdProxy: Float? = null
) {
    companion object {
        /** Combines two summaries of the same 30-second epoch (e.g., motion-only and HR-only deliveries). */
        fun merge(old: SleepEpoch, new: SleepEpoch): SleepEpoch {
            require(old.epochStartMs == new.epochStartMs) {
                "Cannot merge epochs with different starts: ${old.epochStartMs} vs ${new.epochStartMs}"
            }
            val useNewMot = new.nMot > 0 && new.nMot >= old.nMot
            val useOldMot = !useNewMot && old.nMot > 0
            val motSource = when {
                useNewMot -> new
                useOldMot -> old
                else -> null
            }
            val useNewHr = new.nHr > 0 && new.nHr >= old.nHr
            val useOldHr = !useNewHr && old.nHr > 0
            val hrSource = when {
                useNewHr -> new
                useOldHr -> old
                else -> null
            }
            return SleepEpoch(
                epochStartMs = old.epochStartMs,
                nMot = motSource?.nMot ?: 0,
                enmoMean = motSource?.enmoMean,
                enmoStd = motSource?.enmoStd,
                enmoP90 = motSource?.enmoP90,
                enmoMax = motSource?.enmoMax,
                vmStd = motSource?.vmStd,
                madVm = motSource?.madVm,
                axisStdSum = motSource?.axisStdSum,
                anglezMean = motSource?.anglezMean,
                anglezStd = motSource?.anglezStd,
                nHr = hrSource?.nHr ?: 0,
                hrMean = hrSource?.hrMean,
                hrStd = hrSource?.hrStd,
                hrMin = hrSource?.hrMin,
                hrMax = hrSource?.hrMax,
                hrRmssdProxy = hrSource?.hrRmssdProxy
            )
        }
    }
}

/**
 * Streaming aggregator that bins raw 3-axis accelerometer samples (`g` or `m/s^2`) and HR samples
 * (`25..230` bpm) into contiguous aligned [SleepEpoch] summaries without retaining raw waveforms.
 */
class SleepEpochAccumulator(
    val epochSec: Int = DEFAULT_EPOCH_SEC,
    private val originMs: Long? = null,
    private val maxRetainedBuckets: Int? = null
) {
    init {
        require(epochSec > 0) { "epochSec must be positive, got $epochSec" }
        require(maxRetainedBuckets == null || maxRetainedBuckets > 0) {
            "maxRetainedBuckets must be positive, got $maxRetainedBuckets"
        }
    }

    private val epochMs = epochSec * 1_000L

    private class MotBucket {
        var size = 0
        var xs = DoubleArray(INITIAL_MOT_CAP)
        var ys = DoubleArray(INITIAL_MOT_CAP)
        var zs = DoubleArray(INITIAL_MOT_CAP)

        fun add(x: Double, y: Double, z: Double) {
            if (size >= MAX_MOT_SAMPLES_PER_BUCKET) return
            if (size == xs.size) {
                val nextCap = minOf(xs.size * 2, MAX_MOT_SAMPLES_PER_BUCKET)
                xs = xs.copyOf(nextCap)
                ys = ys.copyOf(nextCap)
                zs = zs.copyOf(nextCap)
            }
            xs[size] = x
            ys[size] = y
            zs[size] = z
            size++
        }
    }

    private data class HrPoint(val tsMs: Long, val seq: Int, val bpm: Double)

    private val motBuckets = HashMap<Long, MotBucket>()
    private val hrBuckets = HashMap<Long, ArrayList<HrPoint>>()
    private var hrSeq = 0

    private fun bucketStartMs(tsMs: Long): Long {
        val anchor = originMs ?: 0L
        val idx = Math.floorDiv(tsMs - anchor, epochMs)
        return anchor + idx * epochMs
    }

    /** Records one triaxial accelerometer sample expressed in gravitational units (`g`). */
    fun addAccelG(tsMs: Long, xG: Double, yG: Double, zG: Double) {
        if (!xG.isFinite() || !yG.isFinite() || !zG.isFinite()) return
        val start = bucketStartMs(tsMs)
        val isNew = !motBuckets.containsKey(start) && !hrBuckets.containsKey(start)
        val bucket = motBuckets.getOrPut(start) { MotBucket() }
        bucket.add(xG, yG, zG)
        if (isNew && maxRetainedBuckets != null) evictOldestIfNeeded(maxRetainedBuckets)
    }

    /** Records one Android accelerometer sample expressed in `m/s^2`, scaling by standard gravity. */
    fun addAccelMs2(tsMs: Long, ax: Double, ay: Double, az: Double) {
        addAccelG(tsMs, ax / STANDARD_GRAVITY, ay / STANDARD_GRAVITY, az / STANDARD_GRAVITY)
    }

    /** Records one heart-rate sample in bpm, ignoring out-of-range (`< 25` or `> 230`) or non-finite values. */
    fun addHr(tsMs: Long, bpm: Double) {
        if (!bpm.isFinite() || bpm < MIN_HR_BPM || bpm > MAX_HR_BPM) return
        val start = bucketStartMs(tsMs)
        val isNew = !motBuckets.containsKey(start) && !hrBuckets.containsKey(start)
        val list = hrBuckets.getOrPut(start) { ArrayList() }
        list += HrPoint(tsMs, hrSeq++, bpm)
        if (isNew && maxRetainedBuckets != null) evictOldestIfNeeded(maxRetainedBuckets)
    }

    /**
     * Emits ordered [SleepEpoch] summaries across occupied buckets. When [fillGaps] is true (default),
     * every empty interior [epochSec] step between the first and last sample (or explicit bounds
     * `[startEpochMs]..[endEpochMs]`) is populated with an empty [SleepEpoch].
     */
    fun flush(fillGaps: Boolean = true, startEpochMs: Long? = null, endEpochMs: Long? = null): List<SleepEpoch> {
        val occupied = (motBuckets.keys + hrBuckets.keys).sorted()
        if (occupied.isEmpty() && (startEpochMs == null || endEpochMs == null)) return emptyList()

        val first = startEpochMs ?: occupied.first()
        val last = endEpochMs ?: occupied.last()
        val keys: List<Long> = if (fillGaps) {
            if (last < first) return emptyList()
            val maxSpanMs = (MAX_FLUSH_EPOCHS.toLong() - 1L) * epochMs
            val minFirst = if (last >= Long.MIN_VALUE + maxSpanMs) last - maxSpanMs else Long.MIN_VALUE
            val effectiveFirst = if (startEpochMs == null && first < minFirst) {
                maxOf(first, bucketStartMs(minFirst))
            } else {
                first
            }
            val out = ArrayList<Long>()
            var t = effectiveFirst
            while (t <= last && out.size < MAX_FLUSH_EPOCHS) {
                out += t
                if (t > Long.MAX_VALUE - epochMs) break
                t += epochMs
            }
            out
        } else {
            occupied
        }

        return keys.map { epochStart -> summarizeEpoch(epochStart) }
    }

    /**
     * Summarizes and removes all completed epochs (`epochStartMs + epochMs <= [cutoffMs]`) that contain
     * at least one motion or heart-rate sample, bounding retained in-memory buckets to [maxRetainedBuckets].
     */
    fun drainCompleted(cutoffMs: Long, maxRetainedBuckets: Int = 720): List<SleepEpoch> {
        require(maxRetainedBuckets > 0) { "maxRetainedBuckets must be positive, got $maxRetainedBuckets" }
        if (cutoffMs <= Long.MAX_VALUE - MAX_FUTURE_SKEW_MS) {
            val maxFutureKey = cutoffMs + MAX_FUTURE_SKEW_MS
            motBuckets.keys.removeAll { it > maxFutureKey }
            hrBuckets.keys.removeAll { it > maxFutureKey }
        }
        evictOldestIfNeeded(maxRetainedBuckets)
        val maxCompletedStart = if (cutoffMs >= Long.MIN_VALUE + epochMs) cutoffMs - epochMs else Long.MIN_VALUE
        val completedKeys = (motBuckets.keys + hrBuckets.keys)
            .filter { it <= maxCompletedStart }
            .distinct()
            .sorted()
        if (completedKeys.isEmpty()) return emptyList()
        val drained = ArrayList<SleepEpoch>(completedKeys.size)
        for (key in completedKeys) {
            val epoch = summarizeEpoch(key)
            motBuckets.remove(key)
            hrBuckets.remove(key)
            if (epoch.nMot > 0 || epoch.nHr > 0) {
                drained += epoch
            }
        }
        return drained
    }

    /** Clears all buffered motion and heart-rate epoch buckets and sequence counters. */
    fun clear() {
        motBuckets.clear()
        hrBuckets.clear()
        hrSeq = 0
    }

    private fun summarizeEpoch(epochStart: Long): SleepEpoch {
        val mot = motBuckets[epochStart]
        val hr = hrBuckets[epochStart]

        var nMot = 0
        var enmoMean: Float? = null
        var enmoStd: Float? = null
        var enmoP90: Float? = null
        var enmoMax: Float? = null
        var vmStd: Float? = null
        var madVm: Float? = null
        var axisStdSum: Float? = null
        var anglezMean: Float? = null
        var anglezStd: Float? = null

        if (mot != null && mot.size > 0) {
            val n = mot.size
            nMot = n
            val vm = DoubleArray(n)
            val enmo = DoubleArray(n)
            val anglez = DoubleArray(n)
            val xs = mot.xs.copyOf(n)
            val ys = mot.ys.copyOf(n)
            val zs = mot.zs.copyOf(n)
            for (i in 0 until n) {
                val x = xs[i]
                val y = ys[i]
                val z = zs[i]
                val mag = sqrt(x * x + y * y + z * z)
                vm[i] = mag
                enmo[i] = max(0.0, mag - 1.0)
                val horiz = max(hypot(x, y), 1e-9)
                anglez[i] = Math.toDegrees(atan2(z, horiz))
            }
            val sortedEnmo = enmo.sortedArray()
            val sortedVm = vm.sortedArray()
            val medVm = SleepMlFeatures.percentileLinear(sortedVm, 50.0)
            val absDevVm = DoubleArray(n) { kotlin.math.abs(vm[it] - medVm) }.sortedArray()

            enmoMean = enmo.average().toFloat()
            enmoStd = popStd(enmo).toFloat()
            enmoP90 = SleepMlFeatures.percentileLinear(sortedEnmo, 90.0).toFloat()
            enmoMax = sortedEnmo.last().toFloat()
            vmStd = popStd(vm).toFloat()
            madVm = SleepMlFeatures.percentileLinear(absDevVm, 50.0).toFloat()
            axisStdSum = (popStd(xs) + popStd(ys) + popStd(zs)).toFloat()
            anglezMean = anglez.average().toFloat()
            anglezStd = popStd(anglez).toFloat()
        }

        var nHr = 0
        var hrMean: Float? = null
        var hrStd: Float? = null
        var hrMin: Float? = null
        var hrMax: Float? = null
        var hrRmssdProxy: Float? = null

        if (hr != null && hr.isNotEmpty()) {
            val ordered = hr.sortedWith(compareBy<HrPoint> { it.tsMs }.thenBy { it.seq })
            val n = ordered.size
            val vals = DoubleArray(n) { ordered[it].bpm }
            nHr = n
            hrMean = vals.average().toFloat()
            hrStd = popStd(vals).toFloat()
            hrMin = vals.min().toFloat()
            hrMax = vals.max().toFloat()
            if (n >= 2) {
                var sumSq = 0.0
                for (i in 1 until n) {
                    val d = vals[i] - vals[i - 1]
                    sumSq += d * d
                }
                hrRmssdProxy = sqrt(sumSq / (n - 1)).toFloat()
            }
        }

        return SleepEpoch(
            epochStartMs = epochStart,
            nMot = nMot,
            enmoMean = enmoMean,
            enmoStd = enmoStd,
            enmoP90 = enmoP90,
            enmoMax = enmoMax,
            vmStd = vmStd,
            madVm = madVm,
            axisStdSum = axisStdSum,
            anglezMean = anglezMean,
            anglezStd = anglezStd,
            nHr = nHr,
            hrMean = hrMean,
            hrStd = hrStd,
            hrMin = hrMin,
            hrMax = hrMax,
            hrRmssdProxy = hrRmssdProxy
        )
    }

    private fun popStd(values: DoubleArray): Double {
        if (values.size <= 1) return 0.0
        val mean = values.average()
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        return sqrt(sumSq / values.size)
    }

    private fun evictOldestIfNeeded(limit: Int) {
        val allKeys = (motBuckets.keys + hrBuckets.keys).sorted()
        if (allKeys.size <= limit) return
        val dropCount = allKeys.size - limit
        for (i in 0 until dropCount) {
            val key = allKeys[i]
            motBuckets.remove(key)
            hrBuckets.remove(key)
        }
    }

    companion object {
        const val DEFAULT_EPOCH_SEC = 30
        const val INITIAL_MOT_CAP = 640
        const val MAX_MOT_SAMPLES_PER_BUCKET = 6_000
        const val STANDARD_GRAVITY = 9.80665
        const val MIN_HR_BPM = 25.0
        const val MAX_HR_BPM = 230.0
        const val MAX_FLUSH_EPOCHS = 7 * 24 * 120
        const val MAX_FUTURE_SKEW_MS = 24 * 3_600_000L
    }
}
