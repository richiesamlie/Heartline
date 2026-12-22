// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.share

import android.content.res.Resources
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.report.EcgDetailRows
import com.heartline.phone.report.analysis
import com.heartline.phone.report.detailMetrics
import com.heartline.phone.report.interpretation
import com.heartline.phone.summary.EcgSummary
import com.heartline.phone.summary.PosturalReportSummary
import com.heartline.phone.summary.PosturalSummaries
import com.heartline.shared.bp.BpAccuracy
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.hr.RangeBucket
import com.heartline.shared.pots.PosturalStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Shareable representation of a blood-pressure reading for [ResultSummary.bp]. */
data class BpShareReading(
    val date: String,
    val time: String,
    val systolic: Int,
    val diastolic: Int,
    val pulse: Int?,
    val uncertainty: Int?,
    val beyondCalibration: Boolean,
    val confirmed: Boolean,
    val refined: Boolean,
    val watchSystolic: Int?,
    val watchDiastolic: Int?,
    val channels: String?,
    val bodyState: String?,
    val category: BpCategory,
    val wideRange: Boolean,
    val safety: BpSafety,
    val atMs: Long = 0L,
)

/** Shareable representation of blood-pressure history for [ResultSummary.bp]. */
data class BpShareSummary(
    val readings: List<BpShareReading>,
    val average7: Pair<Int, Int>?,
    val average30: Pair<Int, Int>?,
    val accuracy: BpAccuracy?,
)

/** Shareable representation of heart-rate history for [ResultSummary.heartRate]. */
data class HeartRateShareSummary(
    val latestBpm: Int?,
    val latestTime: String?,
    val restingBpm: Int?,
    val minBpm: Int?,
    val maxBpm: Int?,
    val week: List<RangeBucket>,
    val weekDates: List<String>,
    val hrvTodayMs: Int?,
    val today: java.time.LocalDate = java.time.LocalDate.now(),
    val day: List<RangeBucket> = emptyList(),
    val dayByActivity: Map<com.heartline.shared.hr.HrContext, List<RangeBucket>> = emptyMap(),
    val month: List<RangeBucket> = emptyList(),
)

/** Shareable representation of one night for [ResultSummary.sleep]. */
data class SleepShareNight(
    val date: String,
    val bedtime: String,
    val wakeTime: String,
    val duration: String,
    val awakeMinutes: Int,
    val wakeups: Int,
    val napMinutes: Int = 0,
    val avgHrBpm: Int? = null,
    val medianRmssdMs: Int? = null,
    val spo2Median: Int? = null,
    val skinTempDelta: String? = null,
)

/** Shareable representation of sleep history for [ResultSummary.sleep]. */
data class SleepShareSummary(
    val goal: String,
    val usualDuration: String?,
    val usualSchedule: String?,
    val regularitySri: Int? = null,
    val nights: List<SleepShareNight>,
)

internal fun reportTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(ms).atZone(zone)
    return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).format(time) + " " + time.offset.id
}

/**
 * Plain-text summaries sent to an AI assistant: the user's prompt first, then the measured values
 * in a compact, unambiguous form, and a reminder that this is wellness data, not a diagnosis.
 */
object ResultSummary {
    fun ecg(res: Resources, record: EcgSummary, person: String?, prompt: String): String = buildString {
        appendLine(prompt)
        appendLine()
        appendLine(res.getString(R.string.ai_ecg_header))
        person?.let { appendLine(res.getString(R.string.ai_person, it)) }
        appendLine("${res.getString(R.string.ai_result)}: ${res.getString(record.result.label)}")
        appendLine("${res.getString(R.string.ai_recorded)}: ${record.reportTime}")
        record.summaryBpm?.let { appendLine("${res.getString(R.string.ecg_avg_hr)}: $it bpm") }
        record.waveNote?.let { appendLine(res.getString(it)) }
        record.detailMetrics?.let { m -> EcgDetailRows.rows(res, m.copy(secondOpinion = null)).forEach { (k, v) -> appendLine("$k: $v") } }
        if (record.symptoms.isNotEmpty()) appendLine("${res.getString(R.string.ecg_symptoms)}: ${record.symptoms.joinToString { res.getString(it.label) }}")
        appendLine("${res.getString(R.string.ai_about_result)}: ${record.interpretation.analysis(res, record.metrics).joinToString(". ")}")
        appendLine()
        append(res.getString(R.string.ai_disclaimer))
    }

