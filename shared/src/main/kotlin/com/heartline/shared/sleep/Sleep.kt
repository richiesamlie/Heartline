// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.serialization.Serializable

/** Whether a segment inside a sleep bout was asleep or a brief nighttime wakeup. */
@Serializable
enum class SleepSegmentKind { ASLEEP, AWAKE }

/** A contiguous asleep or awake segment inside a [SleepBout]. */
@Serializable
data class SleepSegment(val startMs: Long, val endMs: Long, val kind: SleepSegmentKind) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/** Whether bout boundaries came from exact watch activity transitions or sparse HR minutes. */
enum class SleepPrecision { EXACT, APPROXIMATE }

/**
 * One continuous sleep episode (either main overnight sleep or a daytime nap), with any merged wakeups.
 *
 * [wakeupCount] counts merged [SleepSegmentKind.AWAKE] segments strictly longer than [SleepAnalyzer.MIN_AWAKENING_MS]
 * (> 5 min, matching Ohayon et al. 2017 awakening criteria), while [awakeMs] and [segments] preserve all
 * merged awake intervals.
 *
 * [efficiencyPercent] is Sleep Maintenance Efficiency (`TST / SPT`, asleep duration divided by Sleep Period
 * Time from detected sleep onset to final wake), excluding sleep-onset latency before falling asleep (unlike
 * clinical Sleep Efficiency `TST / TIB`).
 */
data class SleepBout(
    val startMs: Long,
    val endMs: Long,
    val asleepMs: Long,
    val awakeMs: Long,
    val wakeupCount: Int,
    val segments: List<SleepSegment>,
    val precision: SleepPrecision,
    val ongoing: Boolean = false
) {
    val totalSpanMs: Long get() = (endMs - startMs).coerceAtLeast(0L)

    /** Sleep Maintenance Efficiency (`TST / SPT`, 0–100%), excluding sleep-onset latency before falling asleep. */
    val efficiencyPercent: Int
        get() = if (totalSpanMs <= 0L) 0 else ((asleepMs * 100.0) / totalSpanMs).roundToInt().coerceIn(0, 100)
}

/** Overnight physiology measured during a [SleepDay]'s main sleep bout. */
data class SleepNightVitals(
    val avgHrBpm: Int? = null,
    val minHrBpm: Int? = null,
    val hrDipPercent: Int? = null,
    val medianRmssdMs: Double? = null,
    val spo2Median: Int? = null,
    val spo2Min: Int? = null,
    val spo2Below90Count: Int = 0,
    val skinTempDeltaC: Float? = null,
    val avgStressScore: Int? = null
) {
    val hasAny: Boolean
        get() = avgHrBpm != null || medianRmssdMs != null || spo2Median != null || skinTempDeltaC != null || avgStressScore != null
}

/** All sleep assigned to one local day (18:00–18:00 night ending on [day]). */
data class SleepDay(val day: Long, val main: SleepBout?, val naps: List<SleepBout> = emptyList(), val vitals: SleepNightVitals? = null) {
    val totalAsleepMs: Long get() = (main?.asleepMs ?: 0L) + naps.sumOf { it.asleepMs }
}

/**
 * Compact phone-staged summary of one night's main sleep, synced phone -> watch so the watch
 * sleep card and launcher match the phone's ML-staged duration, awake time, wakeups, and bar.
 */
