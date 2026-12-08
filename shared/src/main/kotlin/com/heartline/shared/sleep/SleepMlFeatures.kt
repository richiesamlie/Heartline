// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** How night-level heart-rate (and staging motion-floor) baselines are computed for normalization. */
enum class SleepHrNormMode {
    /** Uses the current recording's own valid epochs. */
    NIGHT,

    /**
     * For recordings with `>= 60` valid epochs accumulated across [priorNights], normalizes
     * strictly against prior nights (`night_order < current`), falling back to current night 1.
     */
    CAUSAL_PRIOR
}

/** Physiological timing covariates appended to 4-class staging sequences. */
enum class SleepTimeMode {
    BOTH,
    CAUSAL_ONLY,
    NONE
}

/**
 * Pure-Kotlin feature extraction matching Track 2 Python pipelines verbatim:
 * - Sleep/Wake GBDT features (`tools/ml/sleep-ml/features.py`, 56 or 38 features)
 * - 4-Class staging ONNX features (`tools/ml/sleep-ml/staging_model.py`, 95 / 93 / 88 features)
 * - van Hees / Heartline 20-minute bout filtering (`postprocess_sleep_bouts`).
 */
object SleepMlFeatures {
    private val ROLLING_SCALES = listOf(
        "5m" to 11,
        "15m" to 31,
        "30m" to 61,
        "60m" to 121
    )

    val SLEEP_WAKE_MOTION_FEATURES: List<String> = buildList {
        addAll(
            listOf(
                "mot_valid",
                "log_enmo",
                "log_enmo_p90",
                "log_enmo_max",
                "log_enmo_std",
                "vm_std",
                "mad_vm",
                "axis_std_sum",
                "anglez_std",
                "anglez_diff_abs",
                "lids_10m",
                "still_flag",
                "still_run_centered_min",
                "dist_to_active_min"
            )
        )
        for ((tag, _) in ROLLING_SCALES) {
            add("log_enmo_mean_$tag")
            add("log_enmo_max_$tag")
            add("axis_std_mean_$tag")
            add("anglez_diff_mean_$tag")
            add("anglez_flip5_frac_$tag")
            add("anglez_mean_std_$tag")
        }
    }

    val SLEEP_WAKE_HR_FEATURES: List<String> = listOf(
        "hr_valid",
        "hr_valid_frac_15m",
        "hr_rel_med",
        "hr_z_mad",
        "hr_above_p10",
        "hr_std",
        "hr_rmssd_proxy",
        "hr_z_mean_5m",
        "hr_z_mean_15m",
        "hr_z_mean_30m",
        "hr_z_mean_90m",
        "hr_z_minus_30m",
        "hr_z_minus_90m",
        "hr_rel_std_5m",
        "hr_rel_std_15m",
        "hr_slope_15m",
        "hr_min_rel_5m",
        "hr_max_rel_5m"
    )

    val STAGING_MOTION_FEATURES: List<String> = buildList {
        addAll(
            listOf(
                "mot_valid",
                "mot_valid_frac_15m",
                "log_enmo_excess",
                "log_enmo_p90_excess",
                "log_enmo_max_excess",
                "log_enmo_std",
                "log_vm_std",
                "log_mad_vm",
                "log_axis_std",
                "axis_std_z",
                "log_anglez_std",
                "log_anglez_diff",
                "lids_excess_10m",
                "still_flag",
                "still_run_centered_min",
                "dist_to_active_min"
            )
        )
        for ((tag, _) in ROLLING_SCALES) {
            add("log_axis_std_mean_$tag")
            add("log_axis_std_max_$tag")
            add("log_enmo_excess_mean_$tag")
            add("log_enmo_excess_max_$tag")
            add("anglez_diff_mean_$tag")
            add("anglez_flip5_frac_$tag")
            add("anglez_mean_std_$tag")
        }
    }

    val STAGING_HR_FEATURES: List<String> = listOf(
        "hr_valid",
        "hr_valid_frac_15m",
        "hr_rel_med",
        "hr_z_mad",
        "hr_above_p10_mad",
        "hr_pct_rank",
        "hr_std_z",
        "hr_rmssd_z",
        "hr_range_z",
        "hr_rmssd_z_mean_5m",
        "hr_rmssd_z_mean_15m",
        "hr_rmssd_z_mean_30m",
        "hr_rmssd_z_mean_60m",
        "hr_rmssd_z_minus_60m",
        "hr_std_z_mean_5m",
        "hr_std_z_mean_15m",
        "hr_std_z_mean_30m",
        "hr_range_z_mean_5m",
        "hr_range_z_mean_15m",
        "hr_range_z_mean_30m",
        "hr_diff1_abs",
        "hr_diff1_mean_5m",
        "hr_diff1_mean_15m",
        "hr_diff1_mean_30m",
        "hr_z_mean_5m",
        "hr_z_mean_15m",
        "hr_z_mean_30m",
        "hr_z_mean_60m",
        "hr_z_mean_90m",
        "hr_z_minus_15m",
        "hr_z_minus_30m",
        "hr_z_minus_60m",
        "hr_z_minus_90m",
        "hr_z_std_5m",
        "hr_z_std_15m",
        "hr_z_std_30m",
        "hr_z_std_ratio_5m_60m",
        "hr_z_range_5m",
        "hr_z_range_15m",
        "hr_slope_5m",
        "hr_slope_15m",
        "hr_slope_30m",
        "still_x_hr_rmssd_5m",
        "move_x_hr_surge"
    )

    val TIME_CAUSAL_FEATURES: List<String> = listOf(
        "hours_since_start",
        "process_s_fast",
        "process_s_slow",
        "ultradian_sin_90m",
        "ultradian_cos_90m"
    )

    val TIME_END_FEATURES: List<String> = listOf("hours_until_end", "frac_of_night")

    fun sleepWakeFeatureNames(includeHr: Boolean): List<String> =
        if (includeHr) SLEEP_WAKE_MOTION_FEATURES + SLEEP_WAKE_HR_FEATURES else SLEEP_WAKE_MOTION_FEATURES

    fun stagingFeatureNames(timeMode: SleepTimeMode = SleepTimeMode.BOTH): List<String> {
        val base = STAGING_MOTION_FEATURES + STAGING_HR_FEATURES
        return when (timeMode) {
            SleepTimeMode.BOTH -> base + TIME_CAUSAL_FEATURES + TIME_END_FEATURES
            SleepTimeMode.CAUSAL_ONLY -> base + TIME_CAUSAL_FEATURES
            SleepTimeMode.NONE -> base
        }
    }

