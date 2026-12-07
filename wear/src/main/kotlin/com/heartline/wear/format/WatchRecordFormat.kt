// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.format

import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import java.util.Locale

/** Shared value formatting for Wear history rows, launcher entries, and tiles. */
object WatchRecordFormat {
    fun toDisplayTemp(celsius: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) celsius * 9f / 5f + 32f else celsius

    fun toDisplayDelta(deltaCelsius: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) deltaCelsius * 9f / 5f else deltaCelsius

    fun tempUnit(fahrenheit: Boolean): String = if (fahrenheit) "°F" else "°C"

    fun formatTemp(celsius: Float, fahrenheit: Boolean): String =
        String.format(Locale.US, "%.1f %s", toDisplayTemp(celsius, fahrenheit), tempUnit(fahrenheit))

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
