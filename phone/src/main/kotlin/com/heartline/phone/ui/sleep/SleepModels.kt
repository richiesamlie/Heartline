// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.sleep

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.R
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.share.SleepShareNight
import com.heartline.phone.share.SleepShareSummary
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepBaseline
import com.heartline.shared.sleep.SleepDay
import com.heartline.shared.sleep.SleepInsight
import com.heartline.shared.sleep.SleepNightVitals
import com.heartline.shared.sleep.SleepPrecision
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.roundToInt

enum class SleepPeriod(val label: Int) {
    WEEK(R.string.sleep_period_week),
    MONTH(R.string.sleep_period_month),
}

data class SleepNapUi(
    val range: String,
    val duration: String,
)

data class SleepChartBar(
    val day: Long,
    val label: String,
    val axisLabel: String?,
    val asleepMinutes: Int,
    val bedRelMin: Int,
    val wakeRelMin: Int,
    val isSelected: Boolean,
    val deepMinutes: Int = 0,
    val lightMinutes: Int = 0,
    val remMinutes: Int = 0,
    val wakeMinutes: Int = 0,
) {
    val hasStages: Boolean get() = deepMinutes + lightMinutes + remMinutes + wakeMinutes > 0
    val totalMinutes: Int get() = if (hasStages) deepMinutes + lightMinutes + remMinutes + wakeMinutes else asleepMinutes
}

data class SleepStageRunUi(
    val stage: SleepStage,
    val startMs: Long,
    val endMs: Long,
    val startEpochIdx: Int,
    val endEpochIdxExclusive: Int,
    val durationMinutes: Int,
    val timeRange: String,
    val avgHrBpm: Int?,
)

data class SleepHrPointUi(
    val tsMs: Long,
    val bpm: Int,
)

data class SleepStageSummaryUi(
    val epochs: List<SleepStageEpoch>,
    val wakeMinutes: Int,
    val lightMinutes: Int,
    val deepMinutes: Int,
    val remMinutes: Int,
    val wakePercent: Int,
    val lightPercent: Int,
    val deepPercent: Int,
    val remPercent: Int,
    val asleepMinutes: Int = lightMinutes + deepMinutes + remMinutes,
    val stageEfficiencyPercent: Int = (100 - wakePercent).coerceIn(0, 100),
    val onsetLatencyMinutes: Int = 0,
    val wasoMinutes: Int = 0,
    val remLatencyMinutes: Int? = null,
    val longestSleepStretchMinutes: Int = 0,
    val transitions: Int = 0,
    val runs: List<SleepStageRunUi> = emptyList(),
    val awakenings: List<SleepStageRunUi> = emptyList(),
    val stageAvgHr: Map<SleepStage, Int> = emptyMap(),
    val hrSeries: List<SleepHrPointUi> = emptyList(),
    val startMs: Long = epochs.firstOrNull()?.epochStartMs ?: 0L,
    val endMs: Long = epochs.lastOrNull()?.let { it.epochStartMs + 30_000L } ?: 0L,
)

data class SleepNightUi(
    val day: Long,
    val dateLabel: String,
    val duration: String,
    val goalMinutes: Int,
    val efficiencyPercent: Int,
    val bedtime: String,
    val wakeTime: String,
    val awakeMinutes: Int,
    val wakeups: Int,
    val approximate: Boolean,
    val segments: List<SleepSegment>,
    val naps: List<SleepNapUi>,
    val vitals: SleepNightVitals?,
    val stages: SleepStageSummaryUi? = null,
)

data class SleepUi(
    val hasData: Boolean = false,
    val subtitle: String? = null,
    val selected: SleepNightUi? = null,
    val goalMinutes: Int = SleepAnalyzer.DEFAULT_GOAL_MINUTES,
    val weekBars: List<SleepChartBar?> = emptyList(),
    val monthBars: List<SleepChartBar?> = emptyList(),
    val usualDuration: String? = null,
    val usualSchedule: String? = null,
    val regularitySri: Int? = null,
    val insight: SleepInsight? = null,
    val fahrenheit: Boolean = false,
    val hrvUnreadable: Boolean = false,
    val shareSummary: SleepShareSummary? = null,
)

