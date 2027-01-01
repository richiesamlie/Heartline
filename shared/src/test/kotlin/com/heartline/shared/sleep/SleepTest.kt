// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.stress.StressSample
import com.heartline.shared.sync.Protocol
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTest {
    private val zone = ZoneOffset.UTC
    private val min = 60_000L
    private val hour = 3_600_000L

    private fun ts(year: Int, month: Int, day: Int, h: Int, m: Int): Long =
        LocalDateTime.of(year, month, day, h, m).toInstant(zone).toEpochMilli()

    @Test
    fun extractsExactNightMergesShortWakeupAndSplitsNap() {
        val changes = listOf(
            // Noise blip (< 20 min) before bed — ignored.
            ActivityChange(ts(2026, 9, 24, 21, 0), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 24, 21, 10), WatchActivity.PASSIVE),
            // Main sleep 23:00 -> 07:00 with a 20-min wakeup at 02:30 -> 02:50.
            ActivityChange(ts(2026, 9, 24, 23, 0), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 25, 2, 30), WatchActivity.PASSIVE),
            ActivityChange(ts(2026, 9, 25, 2, 50), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 25, 7, 0), WatchActivity.PASSIVE),
            // Afternoon nap 14:00 -> 14:40 (> 60 min gap from 07:00, >= 20 min asleep).
            ActivityChange(ts(2026, 9, 25, 14, 0), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 25, 14, 40), WatchActivity.PASSIVE)
        )
        val now = ts(2026, 9, 25, 16, 0)
        val bouts = SleepAnalyzer.extractBouts(changes, nowMs = now)
        assertEquals(2, bouts.size)

        val night = bouts[0]
        assertEquals(SleepPrecision.EXACT, night.precision)
        assertEquals(7 * hour + 40 * min, night.asleepMs)
        assertEquals(20 * min, night.awakeMs)
        assertEquals(1, night.wakeupCount)
        assertEquals(3, night.segments.size)
        assertEquals(SleepSegmentKind.AWAKE, night.segments[1].kind)

        val nap = bouts[1]
        assertEquals(40 * min, nap.asleepMs)
        assertEquals(0, nap.wakeupCount)

        val days = SleepAnalyzer.groupByDay(bouts, zone)
        assertEquals(1, days.size)
        val day = days.single()
        assertEquals(LocalDate.of(2026, 9, 25).toEpochDay(), day.day)
        assertEquals(night, day.main)
        assertEquals(listOf(nap), day.naps)
    }

    @Test
    fun cutoffAt18AssignsEveningSleepToNextDay() {
        val changes = listOf(
            ActivityChange(ts(2026, 9, 25, 17, 30), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 25, 18, 15), WatchActivity.PASSIVE)
        )
        val days = SleepAnalyzer.groupByDay(SleepAnalyzer.extractBouts(changes, nowMs = ts(2026, 9, 25, 20, 0)), zone)
        assertEquals(LocalDate.of(2026, 9, 26).toEpochDay(), days.single().day)
    }

    @Test
    fun unclosedAsleepClosesAtNonSleepMinuteOrNowWithinCap() {
        val start = ts(2026, 9, 25, 23, 0)
        val wakeMin = ts(2026, 9, 26, 6, 30)
        val minutes = listOf(
            HrMinute(ts(2026, 9, 26, 2, 0), 52, 50, 54, activity = HrContext.SLEEP),
            HrMinute(wakeMin, 68, 65, 70, activity = HrContext.REST)
        )
        val closedByMinute = SleepAnalyzer.extractBouts(
            listOf(ActivityChange(start, WatchActivity.ASLEEP)),
            hrMinutes = minutes,
            nowMs = ts(2026, 9, 26, 12, 0)
        )
        assertEquals(wakeMin, closedByMinute.single().endMs)

        // Stale unclosed ASLEEP > 16h ago with no subsequent minutes is ignored.
        val stale = SleepAnalyzer.extractBouts(
            listOf(ActivityChange(start, WatchActivity.ASLEEP)),
            hrMinutes = emptyList(),
            nowMs = start + 20 * hour
        )
        assertTrue(stale.isEmpty())
    }

    @Test
    fun fallsBackToHrMinutesWithoutDuplicatingExactDays() {
        val exactStart = ts(2026, 9, 25, 23, 0)
        val exactEnd = ts(2026, 9, 26, 6, 30)
        val changes = listOf(
            ActivityChange(exactStart, WatchActivity.ASLEEP),
            ActivityChange(exactEnd, WatchActivity.PASSIVE)
        )
        // Historical night from Sep 24 (outside exact coverage) + overlapping minute inside exact night.
        val histMinutes = (0..60 step 10).map { offset ->
            HrMinute(ts(2026, 9, 24, 1, 0) + offset * min, 54, 52, 56, activity = HrContext.SLEEP)
        } + HrMinute(ts(2026, 9, 26, 1, 0), 53, 50, 55, activity = HrContext.SLEEP)

        val bouts = SleepAnalyzer.extractBouts(changes, histMinutes, ts(2026, 9, 26, 12, 0))
        assertEquals(2, bouts.size)
        assertEquals(SleepPrecision.APPROXIMATE, bouts[0].precision)
        assertEquals(SleepPrecision.EXACT, bouts[1].precision)
    }

    @Test
    fun attachesOvernightVitalsAndRespectsHrvUnreadable() {
        val start = ts(2026, 9, 25, 23, 0)
        val end = ts(2026, 9, 26, 7, 0)
        val days = SleepAnalyzer.groupByDay(
            SleepAnalyzer.extractBouts(
                listOf(ActivityChange(start, WatchActivity.ASLEEP), ActivityChange(end, WatchActivity.PASSIVE)),
                nowMs = end + hour
            ),
            zone
        )
        val hrMinutes = (0 until 6).map { i ->
            HrMinute(start + (i + 1) * hour, 54, 49, 58, rmssdMs = 46.0 + i, activity = HrContext.SLEEP)
        } + (0 until 6).map { i ->
            HrMinute(end + (i + 1) * hour, 68, 65, 72, activity = HrContext.REST)
        }
        val spo2 = listOf(
            Spo2Sample(start + 2 * hour, 96, HrContext.SLEEP),
            Spo2Sample(start + 4 * hour, 94, HrContext.SLEEP)
        )
        val temps = (1..5).map { i ->
            TempSample(start + i * hour, 34.4f, 23f, HrContext.SLEEP, counted = true)
        }
        val stress = listOf(StressSample(start + 3 * hour, 50.0, 54, null, HrContext.SLEEP))

        val withVitals = SleepAnalyzer.attachVitals(
            days,
            hrMinutes,
            spo2,
            temps,
            stress,
            zone,
            hrvUnreadable = false,
            skinTempBaselineC = 34.1f
        )
        val v = withVitals.single().vitals!!
        assertEquals(54, v.avgHrBpm)
        assertEquals(49, v.minHrBpm)
        assertEquals(21, v.hrDipPercent) // (68 - 54) / 68 = 20.6% -> 21%
        assertEquals(95, v.spo2Median)
        assertEquals(94, v.spo2Min)
        assertNotNull(v.medianRmssdMs)
        assertEquals(0.3f, v.skinTempDeltaC!!, 0.01f)

        val masked = SleepAnalyzer.attachVitals(days, hrMinutes, spo2, temps, stress, zone, hrvUnreadable = true)
        assertNull(masked.single().vitals!!.medianRmssdMs)
    }

    @Test
    fun circularBaselineHandlesMidnightWrapAround() {
        // 6 nights alternating 23:30 -> 07:00 and 00:30 -> 08:00: circular bedtime median must be 00:00 (not 12:00!).
        val baseDate = LocalDate.of(2026, 9, 20)
        val bouts = (0 until 6).map { i ->
            val d = baseDate.plusDays(i.toLong())
            val start = if (i % 2 == 0) {
                d.minusDays(1).atTime(23, 30).atZone(zone).toInstant().toEpochMilli()
            } else {
                d.atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
            }
            val end = d.atTime(if (i % 2 == 0) 7 else 8, 0).atZone(zone).toInstant().toEpochMilli()
            SleepBout(
                start,
                end,
                7 * hour + 30 * min,
                0L,
                0,
                listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)),
                SleepPrecision.EXACT
            )
        }
        val days = SleepAnalyzer.groupByDay(bouts, zone)
        val baseline = SleepAnalyzer.baseline(days, baseDate.plusDays(5).toEpochDay(), zone)!!
        assertEquals(6, baseline.nightsCount)
        assertEquals(0, baseline.medianBedtimeMinute)
        assertEquals(7 * 60 + 30, baseline.medianWakeMinute)
        assertTrue(baseline.bedtimeSpreadMinutes in 40..50)

        // Fewer than 5 nights -> null.
        assertNull(SleepAnalyzer.baseline(days.take(4), baseDate.plusDays(3).toEpochDay(), zone))
    }

    @Test
    fun insightDetectsShorterIrregularAndConsistentWeeks() {
        val today = LocalDate.of(2026, 9, 27)
        fun night(dayOffset: Long, bedH: Int, bedM: Int, durMin: Int): SleepDay {
            val wakeDate = today.minusDays(dayOffset)
            val start = wakeDate.minusDays(1).atTime(bedH, bedM).atZone(zone).toInstant().toEpochMilli()
            val end = start + durMin * min
            val b = SleepBout(
                start,
                end,
                durMin * min,
                0L,
                0,
                listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)),
                SleepPrecision.EXACT
            )
            return SleepDay(wakeDate.toEpochDay(), b)
        }

        val consistent = (0L..5L).map { night(it, 23, 0, 8 * 60) }
        val consistentInsight = SleepAnalyzer.insight(consistent, today.toEpochDay(), 8 * 60, zone)
        assertEquals(SleepInsightKind.CONSISTENT_WEEK, consistentInsight?.kind)
        assertEquals(100, consistentInsight?.sri)

        val shorter = (0L..5L).map { night(it, 23, 30, 6 * 60 + 30) }
        val shorterInsight = SleepAnalyzer.insight(shorter, today.toEpochDay(), 8 * 60, zone)
        assertEquals(SleepInsightKind.SHORTER_WEEK, shorterInsight?.kind)
        assertEquals(true, shorterInsight?.comparedToGoal)

        // Chronic short sleeper stays flagged against goal even after 14+ nights form a short personal baseline.
        val chronicShort = (0L..20L).map { night(it, 23, 30, 5 * 60 + 45) }
        val chronicInsight = SleepAnalyzer.insight(chronicShort, today.toEpochDay(), 8 * 60, zone)
        assertEquals(SleepInsightKind.SHORTER_WEEK, chronicInsight?.kind)
        assertEquals(true, chronicInsight?.comparedToGoal)

        val irregular = listOf(
            night(0, 21, 0, 8 * 60),
            night(1, 2, 0, 8 * 60),
            night(2, 22, 0, 8 * 60),
            night(3, 1, 30, 8 * 60),
            night(4, 21, 30, 8 * 60),
            night(5, 2, 30, 8 * 60)
        )
        assertEquals(SleepInsightKind.IRREGULAR_SCHEDULE, SleepAnalyzer.insight(irregular, today.toEpochDay(), 8 * 60, zone)?.kind)
    }

    @Test
    fun hrDipUsesMedianDaytimeRestNot10thPercentile() {
        val start = ts(2026, 9, 25, 23, 0)
        val end = ts(2026, 9, 26, 7, 0)
        val days = SleepAnalyzer.groupByDay(
            SleepAnalyzer.extractBouts(
                listOf(ActivityChange(start, WatchActivity.ASLEEP), ActivityChange(end, WatchActivity.PASSIVE)),
                nowMs = end + hour
            ),
            zone
        )
        // Sleep avg 58 bpm; skewed REST values: 10th pct = 62 (would be 6%), median = 71 (18%).
        val sleepMinutes = (1..6).map { i -> HrMinute(start + i * hour, 58, 55, 60, activity = HrContext.SLEEP) }
        val restBpms = listOf(56, 62, 66, 68, 70, 72, 74, 76, 80, 82)
        val restMinutes = restBpms.mapIndexed { idx, bpm ->
            HrMinute(end + (idx + 1) * 15 * min, bpm, bpm - 2, bpm + 2, activity = HrContext.REST)
        }
        val vitals = SleepAnalyzer.attachVitals(days, sleepMinutes + restMinutes, emptyList(), emptyList(), emptyList(), zone)
            .single().vitals!!
        assertEquals(18, vitals.hrDipPercent)
    }

    @Test
    fun fallbackSkinTempBaselineUsesStrictlyPriorNights() {
        val baseDate = LocalDate.of(2026, 9, 20)
        val bouts = (0 until 5).map { i ->
            val d = baseDate.plusDays(i.toLong())
            val start = d.minusDays(1).atTime(23, 0).atZone(zone).toInstant().toEpochMilli()
            val end = d.atTime(7, 0).atZone(zone).toInstant().toEpochMilli()
            SleepBout(start, end, 8 * hour, 0L, 0, listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)), SleepPrecision.EXACT)
        }
        val days = SleepAnalyzer.groupByDay(bouts, zone)
        val temps = bouts.flatMapIndexed { dayIdx, bout ->
            val skin = if (dayIdx == 3) 35.3f else 34.0f
            (1..4).map { h -> TempSample(bout.startMs + h * hour, skin, 22f, HrContext.SLEEP, counted = true) }
        }
        val result = SleepAnalyzer.attachVitals(days, emptyList(), emptyList(), temps, emptyList(), zone, skinTempBaselineC = null)
        // Days 0..2 lack 3 prior nights; day 3 compares against prior {34.0, 34.0, 34.0}; day 4 uses median of 4 priors (34.0).
        assertNull(result[0].vitals?.skinTempDeltaC)
        assertNull(result[1].vitals?.skinTempDeltaC)
        assertNull(result[2].vitals?.skinTempDeltaC)
        assertEquals(1.3f, result[3].vitals?.skinTempDeltaC!!, 0.01f)
        assertEquals(0.0f, result[4].vitals?.skinTempDeltaC!!, 0.01f)
    }

    @Test
    fun shiftWorkerCircularStatisticsDoNotWrapAtNoonOr1800() {
        val baseDate = LocalDate.of(2026, 9, 20)
        val bouts = (0 until 6).map { i ->
            val d = baseDate.plusDays(i.toLong())
            val bedH = if (i % 2 == 0) 11 else 12
            val start = d.atTime(bedH, 30).atZone(zone).toInstant().toEpochMilli()
            // Wake at 18:15 vs 19:15 so both cross 18:00 boundary symmetrically around 18:45.
            val wakeMinTotal = if (i % 2 == 0) 18 * 60 + 15 else 19 * 60 + 15
            val end = d.atTime(wakeMinTotal / 60, wakeMinTotal % 60).atZone(zone).toInstant().toEpochMilli()
            SleepBout(start, end, end - start, 0L, 0, listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)), SleepPrecision.EXACT)
        }
        val days = SleepAnalyzer.groupByDay(bouts, zone)
        val baseline = SleepAnalyzer.baseline(days, days.last().day, zone)!!
        assertEquals(12 * 60, baseline.medianBedtimeMinute)
        assertEquals(18 * 60 + 45, baseline.medianWakeMinute)
        assertTrue(baseline.bedtimeSpreadMinutes in 40..50)
        assertTrue(baseline.wakeSpreadMinutes in 40..50)
    }

    @Test
    fun sriComputesMinuteLevel24HourAgreementAndRequiresFivePairs() {
        val baseDate = LocalDate.of(2026, 9, 10)
        fun daysFor(offsetsHours: List<Double>): List<SleepDay> {
            val bouts = offsetsHours.mapIndexed { i, shiftH ->
                val d = baseDate.plusDays(i.toLong())
                val shiftMin = (shiftH * 60).roundToInt()
                val start = d.minusDays(1).atTime(23, 0).plusMinutes(shiftMin.toLong()).atZone(zone).toInstant().toEpochMilli()
                val end = start + 8 * hour
                SleepBout(start, end, 8 * hour, 0L, 0, listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)), SleepPrecision.EXACT)
            }
            return SleepAnalyzer.groupByDay(bouts, zone)
        }
        // Only 5 nights -> 4 pairs -> null.
        val tooFew = daysFor(listOf(0.0, 0.0, 0.0, 0.0, 0.0))
        assertNull(SleepAnalyzer.sri(tooFew, tooFew.last().day, zone))

        // Identical 6 nights -> 5 pairs -> SRI 100.
        val steady = daysFor(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        assertEquals(100, SleepAnalyzer.sri(steady, steady.last().day, zone))

        // Alternating 4-hour shifts -> 8h non-overlapping per 24h -> matchRate = (24 - 8 - 0?) wait: 16/24 - wait 4h shift = 8h mismatch/24h = 16/24 => 200*(16/24)-100 = 33.
        val erratic = daysFor(listOf(0.0, 4.0, 0.0, 4.0, 0.0, 4.0))
        val erraticSri = SleepAnalyzer.sri(erratic, erratic.last().day, zone)!!
        assertTrue("Expected low SRI for 4h alternating shifts, got $erraticSri", erraticSri in 30..36)
    }

    @Test
    fun sub5MinuteWakeGapsContributeToWasoButNotAwakeningCount() {
        val bed = ts(2026, 9, 25, 23, 0)
        val changes = listOf(
            ActivityChange(bed, WatchActivity.ASLEEP),
            // 4-minute micro-arousal (<= 5 min)
            ActivityChange(bed + 2 * hour, WatchActivity.PASSIVE),
            ActivityChange(bed + 2 * hour + 4 * min, WatchActivity.ASLEEP),
            // 6-minute awakening (> 5 min)
            ActivityChange(bed + 4 * hour, WatchActivity.PASSIVE),
            ActivityChange(bed + 4 * hour + 6 * min, WatchActivity.ASLEEP),
            ActivityChange(bed + 8 * hour, WatchActivity.PASSIVE)
        )
        val bout = SleepAnalyzer.extractBouts(changes, nowMs = bed + 9 * hour).single()
        assertEquals(10 * min, bout.awakeMs)
        assertEquals(1, bout.wakeupCount)
        assertEquals(5, bout.segments.size)
    }

    @Test
    fun ignoresClockScheduleSleepMinutesWithoutOrAfterActivityChanges() {
        val histMinutes = (0..60 step 10).map { offset ->
            HrMinute(ts(2026, 9, 24, 1, 0) + offset * min, 54, 52, 56, activity = HrContext.SLEEP)
        }
        val futureMinutes = (0..60 step 10).map { offset ->
            HrMinute(ts(2026, 9, 28, 1, 0) + offset * min, 55, 53, 57, activity = HrContext.SLEEP)
        }
        // Empty activity_changes (e.g. ACTIVITY_RECOGNITION denied) must never fabricate sleep bouts.
        assertTrue(SleepAnalyzer.extractBouts(emptyList(), histMinutes + futureMinutes, ts(2026, 9, 28, 12, 0)).isEmpty())

        // With exact transitions present, only minutes strictly before coverageMin fall back to APPROXIMATE;
        // minutes after the latest ActivityChange (e.g. permission revoked later) do not.
        val changes = listOf(
            ActivityChange(ts(2026, 9, 25, 23, 0), WatchActivity.ASLEEP),
            ActivityChange(ts(2026, 9, 26, 6, 30), WatchActivity.PASSIVE)
        )
        val bouts = SleepAnalyzer.extractBouts(changes, histMinutes + futureMinutes, ts(2026, 9, 28, 12, 0))
        assertEquals(2, bouts.size)
        assertEquals(SleepPrecision.APPROXIMATE, bouts[0].precision)
        assertEquals(SleepPrecision.EXACT, bouts[1].precision)
    }

    @Test
    fun olderJsonWithoutActivitiesOrSleepGoalDecodesWithDefaults() {
        val oldBatch = Protocol.json.decodeFromString<HrBatch>("""{"id":"b1","minutes":[]}""")
        assertTrue(oldBatch.activities.isEmpty())
        val oldSettings = Protocol.json.decodeFromString<MonitorSettings>("""{"heartMonitoring":true}""")
        assertEquals(8 * 60, oldSettings.sleepGoalMinutes)
    }

    @Test
    fun closedAsleepOver16hIsCappedToNonSleepMinuteOrDropped() {
        val bed = ts(2026, 9, 24, 23, 0)
        val wakeByHr = ts(2026, 9, 25, 7, 0)
        // Closed transition delayed 40 hours (e.g. missed wake event), with passive HR showing REST at 07:00.
        val corroborated = listOf(
            ActivityChange(bed, WatchActivity.ASLEEP),
            ActivityChange(bed + 40 * hour, WatchActivity.PASSIVE)
        )
        val minutes = listOf(
            HrMinute(wakeByHr, 68, 65, 72, activity = HrContext.REST)
        )
        val capped = SleepAnalyzer.extractBouts(corroborated, hrMinutes = minutes, nowMs = bed + 42 * hour)
        assertEquals(1, capped.size)
        assertEquals(wakeByHr, capped.single().endMs)
        assertEquals(8 * hour, capped.single().asleepMs)

        // Uncorroborated > 16h closed interval is discarded rather than creating a multi-day bout.
        val uncorroborated = SleepAnalyzer.extractBouts(corroborated, hrMinutes = emptyList(), nowMs = bed + 42 * hour)
        assertTrue(uncorroborated.isEmpty())
    }

    @Test
    fun sriRemainsConsistentAcrossSpringForwardAndFallBackDst() {
        val ny = java.time.ZoneId.of("America/New_York")

        fun daysAcross(startDate: LocalDate, count: Int): List<SleepDay> = (0 until count).map { i ->
            val d = startDate.plusDays(i.toLong())
            val start = d.minusDays(1).atTime(23, 0).atZone(ny).toInstant().toEpochMilli()
            val end = d.atTime(7, 0).atZone(ny).toInstant().toEpochMilli()
            val bout = SleepBout(
                start,
                end,
                end - start,
                0L,
                0,
                listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)),
                SleepPrecision.EXACT
            )
            SleepDay(d.toEpochDay(), bout)
        }

        // Spring forward on 2026-03-08 (23h day): identical local 23:00->07:00 sleep must score 100.
        val springDays = daysAcross(LocalDate.of(2026, 3, 5), 6)
        assertEquals(100, SleepAnalyzer.sri(springDays, springDays.last().day, ny))

        // Fall back on 2026-11-01 (25h day): identical local 23:00->07:00 sleep must score 100.
        val fallDays = daysAcross(LocalDate.of(2026, 10, 29), 6)
        assertEquals(100, SleepAnalyzer.sri(fallDays, fallDays.last().day, ny))
    }

    @Test
    fun backdatedAsleepDoesNotPrematurelyCloseOnEarlyRestMinutes() {
        val asleepAt = ts(2026, 12, 7, 23, 14) - 1_000L
        val earlyRest = listOf(
            HrMinute(ts(2026, 12, 7, 23, 15), 60, 58, 62, activity = HrContext.REST),
            HrMinute(ts(2026, 12, 7, 23, 25), 58, 56, 60, activity = HrContext.REST)
        )
        // At 23:38 (> 20m min bout, inside the 45m backdate grace), early REST minutes must NOT collapse ASLEEP to 23:15.
        val midBackdate = SleepAnalyzer.extractBouts(
            listOf(ActivityChange(asleepAt, WatchActivity.ASLEEP)),
            hrMinutes = earlyRest,
            nowMs = ts(2026, 12, 7, 23, 38)
        )
        assertEquals(1, midBackdate.size)
        assertEquals(ts(2026, 12, 7, 23, 38), midBackdate.single().endMs)

        // Later at 06:21 after real SLEEP minutes arrive, the bout remains open until 06:21 (not 23:15).
        val sleepAndRest = earlyRest + listOf(
            HrMinute(ts(2026, 12, 7, 23, 35), 54, 52, 56, activity = HrContext.SLEEP),
            HrMinute(ts(2026, 12, 8, 6, 15), 55, 53, 57, activity = HrContext.SLEEP)
        )
        val morning = SleepAnalyzer.extractBouts(
            listOf(ActivityChange(asleepAt, WatchActivity.ASLEEP)),
            hrMinutes = sleepAndRest,
            nowMs = ts(2026, 12, 8, 6, 21)
        )
        assertEquals(1, morning.size)
        assertEquals(ts(2026, 12, 8, 6, 21), morning.single().endMs)
    }

    @Test
    fun stagedSleepSummaryFromStagesComputesCountsAwakeningsAndRoundTrips() {
        val epochMs = 30_000L
        val startMs = ts(2026, 12, 7, 23, 0)
        val day = SleepAnalyzer.dayOf(startMs + 8 * hour, zone)
        fun mk(idx: Int, stage: SleepStage) = SleepStageEpoch(
            epochStartMs = startMs + idx * epochMs,
            stage = stage,
            wakeProb = if (stage == SleepStage.WAKE) 0.8f else 0.05f,
            lightProb = if (stage == SleepStage.LIGHT) 0.8f else 0.05f,
            deepProb = if (stage == SleepStage.DEEP) 0.8f else 0.05f,
            remProb = if (stage == SleepStage.REM) 0.8f else 0.05f
        )
        val epochs = buildList {
            var i = 0
            repeat(4) { add(mk(i++, SleepStage.WAKE)) } // 2m leading wake -> not an interior awakening
            repeat(20) { add(mk(i++, SleepStage.LIGHT)) } // 10m
            repeat(2) { add(mk(i++, SleepStage.WAKE)) } // 1m micro-arousal (< 4 epochs) -> not counted
            repeat(20) { add(mk(i++, SleepStage.DEEP)) } // 10m
            repeat(6) { add(mk(i++, SleepStage.WAKE)) } // 3m interior awakening (>= 4 epochs) -> 1 wakeup
            repeat(20) { add(mk(i++, SleepStage.REM)) } // 10m
            repeat(4) { add(mk(i++, SleepStage.WAKE)) } // 2m trailing wake -> not an interior awakening
        }
        val endMs = startMs + epochs.size * epochMs
        val summary = StagedSleepSummary.fromStages(day, startMs, endMs, epochs)!!
        assertEquals(day, summary.day)
        assertEquals(30, summary.asleepMinutes)
        assertEquals(8, summary.awakeMinutes)
        assertEquals(1, summary.wakeupCount)
        assertEquals(10, summary.lightMinutes)
        assertEquals(10, summary.deepMinutes)
        assertEquals(10, summary.remMinutes)
        assertEquals(7, summary.segments.size)

        val roundTripped = Protocol.json.decodeFromString<StagedSleepSummary>(
            Protocol.json.encodeToString(StagedSleepSummary.serializer(), summary)
        )
        assertEquals(summary, roundTripped)
    }

    @Test
    fun effectiveEndMsUsesStagedWakeOnlyWhileAsleepIsOpenWithinMain() {
        val bed = ts(2026, 12, 7, 23, 0)
        val earlyWake = ts(2026, 12, 8, 6, 10)
        val nowMs = ts(2026, 12, 8, 6, 30)
        val openBout = SleepBout(
            bed,
            nowMs,
            nowMs - bed,
            0L,
            0,
            listOf(SleepSegment(bed, nowMs, SleepSegmentKind.ASLEEP)),
            SleepPrecision.EXACT
        )
        val openActs = listOf(ActivityChange(bed, WatchActivity.ASLEEP))
        assertEquals(earlyWake, SleepAnalyzer.effectiveEndMs(openBout, openActs, earlyWake))

        val closedActs = openActs + ActivityChange(ts(2026, 12, 8, 6, 15), WatchActivity.PASSIVE)
        assertEquals(nowMs, SleepAnalyzer.effectiveEndMs(openBout, closedActs, earlyWake))
    }

    @Test
    fun allWakeStagesReturnNullSummary() {
        val day = 20_797L
        val startMs = ts(2026, 12, 10, 13, 25)
        val epochMs = 30_000L
        val epochs = List(60) { i ->
            SleepStageEpoch(startMs + i * epochMs, SleepStage.WAKE, 1f, 0f, 0f, 0f)
        }
        assertNull(StagedSleepSummary.fromStages(day, startMs, startMs + 60 * epochMs, epochs))
    }

    @Test
    fun sleepBoutOngoingTracksOnlyUnclosedIntervalsWithoutWakeFallback() {
        val bed = ts(2026, 12, 11, 23, 0)
        val nowMs = ts(2026, 12, 12, 1, 0)
        val openActs = listOf(ActivityChange(bed, WatchActivity.ASLEEP))

        val drifting = SleepAnalyzer.extractBouts(openActs, emptyList(), nowMs).single()
        assertTrue(drifting.ongoing)

        val wakeMinute = HrMinute(bed + 45 * 60_000L, avgBpm = 68, minBpm = 65, maxBpm = 72, activity = HrContext.REST)
        val sleepMinute = HrMinute(bed + 20 * 60_000L, avgBpm = 56, minBpm = 54, maxBpm = 58, activity = HrContext.SLEEP)
        val fallbackClosed = SleepAnalyzer.extractBouts(openActs, listOf(sleepMinute, wakeMinute), nowMs).single()
        assertFalse(fallbackClosed.ongoing)
        assertEquals(wakeMinute.minuteStartMs, fallbackClosed.endMs)

        val closedActs = openActs + ActivityChange(ts(2026, 12, 12, 0, 30), WatchActivity.PASSIVE)
        val closed = SleepAnalyzer.extractBouts(closedActs, emptyList(), nowMs).single()
        assertFalse(closed.ongoing)
    }
}