    fun bp(res: Resources, state: BpShareSummary, person: String?, prompt: String): String = buildString {
        appendLine(prompt)
        appendLine()
        appendLine(res.getString(R.string.ai_bp_header))
        person?.let { appendLine(res.getString(R.string.ai_person, it)) }
        val readings = state.readings.take(14)
        appendLine(res.getString(R.string.review_bp_scope, readings.size, ZoneId.systemDefault().id))
        readings.forEach { r ->
            val recorded = if (r.atMs > 0) reportTime(r.atMs) else "${r.date} ${r.time}"
            appendLine("$recorded: ${r.systolic}/${r.diastolic} mmHg${r.uncertainty?.let { " (±$it)" }.orEmpty()}${r.pulse?.let { res.getString(R.string.report_bp_pulse_suffix, it) }.orEmpty()}")
            if (r.watchSystolic != null && r.watchDiastolic != null) {
                appendLine(res.getString(R.string.review_bp_refined, r.watchSystolic, r.watchDiastolic))
            }
            if (r.confirmed) appendLine(res.getString(R.string.bp_confirmed))
            if (r.beyondCalibration) appendLine(res.getString(R.string.bp_beyond_calibration))
            if (r.wideRange) appendLine(res.getString(R.string.bp_wide_range))
            when (r.safety) {
                BpSafety.VERY_HIGH -> appendLine(res.getString(R.string.bp_safety_high))
                BpSafety.LOW -> appendLine(res.getString(R.string.bp_safety_low))
                BpSafety.NONE -> Unit
            }
        }
        state.average7?.let { appendLine("${res.getString(R.string.bp_avg7)}: ${it.first}/${it.second} mmHg") }
        state.average30?.let { appendLine("${res.getString(R.string.bp_avg30)}: ${it.first}/${it.second} mmHg") }
        state.accuracy?.let { a ->
            appendLine(res.getString(R.string.ai_bp_accuracy, a.count, a.meanDiffSys, a.sdSys, a.meanDiffDia, a.sdDia))
        }
        appendLine(res.getString(R.string.ai_bp_method))
        appendLine()
        append(res.getString(R.string.ai_disclaimer))
    }

    fun heartRate(
        res: Resources,
        state: HeartRateShareSummary,
        person: String?,
        prompt: String,
        periodDays: Int = 7,
        activity: com.heartline.shared.hr.HrContext? = null,
    ): String = buildString {
        val today = state.today
        val from = today.minusDays(periodDays - 1L)
        val buckets = when (periodDays) {
            1 -> if (activity == null) state.day else state.dayByActivity[activity].orEmpty()
            7 -> state.week
            30 -> state.month
            else -> error("Unsupported range")
        }
        appendLine(prompt)
        appendLine()
        appendLine(res.getString(R.string.review_hr_period, "$from – $today", ZoneId.systemDefault().id))
        person?.let { appendLine(res.getString(R.string.ai_person, it)) }
        if (periodDays == 1 && activity != null) {
            appendLine(
                res.getString(
                    when (activity) {
                        com.heartline.shared.hr.HrContext.REST -> R.string.hr_context_rest
                        com.heartline.shared.hr.HrContext.ACTIVE -> R.string.hr_context_active
                        com.heartline.shared.hr.HrContext.EXERCISE -> R.string.hr_context_exercise
                        com.heartline.shared.hr.HrContext.SLEEP -> R.string.hr_context_sleep
                    },
                ),
            )
        }
        if (buckets.isEmpty()) appendLine(res.getString(R.string.review_hr_empty))
        buckets.forEach { b ->
            val label = if (periodDays == 1) {
                val start = java.time.LocalTime.MIDNIGHT.plusMinutes(30L * b.index)
                "$start–${start.plusMinutes(30)}"
            } else {
                from.plusDays(b.index.toLong()).toString()
            }
            appendLine("$label · ${b.min}–${b.max} bpm")
        }
        if (periodDays == 1 && activity == null) {
            state.restingBpm?.let { appendLine("${res.getString(R.string.hr_resting)}: $it bpm") }
            state.hrvTodayMs?.let { appendLine(res.getString(R.string.ai_hrv_rmssd, it)) }
        }
        appendLine()
        append(res.getString(R.string.ai_disclaimer))
    }