object SleepFormat {
    fun durationMs(ms: Long): String = durationMinutes((ms / 60_000L).toInt().coerceAtLeast(0))

    fun durationMinutes(totalMin: Int): String {
        val m = totalMin.coerceAtLeast(0)
        val h = m / 60
        val rem = m % 60
        return when {
            h > 0 && rem > 0 -> "${h}h ${rem}m"
            h > 0 -> "${h}h"
            else -> "${rem}m"
        }
    }

    fun minuteOfDay(minute: Int, locale: Locale = Locale.getDefault()): String {
        val m = Math.floorMod(minute, 24 * 60)
        return LocalTime.of(m / 60, m % 60).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))
    }

    fun tempDelta(deltaC: Float, fahrenheit: Boolean): String {
        val value = if (fahrenheit) deltaC * 9f / 5f else deltaC
        val unit = if (fahrenheit) "°F" else "°C"
        return String.format(Locale.US, "%+.1f %s", value, unit)
    }

    fun buildUi(
        activities: List<ActivityChange>,
        hrMinutes: List<HrMinute>,
        spo2: List<Spo2Sample>,
        temps: List<TempSample>,
        stress: List<StressSample>,
        goalMinutes: Int,
        fahrenheit: Boolean,
        hrvUnreadable: Boolean,
        skinTempBaselineC: Float?,
        selectedDay: Long?,
        formatter: RecordFormatter,
        nowMs: Long,
        zone: ZoneId,
        locale: Locale = Locale.getDefault(),
        stagesByDay: Map<Long, List<SleepStageEpoch>> = emptyMap(),
    ): SleepUi {
        val clampedGoal = SleepAnalyzer.clampGoalMinutes(goalMinutes)
        val bouts = SleepAnalyzer.extractBouts(activities, hrMinutes, nowMs)
        val rawDays = SleepAnalyzer.groupByDay(bouts, zone)
        if (rawDays.none { it.main != null }) {
            return SleepUi(hasData = false, goalMinutes = clampedGoal, fahrenheit = fahrenheit, hrvUnreadable = hrvUnreadable)
        }
        val days = SleepAnalyzer.attachVitals(
            rawDays,
            hrMinutes,
            spo2,
            temps,
            stress,
            zone,
            hrvUnreadable = hrvUnreadable,
            skinTempBaselineC = skinTempBaselineC,
        )
        val dayMap = days.associateBy { it.day }
        val latest = days.lastOrNull { it.main != null } ?: return SleepUi(hasData = false)
        val latestMain = latest.main ?: return SleepUi(hasData = false)
        val chosen = selectedDay?.let { dayMap[it] }?.takeIf { it.main != null } ?: latest
        val chosenMain = chosen.main ?: return SleepUi(hasData = false)

        val todayEpoch = SleepAnalyzer.dayOf(nowMs, zone)
        val shortDateFmt = DateTimeFormatter.ofPattern("MMM d", locale)

        fun dayLabel(epochDay: Long): String {
            val d = LocalDate.ofEpochDay(epochDay)
            return when (epochDay) {
                todayEpoch -> formatter.date(nowMs)
                todayEpoch - 1 -> formatter.date(nowMs - 86_400_000L)
                else -> shortDateFmt.format(d)
            }
        }

        val chosenStages = stagesByDay[chosen.day]?.takeIf { it.isNotEmpty() }?.let { epochs ->
            buildStageSummary(epochs, hrMinutes, formatter)
        }

        val reconciledSegments = if (chosenStages != null && chosenStages.runs.isNotEmpty()) {
            buildList {
                for (run in chosenStages.runs) {
                    val kind = if (run.stage == SleepStage.WAKE) SleepSegmentKind.AWAKE else SleepSegmentKind.ASLEEP
                    val prev = lastOrNull()
                    if (prev != null && prev.kind == kind) {
                        set(lastIndex, prev.copy(endMs = run.endMs))
                    } else {
                        add(SleepSegment(run.startMs, run.endMs, kind))
                    }
                }
            }
        } else {
            chosenMain.segments
        }

        val chosenEndMs = SleepAnalyzer.effectiveEndMs(chosenMain, activities, chosenStages?.endMs)
        val selectedUi = SleepNightUi(
            day = chosen.day,
            dateLabel = dayLabel(chosen.day),
            duration = chosenStages?.let { durationMinutes(it.asleepMinutes) } ?: durationMs(chosenMain.asleepMs),
            goalMinutes = clampedGoal,
            efficiencyPercent = chosenStages?.stageEfficiencyPercent ?: chosenMain.efficiencyPercent,
            bedtime = formatter.time(chosenMain.startMs),
            wakeTime = formatter.time(chosenEndMs),
            awakeMinutes = chosenStages?.wakeMinutes ?: (chosenMain.awakeMs / 60_000L).toInt(),
            wakeups = chosenStages?.awakenings?.size ?: chosenMain.wakeupCount,
            approximate = chosenMain.precision == SleepPrecision.APPROXIMATE,
            segments = reconciledSegments,
            naps = chosen.naps.map { nap ->
                SleepNapUi("${formatter.time(nap.startMs)}–${formatter.time(nap.endMs)}", durationMs(nap.asleepMs))
            },
            vitals = chosen.vitals,
            stages = chosenStages,
        )

        fun makeBars(count: Int): List<SleepChartBar?> = (count - 1 downTo 0).map { back ->
            val d = todayEpoch - back
            val day = dayMap[d]
            val main = day?.main ?: return@map null
            val date = LocalDate.ofEpochDay(d)
            val axisLabel = when {
                count == 7 -> formatter.weekday(date)
                back % 7 == 0 || back == count - 1 -> shortDateFmt.format(date)
                else -> null
            }
            val dayStages = stagesByDay[d]?.takeIf { it.isNotEmpty() }
            val dayStagedEndMs = dayStages?.maxOfOrNull { it.epochStartMs }?.plus(30_000L)
            val barEndMs = SleepAnalyzer.effectiveEndMs(main, activities, dayStagedEndMs)
            var bedRel = SleepAnalyzer.sleepMinutesRelativeToEvening(main.startMs, zone)
            val wakeRel = SleepAnalyzer.sleepMinutesRelativeToEvening(barEndMs, zone)
            if (wakeRel < bedRel) bedRel -= SleepAnalyzer.MINUTES_PER_DAY
            val deepMin = dayStages?.let { (it.count { e -> e.stage == SleepStage.DEEP } * 0.5).roundToInt() } ?: 0
            val lightMin = dayStages?.let { (it.count { e -> e.stage == SleepStage.LIGHT } * 0.5).roundToInt() } ?: 0
            val remMin = dayStages?.let { (it.count { e -> e.stage == SleepStage.REM } * 0.5).roundToInt() } ?: 0
            val wakeMin = dayStages?.let { (it.count { e -> e.stage == SleepStage.WAKE } * 0.5).roundToInt() } ?: 0
            val asleepMin = dayStages?.let { (it.count { e -> e.stage != SleepStage.WAKE } * 0.5).roundToInt() }
                ?: (main.asleepMs / 60_000L).toInt()
            SleepChartBar(
                day = d,
                label = dayLabel(d),
                axisLabel = axisLabel,
                asleepMinutes = asleepMin,
                bedRelMin = bedRel,
                wakeRelMin = wakeRel,
                isSelected = d == chosen.day,
                deepMinutes = deepMin,
                lightMinutes = lightMin,
                remMinutes = remMin,
                wakeMinutes = wakeMin,
            )
        }

        val baseline: SleepBaseline? = SleepAnalyzer.baseline(days, todayEpoch, zone)
        val usualDur = baseline?.let { durationMs(it.medianAsleepMs) }
        val usualSched = baseline?.let { "${minuteOfDay(it.medianBedtimeMinute, locale)}–${minuteOfDay(it.medianWakeMinute, locale)}" }
        val insight = SleepAnalyzer.insight(days, todayEpoch, clampedGoal, zone)

        val shareNights = days.filter { it.main != null }.sortedByDescending { it.day }.take(7).map { d ->
            val m = d.main!!
            val dayStages = stagesByDay[d.day]?.takeIf { it.isNotEmpty() }?.sortedBy { it.epochStartMs }
            val nightDur = dayStages?.let { durationMinutes((it.count { e -> e.stage != SleepStage.WAKE } * 0.5).roundToInt()) }
                ?: durationMs(m.asleepMs)
            val nightAwake = dayStages?.let { (it.count { e -> e.stage == SleepStage.WAKE } * 0.5).roundToInt() }
                ?: (m.awakeMs / 60_000L).toInt()
            val nightWakeups = dayStages?.let { countInteriorAwakenings(it) } ?: m.wakeupCount
            val nightStagedEndMs = dayStages?.lastOrNull()?.epochStartMs?.plus(30_000L)
            val nightEndMs = SleepAnalyzer.effectiveEndMs(m, activities, nightStagedEndMs)
            SleepShareNight(
                date = dayLabel(d.day),
                bedtime = formatter.time(m.startMs),
                wakeTime = formatter.time(nightEndMs),
                duration = nightDur,
                awakeMinutes = nightAwake,
                wakeups = nightWakeups,
                napMinutes = (d.naps.sumOf { it.asleepMs } / 60_000L).toInt(),
                avgHrBpm = d.vitals?.avgHrBpm,
                medianRmssdMs = d.vitals?.medianRmssdMs?.toInt(),
                spo2Median = d.vitals?.spo2Median,
                skinTempDelta = d.vitals?.skinTempDeltaC?.let { tempDelta(it, fahrenheit) },
            )
        }

        val latestStagedEndMs = stagesByDay[latest.day]?.takeIf { it.isNotEmpty() }?.maxOfOrNull { it.epochStartMs }?.plus(30_000L)
        val latestEndMs = SleepAnalyzer.effectiveEndMs(latestMain, activities, latestStagedEndMs)

        return SleepUi(
            hasData = true,
            subtitle = "${dayLabel(latest.day)} · ${formatter.time(latestMain.startMs)}–${formatter.time(latestEndMs)}",
            selected = selectedUi,
            goalMinutes = clampedGoal,
            weekBars = makeBars(7),
            monthBars = makeBars(28),
            usualDuration = usualDur,
            usualSchedule = usualSched,
            regularitySri = baseline?.sri,
            insight = insight,
            fahrenheit = fahrenheit,
            hrvUnreadable = hrvUnreadable,
            shareSummary = SleepShareSummary(
                goal = durationMinutes(clampedGoal),
                usualDuration = usualDur,
                usualSchedule = usualSched,
                regularitySri = baseline?.sri,
                nights = shareNights,
            ),
        )
    }

    /**
     * Derives detailed stage bouts, sleep architecture timings, awakening intervals (>= 2 min),
     * per-stage heart rates, and an aligned overnight HR curve from staged 30 s epochs.
     */
    fun buildStageSummary(
        epochs: List<SleepStageEpoch>,
        hrMinutes: List<HrMinute>,
        formatter: RecordFormatter,
    ): SleepStageSummaryUi {
        val sorted = epochs.sortedBy { it.epochStartMs }
        val epochMs = 30_000L
        val startMs = sorted.first().epochStartMs
        val endMs = sorted.last().epochStartMs + epochMs
        val total = sorted.size.toDouble()
        val wakeCount = sorted.count { it.stage == SleepStage.WAKE }
        val lightCount = sorted.count { it.stage == SleepStage.LIGHT }
        val deepCount = sorted.count { it.stage == SleepStage.DEEP }
        val remCount = sorted.count { it.stage == SleepStage.REM }
        val asleepCount = sorted.size - wakeCount

        val nightHr = hrMinutes.filter { it.minuteStartMs in startMs until endMs && it.avgBpm > 0 }.sortedBy { it.minuteStartMs }
        val hrSeries = nightHr.map { SleepHrPointUi(it.minuteStartMs, it.avgBpm) }

        val runs = ArrayList<SleepStageRunUi>()
        var rStart = 0
        while (rStart < sorted.size) {
            val stage = sorted[rStart].stage
            var rEnd = rStart + 1
            while (rEnd < sorted.size && sorted[rEnd].stage == stage) rEnd++
            val runStartMs = sorted[rStart].epochStartMs
            val runEndMs = sorted[rEnd - 1].epochStartMs + epochMs
            val runHrs = nightHr.filter { it.minuteStartMs in runStartMs until runEndMs }.map { it.avgBpm }
            runs += SleepStageRunUi(
                stage = stage,
                startMs = runStartMs,
                endMs = runEndMs,
                startEpochIdx = rStart,
                endEpochIdxExclusive = rEnd,
                durationMinutes = ((rEnd - rStart) * 0.5).roundToInt().coerceAtLeast(1),
                timeRange = "${formatter.time(runStartMs)}–${formatter.time(runEndMs)}",
                avgHrBpm = runHrs.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
            )
            rStart = rEnd
        }

        val epochByStart = sorted.associateBy { it.epochStartMs }
        val hrByStage = mutableMapOf<SleepStage, MutableList<Int>>()
        for (m in nightHr) {
            val aligned = Math.floorDiv(m.minuteStartMs, epochMs) * epochMs
            val st = (epochByStart[aligned] ?: epochByStart[aligned + epochMs])?.stage ?: continue
            hrByStage.getOrPut(st) { ArrayList() }.add(m.avgBpm)
        }
        val stageAvgHr = hrByStage.mapValues { (_, vals) -> vals.average().roundToInt() }

        val firstSleepIdx = sorted.indexOfFirst { it.stage != SleepStage.WAKE }
        val lastSleepIdx = sorted.indexOfLast { it.stage != SleepStage.WAKE }
        val onsetLatencyMin = if (firstSleepIdx < 0) 0 else (firstSleepIdx * 0.5).roundToInt()
        val wasoMin = if (firstSleepIdx < 0 || lastSleepIdx <= firstSleepIdx) {
            0
        } else {
            (sorted.subList(firstSleepIdx, lastSleepIdx + 1).count { it.stage == SleepStage.WAKE } * 0.5).roundToInt()
        }
        val remLatencyMin = if (firstSleepIdx >= 0) {
            val firstRem = (firstSleepIdx until sorted.size).firstOrNull { sorted[it].stage == SleepStage.REM }
            firstRem?.let { ((it - firstSleepIdx) * 0.5).roundToInt() }
        } else {
            null
        }
        var maxStreak = 0
        var streak = 0
        for (e in sorted) {
            if (e.stage != SleepStage.WAKE) {
                streak++
                if (streak > maxStreak) maxStreak = streak
            } else {
                streak = 0
            }
        }
        val transitions = (0 until sorted.lastIndex).count { sorted[it].stage != sorted[it + 1].stage }
        val awakenings = if (firstSleepIdx < 0) {
            emptyList()
        } else {
            runs.filter {
                it.stage == SleepStage.WAKE &&
                    it.startEpochIdx > firstSleepIdx &&
                    it.endEpochIdxExclusive <= lastSleepIdx &&
                    (it.endEpochIdxExclusive - it.startEpochIdx) >= MIN_AWAKENING_EPOCHS
            }
        }

        return SleepStageSummaryUi(
            epochs = sorted,
            wakeMinutes = (wakeCount * 0.5).roundToInt(),
            lightMinutes = (lightCount * 0.5).roundToInt(),
            deepMinutes = (deepCount * 0.5).roundToInt(),
            remMinutes = (remCount * 0.5).roundToInt(),
            wakePercent = ((wakeCount * 100.0) / total).roundToInt(),
            lightPercent = ((lightCount * 100.0) / total).roundToInt(),
            deepPercent = ((deepCount * 100.0) / total).roundToInt(),
            remPercent = ((remCount * 100.0) / total).roundToInt(),
            asleepMinutes = (asleepCount * 0.5).roundToInt(),
            stageEfficiencyPercent = ((asleepCount * 100.0) / total).roundToInt().coerceIn(0, 100),
            onsetLatencyMinutes = onsetLatencyMin,
            wasoMinutes = wasoMin,
            remLatencyMinutes = remLatencyMin,
            longestSleepStretchMinutes = (maxStreak * 0.5).roundToInt(),
            transitions = transitions,
            runs = runs,
            awakenings = awakenings,
            stageAvgHr = stageAvgHr,
            hrSeries = hrSeries,
            startMs = startMs,
            endMs = endMs,
        )
    }

    private fun countInteriorAwakenings(sorted: List<SleepStageEpoch>): Int {
        val firstSleep = sorted.indexOfFirst { it.stage != SleepStage.WAKE }
        val lastSleep = sorted.indexOfLast { it.stage != SleepStage.WAKE }
        if (firstSleep < 0 || lastSleep <= firstSleep) return 0
        var count = 0
        var i = firstSleep + 1
        while (i <= lastSleep) {
            if (sorted[i].stage == SleepStage.WAKE) {
                var end = i + 1
                while (end <= lastSleep && sorted[end].stage == SleepStage.WAKE) end++
                if (end <= lastSleep && end - i >= MIN_AWAKENING_EPOCHS) count++
                i = end
            } else {
                i++
            }
        }
        return count
    }

    private const val MIN_AWAKENING_EPOCHS = 4
}