    /**
     * Computes Track 2 Sleep/Wake GBDT features `[epochs.size][F]` matching `features.py`
     * without cross-recording bleed.
     */
    fun computeSleepWakeFeatures(
        epochs: List<SleepEpoch>,
        priorNights: List<List<SleepEpoch>> = emptyList(),
        hrNormMode: SleepHrNormMode = SleepHrNormMode.NIGHT,
        includeHr: Boolean = true
    ): Array<FloatArray> {
        val n = epochs.size
        val nCols = sleepWakeFeatureNames(includeHr).size
        if (n == 0) return emptyArray()

        val motValid = BooleanArray(n)
        val enmoRaw = DoubleArray(n) { Double.NaN }
        val enmoP90Raw = DoubleArray(n) { Double.NaN }
        val enmoMaxRaw = DoubleArray(n) { Double.NaN }
        val enmoStdRaw = DoubleArray(n) { Double.NaN }
        val vmStdRaw = DoubleArray(n) { Double.NaN }
        val madVmRaw = DoubleArray(n) { Double.NaN }
        val axisStdRaw = DoubleArray(n) { Double.NaN }
        val anglezRaw = DoubleArray(n) { Double.NaN }
        val anglezStdRaw = DoubleArray(n) { Double.NaN }

        for (i in 0 until n) {
            val ep = epochs[i]
            val mv = ep.nMot > 0 && ep.enmoMean.isFiniteValue()
            motValid[i] = mv
            if (mv) {
                enmoRaw[i] = safeNonNegNanMissing(ep.enmoMean)
                enmoP90Raw[i] = safeNonNegNanMissing(ep.enmoP90)
                enmoMaxRaw[i] = safeNonNegNanMissing(ep.enmoMax)
                enmoStdRaw[i] = safeNonNegNanMissing(ep.enmoStd)
                vmStdRaw[i] = safeNonNegNanMissing(ep.vmStd)
                madVmRaw[i] = safeNonNegNanMissing(ep.madVm)
                axisStdRaw[i] = safeNonNegNanMissing(ep.axisStdSum)
                anglezRaw[i] = ep.anglezMean.finiteOr(Double.NaN)
                anglezStdRaw[i] = safeNonNegNanMissing(ep.anglezStd)
            }
        }

        val enmoInterp = fillShortGaps(enmoRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoP90Interp = fillShortGaps(enmoP90Raw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoMaxInterp = fillShortGaps(enmoMaxRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoStdInterp = fillShortGaps(enmoStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val vmStdInterp = fillShortGaps(vmStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val madVmInterp = fillShortGaps(madVmRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val axisStdInterp = fillShortGaps(axisStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val anglezInterp = fillShortGaps(anglezRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val anglezStdInterp = fillShortGaps(anglezStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)

        val motFilled = BooleanArray(n) { enmoInterp[it].isFinite() }
        val enmo = DoubleArray(n) { if (motFilled[it]) enmoInterp[it] else 0.0 }
        val enmoP90 = DoubleArray(n) { if (motFilled[it] && enmoP90Interp[it].isFinite()) enmoP90Interp[it] else 0.0 }
        val enmoMax = DoubleArray(n) { if (motFilled[it] && enmoMaxInterp[it].isFinite()) enmoMaxInterp[it] else 0.0 }
        val enmoStd = DoubleArray(n) { if (motFilled[it] && enmoStdInterp[it].isFinite()) enmoStdInterp[it] else 0.0 }
        val vmStd = DoubleArray(n) { if (motFilled[it] && vmStdInterp[it].isFinite()) vmStdInterp[it] else 0.0 }
        val madVm = DoubleArray(n) { if (motFilled[it] && madVmInterp[it].isFinite()) madVmInterp[it] else 0.0 }
        val axisStd = DoubleArray(n) { if (motFilled[it] && axisStdInterp[it].isFinite()) axisStdInterp[it] else 0.0 }
        val anglez = DoubleArray(n) { if (motFilled[it] && anglezInterp[it].isFinite()) anglezInterp[it] else 0.0 }
        val anglezStd = DoubleArray(n) { if (motFilled[it] && anglezStdInterp[it].isFinite()) anglezStdInterp[it] else 0.0 }

        val logEnmo = DoubleArray(n) { ln(1.0 + enmo[it] * 1000.0) }
        val logEnmoP90 = DoubleArray(n) { ln(1.0 + enmoP90[it] * 1000.0) }
        val logEnmoMax = DoubleArray(n) { ln(1.0 + enmoMax[it] * 1000.0) }
        val logEnmoStd = DoubleArray(n) { ln(1.0 + enmoStd[it] * 1000.0) }

        val anglezDiff = DoubleArray(n)
        var lastValidAz = -1
        for (i in 0 until n) {
            if (motValid[i] && anglezRaw[i].isFinite()) {
                if (lastValidAz >= 0 && (i - lastValidAz) <= (MOTION_MAX_GAP_EPOCHS + 1)) {
                    anglezDiff[i] = abs(anglezRaw[i] - anglezRaw[lastValidAz])
                }
                lastValidAz = i
            }
        }
        val enmoMean21 = rollingMeanNearest(enmo, 21)
        val lids = DoubleArray(n) { 100.0 / (1.0 + 21.0 * enmoMean21[it] * 100.0) }
        val stillBool = BooleanArray(n) { motFilled[it] && enmo[it] < 0.015 && anglezDiff[it] < 5.0 }
        val activeBool = BooleanArray(n) { motFilled[it] && enmo[it] >= 0.05 }
        val stillRun = stillRunMinutes(stillBool)
        val distActive = distToActiveMinutes(activeBool)
        val flip5 = DoubleArray(n) { if (anglezDiff[it] > 5.0) 1.0 else 0.0 }

        val rollMotMeans = ROLLING_SCALES.map { (_, win) ->
            arrayOf(
                rollingMeanNearest(logEnmo, win),
                maxFilterNearest(logEnmo, win),
                rollingMeanNearest(axisStd, win),
                rollingMeanNearest(anglezDiff, win),
                rollingMeanNearest(flip5, win),
                rollingStdNearest(anglez, win)
            )
        }

        val out = Array(n) { FloatArray(nCols) }
        for (i in 0 until n) {
            val r = out[i]
            r[0] = if (motValid[i]) 1f else 0f
            r[1] = cleanFloat(logEnmo[i])
            r[2] = cleanFloat(logEnmoP90[i])
            r[3] = cleanFloat(logEnmoMax[i])
            r[4] = cleanFloat(logEnmoStd[i])
            r[5] = cleanFloat(vmStd[i])
            r[6] = cleanFloat(madVm[i])
            r[7] = cleanFloat(axisStd[i])
            r[8] = cleanFloat(anglezStd[i])
            r[9] = cleanFloat(anglezDiff[i])
            r[10] = cleanFloat(lids[i])
            r[11] = if (stillBool[i]) 1f else 0f
            r[12] = cleanFloat(stillRun[i])
            r[13] = cleanFloat(distActive[i])
            var col = 14
            for (scaleSet in rollMotMeans) {
                for (arr in scaleSet) {
                    r[col++] = cleanFloat(arr[i])
                }
            }
        }

        if (!includeHr) return out

        val hrRaw = DoubleArray(n) { epochs[it].hrMean.finiteOr(Double.NaN) }
        val hrValidRaw = BooleanArray(n) { hrRaw[it].isFinite() }
        val hrInterp = fillShortGaps(hrRaw, maxGap = 4)
        val hrValid = BooleanArray(n) { hrInterp[it].isFinite() }

        val (med, mad, p10) = resolveSleepWakeHrStats(hrRaw, hrValidRaw, priorNights, hrNormMode)

        val hrRel = DoubleArray(n) { if (hrValid[it]) hrInterp[it] - med else 0.0 }
        val hrZ = DoubleArray(n) { if (hrValid[it]) (hrInterp[it] - med) / mad else 0.0 }
        val hrAboveP10 = DoubleArray(n) { if (hrValid[it]) hrInterp[it] - p10 else 0.0 }
        val hrEpStd = DoubleArray(n) {
            if (hrValidRaw[it]) epochs[it].hrStd.finiteOr(0.0) else 0.0
        }
        val hrRmssd = DoubleArray(n) {
            if (hrValidRaw[it]) epochs[it].hrRmssdProxy.finiteOr(0.0) else 0.0
        }

        val hrValidRawNum = DoubleArray(n) { if (hrValidRaw[it]) 1.0 else 0.0 }
        val hrValidFrac15 = rollingMeanNearest(hrValidRawNum, 31)
        val hrZ5 = rollingMeanNearest(hrZ, 11)
        val hrZ15 = rollingMeanNearest(hrZ, 31)
        val hrZ30 = rollingMeanNearest(hrZ, 61)
        val hrZ90 = rollingMeanNearest(hrZ, 181)
        val hrRelStd5 = rollingStdNearest(hrRel, 11)
        val hrRelStd15 = rollingStdNearest(hrRel, 31)
        val hrMinRel5 = minFilterNearest(hrRel, 11)
        val hrMaxRel5 = maxFilterNearest(hrRel, 11)
        val hrSlope15 = DoubleArray(n)
        for (i in 30 until n) {
            hrSlope15[i] = hrZ[i] - hrZ[i - 30]
        }

        val baseCol = SLEEP_WAKE_MOTION_FEATURES.size
        for (i in 0 until n) {
            val r = out[i]
            r[baseCol + 0] = if (hrValid[i]) 1f else 0f
            r[baseCol + 1] = cleanFloat(hrValidFrac15[i])
            r[baseCol + 2] = cleanFloat(hrRel[i])
            r[baseCol + 3] = cleanFloat(hrZ[i])
            r[baseCol + 4] = cleanFloat(hrAboveP10[i])
            r[baseCol + 5] = cleanFloat(hrEpStd[i])
            r[baseCol + 6] = cleanFloat(hrRmssd[i])
            r[baseCol + 7] = cleanFloat(hrZ5[i])
            r[baseCol + 8] = cleanFloat(hrZ15[i])
            r[baseCol + 9] = cleanFloat(hrZ30[i])
            r[baseCol + 10] = cleanFloat(hrZ90[i])
            r[baseCol + 11] = cleanFloat(hrZ[i] - hrZ30[i])
            r[baseCol + 12] = cleanFloat(hrZ[i] - hrZ90[i])
            r[baseCol + 13] = cleanFloat(hrRelStd5[i])
            r[baseCol + 14] = cleanFloat(hrRelStd15[i])
            r[baseCol + 15] = cleanFloat(hrSlope15[i])
            r[baseCol + 16] = cleanFloat(hrMinRel5[i])
            r[baseCol + 17] = cleanFloat(hrMaxRel5[i])
        }
        return out
    }

    /**
     * Computes device-invariant multi-scale HRV + motion staging features `[epochs.size][F]` matching
     * `staging_model.py` verbatim.
     */
    fun computeStagingFeatures(
        epochs: List<SleepEpoch>,
        priorNights: List<List<SleepEpoch>> = emptyList(),
        hrNormMode: SleepHrNormMode = SleepHrNormMode.NIGHT,
        timeMode: SleepTimeMode = SleepTimeMode.BOTH
    ): Array<FloatArray> {
        val n = epochs.size
        val nCols = stagingFeatureNames(timeMode).size
        if (n == 0) return emptyArray()

        val motValid = BooleanArray(n)
        val enmoRaw = DoubleArray(n) { Double.NaN }
        val enmoP90Raw = DoubleArray(n) { Double.NaN }
        val enmoMaxRaw = DoubleArray(n) { Double.NaN }
        val enmoStdRaw = DoubleArray(n) { Double.NaN }
        val vmStdRaw = DoubleArray(n) { Double.NaN }
        val madVmRaw = DoubleArray(n) { Double.NaN }
        val axisStdRaw = DoubleArray(n) { Double.NaN }
        val anglezRaw = DoubleArray(n) { Double.NaN }
        val anglezStdRaw = DoubleArray(n) { Double.NaN }

        for (i in 0 until n) {
            val ep = epochs[i]
            val mv = ep.nMot > 0 && ep.enmoMean.isFiniteValue()
            motValid[i] = mv
            if (mv) {
                enmoRaw[i] = safeNonNegNanMissing(ep.enmoMean)
                enmoP90Raw[i] = safeNonNegNanMissing(ep.enmoP90)
                enmoMaxRaw[i] = safeNonNegNanMissing(ep.enmoMax)
                enmoStdRaw[i] = safeNonNegNanMissing(ep.enmoStd)
                vmStdRaw[i] = safeNonNegNanMissing(ep.vmStd)
                madVmRaw[i] = safeNonNegNanMissing(ep.madVm)
                axisStdRaw[i] = safeNonNegNanMissing(ep.axisStdSum)
                anglezRaw[i] = ep.anglezMean.finiteOr(Double.NaN)
                anglezStdRaw[i] = safeNonNegNanMissing(ep.anglezStd)
            }
        }

        val enmoInterp = fillShortGaps(enmoRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoP90Interp = fillShortGaps(enmoP90Raw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoMaxInterp = fillShortGaps(enmoMaxRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val enmoStdInterp = fillShortGaps(enmoStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val vmStdInterp = fillShortGaps(vmStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val madVmInterp = fillShortGaps(madVmRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val axisStdInterp = fillShortGaps(axisStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val anglezInterp = fillShortGaps(anglezRaw, maxGap = MOTION_MAX_GAP_EPOCHS)
        val anglezStdInterp = fillShortGaps(anglezStdRaw, maxGap = MOTION_MAX_GAP_EPOCHS)

        val motFilled = BooleanArray(n) { enmoInterp[it].isFinite() }
        val enmo = DoubleArray(n) { if (motFilled[it]) enmoInterp[it] else 0.0 }
        val enmoP90 = DoubleArray(n) { if (motFilled[it] && enmoP90Interp[it].isFinite()) enmoP90Interp[it] else 0.0 }
        val enmoMax = DoubleArray(n) { if (motFilled[it] && enmoMaxInterp[it].isFinite()) enmoMaxInterp[it] else 0.0 }
        val enmoStd = DoubleArray(n) { if (motFilled[it] && enmoStdInterp[it].isFinite()) enmoStdInterp[it] else 0.0 }
        val vmStd = DoubleArray(n) { if (motFilled[it] && vmStdInterp[it].isFinite()) vmStdInterp[it] else 0.0 }
        val madVm = DoubleArray(n) { if (motFilled[it] && madVmInterp[it].isFinite()) madVmInterp[it] else 0.0 }
        val axisStd = DoubleArray(n) { if (motFilled[it] && axisStdInterp[it].isFinite()) axisStdInterp[it] else 0.0 }
        val anglez = DoubleArray(n) { if (motFilled[it] && anglezInterp[it].isFinite()) anglezInterp[it] else 0.0 }
        val anglezStd = DoubleArray(n) { if (motFilled[it] && anglezStdInterp[it].isFinite()) anglezStdInterp[it] else 0.0 }
        val logAxis = DoubleArray(n) { if (motFilled[it]) ln(1.0 + axisStd[it] * 1000.0) else 0.0 }

        val (enmoFloor, axMed, axMad) = resolveStagingMotionStats(motValid, enmo, logAxis, priorNights, hrNormMode)

        val enmoExc = DoubleArray(n) { if (motFilled[it]) max(0.0, enmo[it] - enmoFloor) else 0.0 }
        val enmoP90Exc = DoubleArray(n) { if (motFilled[it]) max(0.0, enmoP90[it] - enmoFloor) else 0.0 }
        val enmoMaxExc = DoubleArray(n) { if (motFilled[it]) max(0.0, enmoMax[it] - enmoFloor) else 0.0 }
        val logEnmoExc = DoubleArray(n) { ln(1.0 + enmoExc[it] * 1000.0) }
        val logAxisZ = DoubleArray(n) { if (motFilled[it]) (logAxis[it] - axMed) / axMad else 0.0 }

        val anglezDiff = DoubleArray(n)
        var lastValidAz = -1
        for (i in 0 until n) {
            if (motValid[i] && anglezRaw[i].isFinite()) {
                if (lastValidAz >= 0 && (i - lastValidAz) <= (MOTION_MAX_GAP_EPOCHS + 1)) {
                    anglezDiff[i] = abs(anglezRaw[i] - anglezRaw[lastValidAz])
                }
                lastValidAz = i
            }
        }

        val enmoExcMean21 = rollingMeanNearest(enmoExc, 21)
        val lidsExc = DoubleArray(n) { 100.0 / (1.0 + 21.0 * enmoExcMean21[it] * 100.0) }
        val stillBool = BooleanArray(n) { motFilled[it] && enmoExc[it] < 0.012 && anglezDiff[it] < 5.0 && axisStd[it] < 0.025 }
        val activeBool = BooleanArray(n) { motFilled[it] && (enmoExc[it] >= 0.035 || axisStd[it] >= 0.050) }
        val stillRun = stillRunMinutes(stillBool)
        val distActive = distToActiveMinutes(activeBool)
        val motValidFrac15 = rollingMeanNearest(DoubleArray(n) { if (motValid[it]) 1.0 else 0.0 }, 31)
        val flip5 = DoubleArray(n) { if (anglezDiff[it] > 5.0) 1.0 else 0.0 }

        val rollStagingMot = ROLLING_SCALES.map { (_, win) ->
            arrayOf(
                rollingMeanNearest(logAxis, win),
                maxFilterNearest(logAxis, win),
                rollingMeanNearest(logEnmoExc, win),
                maxFilterNearest(logEnmoExc, win),
                rollingMeanNearest(anglezDiff, win),
                rollingMeanNearest(flip5, win),
                rollingStdNearest(anglez, win)
            )
        }

        // HR + HRV multi-scale pipeline
        val hrRaw = DoubleArray(n) { epochs[it].hrMean.finiteOr(Double.NaN) }
        val hrValidRaw = BooleanArray(n) { hrRaw[it].isFinite() }
        val hrInterp = fillShortGaps(hrRaw, maxGap = 4)
        val hrValid = BooleanArray(n) { hrInterp[it].isFinite() }

        val hrStdRaw = DoubleArray(n) { if (hrValidRaw[it]) safeNonNegNanMissing(epochs[it].hrStd) else Double.NaN }
        val hrRmRaw = DoubleArray(n) { if (hrValidRaw[it]) safeNonNegNanMissing(epochs[it].hrRmssdProxy) else Double.NaN }
        val hrRgRaw = DoubleArray(n) {
            val hi = epochs[it].hrMax
            val lo = epochs[it].hrMin
            if (hrValidRaw[it] && hi.isFiniteValue() && lo.isFiniteValue()) {
                max(0.0, hi!!.toDouble() - lo!!.toDouble())
            } else {
                Double.NaN
            }
        }
        val hrStdInterp = fillShortGaps(hrStdRaw, maxGap = 4)
        val hrRmInterp = fillShortGaps(hrRmRaw, maxGap = 4)
        val hrRgInterp = fillShortGaps(hrRgRaw, maxGap = 4)

        val logStd = DoubleArray(n) { if (hrStdInterp[it].isFinite()) ln(1.0 + max(0.0, hrStdInterp[it])) else Double.NaN }
        val logRm = DoubleArray(n) { if (hrRmInterp[it].isFinite()) ln(1.0 + max(0.0, hrRmInterp[it])) else Double.NaN }
        val logRg = DoubleArray(n) { if (hrRgInterp[it].isFinite()) ln(1.0 + max(0.0, hrRgInterp[it])) else Double.NaN }

        val st = resolveStagingHrStats(hrRaw, hrValidRaw, logStd, logRm, logRg, priorNights, hrNormMode)

        val hrRel = DoubleArray(n) { if (hrValid[it]) hrInterp[it] - st.med else 0.0 }
        val hrZ = DoubleArray(n) { if (hrValid[it]) (hrInterp[it] - st.med) / st.mad else 0.0 }
        val hrAboveP10Mad = DoubleArray(n) { if (hrValid[it]) (hrInterp[it] - st.p10) / st.mad else 0.0 }
        val hrPctRank = DoubleArray(n) {
            if (hrValid[it]) {
                upperBoundSearch(st.sortedHr, hrInterp[it]).toDouble() / max(st.sortedHr.size.toDouble(), 1.0)
            } else {
                0.5
            }
        }

        val hrStdZ = DoubleArray(n) { if (logStd[it].isFinite()) (logStd[it] - st.stdMed) / st.stdMad else 0.0 }
        val hrRmZ = DoubleArray(n) { if (logRm[it].isFinite()) (logRm[it] - st.rmMed) / st.rmMad else 0.0 }
        val hrRgZ = DoubleArray(n) { if (logRg[it].isFinite()) (logRg[it] - st.rgMed) / st.rgMad else 0.0 }

        val hrDiff1 = DoubleArray(n)
        for (i in 1 until n) {
            if (hrValid[i] && hrValid[i - 1]) {
                hrDiff1[i] = abs(hrZ[i] - hrZ[i - 1])
            }
        }

        val hrZ15 = rollingMeanNearest(hrZ, 31)
        val hrZ30 = rollingMeanNearest(hrZ, 61)
        val hrZ60 = rollingMeanNearest(hrZ, 121)
        val hrZ90 = rollingMeanNearest(hrZ, 181)
        val hrRmZ5 = rollingMeanNearest(hrRmZ, 11)
        val hrRmZ60 = rollingMeanNearest(hrRmZ, 121)
        val hrZStd5 = rollingStdNearest(hrZ, 11)
        val hrZStd60 = rollingStdNearest(hrZ, 121)

        val hrSlope5 = causalSlope(hrZ, hrValid, 10)
        val hrSlope15 = causalSlope(hrZ, hrValid, 30)
        val hrSlope30 = causalSlope(hrZ, hrValid, 60)

        val hrValidFrac15 = rollingMeanNearest(DoubleArray(n) { if (hrValidRaw[it]) 1.0 else 0.0 }, 31)
        val hrRmZ15 = rollingMeanNearest(hrRmZ, 31)
        val hrRmZ30 = rollingMeanNearest(hrRmZ, 61)
        val hrStdZ5 = rollingMeanNearest(hrStdZ, 11)
        val hrStdZ15 = rollingMeanNearest(hrStdZ, 31)
        val hrStdZ30 = rollingMeanNearest(hrStdZ, 61)
        val hrRgZ5 = rollingMeanNearest(hrRgZ, 11)
        val hrRgZ15 = rollingMeanNearest(hrRgZ, 31)
        val hrRgZ30 = rollingMeanNearest(hrRgZ, 61)
        val hrDiff5 = rollingMeanNearest(hrDiff1, 11)
        val hrDiff15 = rollingMeanNearest(hrDiff1, 31)
        val hrDiff30 = rollingMeanNearest(hrDiff1, 61)
        val hrZ5 = rollingMeanNearest(hrZ, 11)
        val hrZStd15 = rollingStdNearest(hrZ, 31)
        val hrZStd30 = rollingStdNearest(hrZ, 61)
        val hrZRange5 = rangeFilterNearest(hrZ, 11)
        val hrZRange15 = rangeFilterNearest(hrZ, 31)

        val out = Array(n) { FloatArray(nCols) }
        for (i in 0 until n) {
            val r = out[i]
            r[0] = if (motValid[i]) 1f else 0f
            r[1] = cleanFloat(motValidFrac15[i])
            r[2] = cleanFloat(logEnmoExc[i])
            r[3] = cleanFloat(ln(1.0 + enmoP90Exc[i] * 1000.0))
            r[4] = cleanFloat(ln(1.0 + enmoMaxExc[i] * 1000.0))
            r[5] = cleanFloat(ln(1.0 + enmoStd[i] * 1000.0))
            r[6] = cleanFloat(ln(1.0 + vmStd[i] * 1000.0))
            r[7] = cleanFloat(ln(1.0 + madVm[i] * 1000.0))
            r[8] = cleanFloat(logAxis[i])
            r[9] = cleanFloat(logAxisZ[i])
            r[10] = cleanFloat(ln(1.0 + anglezStd[i] * 10.0))
            r[11] = cleanFloat(ln(1.0 + anglezDiff[i]))
            r[12] = cleanFloat(lidsExc[i])
            r[13] = if (stillBool[i]) 1f else 0f
            r[14] = cleanFloat(stillRun[i])
            r[15] = cleanFloat(distActive[i])

            var col = 16
            for (scaleSet in rollStagingMot) {
                for (arr in scaleSet) {
                    r[col++] = cleanFloat(arr[i])
                }
            }

            r[col++] = if (hrValid[i]) 1f else 0f
            r[col++] = cleanFloat(hrValidFrac15[i])
            r[col++] = cleanFloat(hrRel[i])
            r[col++] = cleanFloat(hrZ[i])
            r[col++] = cleanFloat(hrAboveP10Mad[i])
            r[col++] = cleanFloat(hrPctRank[i])
            r[col++] = cleanFloat(hrStdZ[i])
            r[col++] = cleanFloat(hrRmZ[i])
            r[col++] = cleanFloat(hrRgZ[i])
            r[col++] = cleanFloat(hrRmZ5[i])
            r[col++] = cleanFloat(hrRmZ15[i])
            r[col++] = cleanFloat(hrRmZ30[i])
            r[col++] = cleanFloat(hrRmZ60[i])
            r[col++] = cleanFloat(hrRmZ5[i] - hrRmZ60[i])
            r[col++] = cleanFloat(hrStdZ5[i])
            r[col++] = cleanFloat(hrStdZ15[i])
            r[col++] = cleanFloat(hrStdZ30[i])
            r[col++] = cleanFloat(hrRgZ5[i])
            r[col++] = cleanFloat(hrRgZ15[i])
            r[col++] = cleanFloat(hrRgZ30[i])
            r[col++] = cleanFloat(hrDiff1[i])
            r[col++] = cleanFloat(hrDiff5[i])
            r[col++] = cleanFloat(hrDiff15[i])
            r[col++] = cleanFloat(hrDiff30[i])
            r[col++] = cleanFloat(hrZ5[i])
            r[col++] = cleanFloat(hrZ15[i])
            r[col++] = cleanFloat(hrZ30[i])
            r[col++] = cleanFloat(hrZ60[i])
            r[col++] = cleanFloat(hrZ90[i])
            r[col++] = cleanFloat(hrZ[i] - hrZ15[i])
            r[col++] = cleanFloat(hrZ[i] - hrZ30[i])
            r[col++] = cleanFloat(hrZ[i] - hrZ60[i])
            r[col++] = cleanFloat(hrZ[i] - hrZ90[i])
            r[col++] = cleanFloat(hrZStd5[i])
            r[col++] = cleanFloat(hrZStd15[i])
            r[col++] = cleanFloat(hrZStd30[i])
            r[col++] = cleanFloat(hrZStd5[i] / (hrZStd60[i] + 0.25))
            r[col++] = cleanFloat(hrZRange5[i])
            r[col++] = cleanFloat(hrZRange15[i])
            r[col++] = cleanFloat(hrSlope5[i])
            r[col++] = cleanFloat(hrSlope15[i])
            r[col++] = cleanFloat(hrSlope30[i])
            r[col++] = cleanFloat((if (stillBool[i]) 1.0 else 0.0) * hrRmZ5[i])
            r[col++] = cleanFloat(logAxis[i] * max(0.0, hrZ[i] - hrZ30[i]))

            if (timeMode != SleepTimeMode.NONE) {
                val tH = i * (30.0 / 3600.0)
                r[col++] = cleanFloat(tH)
                r[col++] = cleanFloat(exp(-tH / 2.0))
                r[col++] = cleanFloat(exp(-tH / 4.5))
                r[col++] = cleanFloat(sin((2.0 * PI / 1.5) * tH))
                r[col++] = cleanFloat(cos((2.0 * PI / 1.5) * tH))
                if (timeMode == SleepTimeMode.BOTH) {
                    val remH = max(n - 1, 0) - i
                    r[col++] = cleanFloat(remH * (30.0 / 3600.0))
                    r[col++] = cleanFloat(i.toDouble() / max((n - 1).toDouble(), 1.0))
                }
            }
        }
        return out
    }

    /**
     * Applies median probability smoothing + van Hees / Heartline bout filtering on a single recording
     * (matching `features.py`'s `postprocess_sleep_bouts`):
     * - `smoothWin = 5` epochs (2.5 min)
     * - drops isolated consolidated sleep bouts (after bridging `<= maxWakeGapEpochs`) with fewer than
     *   `minBoutEpochs` asleep epochs, while preserving raw interior wake gaps.
     */
    fun postprocessSleepBouts(
        probs: DoubleArray,
        threshold: Double = 0.5,
        smoothWin: Int = 5,
        minBoutEpochs: Int = 40,
        maxWakeGapEpochs: Int = 120
    ): BooleanArray {
        val n = probs.size
        if (n == 0) return BooleanArray(0)
        val sm = if (smoothWin > 1) medianFilterNearest(probs, smoothWin) else probs
        val out = BooleanArray(n) { sm[it] >= threshold }

        val sleepIdx = ArrayList<Int>()
        for (i in 0 until n) if (out[i]) sleepIdx += i
        if (sleepIdx.isEmpty()) return out

        val bouts = ArrayList<IntRange>()
        var curStart = sleepIdx[0]
        for (k in 0 until sleepIdx.size - 1) {
            val a = sleepIdx[k]
            val b = sleepIdx[k + 1]
            if (b - a - 1 > maxWakeGapEpochs) {
                bouts += curStart..(a + 1)
                curStart = b
            }
        }
        bouts += curStart..(sleepIdx.last() + 1)

        for (range in bouts) {
            var asleepCount = 0
            for (i in range.first until range.last) if (out[i]) asleepCount++
            if (asleepCount < minBoutEpochs) {
                for (i in range.first until range.last) out[i] = false
            }
        }
        return out
    }

    private fun resolveSleepWakeHrStats(
        hrRaw: DoubleArray,
        hrValidRaw: BooleanArray,
        priorNights: List<List<SleepEpoch>>,
        hrNormMode: SleepHrNormMode
    ): Triple<Double, Double, Double> {
        if (hrNormMode == SleepHrNormMode.CAUSAL_PRIOR && priorNights.isNotEmpty()) {
            val priorVals = collectPriorHrValues(priorNights)
            if (priorVals.size >= CAUSAL_MIN_PRIOR_EPOCHS) {
                val (med, mad) = robustMedMad(priorVals, minMad = 2.5, defaultMed = 65.0, defaultMad = 5.0)
                val p10 = percentileLinear(priorVals.sortedArray(), 10.0)
                return Triple(med, mad, p10)
            }
        }
        val cur = validValues(hrRaw, hrValidRaw)
        if (cur.isEmpty()) return Triple(65.0, 5.0, 58.0)
        val (med, mad) = robustMedMad(cur, minMad = 2.5, defaultMed = 65.0, defaultMad = 5.0)
        val p10 = percentileLinear(cur.sortedArray(), 10.0)
        return Triple(med, mad, p10)
    }

    private fun resolveStagingMotionStats(
        motValid: BooleanArray,
        enmo: DoubleArray,
        logAxis: DoubleArray,
        priorNights: List<List<SleepEpoch>>,
        hrNormMode: SleepHrNormMode
    ): Triple<Double, Double, Double> {
        if (hrNormMode == SleepHrNormMode.CAUSAL_PRIOR && priorNights.isNotEmpty()) {
            val priorEnmos = ArrayList<Double>()
            val priorAxes = ArrayList<Double>()
            for (night in priorNights) {
                for (ep in night) {
                    if (ep.nMot > 0 && ep.enmoMean.isFiniteValue()) {
                        val ax = ln(1.0 + safeNonNeg(ep.axisStdSum) * 1000.0)
                        if (ax.isFinite()) {
                            priorEnmos += safeNonNeg(ep.enmoMean)
                            priorAxes += ax
                        }
                    }
                }
            }
            if (priorEnmos.size >= CAUSAL_MIN_PRIOR_EPOCHS) {
                val floorVal = percentileLinear(priorEnmos.toDoubleArray().sortedArray(), 10.0)
                val (axMed, axMad) = robustMedMad(priorAxes.toDoubleArray(), minMad = 0.15, defaultMed = 2.0, defaultMad = 0.5)
                return Triple(floorVal, axMed, axMad)
            }
        }
        val curEnmos = validValues(enmo, motValid)
        if (curEnmos.isEmpty()) return Triple(0.0, 2.0, 0.5)
        val curAxes = validValues(logAxis, motValid)
        val floorVal = percentileLinear(curEnmos.sortedArray(), 10.0)
        val (axMed, axMad) = robustMedMad(curAxes, minMad = 0.15, defaultMed = 2.0, defaultMad = 0.5)
        return Triple(floorVal, axMed, axMad)
    }

    private data class StagingHrStats(
        val med: Double,
        val mad: Double,
        val p10: Double,
        val sortedHr: DoubleArray,
        val stdMed: Double,
        val stdMad: Double,
        val rmMed: Double,
        val rmMad: Double,
        val rgMed: Double,
        val rgMad: Double
    )

    private fun resolveStagingHrStats(
        hrRaw: DoubleArray,
        hrValidRaw: BooleanArray,
        logStd: DoubleArray,
        logRm: DoubleArray,
        logRg: DoubleArray,
        priorNights: List<List<SleepEpoch>>,
        hrNormMode: SleepHrNormMode
    ): StagingHrStats {
        if (hrNormMode == SleepHrNormMode.CAUSAL_PRIOR && priorNights.isNotEmpty()) {
            val pHr = ArrayList<Double>()
            val pStd = ArrayList<Double>()
            val pRm = ArrayList<Double>()
            val pRg = ArrayList<Double>()
            for (night in priorNights) {
                for (ep in night) {
                    val hrVal = ep.hrMean
                    if (hrVal != null && hrVal.isFinite()) {
                        pHr += hrVal.toDouble()
                        ep.hrStd?.takeIf { it.isFinite() }?.let { pStd += ln(1.0 + max(0.0, it.toDouble())) }
                        ep.hrRmssdProxy?.takeIf { it.isFinite() }?.let { pRm += ln(1.0 + max(0.0, it.toDouble())) }
                        val hi = ep.hrMax
                        val lo = ep.hrMin
                        if (hi != null && hi.isFinite() && lo != null && lo.isFinite()) {
                            pRg += ln(1.0 + max(0.0, hi.toDouble() - lo.toDouble()))
                        }
                    }
                }
            }
            if (pHr.size >= CAUSAL_MIN_PRIOR_EPOCHS) {
                val pHrArr = pHr.toDoubleArray()
                val sortedHr = pHrArr.sortedArray()
                val (med, mad) = robustMedMad(pHrArr, minMad = 2.5, defaultMed = 65.0, defaultMad = 5.0)
                val p10 = percentileLinear(sortedHr, 10.0)
                val (stdMed, stdMad) = robustMedMad(pStd.toDoubleArray(), minMad = 0.15, defaultMed = 0.6, defaultMad = 0.3)
                val (rmMed, rmMad) = robustMedMad(pRm.toDoubleArray(), minMad = 0.15, defaultMed = 0.65, defaultMad = 0.3)
                val (rgMed, rgMad) = robustMedMad(pRg.toDoubleArray(), minMad = 0.15, defaultMed = 1.1, defaultMad = 0.4)
                return StagingHrStats(med, mad, p10, sortedHr, stdMed, stdMad, rmMed, rmMad, rgMed, rgMad)
            }
        }

        val curHr = validValues(hrRaw, hrValidRaw)
        if (curHr.isEmpty()) {
            return StagingHrStats(
                med = 65.0,
                mad = 5.0,
                p10 = 58.0,
                sortedHr = doubleArrayOf(65.0),
                stdMed = 0.6,
                stdMad = 0.3,
                rmMed = 0.65,
                rmMad = 0.3,
                rgMed = 1.1,
                rgMad = 0.4
            )
        }
        val sortedHr = curHr.sortedArray()
        val (med, mad) = robustMedMad(curHr, minMad = 2.5, defaultMed = 65.0, defaultMad = 5.0)
        val p10 = percentileLinear(sortedHr, 10.0)
        val (stdMed, stdMad) = robustMedMad(validValues(logStd, hrValidRaw), minMad = 0.15, defaultMed = 0.6, defaultMad = 0.3)
        val (rmMed, rmMad) = robustMedMad(validValues(logRm, hrValidRaw), minMad = 0.15, defaultMed = 0.65, defaultMad = 0.3)
        val (rgMed, rgMad) = robustMedMad(validValues(logRg, hrValidRaw), minMad = 0.15, defaultMed = 1.1, defaultMad = 0.4)
        return StagingHrStats(med, mad, p10, sortedHr, stdMed, stdMad, rmMed, rmMad, rgMed, rgMad)
    }

    private fun collectPriorHrValues(priorNights: List<List<SleepEpoch>>): DoubleArray {
        val vals = ArrayList<Double>()
        for (night in priorNights) {
            for (ep in night) {
                val hrVal = ep.hrMean
                if (hrVal != null && hrVal.isFinite()) vals += hrVal.toDouble()
            }
        }
        return vals.toDoubleArray()
    }

    private fun validValues(values: DoubleArray, mask: BooleanArray): DoubleArray {
        val out = ArrayList<Double>()
        for (i in values.indices) {
            if (mask[i] && values[i].isFinite()) out += values[i]
        }
        return out.toDoubleArray()
    }

    private fun Float?.isFiniteValue(): Boolean = this != null && isFinite()

    private fun Float?.finiteOr(fallback: Double): Double = if (this != null && isFinite()) toDouble() else fallback

    private fun safeNonNeg(v: Float?): Double = if (v != null && v.isFinite() && v > 0f) v.toDouble() else 0.0

    private fun safeNonNegNanMissing(v: Float?): Double = if (v != null && v.isFinite()) max(0.0, v.toDouble()) else Double.NaN

    private fun cleanFloat(v: Double): Float = if (v.isFinite()) v.toFloat() else 0f

    private fun causalSlope(arr: DoubleArray, valid: BooleanArray, lagEpochs: Int): DoubleArray {
        val out = DoubleArray(arr.size)
        for (i in lagEpochs until arr.size) {
            if (valid[i] && valid[i - lagEpochs]) out[i] = arr[i] - arr[i - lagEpochs]
        }
        return out
    }

    internal fun percentileLinear(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val pos = (p / 100.0) * (sorted.size - 1)
        val lo = floor(pos).toInt().coerceIn(0, sorted.lastIndex)
        val hi = ceil(pos).toInt().coerceIn(0, sorted.lastIndex)
        val frac = pos - lo
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    internal fun robustMedMad(values: DoubleArray, minMad: Double, defaultMed: Double, defaultMad: Double): Pair<Double, Double> {
        val finite = values.filter { it.isFinite() }.toDoubleArray()
        if (finite.isEmpty()) return defaultMed to defaultMad
        val sorted = finite.sortedArray()
        val med = percentileLinear(sorted, 50.0)
        val absDev = DoubleArray(sorted.size) { abs(sorted[it] - med) }.sortedArray()
        val mad = max(minMad, 1.4826 * percentileLinear(absDev, 50.0))
        return med to mad
    }

    internal fun fillShortGaps(arr: DoubleArray, maxGap: Int = 4): DoubleArray {
        val out = arr.copyOf()
        val validIdx = ArrayList<Int>()
        for (i in out.indices) if (out[i].isFinite()) validIdx += i
        if (validIdx.size < 2) return out
        for (k in 0 until validIdx.size - 1) {
            val a = validIdx[k]
            val b = validIdx[k + 1]
            val gap = b - a - 1
            if (gap in 1..maxGap) {
                val startVal = out[a]
                val delta = (out[b] - startVal) / (gap + 1)
                for (j in 1..gap) {
                    out[a + j] = startVal + delta * j
                }
            }
        }
        return out
    }

    internal fun rollingMeanNearest(arr: DoubleArray, win: Int): DoubleArray {
        val n = arr.size
        if (n == 0) return DoubleArray(0)
        val left = win / 2
        val right = win - 1 - left
        val prefix = DoubleArray(n + left + right + 1)
        for (k in 0 until (n + left + right)) {
            val idx = (k - left).coerceIn(0, n - 1)
            prefix[k + 1] = prefix[k] + arr[idx]
        }
        return DoubleArray(n) { i -> (prefix[i + win] - prefix[i]) / win }
    }

    internal fun rollingStdNearest(arr: DoubleArray, win: Int): DoubleArray {
        val n = arr.size
        if (n == 0) return DoubleArray(0)
        val m1 = rollingMeanNearest(arr, win)
        val sq = DoubleArray(n) { arr[it] * arr[it] }
        val m2 = rollingMeanNearest(sq, win)
        return DoubleArray(n) { i -> sqrt(max(0.0, m2[i] - m1[i] * m1[i])) }
    }

    internal fun maxFilterNearest(arr: DoubleArray, win: Int): DoubleArray {
        val n = arr.size
        if (n == 0) return DoubleArray(0)
        val left = win / 2
        val right = win - 1 - left
        return DoubleArray(n) { i ->
            val lo = max(0, i - left)
            val hi = min(n - 1, i + right)
            var best = arr[lo]
            for (k in lo + 1..hi) if (arr[k] > best) best = arr[k]
            best
        }
    }

    internal fun minFilterNearest(arr: DoubleArray, win: Int): DoubleArray {
        val n = arr.size
        if (n == 0) return DoubleArray(0)
        val left = win / 2
        val right = win - 1 - left
        return DoubleArray(n) { i ->
            val lo = max(0, i - left)
            val hi = min(n - 1, i + right)
            var best = arr[lo]
            for (k in lo + 1..hi) if (arr[k] < best) best = arr[k]
            best
        }
    }

    private fun rangeFilterNearest(arr: DoubleArray, win: Int): DoubleArray {
        val hi = maxFilterNearest(arr, win)
        val lo = minFilterNearest(arr, win)
        return DoubleArray(arr.size) { hi[it] - lo[it] }
    }

    internal fun medianFilterNearest(arr: DoubleArray, win: Int): DoubleArray {
        val n = arr.size
        if (n == 0) return DoubleArray(0)
        val left = win / 2
        val right = win - 1 - left
        val buf = DoubleArray(win)
        return DoubleArray(n) { i ->
            for (offset in 0 until win) {
                val idx = (i - left + offset).coerceIn(0, n - 1)
                buf[offset] = arr[idx]
            }
            buf.sort()
            percentileLinear(buf, 50.0)
        }
    }

    internal fun stillRunMinutes(stillBool: BooleanArray, capMin: Double = 180.0): DoubleArray {
        val n = stillBool.size
        if (n == 0) return DoubleArray(0)
        val bridged = stillBool.copyOf()
        for (i in 1 until n - 1) {
            if (stillBool[i - 1] && stillBool[i + 1]) bridged[i] = true
        }
        val out = DoubleArray(n)
        var i = 0
        while (i < n) {
            if (!bridged[i]) {
                i++
                continue
            }
            var j = i
            while (j < n && bridged[j]) j++
            val dur = min(capMin, (j - i) * 0.5)
            for (k in i until j) out[k] = dur
            i = j
        }
        return out
    }

    internal fun distToActiveMinutes(activeBool: BooleanArray, capMin: Double = 120.0): DoubleArray {
        val n = activeBool.size
        val inf = capMin * 2.0 + 10.0
        val distEp = DoubleArray(n) { inf }
        var last = -1_000_000_000
        for (i in 0 until n) {
            if (activeBool[i]) last = i
            distEp[i] = min(distEp[i], (i - last).toDouble())
        }
        var nxt = 1_000_000_000
        for (i in n - 1 downTo 0) {
            if (activeBool[i]) nxt = i
            distEp[i] = min(distEp[i], (nxt - i).toDouble())
        }
        return DoubleArray(n) { min(capMin, distEp[it] * 0.5) }
    }

    internal fun upperBoundSearch(sorted: DoubleArray, value: Double): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] <= value) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private const val MOTION_MAX_GAP_EPOCHS = 12
    private const val CAUSAL_MIN_PRIOR_EPOCHS = 60
}