    /** The report of rises after getting up, for AI apps: the summary and each rise, no conclusions. */
    fun postural(res: Resources, state: PosturalReportSummary, person: String?, prompt: String): String = buildString {
        appendLine(prompt)
        appendLine()
        appendLine(res.getString(R.string.postural_report_title_pdf))
        person?.let { appendLine(res.getString(R.string.ai_person, it)) }
        appendLine(res.getString(state.statusText))
        if (state.available) {
            appendLine(res.getString(R.string.postural_report_guidance))
            appendLine(res.getString(R.string.review_rise_period))
            appendLine("${res.getString(R.string.postural_before_label)}: ${state.previousDays}")
            appendLine("${res.getString(R.string.postural_rises_label)}: ${state.riseCount}")
            appendLine("${res.getString(R.string.postural_days_label)}: ${res.getString(R.string.postural_days_value, state.days, PosturalSummaries.PATTERN_DAYS)}")
            state.medianRiseBpm?.let { appendLine("${res.getString(R.string.postural_report_rise)}: +$it bpm (${state.medianRestBpm} → ${state.medianPeakBpm} bpm)") }
            appendLine(res.getString(R.string.review_rise_list))
            state.chartStart?.let { appendLine("$it – ${it.plusDays(PosturalSummaries.CHART_DAYS - 1L)} · ${ZoneId.systemDefault().id}") }
            state.rises.forEach { r ->
                val felt = r.symptoms.joinToString { res.getString(it.label) }
                appendLine("${reportTime(r.startMs)}: ${r.restBpm} → ${r.peakBpm} bpm (+${r.riseBpm})" + if (felt.isNotEmpty()) " · $felt" else "")
            }
        }
        appendLine()
        append(res.getString(R.string.ai_disclaimer))
    }

    /** Recent sleep nights and overnight vitals, for AI apps: factual wellness summary only. */
    fun sleep(res: Resources, state: SleepShareSummary, person: String?, prompt: String): String = buildString {
        appendLine(prompt)
        appendLine()
        appendLine(res.getString(R.string.ai_sleep_header))
        person?.let { appendLine(res.getString(R.string.ai_person, it)) }
        appendLine(res.getString(R.string.ai_sleep_goal, state.goal))
        state.usualDuration?.let { d ->
            val sched = state.usualSchedule?.let { " ($it)" }.orEmpty()
            appendLine(res.getString(R.string.ai_sleep_usual, "$d$sched"))
        }
        state.regularitySri?.let { sri ->
            appendLine(res.getString(R.string.ai_sleep_regularity, sri))
        }
        state.nights.take(7).forEach { n ->
            val awakeSummary = if (n.wakeups > 0) {
                res.getString(R.string.timeline_sleep_awake_count, n.awakeMinutes, n.wakeups)
            } else {
                res.getString(R.string.timeline_sleep_awake, n.awakeMinutes)
            }
            val details = listOfNotNull(
                awakeSummary,
                n.napMinutes.takeIf { it > 0 }?.let { res.getString(R.string.timeline_sleep_nap, it) },
                n.avgHrBpm?.let { res.getString(R.string.timeline_sleep_hr, it) },
                n.medianRmssdMs?.let { res.getString(R.string.timeline_sleep_hrv, it.toString()) },
                n.spo2Median?.let { res.getString(R.string.timeline_sleep_spo2, it) },
                n.skinTempDelta?.let { res.getString(R.string.timeline_sleep_temp, it) },
            ).joinToString(", ")
            appendLine("${n.date}: ${n.duration} (${n.bedtime}–${n.wakeTime}) · $details")
        }
        appendLine()
        append(res.getString(R.string.ai_disclaimer))
    }
}