@Serializable
data class StagedSleepSummary(
    val day: Long,
    val startMs: Long,
    val endMs: Long,
    val asleepMinutes: Int,
    val awakeMinutes: Int,
    val wakeupCount: Int,
    val deepMinutes: Int = 0,
    val lightMinutes: Int = 0,
    val remMinutes: Int = 0,
    val segments: List<SleepSegment> = emptyList()
) {
    companion object {
        private const val EPOCH_MS = 30_000L
        private const val MIN_AWAKENING_EPOCHS = 4

        fun fromStages(day: Long, startMs: Long, endMs: Long, epochs: List<SleepStageEpoch>): StagedSleepSummary? {
            if (epochs.isEmpty()) return null
            val sorted = epochs.sortedBy { it.epochStartMs }
            val wakeCount = sorted.count { it.stage == SleepStage.WAKE }
            val lightCount = sorted.count { it.stage == SleepStage.LIGHT }
            val deepCount = sorted.count { it.stage == SleepStage.DEEP }
            val remCount = sorted.count { it.stage == SleepStage.REM }
            val asleepCount = sorted.size - wakeCount
            if (asleepCount == 0) return null

            val segments = ArrayList<SleepSegment>()
            var i = 0
            while (i < sorted.size) {
                val kind = if (sorted[i].stage == SleepStage.WAKE) SleepSegmentKind.AWAKE else SleepSegmentKind.ASLEEP
                var j = i + 1
                while (j < sorted.size) {
                    val nextKind = if (sorted[j].stage == SleepStage.WAKE) SleepSegmentKind.AWAKE else SleepSegmentKind.ASLEEP
                    if (nextKind != kind) break
                    j++
                }
                segments += SleepSegment(
                    startMs = sorted[i].epochStartMs,
                    endMs = sorted[j - 1].epochStartMs + EPOCH_MS,
                    kind = kind
                )
                i = j
            }

            val firstSleep = sorted.indexOfFirst { it.stage != SleepStage.WAKE }
            val lastSleep = sorted.indexOfLast { it.stage != SleepStage.WAKE }
            var wakeups = 0
            if (firstSleep >= 0 && lastSleep > firstSleep) {
                var k = firstSleep + 1
                while (k <= lastSleep) {
                    if (sorted[k].stage == SleepStage.WAKE) {
                        var end = k + 1
                        while (end <= lastSleep && sorted[end].stage == SleepStage.WAKE) end++
                        if (end <= lastSleep && end - k >= MIN_AWAKENING_EPOCHS) wakeups++
                        k = end
                    } else {
                        k++
                    }
                }
            }

            return StagedSleepSummary(
                day = day,
                startMs = startMs,
                endMs = endMs,
                asleepMinutes = (asleepCount * 0.5).roundToInt(),
                awakeMinutes = (wakeCount * 0.5).roundToInt(),
                wakeupCount = wakeups,
                deepMinutes = (deepCount * 0.5).roundToInt(),
                lightMinutes = (lightCount * 0.5).roundToInt(),
                remMinutes = (remCount * 0.5).roundToInt(),
                segments = segments
            )
        }
    }
}

/** Personal rolling sleep norms over recent nights, using circular clock statistics and Sleep Regularity Index. */
data class SleepBaseline(
    val nightsCount: Int,
    val medianAsleepMs: Long,
    val medianBedtimeMinute: Int,
    val medianWakeMinute: Int,
    val bedtimeSpreadMinutes: Int,
    val wakeSpreadMinutes: Int,
    val sri: Int? = null
)

/** Non-diagnostic wellness insight derived from the last 7 nights vs baseline or goal. */
enum class SleepInsightKind { SHORTER_WEEK, IRREGULAR_SCHEDULE, CONSISTENT_WEEK }

data class SleepInsight(
    val kind: SleepInsightKind,
    val deltaMinutes: Int,
    val spreadMinutes: Int,
    val sri: Int? = null,
    val comparedToGoal: Boolean = false
)

/**
 * Pure sleep segmentation, day attribution (18:00–18:00), overnight vitals alignment,
 * circular bedtime/wake baseline math, and Sleep Regularity Index (SRI).
 */
object SleepAnalyzer {
    const val MINUTE_MS = 60_000L
    const val HOUR_MS = 3_600_000L
    const val MINUTES_PER_DAY = 24 * 60

    /** Wakeups up to 60 minutes are merged into one bout as awake segments. */
    const val MAX_WAKE_GAP_MS = 60 * MINUTE_MS

    /** Merged AWAKE segments strictly longer than 5 min count toward [SleepBout.wakeupCount] (Ohayon et al. 2017). */
    const val MIN_AWAKENING_MS = 5 * MINUTE_MS

    /** Ignore brief asleep blips under 20 minutes. */
    const val MIN_BOUT_ASLEEP_MS = 20 * MINUTE_MS

    /** Passive HR polls every 5–10 minutes; gaps up to 20 min stay contiguous in fallback mode. */
    const val HR_MINUTE_CONTIGUOUS_GAP_MS = 20 * MINUTE_MS

    /** Safety cap on an unclosed ASLEEP transition (e.g., watch taken off or powered off). */
    const val MAX_OPEN_SLEEP_MS = 16 * HOUR_MS

