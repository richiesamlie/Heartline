// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.sleep

import com.heartline.phone.format.RecordFormatter
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepModelsTest {
    private val epochMs = 30_000L
    private val zone = ZoneOffset.UTC
    private val formatter = RecordFormatter("Today", "Yesterday", zone = zone, locale = Locale.US)

    private fun stageEpochs(startMs: Long, blocks: List<Pair<Int, SleepStage>>): List<SleepStageEpoch> = buildList {
        var cursor = startMs
        for ((count, stage) in blocks) {
            repeat(count) {
                add(
                    SleepStageEpoch(
                        epochStartMs = cursor,
                        stage = stage,
                        wakeProb = if (stage == SleepStage.WAKE) 0.85f else 0.05f,
                        lightProb = if (stage == SleepStage.LIGHT) 0.85f else 0.05f,
                        deepProb = if (stage == SleepStage.DEEP) 0.85f else 0.05f,
                        remProb = if (stage == SleepStage.REM) 0.85f else 0.05f,
                    ),
                )
                cursor += epochMs
            }
        }
    }

    @Test
    fun buildStageSummaryComputesArchitectureAwakeningsAndStageHr() {
        val startMs = 1_790_204_400_000L // exact minute multiple
        // Blocks:
        // 0..10  (5m WAKE -> onsetLatency=5m)
        // 10..40 (15m LIGHT)
        // 40..42 (1m WAKE -> micro-arousal, < 4 epochs -> ignored in awakenings, counted in WASO)
        // 42..72 (15m DEEP)
        // 72..78 (3m WAKE -> interior awakening >= 2 min)
        // 78..98 (10m REM -> remLatency = (78 - 10) * 0.5 = 34m)
        // 98..102 (2m WAKE -> trailing wake, not interior awakening or counted in WASO)
        val epochs = stageEpochs(
            startMs,
            listOf(
                10 to SleepStage.WAKE,
                30 to SleepStage.LIGHT,
                2 to SleepStage.WAKE,
                30 to SleepStage.DEEP,
                6 to SleepStage.WAKE,
                20 to SleepStage.REM,
                4 to SleepStage.WAKE,
            ),
        )
        val hrMinutes = listOf(
            HrMinute(startMs, 70, 68, 72, activity = HrContext.SLEEP), // WAKE
            HrMinute(startMs + 6 * 60_000L, 58, 56, 60, activity = HrContext.SLEEP), // LIGHT
            HrMinute(startMs + 22 * 60_000L, 50, 48, 52, activity = HrContext.SLEEP), // DEEP
            HrMinute(startMs + 37 * 60_000L, 66, 64, 68, activity = HrContext.SLEEP), // WAKE (interior awakening)
            HrMinute(startMs + 42 * 60_000L, 60, 58, 62, activity = HrContext.SLEEP), // REM
        )

        val summary = SleepFormat.buildStageSummary(epochs, hrMinutes, formatter)

        assertEquals(11, summary.wakeMinutes)
        assertEquals(40, summary.asleepMinutes)
        assertEquals(78, summary.stageEfficiencyPercent)
        assertEquals(5, summary.onsetLatencyMinutes)
        assertEquals(4, summary.wasoMinutes)
        assertEquals(34, summary.remLatencyMinutes)
        assertEquals(15, summary.longestSleepStretchMinutes)
        assertEquals(6, summary.transitions)
        assertEquals(7, summary.runs.size)
        assertEquals(1, summary.awakenings.size)
        assertEquals(3, summary.awakenings.single().durationMinutes)
        assertEquals(66, summary.awakenings.single().avgHrBpm)
        assertEquals(68, summary.stageAvgHr[SleepStage.WAKE])
        assertEquals(58, summary.stageAvgHr[SleepStage.LIGHT])
        assertEquals(50, summary.stageAvgHr[SleepStage.DEEP])
        assertEquals(60, summary.stageAvgHr[SleepStage.REM])
        assertEquals(5, summary.hrSeries.size)
    }

    @Test
    fun buildUiReconcilesTodayCardSegmentsAndChartBarsWhenStagesExistAndPreservesV1Otherwise() {
        val startMs = 1_790_204_400_000L
        val endMs = startMs + 120 * epochMs // 60 min coarse ASLEEP
        val activities = listOf(
            ActivityChange(startMs, WatchActivity.ASLEEP),
            ActivityChange(endMs, WatchActivity.PASSIVE),
        )
        val day = SleepAnalyzer.dayOf(endMs, zone)
        val stages = stageEpochs(
            startMs,
            listOf(
                10 to SleepStage.WAKE, // 5m
                40 to SleepStage.LIGHT, // 20m
                6 to SleepStage.WAKE, // 3m interior awakening
                44 to SleepStage.DEEP, // 22m
                20 to SleepStage.REM, // 10m
            ),
        )

        val withoutStages = SleepFormat.buildUi(
            activities = activities,
            hrMinutes = emptyList(),
            spo2 = emptyList(),
            temps = emptyList(),
            stress = emptyList(),
            goalMinutes = 480,
            fahrenheit = false,
            hrvUnreadable = false,
            skinTempBaselineC = null,
            selectedDay = day,
            formatter = formatter,
            nowMs = endMs + 60_000L,
            zone = zone,
        )
        val v1Night = withoutStages.selected!!
        assertEquals("1h", v1Night.duration)
        assertEquals(100, v1Night.efficiencyPercent)
        assertEquals(0, v1Night.awakeMinutes)
        assertEquals(0, v1Night.wakeups)
        assertFalse(withoutStages.weekBars.filterNotNull().last().hasStages)

        val withStages = SleepFormat.buildUi(
            activities = activities,
            hrMinutes = emptyList(),
            spo2 = emptyList(),
            temps = emptyList(),
            stress = emptyList(),
            goalMinutes = 480,
            fahrenheit = false,
            hrvUnreadable = false,
            skinTempBaselineC = null,
            selectedDay = day,
            formatter = formatter,
            nowMs = endMs + 60_000L,
            zone = zone,
            stagesByDay = mapOf(day to stages),
        )
        val stagedNight = withStages.selected!!
        assertNotNull(stagedNight.stages)
        assertEquals("52m", stagedNight.duration)
        assertEquals(87, stagedNight.efficiencyPercent)
        assertEquals(8, stagedNight.awakeMinutes)
        assertEquals(1, stagedNight.wakeups)
        assertEquals(4, stagedNight.segments.size)
        assertEquals(SleepSegmentKind.AWAKE, stagedNight.segments[0].kind)
        assertEquals(SleepSegmentKind.ASLEEP, stagedNight.segments[1].kind)
        assertEquals(SleepSegmentKind.AWAKE, stagedNight.segments[2].kind)
        assertEquals(SleepSegmentKind.ASLEEP, stagedNight.segments[3].kind)

        val stagedBar = withStages.weekBars.filterNotNull().last()
        assertTrue(stagedBar.hasStages)
        assertEquals(22, stagedBar.deepMinutes)
        assertEquals(20, stagedBar.lightMinutes)
        assertEquals(10, stagedBar.remMinutes)
        assertEquals(8, stagedBar.wakeMinutes)
        assertEquals(60, stagedBar.totalMinutes)
    }

    @Test
    fun hypnogramAxisMatchesContiguousIndexSpacingAndPreservesGaps() {
        val startMs = 1_790_204_400_000L
        val contiguous = stageEpochs(startMs, listOf(4 to SleepStage.LIGHT))
        val endMs = startMs + 4 * epochMs
        for (i in contiguous.indices) {
            assertEquals(i.toFloat() / 4f, HypnogramAxis.xFraction(contiguous[i].epochStartMs, startMs, endMs), 1e-5f)
            assertEquals(i, HypnogramAxis.nearestEpochIndex(contiguous, startMs, endMs, (i + 0.5f) / 4f))
        }

        val gapped = listOf(contiguous[0], contiguous[3])
        assertEquals(0f, HypnogramAxis.xFraction(gapped[0].epochStartMs, startMs, endMs), 1e-5f)
        assertEquals(0.75f, HypnogramAxis.xFraction(gapped[1].epochStartMs, startMs, endMs), 1e-5f)
        assertEquals(1, HypnogramAxis.nearestEpochIndex(gapped, startMs, endMs, 0.85f))
    }

    @Test
    fun buildUiUsesStagedEndMsWhenAsleepRemainsOpen() {
        val bedMs = 1_790_204_400_000L
        val earlyWakeMs = bedMs + 120 * epochMs
        val nowMs = bedMs + 150 * epochMs
        val day = SleepAnalyzer.dayOf(nowMs, zone)
        val stages = stageEpochs(bedMs, listOf(120 to SleepStage.LIGHT))
        val ui = SleepFormat.buildUi(
            activities = listOf(ActivityChange(bedMs, WatchActivity.ASLEEP)),
            hrMinutes = emptyList(),
            spo2 = emptyList(),
            temps = emptyList(),
            stress = emptyList(),
            goalMinutes = 480,
            fahrenheit = false,
            hrvUnreadable = false,
            skinTempBaselineC = null,
            selectedDay = day,
            formatter = formatter,
            nowMs = nowMs,
            zone = zone,
            stagesByDay = mapOf(day to stages),
        )
        assertEquals(formatter.time(earlyWakeMs), ui.selected!!.wakeTime)
        assertTrue(ui.subtitle!!.endsWith("${formatter.time(bedMs)}–${formatter.time(earlyWakeMs)}"))
        val expectedWakeRel = SleepAnalyzer.sleepMinutesRelativeToEvening(earlyWakeMs, zone)
        assertEquals(expectedWakeRel, ui.weekBars.filterNotNull().last().wakeRelMin)
    }
}
