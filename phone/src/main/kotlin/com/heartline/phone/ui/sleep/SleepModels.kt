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
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
            val total = epochs.size.toDouble()
            val wakeCount = epochs.count { it.stage == SleepStage.WAKE }
            val lightCount = epochs.count { it.stage == SleepStage.LIGHT }
            val deepCount = epochs.count { it.stage == SleepStage.DEEP }
            val remCount = epochs.count { it.stage == SleepStage.REM }
            SleepStageSummaryUi(
                epochs = epochs,
                wakeMinutes = (wakeCount * 0.5).roundToInt(),
                lightMinutes = (lightCount * 0.5).roundToInt(),
                deepMinutes = (deepCount * 0.5).roundToInt(),
                remMinutes = (remCount * 0.5).roundToInt(),
                wakePercent = ((wakeCount * 100.0) / total).roundToInt(),
                lightPercent = ((lightCount * 100.0) / total).roundToInt(),
                deepPercent = ((deepCount * 100.0) / total).roundToInt(),
                remPercent = ((remCount * 100.0) / total).roundToInt(),
            )
        }

        val selectedUi = SleepNightUi(
            day = chosen.day,
            dateLabel = dayLabel(chosen.day),
            duration = durationMs(chosenMain.asleepMs),
            goalMinutes = clampedGoal,
            efficiencyPercent = chosenMain.efficiencyPercent,
            bedtime = formatter.time(chosenMain.startMs),
            wakeTime = formatter.time(chosenMain.endMs),
            awakeMinutes = (chosenMain.awakeMs / 60_000L).toInt(),
            wakeups = chosenMain.wakeupCount,
            approximate = chosenMain.precision == SleepPrecision.APPROXIMATE,
            segments = chosenMain.segments,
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
            var bedRel = SleepAnalyzer.sleepMinutesRelativeToEvening(main.startMs, zone)
            val wakeRel = SleepAnalyzer.sleepMinutesRelativeToEvening(main.endMs, zone)
            if (wakeRel < bedRel) bedRel -= SleepAnalyzer.MINUTES_PER_DAY
            SleepChartBar(
                day = d,
                label = dayLabel(d),
                axisLabel = axisLabel,
                asleepMinutes = (main.asleepMs / 60_000L).toInt(),
                bedRelMin = bedRel,
                wakeRelMin = wakeRel,
                isSelected = d == chosen.day,
            )
        }

        val baseline: SleepBaseline? = SleepAnalyzer.baseline(days, todayEpoch, zone)
        val usualDur = baseline?.let { durationMs(it.medianAsleepMs) }
        val usualSched = baseline?.let { "${minuteOfDay(it.medianBedtimeMinute, locale)}–${minuteOfDay(it.medianWakeMinute, locale)}" }
        val insight = SleepAnalyzer.insight(days, todayEpoch, clampedGoal, zone)

        val shareNights = days.filter { it.main != null }.sortedByDescending { it.day }.take(7).map { d ->
            val m = d.main!!
            SleepShareNight(
                date = dayLabel(d.day),
                bedtime = formatter.time(m.startMs),
                wakeTime = formatter.time(m.endMs),
                duration = durationMs(m.asleepMs),
                awakeMinutes = (m.awakeMs / 60_000L).toInt(),
                wakeups = m.wakeupCount,
                napMinutes = (d.naps.sumOf { it.asleepMs } / 60_000L).toInt(),
                avgHrBpm = d.vitals?.avgHrBpm,
                medianRmssdMs = d.vitals?.medianRmssdMs?.toInt(),
                spo2Median = d.vitals?.spo2Median,
                skinTempDelta = d.vitals?.skinTempDeltaC?.let { tempDelta(it, fahrenheit) },
            )
        }

        return SleepUi(
            hasData = true,
            subtitle = "${dayLabel(latest.day)} · ${formatter.time(latestMain.startMs)}–${formatter.time(latestMain.endMs)}",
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
}

class SleepViewModel(
    heart: HeartRepository,
    settings: SettingsRepository,
    private val formatter: RecordFormatter,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : ViewModel() {
    private val selectedDay = MutableStateFlow<Long?>(null)
    private val lookbackFrom = now() - 35 * 86_400_000L

    private val baseSignals = combine(
        heart.activitiesSince(lookbackFrom),
        heart.minutes(lookbackFrom, Long.MAX_VALUE),
        heart.spo2Since(lookbackFrom),
        heart.tempsSince(lookbackFrom),
        heart.stressSince(lookbackFrom),
    ) { activities, minutes, spo2, temps, stress ->
        Signals(activities, minutes, spo2, temps, stress)
    }

    private val rawSignals = combine(
        baseSignals,
        heart.sleepStagesSinceDay(SleepAnalyzer.dayOf(lookbackFrom, zone())),
    ) { base, stagesByDay ->
        base.copy(stagesByDay = stagesByDay)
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
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SleepUi())

    fun selectDay(day: Long) {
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