    /** Window after sleep onset where Health Services backdating can leave earlier REST minutes. */
    private const val BACKDATE_REST_GRACE_MS = 45 * MINUTE_MS

    /** Nights belong to the calendar day they end, with 18:00 as the day boundary. */
    const val NIGHT_CUTOFF_HOUR = 18

    const val MIN_BASELINE_NIGHTS = 5
    const val MIN_TEMP_BASELINE_NIGHTS = 3
    const val BASELINE_WINDOW_DAYS = 28
    const val MIN_SRI_DAY_PAIRS = 5
    const val SRI_LOW_THRESHOLD = 72
    const val SRI_STEADY_THRESHOLD = 75
    const val RECOMMENDED_MIN_SLEEP_MINUTES = 7 * 60
    const val DEFAULT_GOAL_MINUTES = 8 * 60
    const val MIN_GOAL_MINUTES = 5 * 60
    const val MAX_GOAL_MINUTES = 12 * 60

    fun clampGoalMinutes(minutes: Int): Int = minutes.coerceIn(MIN_GOAL_MINUTES, MAX_GOAL_MINUTES)

    /** Epoch day of the sleep day that [endMs] belongs to (18:00–18:00 cutoff). */
    fun dayOf(endMs: Long, zone: ZoneId): Long {
        val t = Instant.ofEpochMilli(endMs).atZone(zone)
        val date = if (t.hour < NIGHT_CUTOFF_HOUR) t.toLocalDate() else t.toLocalDate().plusDays(1)
        return date.toEpochDay()
    }

    /**
     * Minutes since 18:00 of the night's start, so overnight schedules (22:00 → 07:00) form a
     * single monotonic axis without wrapping at midnight.
     */
    fun sleepMinutesRelativeToEvening(epochMs: Long, zone: ZoneId): Int {
        val t = Instant.ofEpochMilli(epochMs).atZone(zone)
        val minOfDay = t.hour * 60 + t.minute
        return if (minOfDay >= NIGHT_CUTOFF_HOUR * 60) {
            minOfDay - NIGHT_CUTOFF_HOUR * 60
        } else {
            minOfDay + (24 - NIGHT_CUTOFF_HOUR) * 60
        }
    }

    /**
     * Resolves the displayed wake timestamp for [main]: when [activities] still ends with an
     * unclosed [WatchActivity.ASLEEP] inside [main] and ML early-wake staging already ended
     * earlier within [main], returns [stagedEndMs] so phone and watch wake times match instead
     * of drifting with `nowMs`.
     */
    fun effectiveEndMs(main: SleepBout, activities: List<ActivityChange>, stagedEndMs: Long?): Long {
        if (stagedEndMs == null || stagedEndMs !in (main.startMs + 1L) until main.endMs) return main.endMs
        val latest = activities.withIndex()
            .maxWithOrNull(compareBy<IndexedValue<ActivityChange>> { it.value.atMs }.thenBy { it.index })
            ?.value
        val isOpen = latest?.activity == WatchActivity.ASLEEP && latest.atMs in main.startMs..main.endMs
        return if (isOpen) stagedEndMs else main.endMs
    }

    /**
     * Extracts merged [SleepBout]s from exact [ActivityChange] transitions, falling back to
     * [HrMinute] (`HrContext.SLEEP`) only for historical pre-transition nights strictly prior to
     * the earliest [ActivityChange] so denying or revoking `ACTIVITY_RECOGNITION` never manufactures
     * clock-schedule (`23:00–07:00`) sleep bouts.
     */
    fun extractBouts(changes: List<ActivityChange>, hrMinutes: List<HrMinute> = emptyList(), nowMs: Long): List<SleepBout> {
        val sortedMinutes = hrMinutes.sortedBy { it.minuteStartMs }
        val exactBouts = extractExactBouts(changes, sortedMinutes, nowMs)
        val fallbackBouts = extractApproximateBouts(changes, sortedMinutes)
        return (exactBouts + fallbackBouts).sortedBy { it.startMs }
    }

    private data class RawInterval(val startMs: Long, val endMs: Long, val ongoing: Boolean = false)

