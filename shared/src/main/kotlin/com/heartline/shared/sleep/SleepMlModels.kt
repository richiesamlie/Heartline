// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import com.heartline.shared.ecg.RhythmModel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 4-class sleep stage output aligned with Track 2 TCN+BiGRU ONNX staging (`Wake / Light / Deep / REM`). */
enum class SleepStage {
    WAKE,
    LIGHT,
    DEEP,
    REM
}

/** One 30-second epoch's calibrated 4-class stage prediction and posterior probabilities. */
@Serializable
data class SleepStageEpoch(
    val epochStartMs: Long,
    val stage: SleepStage,
    val wakeProb: Float,
    val lightProb: Float,
    val deepProb: Float,
    val remProb: Float
)

/**
 * Pure-Kotlin inference wrapper around a Track 2 Sleep/Wake GBDT [RhythmModel] JSON export
 * (`overnight_motion_hr_gbdt.json` or `freeliving_motion_gbdt.json`).
 */
class SleepWakeClassifier(private val model: RhythmModel, val includeHr: Boolean) {
    private val bound: RhythmModel = requireNotNull(model.bindFeatures(SleepMlFeatures.sleepWakeFeatureNames(includeHr))) {
        "Sleep/wake model features do not match expected ${if (includeHr) "motion+HR" else "motion-only"} schema"
    }

    private val sleepClassIdx: Int = bound.classes
        .indexOfFirst { it.equals("SLEEP", ignoreCase = true) }
        .takeIf { it >= 0 }
        ?: if (bound.classes.size == 2) 1 else error("Sleep/wake model missing SLEEP class: ${bound.classes}")

    val defaultThreshold: Double =
        bound.thresholds["sleep"] ?: bound.thresholds["SLEEP"] ?: 0.5

    /** Computes per-epoch sleep probabilities `P(SLEEP)` in `[0.0, 1.0]`. */
    fun predictProbabilities(
        epochs: List<SleepEpoch>,
        priorNights: List<List<SleepEpoch>> = emptyList(),
        hrNormMode: SleepHrNormMode = SleepHrNormMode.NIGHT
    ): DoubleArray {
        if (epochs.isEmpty() || epochs.none { it.nMot > 0 } || (includeHr && epochs.none { it.nHr > 0 })) {
            return DoubleArray(0)
        }
        val matrix = SleepMlFeatures.computeSleepWakeFeatures(
            epochs = epochs,
            priorNights = priorNights,
            hrNormMode = hrNormMode,
            includeHr = includeHr
        )
        return DoubleArray(matrix.size) { i ->
            val row = matrix[i]
            val dRow = DoubleArray(row.size) { row[it].toDouble() }
            bound.predict(dRow)[sleepClassIdx]
        }
    }

    /** Computes post-processed binary sleep mask matching `features.py`'s `postprocess_sleep_bouts`. */
    fun predictSleepMask(
        epochs: List<SleepEpoch>,
        priorNights: List<List<SleepEpoch>> = emptyList(),
        hrNormMode: SleepHrNormMode = SleepHrNormMode.NIGHT,
        thresholdOverride: Double? = null,
        smoothWin: Int = 5,
        minBoutEpochs: Int = 40,
        maxWakeGapEpochs: Int = 120
    ): BooleanArray {
        val probs = predictProbabilities(epochs, priorNights, hrNormMode)
        if (probs.isEmpty()) return BooleanArray(epochs.size)
        return SleepMlFeatures.postprocessSleepBouts(
            probs = probs,
            threshold = thresholdOverride ?: defaultThreshold,
            smoothWin = smoothWin,
            minBoutEpochs = minBoutEpochs,
            maxWakeGapEpochs = maxWakeGapEpochs
        )
    }

    /**
     * Converts a 30-second [sleepMask] into merged [SleepBout] intervals obeying [SleepAnalyzer]'s
     * 60-minute wakeup merge gap, `> 5` minute awakening counter, and 20-minute minimum bout rules.
     */
    fun toSleepBouts(
        epochs: List<SleepEpoch>,
        sleepMask: BooleanArray,
        epochMs: Long = SleepEpochAccumulator.DEFAULT_EPOCH_SEC * 1_000L
    ): List<SleepBout> {
        require(epochs.size == sleepMask.size) {
            "epochs (${epochs.size}) and sleepMask (${sleepMask.size}) must match"
        }
        require(epochMs > 0L) { "epochMs must be positive" }
        if (epochs.isEmpty()) return emptyList()

        val rawIntervals = ArrayList<Pair<Long, Long>>()
        var runStart = -1
        for (i in sleepMask.indices) {
            if (sleepMask[i]) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                rawIntervals += epochs[runStart].epochStartMs to (epochs[i - 1].epochStartMs + epochMs)
                runStart = -1
            }
        }
        if (runStart >= 0) {
            rawIntervals += epochs[runStart].epochStartMs to (epochs.last().epochStartMs + epochMs)
        }
        if (rawIntervals.isEmpty()) return emptyList()

        val bouts = ArrayList<SleepBout>()
        var current = mutableListOf(rawIntervals[0])

        fun flush() {
            val segments = ArrayList<SleepSegment>()
            var asleepMs = 0L
            var awakeMs = 0L
            var wakeups = 0
            for (idx in current.indices) {
                val (s, e) = current[idx]
                if (idx > 0) {
                    val prevEnd = current[idx - 1].second
                    if (s > prevEnd) {
                        val gapMs = s - prevEnd
                        segments += SleepSegment(prevEnd, s, SleepSegmentKind.AWAKE)
                        awakeMs += gapMs
                        if (gapMs > SleepAnalyzer.MIN_AWAKENING_MS) wakeups++
                    }
                }
                segments += SleepSegment(s, e, SleepSegmentKind.ASLEEP)
                asleepMs += e - s
            }
            if (asleepMs >= SleepAnalyzer.MIN_BOUT_ASLEEP_MS) {
                bouts += SleepBout(
                    startMs = current.first().first,
                    endMs = current.last().second,
                    asleepMs = asleepMs,
                    awakeMs = awakeMs,
                    wakeupCount = wakeups,
                    segments = segments,
                    precision = SleepPrecision.EXACT
                )
            }
        }

        for (i in 1 until rawIntervals.size) {
            val prev = current.last()
            val next = rawIntervals[i]
            if (next.first - prev.second <= SleepAnalyzer.MAX_WAKE_GAP_MS) {
                if (next.second > prev.second) {
                    if (next.first <= prev.second) {
                        current[current.lastIndex] = prev.first to next.second
                    } else {
                        current += next
                    }
                }
            } else {
                flush()
                current = mutableListOf(next)
            }
        }
        flush()
        return bouts
    }

    companion object {
        fun createOrNull(model: RhythmModel, includeHr: Boolean): SleepWakeClassifier? =
            runCatching { SleepWakeClassifier(model, includeHr) }.getOrNull()

        fun parse(jsonText: String, includeHr: Boolean): SleepWakeClassifier? = runCatching {
            val parsed = runCatching { RhythmModel.parse(jsonText) }.getOrElse { firstErr ->
                val root = Json.parseToJsonElement(jsonText) as? JsonObject ?: throw firstErr
                val infoEl = root["info"]
                if (infoEl != null && infoEl !is JsonPrimitive) {
                    val normalized = JsonObject(root + ("info" to JsonPrimitive(infoEl.toString())))
                    RhythmModel.parse(normalized.toString())
                } else {
                    throw firstErr
                }
            }
            createOrNull(parsed, includeHr)
        }.getOrNull()
    }
}
