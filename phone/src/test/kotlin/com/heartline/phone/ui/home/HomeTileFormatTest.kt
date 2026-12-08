// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.home

import com.heartline.phone.data.BackgroundLatest
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.format.RecordFormatter
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.bp.BpEstimator
import com.heartline.shared.bp.CalibrationPoint
import com.heartline.shared.bp.PpgFeatures
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.sample.SyntheticPpg
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class HomeTileFormatTest {
    private val zone = ZoneOffset.UTC
    private val todayDate = LocalDate.of(2026, 9, 24)
    private val todayEpoch = todayDate.toEpochDay()
    private val formatter = RecordFormatter("Today", "Yesterday", zone = zone, locale = Locale.US) { todayDate }

    private fun at(dayEpoch: Long, hour: Int, minute: Int = 0): Long =
        dayEpoch * 86_400_000L + hour * 3_600_000L + minute * 60_000L

    @Test
    fun bpTilePopulatesCategoryPulseUncertaintyAndSuppressesWideCategory() {
        val nowMs = at(todayEpoch, 10)
        val calPoints = (1..3).map {
            CalibrationPoint(PpgFeatures.extract(SyntheticPpg.generate(20.0, 68.0, 0.45, seed = it), 100)!!, 120, 78, 68)
        }
        val calibration = BpCalibration("cal", nowMs - 2 * 86_400_000L, calPoints)

        val normalRec = HealthRecord(
            "bp1",
            RecordKind.BLOOD_PRESSURE,
            nowMs - 3_600_000L,
            20_000L,
            100,
            2000,
            RecordSummary.BloodPressure(118, 76, pulse = 64, uncertainty = 6),
        )
        val (tile, meta) = HomeTileFormat.bp(normalRec, calibration, formatter, nowMs)!!
        assertEquals("118/76", tile.value)
        assertEquals(BpCategory.NORMAL, meta.category)
        assertEquals(64, meta.pulse)
        assertEquals(6, meta.uncertainty)

        val wideRec = normalRec.copy(
            summary = RecordSummary.BloodPressure(135, 86, pulse = 70, uncertainty = BpEstimator.RANGE_ONLY_SD + 2),
        )
        val (_, wideMeta) = HomeTileFormat.bp(wideRec, calibration, formatter, nowMs)!!
        assertNull(wideMeta.category)
        assertEquals(BpEstimator.RANGE_ONLY_SD + 2, wideMeta.uncertainty)
    }

    @Test
    fun heartRateAndSpo2AndBodyAndStressMetadataArePopulated() {
        val minutes = (0..10).map { i ->
            HrMinute(at(todayEpoch, 8, i), avgBpm = 56 + i, minBpm = 54 + i, maxBpm = 60 + i, activity = HrContext.REST)
        }
        val (hrTile, hrMeta) = HomeTileFormat.heartRate(minutes.last(), minutes, unreadAlerts = 2, formatter)!!
        assertEquals("66", hrTile.value)
        assertEquals(2, hrMeta.unreadAlerts)
        assertEquals(57, hrMeta.restingBpm)
        assertEquals(54, hrMeta.minBpm)
        assertEquals(70, hrMeta.maxBpm)

        val spo2Samples = listOf(
            Spo2Sample(at(todayEpoch, 2), 96, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch, 3), 91, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch, 4), 95, HrContext.SLEEP),
        )
        val bg = BackgroundLatest(
            spo2 = spo2Samples.last(),
            stress = StressSample(at(todayEpoch, 9), rmssdMs = 54.0, bpm = 60, score = 26, context = HrContext.REST),
        )
        val (spo2Tile, spo2Meta) = HomeTileFormat.spo2(emptyList(), spo2Samples, null, bg, formatter, todayEpoch, zone)!!
        assertEquals("95", spo2Tile.value)
        assertEquals(91, spo2Meta.lastNightLow)
        assertEquals(true, spo2Meta.asleep)

        val bodyRec = HealthRecord(
            "b1",
            RecordKind.BODY_COMPOSITION,
            at(todayEpoch, 7),
            30_000L,
            0,
            0,
            RecordSummary.BodyComposition(21.4f, skeletalMuscleKg = 33.8f, bodyWaterKg = 40f, bmrKcal = 1600, weightKg = null),
        )
        val (_, bodyMeta) = HomeTileFormat.bodyComposition(listOf(bodyRec), profileWeightKg = 76.4f, formatter)!!
        assertEquals(76.4f, bodyMeta.weightKg!!, 0.01f)
        assertEquals(33.8f, bodyMeta.muscleKg!!, 0.01f)

        val (stressTile, stressMeta) = HomeTileFormat.stress(emptyList(), bg, formatter)!!
        assertEquals("26", stressTile.value)
        assertEquals(StressLevel.LOW, stressMeta.level)
        assertEquals(54, stressMeta.rmssdMs)
    }

    @Test
    fun temperatureTileShowsDeltaWhenLearnedAndLearningOtherwise() {
        val learningSamples = listOf(
            TempSample(at(todayEpoch, 2), 34.2f, 22f, HrContext.SLEEP, counted = true),
            TempSample(at(todayEpoch, 3), 34.4f, 22f, HrContext.SLEEP, counted = true),
        )
        val bgLearn = BackgroundLatest(temp = learningSamples.last())
        val (learnTile, learnMeta) = HomeTileFormat.temperature(emptyList(), learningSamples, null, bgLearn, formatter, todayEpoch, zone)!!
        assertEquals("34.4", learnTile.value)
        assertFalse(learnMeta.vsUsual)
        assertTrue(learnMeta.learning)

        val learnedSamples = buildList {
            for (d in (todayEpoch - 3)..(todayEpoch - 1)) {
                repeat(4) { k -> add(TempSample(at(d, 2, k * 15), 34.0f, 22f, HrContext.SLEEP, counted = true)) }
            }
            repeat(4) { k -> add(TempSample(at(todayEpoch, 2, k * 15), 34.6f, 22f, HrContext.SLEEP, counted = true)) }
        }
        val bgLearned = BackgroundLatest(temp = learnedSamples.last())
        val (deltaTile, deltaMeta) = HomeTileFormat.temperature(emptyList(), learnedSamples, null, bgLearned, formatter, todayEpoch, zone)!!
        assertEquals("+0.6", deltaTile.value)
        assertTrue(deltaMeta.vsUsual)
        assertFalse(deltaMeta.learning)
    }

    @Test
    fun sleepTileReconcilesWithStagedEpochs() {
        val bedMs = at(todayEpoch - 1, 23, 0)
        val wakeMs = at(todayEpoch, 6, 0)
        val activities = listOf(
            ActivityChange(bedMs, WatchActivity.ASLEEP),
            ActivityChange(wakeMs, WatchActivity.PASSIVE),
        )
        val minutes = (0 until 420).map { m ->
            HrMinute(bedMs + m * 60_000L, 54, 52, 56, activity = HrContext.SLEEP)
        }
        // 840 epochs (7h), with 20 Wake epochs (10m) and 820 asleep epochs (410m = 6h 50m).
        val epochs = (0 until 840).map { i ->
            val stage = when {
                i < 100 -> SleepStage.LIGHT
                i < 220 -> SleepStage.DEEP
                i < 240 -> SleepStage.WAKE
                i < 420 -> SleepStage.REM
                else -> SleepStage.LIGHT
            }
            SleepStageEpoch(bedMs + i * 30_000L, stage, 0.1f, 0.7f, 0.1f, 0.1f)
        }
        val (tile, meta) = HomeTileFormat.sleep(
            activities,
            minutes,
            mapOf(todayEpoch to epochs),
            formatter,
            nowMs = at(todayEpoch, 9),
            zone = zone,
        )!!
        assertEquals("6h 50m", tile.value)
        assertNotNull(meta)
        assertEquals(60, meta!!.deepMinutes)
        assertEquals(260, meta.lightMinutes)
        assertEquals(90, meta.remMinutes)
        assertEquals(10, meta.wakeMinutes)
    }

    @Test
    fun sleepTileUsesStagedWakeTimeWhileAsleepIsOpen() {
        val bedMs = at(todayEpoch - 1, 23, 0)
        val earlyWakeMs = at(todayEpoch, 6, 10)
        val nowMs = at(todayEpoch, 6, 30)
        val activities = listOf(ActivityChange(bedMs, WatchActivity.ASLEEP))
        val epochs = (0 until 860).map { i ->
            SleepStageEpoch(bedMs + i * 30_000L, SleepStage.LIGHT, 0.05f, 0.8f, 0.1f, 0.05f)
        }
        val (tile, _) = HomeTileFormat.sleep(
            activities,
            emptyList(),
            mapOf(todayEpoch to epochs),
            formatter,
            nowMs = nowMs,
            zone = zone,
        )!!
        assertEquals(earlyWakeMs, bedMs + 860 * 30_000L)
        assertEquals("7h 10m", tile.value)
        assertEquals("${formatter.time(bedMs)}–${formatter.time(earlyWakeMs)}", tile.detail)
    }
}