    private fun extractExactBouts(changes: List<ActivityChange>, sortedMinutes: List<HrMinute>, nowMs: Long): List<SleepBout> {
        if (changes.isEmpty()) return emptyList()
        // Deduplicate same timestamp (last entry wins), then collapse consecutive identical states.
        val deduped = changes.withIndex()
            .sortedWith(compareBy<IndexedValue<ActivityChange>> { it.value.atMs }.thenBy { it.index })
            .map { it.value }
            .groupBy { it.atMs }
            .values
            .map { it.last() }
            .sortedBy { it.atMs }

        val collapsed = mutableListOf<ActivityChange>()
        for (c in deduped) {
            if (collapsed.lastOrNull()?.activity != c.activity) collapsed += c
        }

        val rawIntervals = mutableListOf<RawInterval>()
        var sleepStart: Long? = null
        for (c in collapsed) {
            if (c.activity == WatchActivity.ASLEEP) {
                if (sleepStart == null) sleepStart = c.atMs
            } else if (sleepStart != null) {
                if (c.atMs > sleepStart) {
                    if (c.atMs - MAX_OPEN_SLEEP_MS <= sleepStart) {
                        rawIntervals += RawInterval(sleepStart, c.atMs)
                    } else {
                        val endByMinute = findOpenWakeMinute(sortedMinutes, sleepStart, nowMs, upperBoundMs = c.atMs)
                        if (endByMinute != null && endByMinute - MAX_OPEN_SLEEP_MS <= sleepStart) {
                            rawIntervals += RawInterval(sleepStart, endByMinute)
                        }
                    }
                }
                sleepStart = null
            }
        }
        if (sleepStart != null) {
            val endByMinute = findOpenWakeMinute(sortedMinutes, sleepStart, nowMs)
            val candidateEnd = endByMinute ?: nowMs
            if (candidateEnd > sleepStart && candidateEnd - sleepStart <= MAX_OPEN_SLEEP_MS) {
                rawIntervals += RawInterval(sleepStart, candidateEnd, ongoing = endByMinute == null)
            }
        }
        return mergeIntervals(rawIntervals, SleepPrecision.EXACT)
    }

    private fun findOpenWakeMinute(
        sortedMinutes: List<HrMinute>,
        sleepStart: Long,
        nowMs: Long,
        upperBoundMs: Long = Long.MAX_VALUE
    ): Long? {
        val maxMs = minOf(upperBoundMs, sleepStart + MAX_OPEN_SLEEP_MS)
        val lastSleepMin = sortedMinutes.lastOrNull {
            it.minuteStartMs > sleepStart && it.minuteStartMs <= maxMs && it.activity == HrContext.SLEEP
        }?.minuteStartMs
        // Health Services backdates ASLEEP by ~15-30 min, so HrMinutes recorded right after
        // sleepStart carry HrContext.REST until ASLEEP is delivered. Only treat a non-SLEEP
        // minute as wake once it falls after the last observed SLEEP minute (or after
        // MIN_BOUT_ASLEEP_MS once outside the initial backdate delivery window).
        if (lastSleepMin == null && upperBoundMs == Long.MAX_VALUE && nowMs - sleepStart <= BACKDATE_REST_GRACE_MS) {
            return null
        }
        val minWakeMs = maxOf(lastSleepMin ?: sleepStart, sleepStart + MIN_BOUT_ASLEEP_MS)
        return sortedMinutes.firstOrNull {
            it.minuteStartMs > minWakeMs && it.minuteStartMs <= upperBoundMs && it.activity != HrContext.SLEEP
        }?.minuteStartMs
    }

    private fun extractApproximateBouts(changes: List<ActivityChange>, sortedMinutes: List<HrMinute>): List<SleepBout> {
        if (changes.isEmpty()) return emptyList()
        val sleepMinutes = sortedMinutes.filter { it.activity == HrContext.SLEEP }
        if (sleepMinutes.isEmpty()) return emptyList()
        val coverageMin = changes.minOf { it.atMs } - HOUR_MS
        val uncovered = sleepMinutes.filter { it.minuteStartMs < coverageMin }
        if (uncovered.isEmpty()) return emptyList()

        // Group sparse HR sleep minutes (polls every 5–10 min) into raw asleep intervals.
        val rawIntervals = mutableListOf<RawInterval>()
        var start = uncovered.first().minuteStartMs
        var end = start + MINUTE_MS
        for (i in 1 until uncovered.size) {
            val m = uncovered[i]
            val gap = m.minuteStartMs - end
            if (gap <= HR_MINUTE_CONTIGUOUS_GAP_MS) {
                end = maxOf(end, m.minuteStartMs + MINUTE_MS)
            } else {
                rawIntervals += RawInterval(start, end)
                start = m.minuteStartMs
                end = m.minuteStartMs + MINUTE_MS
            }
        }
        rawIntervals += RawInterval(start, end)
        return mergeIntervals(rawIntervals, SleepPrecision.APPROXIMATE)
    }