@OptIn(ExperimentalCoroutinesApi::class)
class SleepViewModel(
    private val heart: HeartRepository,
    settings: SettingsRepository,
    private val formatter: RecordFormatter,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val selectedDay = MutableStateFlow<Long?>(null)
    private val defaultLookbackMs = now() - 35 * 86_400_000L
    private val lookbackFrom = MutableStateFlow(defaultLookbackMs)

    private val rawSignals = lookbackFrom.flatMapLatest { fromMs ->
        val baseSignals = combine(
            heart.activitiesSince(fromMs),
            heart.minutes(fromMs, Long.MAX_VALUE),
            heart.spo2Since(fromMs),
            heart.tempsSince(fromMs),
            heart.stressSince(fromMs),
        ) { activities, minutes, spo2, temps, stress ->
            Signals(activities, minutes, spo2, temps, stress)
        }
        combine(
            baseSignals,
            heart.sleepStagesSinceDay(SleepAnalyzer.dayOf(fromMs, zone())),
        ) { base, stagesByDay ->
            base.copy(stagesByDay = stagesByDay)
        }
    }

    val state: StateFlow<SleepUi> = combine(
        rawSignals,
        settings.monitor,
        settings.vitalsLimits,
        selectedDay,
    ) { signals, monitor, vitalsLimits, chosenDay ->
        SleepFormat.buildUi(
            activities = signals.activities,
            hrMinutes = signals.minutes,
            spo2 = signals.spo2,
            temps = signals.temps,
            stress = signals.stress,
            goalMinutes = monitor.sleepGoalMinutes,
            fahrenheit = monitor.temperatureFahrenheit,
            hrvUnreadable = monitor.health.hrvUnreadable,
            skinTempBaselineC = vitalsLimits?.tempBaseline,
            selectedDay = chosenDay,
            formatter = formatter,
            nowMs = now(),
            zone = zone(),
            stagesByDay = signals.stagesByDay,
        )
    }.flowOn(computeDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SleepUi())

    fun selectDay(day: Long) {
        val neededStartMs = LocalDate.ofEpochDay(day).minusDays(14).atStartOfDay(zone()).toInstant().toEpochMilli()
        if (neededStartMs < lookbackFrom.value) {
            lookbackFrom.value = neededStartMs
        }
        selectedDay.value = day
    }

    private data class Signals(
        val activities: List<ActivityChange>,
        val minutes: List<HrMinute>,
        val spo2: List<Spo2Sample>,
        val temps: List<TempSample>,
        val stress: List<StressSample>,
        val stagesByDay: Map<Long, List<SleepStageEpoch>> = emptyMap(),
    )
}
