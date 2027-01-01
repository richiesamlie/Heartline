// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import com.heartline.phone.data.HealthRecord
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sleep.SleepBout
import com.heartline.shared.sleep.SleepDay
import com.heartline.shared.sleep.SleepPrecision
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectMapperTest {
    private val zone = ZoneOffset.UTC
    private val baseMs = 1_760_000_000_000L

    @Test
    fun mapsSpotRecordsAndVersionsRefinedBloodPressure() {
        val hr = HealthRecord("hr-1", RecordKind.HEART_RATE, baseMs, 30_000L, 1, 30, RecordSummary.HeartRate(72, 68, 76, 30))
        val hrMapped = HealthConnectMapper.fromRecord(hr, zone).single() as HeartRateRecord
        assertEquals("hl:rec:hr:hr-1", hrMapped.metadata.clientRecordId)
        assertEquals(72L, hrMapped.samples.single().beatsPerMinute)

        val bpWatch = HealthRecord("bp-1", RecordKind.BLOOD_PRESSURE, baseMs, 20_000L, 100, 2000, RecordSummary.BloodPressure(122, 78, 70))
        val bpWatchMapped = HealthConnectMapper.fromRecord(bpWatch, zone).single() as BloodPressureRecord
        assertEquals(1L, bpWatchMapped.metadata.clientRecordVersion)
        assertEquals(122.0, bpWatchMapped.systolic.inMillimetersOfMercury, 0.01)
        assertEquals(78.0, bpWatchMapped.diastolic.inMillimetersOfMercury, 0.01)

        val bpRefined = bpWatch.copy(summary = RecordSummary.BloodPressure(126, 80, 70, watchSystolic = 122, watchDiastolic = 78))
        val bpRefinedMapped = HealthConnectMapper.fromRecord(bpRefined, zone).single() as BloodPressureRecord
        assertEquals(2L, bpRefinedMapped.metadata.clientRecordVersion)

        val bpInvalid = bpWatch.copy(summary = RecordSummary.BloodPressure(80, 90, 70))
        assertTrue(HealthConnectMapper.fromRecord(bpInvalid, zone).isEmpty())

        val bpAtMax = bpWatch.copy(id = "bp-max", summary = RecordSummary.BloodPressure(200, 120, 70))
        val bpAtMaxMapped = HealthConnectMapper.fromRecord(bpAtMax, zone).single() as BloodPressureRecord
        assertEquals(200.0, bpAtMaxMapped.systolic.inMillimetersOfMercury, 0.01)

        val bpOverMax = bpWatch.copy(id = "bp-over", summary = RecordSummary.BloodPressure(201, 120, 70))
        assertTrue(HealthConnectMapper.fromRecord(bpOverMax, zone).isEmpty())

        val spo2Low = HealthRecord("s-low", RecordKind.SPO2, baseMs, 10_000L, 1, 10, RecordSummary.Spo2(95, 70, lowConfidence = true))
        assertTrue(HealthConnectMapper.fromRecord(spo2Low, zone).isEmpty())
        val spo2Ok = HealthRecord("s-ok", RecordKind.SPO2, baseMs, 10_000L, 1, 10, RecordSummary.Spo2(98, 70, lowConfidence = false))
        assertEquals(98.0, (HealthConnectMapper.fromRecord(spo2Ok, zone).single() as OxygenSaturationRecord).percentage.value, 0.01)

        val temp = HealthRecord("t-1", RecordKind.SKIN_TEMPERATURE, baseMs, 10_000L, 1, 10, RecordSummary.SkinTemperature(33.4f, 22.0f))
        val tempMapped = HealthConnectMapper.fromRecord(temp, zone).single() as SkinTemperatureRecord
        assertEquals(33.4, tempMapped.baseline!!.inCelsius, 0.01)
        assertEquals(SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST, tempMapped.measurementLocation)

        val stress = HealthRecord("st-1", RecordKind.STRESS, baseMs, 60_000L, 1, 60, RecordSummary.Stress(40, 48.5))
        val stressMapped = HealthConnectMapper.fromRecord(stress, zone).single() as HeartRateVariabilityRmssdRecord
        assertEquals(48.5, stressMapped.heartRateVariabilityMillis, 0.01)

        val ecg = HealthRecord("e-1", RecordKind.ECG, baseMs, 30_000L, 500, 15_000, RecordSummary.Ecg(70, EcgResult.SINUS_RHYTHM, 0f))
        assertTrue(HealthConnectMapper.fromRecord(ecg, zone).isEmpty())
    }

    @Test
    fun mapsReliableBodyCompositionAndInverseClientIds() {
        val good = HealthRecord(
            id = "bc-1",
            kind = RecordKind.BODY_COMPOSITION,
            startedAtMs = baseMs,
            durationMs = 5_000L,
            sampleRateHz = 1,
            sampleCount = 1,
            summary = RecordSummary.BodyComposition(
                bodyFatPercent = 18.5f,
                skeletalMuscleKg = 31.2f,
                bodyWaterKg = 41.0f,
                bmrKcal = 1650,
                weightKg = 70.0f,
                heightCm = 175.0f,
                fatFreeMassKg = 57.0f,
            ),
        )
        val mapped = HealthConnectMapper.fromRecord(good, zone)
        val idMap = HealthConnectMapper.clientRecordIdsForRecord(good)
        assertEquals(6, mapped.size)
        assertTrue(mapped.any { it is BodyFatRecord && it.metadata.clientRecordId == "hl:rec:bf:bc-1" })
        assertTrue(mapped.any { it is WeightRecord && it.metadata.clientRecordId == "hl:rec:wt:bc-1" })
        assertTrue(mapped.any { it is HeightRecord && it.metadata.clientRecordId == "hl:rec:ht:bc-1" })
        assertTrue(mapped.any { it is BodyWaterMassRecord && it.metadata.clientRecordId == "hl:rec:bw:bc-1" })
        assertTrue(mapped.any { it is LeanBodyMassRecord && it.metadata.clientRecordId == "hl:rec:lbm:bc-1" })
        assertTrue(mapped.any { it is BasalMetabolicRateRecord && it.metadata.clientRecordId == "hl:rec:bmr:bc-1" })
        mapped.forEach { rec ->
            assertTrue("missing inverse id for ${rec::class}", idMap[rec::class]?.contains(rec.metadata.clientRecordId) == true)
        }

        val unreliable = good.copy(
            id = "bc-bad",
            summary = RecordSummary.BodyComposition(
                bodyFatPercent = 2.9f,
                skeletalMuscleKg = null,
                bodyWaterKg = null,
                bmrKcal = null,
                weightKg = 70f,
                bodyFatMassKg = 2.0f,
            ),
        )
        assertTrue(HealthConnectMapper.fromRecord(unreliable, zone).isEmpty())
    }

    @Test
    fun mapsHourlyBackgroundHeartRateSkipsZeroStepsAndFiltersSpo2() {
        val hourBucket = baseMs / 3_600_000L
        val m0 = hourBucket * 3_600_000L
        val minutes = listOf(
            HrMinute(m0, avgBpm = 62, minBpm = 60, maxBpm = 65, rmssdMs = 52.0, steps = 0),
            HrMinute(m0 + 60_000L, avgBpm = 64, minBpm = 61, maxBpm = 68, steps = 0),
        )
        val noSteps = HealthConnectMapper.fromHrHour(hourBucket, minutes, zone)
        assertTrue(noSteps.any { it is HeartRateRecord && it.samples.size == 2 })
        assertTrue(noSteps.none { it is StepsRecord })
        assertTrue(noSteps.any { it is HeartRateVariabilityRmssdRecord })

        val withSteps = HealthConnectMapper.fromHrHour(
            hourBucket,
            minutes + HrMinute(m0 + 120_000L, avgBpm = 90, minBpm = 80, maxBpm = 100, steps = 45),
            zone,
        )
        val steps = withSteps.filterIsInstance<StepsRecord>().single()
        assertEquals(45L, steps.count)

        val stress = listOf(
            StressSample(m0 + 5_000L, 42.0, 65, 30, HrContext.REST),
            StressSample(m0 + 40_000L, 44.0, 64, 28, HrContext.REST),
        )
        assertEquals(1, HealthConnectMapper.fromStressSamples(stress, zone).size)

        val spo2 = listOf(
            Spo2Sample(m0, 97, HrContext.SLEEP, lowConfidence = false),
            Spo2Sample(m0 + 60_000L, 88, HrContext.REST, lowConfidence = true),
        )
        assertEquals(1, HealthConnectMapper.fromSpo2Samples(spo2, zone).size)

        val temp = HealthConnectMapper.fromTempDay(
            dayBucket = 20_000L,
            samples = listOf(
                TempSample(m0, 33.0f, 22.0f, HrContext.SLEEP),
                TempSample(m0 + 60_000L, 33.5f, 22.0f, HrContext.SLEEP),
            ),
            baselineC = 33.0,
            zone = zone,
        )
        assertNotNull(temp)
        assertEquals(2, temp!!.deltas.size)
        assertEquals(0.5, temp.deltas.last().delta.inCelsius, 0.01)
        assertTrue(temp.deltas.last().time.isBefore(temp.endTime))
    }

    @Test
    fun deduplicateCollapsesOverlappingHrvAndKeepsHighestVersion() {
        val minuteMs = (baseMs / 60_000L) * 60_000L
        val hourBucket = minuteMs / 3_600_000L
        val fromHr = HealthConnectMapper.fromHrHour(
            hourBucket,
            listOf(HrMinute(minuteMs, avgBpm = 62, minBpm = 60, maxBpm = 65, rmssdMs = 52.0)),
            zone,
        ).filterIsInstance<HeartRateVariabilityRmssdRecord>()
        val fromStress = HealthConnectMapper.fromStressSamples(
            listOf(StressSample(minuteMs + 5_000L, 48.0, 62, 30, HrContext.REST)),
            zone,
        ).filterIsInstance<HeartRateVariabilityRmssdRecord>()

        val dedupedHrv = HealthConnectMapper.deduplicate(fromHr + fromStress)
            .filterIsInstance<HeartRateVariabilityRmssdRecord>()
        assertEquals(1, dedupedHrv.size)
        assertEquals("hl:bg:hrv:$minuteMs", dedupedHrv.single().metadata.clientRecordId)
        assertEquals(48.0, dedupedHrv.single().heartRateVariabilityMillis, 0.01)

        val bpV1 = HealthConnectMapper.fromRecord(
            HealthRecord("bp-dup", RecordKind.BLOOD_PRESSURE, baseMs, 20_000L, 100, 2000, RecordSummary.BloodPressure(122, 78, 70)),
            zone,
        )
        val bpV2 = HealthConnectMapper.fromRecord(
            HealthRecord("bp-dup", RecordKind.BLOOD_PRESSURE, baseMs, 20_000L, 100, 2000, RecordSummary.BloodPressure(126, 80, 70, watchSystolic = 122, watchDiastolic = 78)),
            zone,
        )
        val dedupedBp = HealthConnectMapper.deduplicate(bpV2 + bpV1)
            .filterIsInstance<BloodPressureRecord>()
        assertEquals(1, dedupedBp.size)
        assertEquals(2L, dedupedBp.single().metadata.clientRecordVersion)
        assertEquals(126.0, dedupedBp.single().systolic.inMillimetersOfMercury, 0.01)
    }

    @Test
    fun mapsSleepSessionsMergingMlStagesAndFallbackSegments() {
        val start = baseMs
        val end = baseMs + 6 * 30_000L
        val main = SleepBout(
            startMs = start,
            endMs = end,
            asleepMs = 5 * 30_000L,
            awakeMs = 30_000L,
            wakeupCount = 1,
            segments = listOf(
                SleepSegment(start, start + 3 * 30_000L, SleepSegmentKind.ASLEEP),
                SleepSegment(start + 3 * 30_000L, start + 4 * 30_000L, SleepSegmentKind.AWAKE),
                SleepSegment(start + 4 * 30_000L, end, SleepSegmentKind.ASLEEP),
            ),
            precision = SleepPrecision.EXACT,
        )
        val nap = SleepBout(
            startMs = end + 3_600_000L,
            endMs = end + 5_400_000L,
            asleepMs = 1_800_000L,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(end + 3_600_000L, end + 5_400_000L, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.APPROXIMATE,
        )
        val epochs = listOf(
            SleepStageEpoch(start - 30_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f),
            SleepStageEpoch(start, SleepStage.LIGHT, 0f, 1f, 0f, 0f),
            SleepStageEpoch(start + 30_000L, SleepStage.LIGHT, 0f, 1f, 0f, 0f),
            SleepStageEpoch(start + 60_000L, SleepStage.DEEP, 0f, 0f, 1f, 0f),
            SleepStageEpoch(start + 90_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f),
            SleepStageEpoch(start + 120_000L, SleepStage.REM, 0f, 0f, 0f, 1f),
            SleepStageEpoch(start + 150_000L, SleepStage.REM, 0f, 0f, 0f, 1f),
        )
        val mapped = HealthConnectMapper.fromSleepDay(SleepDay(20_000L, main, listOf(nap)), epochs, zone)
        assertEquals(2, mapped.size)

        val mainHc = mapped.first()
        assertEquals(4, mainHc.stages.size)
        assertEquals(SleepSessionRecord.STAGE_TYPE_LIGHT, mainHc.stages[0].stage)
        assertEquals(SleepSessionRecord.STAGE_TYPE_DEEP, mainHc.stages[1].stage)
        assertEquals(SleepSessionRecord.STAGE_TYPE_AWAKE, mainHc.stages[2].stage)
        assertEquals(SleepSessionRecord.STAGE_TYPE_REM, mainHc.stages[3].stage)
        assertEquals(start, mainHc.stages.first().startTime.toEpochMilli())
        assertEquals(end, mainHc.stages.last().endTime.toEpochMilli())
        assertTrue(mainHc.metadata.clientRecordVersion >= 2_000_000L)

        val napHc = mapped.last()
        assertEquals(1, napHc.stages.size)
        assertEquals(SleepSessionRecord.STAGE_TYPE_SLEEPING, napHc.stages.single().stage)
    }

    @Test
    fun omitsAllWakeSleepBoutWhileKeepingValidNap() {
        val start = baseMs
        val end = baseMs + 4 * 30_000L
        val main = SleepBout(
            startMs = start,
            endMs = end,
            asleepMs = 4 * 30_000L,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.EXACT,
        )
        val nap = SleepBout(
            startMs = end + 3_600_000L,
            endMs = end + 5_400_000L,
            asleepMs = 1_800_000L,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(end + 3_600_000L, end + 5_400_000L, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.APPROXIMATE,
        )
        val allWake = List(4) { i ->
            SleepStageEpoch(start + i * 30_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f)
        }
        assertTrue(HealthConnectMapper.fromSleepDay(SleepDay(20_797L, main, emptyList()), allWake, zone).isEmpty())

        val withNap = HealthConnectMapper.fromSleepDay(SleepDay(20_797L, main, listOf(nap)), allWake, zone)
        assertEquals(1, withNap.size)
        assertEquals(nap.startMs, withNap.single().startTime.toEpochMilli())
    }

    @Test
    fun ongoingSleepBoutsAreSkippedWithoutMlAndCappedWithEarlyWakeMl() {
        val start = baseMs
        val nowMs = baseMs + 10 * 30_000L
        val ongoing = SleepBout(
            startMs = start,
            endMs = nowMs,
            asleepMs = nowMs - start,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(start, nowMs, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.EXACT,
            ongoing = true,
        )
        assertTrue(HealthConnectMapper.fromSleepDay(SleepDay(20_797L, ongoing), emptyList(), zone).isEmpty())

        val earlyWakeEpochs = listOf(
            SleepStageEpoch(start, SleepStage.LIGHT, 0f, 1f, 0f, 0f),
            SleepStageEpoch(start + 30_000L, SleepStage.DEEP, 0f, 0f, 1f, 0f),
        )
        val mapped = HealthConnectMapper.fromSleepDay(SleepDay(20_797L, ongoing), earlyWakeEpochs, zone).single()
        assertEquals(start + 60_000L, mapped.endTime.toEpochMilli())
        assertEquals("hl:sleep:$start", mapped.metadata.clientRecordId)
    }

    @Test
    fun sleepIdIsStableAcrossDayBoundaryAndAllWakeClampsToBout() {
        val start = baseMs
        val end = baseMs + 4 * 30_000L
        val bout = SleepBout(
            startMs = start,
            endMs = end,
            asleepMs = end - start,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(start, end, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.EXACT,
        )
        val day1 = HealthConnectMapper.fromSleepDay(SleepDay(20_797L, bout), emptyList(), zone).single()
        val day2 = HealthConnectMapper.fromSleepDay(SleepDay(20_798L, bout), emptyList(), zone).single()
        assertEquals("hl:sleep:$start", day1.metadata.clientRecordId)
        assertEquals(day1.metadata.clientRecordId, day2.metadata.clientRecordId)
        assertEquals(HealthConnectMapper.fingerprint(day1), HealthConnectMapper.fingerprint(day2))

        val outsideOnlyWake = listOf(SleepStageEpoch(start - 60_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f))
        assertTrue(!HealthConnectMapper.isAllWakeStaged(bout, outsideOnlyWake))
        assertEquals(1, HealthConnectMapper.fromSleepDay(SleepDay(20_797L, bout), outsideOnlyWake, zone).size)

        val insideWake = listOf(SleepStageEpoch(start + 30_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f))
        assertTrue(HealthConnectMapper.isAllWakeStaged(bout, insideWake))
        assertTrue(HealthConnectMapper.fromSleepDay(SleepDay(20_797L, bout), insideWake, zone).isEmpty())
    }

    @Test
    fun fingerprintIgnoresVersionAndWithVersionRoundTripsAll13RecordTypes() {
        val hourBucket = baseMs / 3_600_000L
        val m0 = hourBucket * 3_600_000L
        val sleepStart = baseMs
        val sleepEnd = baseMs + 4 * 30_000L
        val sleepBout = SleepBout(
            startMs = sleepStart,
            endMs = sleepEnd,
            asleepMs = sleepEnd - sleepStart,
            awakeMs = 0L,
            wakeupCount = 0,
            segments = listOf(SleepSegment(sleepStart, sleepEnd, SleepSegmentKind.ASLEEP)),
            precision = SleepPrecision.EXACT,
        )
        val allTypes = buildList {
            addAll(HealthConnectMapper.fromRecord(HealthRecord("hr-1", RecordKind.HEART_RATE, baseMs, 30_000L, 1, 30, RecordSummary.HeartRate(72, 68, 76, 30)), zone))
            addAll(HealthConnectMapper.fromRecord(HealthRecord("bp-1", RecordKind.BLOOD_PRESSURE, baseMs, 20_000L, 100, 2000, RecordSummary.BloodPressure(122, 78, 70)), zone))
            addAll(HealthConnectMapper.fromRecord(HealthRecord("s-1", RecordKind.SPO2, baseMs, 10_000L, 1, 10, RecordSummary.Spo2(98, 70, false)), zone))
            addAll(HealthConnectMapper.fromRecord(HealthRecord("st-1", RecordKind.STRESS, baseMs, 60_000L, 1, 60, RecordSummary.Stress(40, 48.5)), zone))
            addAll(
                HealthConnectMapper.fromRecord(
                    HealthRecord(
                        "bc-1",
                        RecordKind.BODY_COMPOSITION,
                        baseMs,
                        5_000L,
                        1,
                        1,
                        RecordSummary.BodyComposition(18.5f, 31.2f, 41.0f, 1650, weightKg = 70.0f, heightCm = 175.0f, fatFreeMassKg = 57.0f),
                    ),
                    zone,
                ),
            )
            add(HealthConnectMapper.fromHrHour(hourBucket, listOf(HrMinute(m0, 62, 60, 65, steps = 45)), zone).filterIsInstance<StepsRecord>().single())
            add(HealthConnectMapper.fromTempDay(20_000L, listOf(TempSample(m0, 33.0f, 22.0f, HrContext.SLEEP)), baselineC = 33.0, zone = zone)!!)
            addAll(HealthConnectMapper.fromSleepDay(SleepDay(20_797L, sleepBout), emptyList(), zone))
        }
        assertEquals(13, allTypes.map { it::class }.toSet().size)

        allTypes.forEach { record ->
            val h1 = HealthConnectMapper.fingerprint(record)
            val bumped = HealthConnectMapper.withVersion(record, 1_790_000_000_123L)
            assertEquals("version must match for ${record::class.simpleName}", 1_790_000_000_123L, bumped.metadata.clientRecordVersion)
            assertEquals("recordingMethod changed for ${record::class.simpleName}", record.metadata.recordingMethod, bumped.metadata.recordingMethod)
            assertEquals("clientRecordId changed for ${record::class.simpleName}", record.metadata.clientRecordId, bumped.metadata.clientRecordId)
            assertEquals("device changed for ${record::class.simpleName}", record.metadata.device, bumped.metadata.device)
            assertEquals("fingerprint must ignore version for ${record::class.simpleName}", h1, HealthConnectMapper.fingerprint(bumped))
        }

        // Changing a semantic field (even with same stage count) changes the fingerprint.
        val lightEpochs = List(4) { i -> SleepStageEpoch(sleepStart + i * 30_000L, SleepStage.LIGHT, 0f, 1f, 0f, 0f) }
        val deepEpochs = List(4) { i -> SleepStageEpoch(sleepStart + i * 30_000L, SleepStage.DEEP, 0f, 0f, 1f, 0f) }
        val lightRec = HealthConnectMapper.fromSleepDay(SleepDay(20_797L, sleepBout), lightEpochs, zone).single()
        val deepRec = HealthConnectMapper.fromSleepDay(SleepDay(20_797L, sleepBout), deepEpochs, zone).single()
        assertTrue(HealthConnectMapper.fingerprint(lightRec) != HealthConnectMapper.fingerprint(deepRec))
    }
}