    private fun mergeIntervals(intervals: List<RawInterval>, precision: SleepPrecision): List<SleepBout> {
        if (intervals.isEmpty()) return emptyList()
        val sorted = intervals.filter { it.endMs > it.startMs }.sortedBy { it.startMs }
        if (sorted.isEmpty()) return emptyList()

        val bouts = mutableListOf<SleepBout>()
        var current = mutableListOf(sorted.first())

        fun flush() {
            val segments = mutableListOf<SleepSegment>()
            var asleepMs = 0L
            var awakeMs = 0L
            var wakeups = 0
            for (idx in current.indices) {
                val (s, e, _) = current[idx]
                if (idx > 0) {
                    val prevEnd = current[idx - 1].endMs
                    if (s > prevEnd) {
                        val gapMs = s - prevEnd
                        segments += SleepSegment(prevEnd, s, SleepSegmentKind.AWAKE)
                        awakeMs += gapMs
                        if (gapMs > MIN_AWAKENING_MS) wakeups++
                    }
                }
                segments += SleepSegment(s, e, SleepSegmentKind.ASLEEP)
                asleepMs += e - s
            }
            if (asleepMs >= MIN_BOUT_ASLEEP_MS) {
                bouts += SleepBout(
                    startMs = current.first().startMs,
                    endMs = current.last().endMs,
                    asleepMs = asleepMs,
                    awakeMs = awakeMs,
                    wakeupCount = wakeups,
                    segments = segments,
                    precision = precision,
                    ongoing = current.any { it.ongoing }
                )
            }
        }

        for (i in 1 until sorted.size) {
            val prev = current.last()
            val next = sorted[i]
            if (next.startMs - prev.endMs <= MAX_WAKE_GAP_MS) {
                if (next.endMs > prev.endMs) {
                    if (next.startMs <= prev.endMs) {
                        current[current.lastIndex] = RawInterval(prev.startMs, next.endMs, prev.ongoing || next.ongoing)
                    } else {
                        current += next
                    }
                } else if (next.ongoing && !prev.ongoing) {
                    current[current.lastIndex] = prev.copy(ongoing = true)
                }
            } else {
                flush()
                current = mutableListOf(next)
            }
        }
        flush()
        return bouts
    }

    /** Groups bouts by sleep day (18:00–18:00), selecting the longest bout as [SleepDay.main]. */
    fun groupByDay(bouts: List<SleepBout>, zone: ZoneId): List<SleepDay> {
        if (bouts.isEmpty()) return emptyList()
        return bouts.groupBy { dayOf(it.endMs, zone) }
            .entries
            .sortedBy { it.key }
            .map { (day, dayBouts) ->
                val main = dayBouts.maxWithOrNull(compareBy<SleepBout> { it.asleepMs }.thenByDescending { it.startMs })
                val naps = dayBouts.filter { it !== main }.sortedBy { it.startMs }
                SleepDay(day = day, main = main, naps = naps)
            }
    }

