// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.format

import com.heartline.shared.bp.BpEstimator
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.Temperature

/** Shared value formatting for Wear history rows, launcher entries, and tiles. */
object WatchRecordFormat {
    fun toDisplayTemp(celsius: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) celsius * 9f / 5f + 32f else celsius

    fun toDisplayDelta(deltaCelsius: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) deltaCelsius * 9f / 5f else deltaCelsius

    fun tempUnit(fahrenheit: Boolean): String = if (fahrenheit) "°F" else "°C"

    fun formatTemp(celsius: Float, fahrenheit: Boolean): String =
        Temperature.format(celsius.toDouble(), fahrenheit)

    fun wideEstimate(summary: RecordSummary.BloodPressure): Boolean =
        summary.rangeOnly || (summary.uncertainty ?: 0) > BpEstimator.RANGE_ONLY_SD

    fun needsReview(summary: RecordSummary): Boolean = when (summary) {
        is RecordSummary.BloodPressure -> wideEstimate(summary) || summary.beyondCalibration || summary.safety != BpSafety.NONE
        is RecordSummary.Spo2 -> summary.lowConfidence
        else -> false
    }

    fun lastValue(meta: RecordMeta, fahrenheit: Boolean = false): String? = when (val s = meta.summary) {
        is RecordSummary.Ecg -> s.averageBpm?.let { "$it bpm" }
        is RecordSummary.BloodPressure -> "${s.systolic}/${s.diastolic}"
        is RecordSummary.Spo2 -> "${s.percent}%"
        is RecordSummary.SkinTemperature -> formatTemp(s.skinCelsius, fahrenheit)
        is RecordSummary.BodyComposition -> "%.1f%%".format(s.bodyFatPercent)
        is RecordSummary.Stress -> "${s.score}/100"
        is RecordSummary.HeartRate -> "${s.bpm} bpm"
    }
}