    /** Attaches overnight HR, HR dip %, HRV, SpO2, skin temp delta, and stress to each [SleepDay]. */
    fun attachVitals(
        days: List<SleepDay>,
        hrMinutes: List<HrMinute>,
        spo2: List<Spo2Sample>,
        temps: List<TempSample>,
        stress: List<StressSample>,
        zone: ZoneId,
        hrvUnreadable: Boolean = false,
        skinTempBaselineC: Float? = null
    ): List<SleepDay> {
        if (days.isEmpty()) return emptyList()
        // Per-night counted temp medians (requires >= 4 counted readings) for personal baseline fallback.
        val nightTempMedians = days.mapNotNull { day ->
            val main = day.main ?: return@mapNotNull null
            val values = temps.filter { it.counted && it.tsMs in main.startMs..main.endMs }
                .map { it.skinC.toDouble() }
            if (values.size >= 4) day.day to median(values) else null
        }.toMap()

        return days.map { day ->
            val main = day.main ?: return@map day
            val win = main.startMs..main.endMs

            val nightHr = hrMinutes.filter { it.minuteStartMs in win }
            val avgHrExact = nightHr.takeIf { it.isNotEmpty() }?.map { it.avgBpm.toDouble() }?.average()
            val avgHr = avgHrExact?.roundToInt()
            val minHr = nightHr.minOfOrNull { it.minBpm }

            val restWindow = (main.endMs - 18 * HOUR_MS)..(main.endMs + 18 * HOUR_MS)
            val restBpms = hrMinutes.filter {
                it.minuteStartMs in restWindow && it.minuteStartMs !in win && it.activity == HrContext.REST
            }.map { it.avgBpm.toDouble() }
            val awakeRestMedian = restBpms.takeIf { it.size >= 5 }?.let { median(it) }
            val hrDip = if (avgHrExact != null && awakeRestMedian != null && awakeRestMedian > 0.0) {
                (((awakeRestMedian - avgHrExact) * 100.0) / awakeRestMedian).roundToInt()
            } else {
                null
            }

            val rmssdValues = if (hrvUnreadable) {
                emptyList()
            } else {
                val fromMinutes = nightHr.mapNotNull { it.rmssdMs }
                val fromStress = stress.filter { it.tsMs in win }.map { it.rmssdMs }
                (fromMinutes + fromStress).filter { it.isFinite() && it > 0.0 }
            }
            val medianRmssd = rmssdValues.takeIf { it.isNotEmpty() }?.let { median(it) }

            val nightSpo2 = spo2.filter { it.tsMs in win }.sortedBy { it.tsMs }
            val spo2Values = nightSpo2.filter { !it.confirmation }.ifEmpty { nightSpo2 }.map { it.percent }
            val spo2Median = spo2Values.takeIf { it.isNotEmpty() }?.let { median(it.map { v -> v.toDouble() }).roundToInt() }
            val spo2Min = nightSpo2.minOfOrNull { it.percent }
            val spo2Below90 = nightSpo2.count { it.percent < 90 && !it.confirmation }

            val tempBaselineForDay = skinTempBaselineC?.toDouble() ?: run {
                val prior = nightTempMedians.entries
                    .filter { (d, _) -> d in (day.day - BASELINE_WINDOW_DAYS) until day.day }
                    .map { it.value }
                prior.takeIf { it.size >= MIN_TEMP_BASELINE_NIGHTS }?.let { median(it) }
            }
            val tempDelta = nightTempMedians[day.day]?.let { nightMed ->
                tempBaselineForDay?.let { base -> (nightMed - base).toFloat() }
            }

            val stressScores = stress.filter { it.tsMs in win }.mapNotNull { it.score }
            val avgStress = stressScores.takeIf { it.isNotEmpty() }?.average()?.roundToInt()

            val vitals = SleepNightVitals(
                avgHrBpm = avgHr,
                minHrBpm = minHr,
                hrDipPercent = hrDip,
                medianRmssdMs = medianRmssd,
                spo2Median = spo2Median,
                spo2Min = spo2Min,
                spo2Below90Count = spo2Below90,
                skinTempDeltaC = tempDelta,
                avgStressScore = avgStress
            )
            day.copy(vitals = vitals.takeIf { it.hasAny })
        }
    }

    /** Personal baseline across the trailing [windowDays] ending at [asOfDay], requiring >= 5 nights. */
    fun baseline(days: List<SleepDay>, asOfDay: Long, zone: ZoneId, windowDays: Int = BASELINE_WINDOW_DAYS): SleepBaseline? {
        val from = asOfDay - windowDays + 1
        val mains = days.filter { it.day in from..asOfDay }.mapNotNull { it.main }
        if (mains.size < MIN_BASELINE_NIGHTS) return null

        val durations = mains.map { it.asleepMs.toDouble() }
        val medianDuration = median(durations).toLong()

        val bedStats = circularStats(mains.map { minuteOfDay(it.startMs, zone) })
        val wakeStats = circularStats(mains.map { minuteOfDay(it.endMs, zone) })

        return SleepBaseline(
            nightsCount = mains.size,
            medianAsleepMs = medianDuration,
            medianBedtimeMinute = bedStats.medianMinute,
            medianWakeMinute = wakeStats.medianMinute,
            bedtimeSpreadMinutes = bedStats.spreadMinutes,
            wakeSpreadMinutes = wakeStats.spreadMinutes,
            sri = sri(days, asOfDay, zone, windowDays)
        )
    }

    /**
     * Sleep Regularity Index (SRI, 0–100; Phillips et al. 2017, Windred et al. 2024):
     * percentage probability of matching asleep/awake state across minute-by-minute 24 h pairs,
     * scaled as `200 * matchRate - 100` (requiring >= [MIN_SRI_DAY_PAIRS] consecutive day pairs).
     */
    fun sri(days: List<SleepDay>, asOfDay: Long, zone: ZoneId, windowDays: Int = BASELINE_WINDOW_DAYS): Int? {
        val from = asOfDay - windowDays + 1
        val observedDays = days.filter { it.day in from..asOfDay && it.main != null }.map { it.day }.toSet()
        val pairs = observedDays.filter { (it + 1) in observedDays }.sorted()
        if (pairs.size < MIN_SRI_DAY_PAIRS) return null

        val asleepSegments = days.filter { it.day in (from - 1)..(asOfDay + 1) }
            .flatMap { listOfNotNull(it.main) + it.naps }
            .flatMap { it.segments }
            .filter { it.kind == SleepSegmentKind.ASLEEP }

        val neededDays = buildSet {
            pairs.forEach { d ->
                add(d)
                add(d + 1)
            }
        }
        val grid = neededDays.associateWith { d ->
            val wStart = LocalDate.ofEpochDay(d - 1).atTime(NIGHT_CUTOFF_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
            val wEnd = LocalDate.ofEpochDay(d).atTime(NIGHT_CUTOFF_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
            val nextTransition = zone.rules.nextTransition(Instant.ofEpochMilli(wStart))
            val normalDay = wEnd - wStart == MINUTES_PER_DAY * MINUTE_MS &&
                (nextTransition == null || nextTransition.instant.toEpochMilli() >= wEnd)
            if (normalDay) {
                val asleep = BooleanArray(MINUTES_PER_DAY).also { arr ->
                    for (seg in asleepSegments) {
                        if (seg.endMs <= wStart || seg.startMs >= wEnd) continue
                        val s = maxOf(seg.startMs, wStart)
                        val e = minOf(seg.endMs, wEnd)
                        val mStart = ((s - wStart + 30_000L) / MINUTE_MS).toInt().coerceIn(0, MINUTES_PER_DAY)
                        val mEnd = ((e - wStart + 30_000L) / MINUTE_MS).toInt().coerceIn(0, MINUTES_PER_DAY)
                        for (m in mStart until mEnd) arr[m] = true
                    }
                }
                asleep to null
            } else {
                val minuteCount = ((wEnd - wStart) / MINUTE_MS).toInt().coerceAtLeast(0)
                val asleep = BooleanArray(MINUTES_PER_DAY)
                val observed = BooleanArray(MINUTES_PER_DAY)
                val daySegments = asleepSegments.filter { it.endMs > wStart && it.startMs < wEnd }
                for (k in 0 until minuteCount) {
                    val tMs = wStart + k * MINUTE_MS
                    val midMs = tMs + 30_000L
                    val slot = sleepMinutesRelativeToEvening(tMs, zone).coerceIn(0, MINUTES_PER_DAY - 1)
                    observed[slot] = true
                    if (daySegments.any { it.startMs < midMs && midMs <= it.endMs }) {
                        asleep[slot] = true
                    }
                }
                asleep to observed
            }
        }

        var matchingMinutes = 0L
        var totalMinutes = 0L
        for (d in pairs) {
            val (a, obsA) = grid.getValue(d)
            val (b, obsB) = grid.getValue(d + 1)
            for (m in 0 until MINUTES_PER_DAY) {
                if ((obsA == null || obsA[m]) && (obsB == null || obsB[m])) {
                    totalMinutes++
                    if (a[m] == b[m]) matchingMinutes++
                }
            }
        }
        if (totalMinutes == 0L) return null
        val matchRate = matchingMinutes.toDouble() / totalMinutes
        return ((200.0 * matchRate) - 100.0).roundToInt().coerceIn(0, 100)
    }

    /** Gentle 7-night wellness insight grounded in duration vs baseline/goal, circular timing spread, and SRI. */
    fun insight(days: List<SleepDay>, today: Long, goalMinutes: Int, zone: ZoneId): SleepInsight? {
        val recent = days.filter { it.day in (today - 6)..today }.mapNotNull { it.main }
        if (recent.size < 4) return null

        val avgMinutes = recent.map { it.asleepMs / MINUTE_MS.toDouble() }.average()
        val goal = clampGoalMinutes(goalMinutes)
        val priorBaseline = baseline(days, today - 7, zone)
        val deltaVsBaseline = priorBaseline?.let { (avgMinutes - it.medianAsleepMs / MINUTE_MS.toDouble()).roundToInt() }
        val deltaVsGoal = (avgMinutes - goal).roundToInt()

        val bedSpread = circularStats(recent.map { minuteOfDay(it.startMs, zone) }).spreadMinutes
        val recentSri = sri(days, today, zone, windowDays = 7)

        if (priorBaseline != null) {
            if (deltaVsBaseline!! <= -45) {
                return SleepInsight(SleepInsightKind.SHORTER_WEEK, deltaVsBaseline, bedSpread, recentSri, comparedToGoal = false)
            }
            if (avgMinutes < RECOMMENDED_MIN_SLEEP_MINUTES && deltaVsGoal <= -45) {
                return SleepInsight(SleepInsightKind.SHORTER_WEEK, deltaVsGoal, bedSpread, recentSri, comparedToGoal = true)
            }
        } else if (deltaVsGoal <= -45) {
            return SleepInsight(SleepInsightKind.SHORTER_WEEK, deltaVsGoal, bedSpread, recentSri, comparedToGoal = true)
        }

        val refDelta = deltaVsBaseline ?: deltaVsGoal
        val comparedToGoal = priorBaseline == null
        return when {
            (recentSri != null && recentSri < SRI_LOW_THRESHOLD) || bedSpread > 60 ->
                SleepInsight(SleepInsightKind.IRREGULAR_SCHEDULE, refDelta, bedSpread, recentSri, comparedToGoal)
            abs(refDelta) <= 30 && bedSpread <= 45 && (recentSri == null || recentSri >= SRI_STEADY_THRESHOLD) ->
                SleepInsight(SleepInsightKind.CONSISTENT_WEEK, refDelta, bedSpread, recentSri, comparedToGoal)
            else -> null
        }
    }

    private data class CircularSummary(val medianMinute: Int, val spreadMinutes: Int)

    private fun minuteOfDay(epochMs: Long, zone: ZoneId): Double {
        val t = Instant.ofEpochMilli(epochMs).atZone(zone)
        return (t.hour * 60 + t.minute).toDouble()
    }

    private fun wrapSignedMinutes(diff: Double): Double = ((diff + 720.0) % MINUTES_PER_DAY + MINUTES_PER_DAY) % MINUTES_PER_DAY - 720.0

    private fun circularStats(minutesOfDay: List<Double>): CircularSummary {
        val sumCos = minutesOfDay.sumOf { cos(2.0 * PI * it / MINUTES_PER_DAY) }
        val sumSin = minutesOfDay.sumOf { sin(2.0 * PI * it / MINUTES_PER_DAY) }
        val meanMin = if (hypot(sumCos, sumSin) < 1e-9) {
            minutesOfDay.first()
        } else {
            val angle = atan2(sumSin, sumCos)
            ((angle / (2.0 * PI)) * MINUTES_PER_DAY + MINUTES_PER_DAY) % MINUTES_PER_DAY
        }
        val deltas = minutesOfDay.map { wrapSignedMinutes(it - meanMin) }
        val medDelta = median(deltas)
        val medMin = Math.floorMod((meanMin + medDelta).roundToInt(), MINUTES_PER_DAY)
        val spread = (1.4826 * mad(deltas, medDelta)).roundToInt()
        return CircularSummary(medMin, spread)
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2.0
    }

    private fun mad(values: List<Double>, med: Double): Double = median(values.map { abs(it - med) })
}
