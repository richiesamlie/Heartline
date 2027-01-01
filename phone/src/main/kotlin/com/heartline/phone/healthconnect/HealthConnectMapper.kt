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
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Pressure
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import com.heartline.phone.data.HealthRecord
import com.heartline.shared.body.BodyCompositionCheck
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sleep.SleepBout
import com.heartline.shared.sleep.SleepDay
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import kotlin.reflect.KClass

/** Pure, deterministic mapper from Heartline domain models to Android Health Connect records. */
object HealthConnectMapper {
    private val WATCH = Device(type = Device.TYPE_WATCH)
    private const val MIN_INTERVAL_MS = 1_000L
    private const val MINUTE_MS = 60_000L
    private const val STAGE_EPOCH_MS = 30_000L

    private const val MIN_HR_BPM = 1
    private const val MAX_HR_BPM = 300
    private const val MIN_HRV_MS = 1.0
    private const val MAX_HRV_MS = 200.0
    private const val MIN_SYS_MMHG = 20
    private const val MAX_SYS_MMHG = 200
    private const val MIN_DIA_MMHG = 10
    private const val MAX_DIA_MMHG = 180
    private const val MIN_TEMP_C = 10.0
    private const val MAX_TEMP_C = 50.0
    private const val MIN_TEMP_DELTA_C = -30.0
    private const val MAX_TEMP_DELTA_C = 30.0
    private const val MIN_WEIGHT_KG = 20.0
    private const val MAX_WEIGHT_KG = 350.0
    private const val MIN_HEIGHT_CM = 50.0
    private const val MAX_HEIGHT_CM = 260.0
    private const val MIN_BMR_KCAL = 100
    private const val MAX_BMR_KCAL = 10_000
    private const val MAX_STEPS_COUNT = 1_000_000L

    private fun offsetAt(zone: ZoneId, instant: Instant) = zone.rules.getOffset(instant)

    private fun activeMeta(id: String, version: Long = 1L): Metadata =
        Metadata.activelyRecorded(device = WATCH, clientRecordId = id, clientRecordVersion = version)

    private fun autoMeta(id: String, version: Long = 1L): Metadata =
        Metadata.autoRecorded(device = WATCH, clientRecordId = id, clientRecordVersion = version)

    fun fromRecord(record: HealthRecord, zone: ZoneId = ZoneId.systemDefault()): List<Record> {
        val start = Instant.ofEpochMilli(record.startedAtMs)
        val end = Instant.ofEpochMilli(record.startedAtMs + maxOf(record.durationMs, MIN_INTERVAL_MS))
        val startOffset = offsetAt(zone, start)
        val endOffset = offsetAt(zone, end)

        return when (val s = record.summary) {
            is RecordSummary.HeartRate -> {
                if (s.bpm !in MIN_HR_BPM..MAX_HR_BPM) return emptyList()
                val sampleTime = Instant.ofEpochMilli(record.startedAtMs + (record.durationMs.coerceAtLeast(0L) / 2L))
                    .coerceIn(start, end)
                listOf(
                    HeartRateRecord(
                        startTime = start,
                        startZoneOffset = startOffset,
                        endTime = end,
                        endZoneOffset = endOffset,
                        samples = listOf(HeartRateRecord.Sample(time = sampleTime, beatsPerMinute = s.bpm.toLong())),
                        metadata = activeMeta("hl:rec:hr:${record.id}"),
                    ),
                )
            }
            is RecordSummary.BloodPressure -> {
                if (s.systolic !in MIN_SYS_MMHG..MAX_SYS_MMHG ||
                    s.diastolic !in MIN_DIA_MMHG..MAX_DIA_MMHG ||
                    s.systolic <= s.diastolic
                ) {
                    return emptyList()
                }
                val version = if (s.watchSystolic != null) 2L else 1L
                listOf(
                    BloodPressureRecord(
                        time = start,
                        zoneOffset = startOffset,
                        systolic = Pressure.millimetersOfMercury(s.systolic.toDouble()),
                        diastolic = Pressure.millimetersOfMercury(s.diastolic.toDouble()),
                        bodyPosition = BloodPressureRecord.BODY_POSITION_UNKNOWN,
                        measurementLocation = BloodPressureRecord.MEASUREMENT_LOCATION_UNKNOWN,
                        metadata = activeMeta("hl:rec:bp:${record.id}", version = version),
                    ),
                )
            }
            is RecordSummary.Spo2 -> {
                if (s.lowConfidence || s.percent !in 1..100) return emptyList()
                listOf(
                    OxygenSaturationRecord(
                        time = start,
                        zoneOffset = startOffset,
                        percentage = Percentage(s.percent.toDouble()),
                        metadata = activeMeta("hl:rec:spo2:${record.id}"),
                    ),
                )
            }
            is RecordSummary.SkinTemperature -> {
                val c = s.skinCelsius.toDouble()
                if (!c.isFinite() || c !in MIN_TEMP_C..MAX_TEMP_C) return emptyList()
                listOf(
                    SkinTemperatureRecord(
                        startTime = start,
                        startZoneOffset = startOffset,
                        endTime = end,
                        endZoneOffset = endOffset,
                        deltas = listOf(SkinTemperatureRecord.Delta(start, TemperatureDelta.celsius(0.0))),
                        baseline = Temperature.celsius(c),
                        measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST,
                        metadata = activeMeta("hl:rec:temp:${record.id}"),
                    ),
                )
            }
            is RecordSummary.Stress -> {
                val rmssd = s.rmssdMs ?: return emptyList()
                if (!rmssd.isFinite() || rmssd !in MIN_HRV_MS..MAX_HRV_MS) return emptyList()
                listOf(
                    HeartRateVariabilityRmssdRecord(
                        time = start,
                        zoneOffset = startOffset,
                        heartRateVariabilityMillis = rmssd,
                        metadata = activeMeta("hl:rec:hrv:${record.id}"),
                    ),
                )
            }
            is RecordSummary.BodyComposition -> {
                if (BodyCompositionCheck.unreliable(s)) return emptyList()
                buildList {
                    val fat = s.bodyFatPercent.toDouble()
                    if (fat.isFinite() && fat in 0.0..100.0) {
                        add(
                            BodyFatRecord(
                                time = start,
                                zoneOffset = startOffset,
                                percentage = Percentage(fat),
                                metadata = activeMeta("hl:rec:bf:${record.id}"),
                            ),
                        )
                    }
                    s.weightKg?.toDouble()?.takeIf { it.isFinite() && it in MIN_WEIGHT_KG..MAX_WEIGHT_KG }?.let { kg ->
                        add(
                            WeightRecord(
                                time = start,
                                zoneOffset = startOffset,
                                weight = Mass.kilograms(kg),
                                metadata = activeMeta("hl:rec:wt:${record.id}"),
                            ),
                        )
                    }
                    s.heightCm?.toDouble()?.takeIf { it.isFinite() && it in MIN_HEIGHT_CM..MAX_HEIGHT_CM }?.let { cm ->
                        add(
                            HeightRecord(
                                time = start,
                                zoneOffset = startOffset,
                                height = Length.meters(cm / 100.0),
                                metadata = activeMeta("hl:rec:ht:${record.id}"),
                            ),
                        )
                    }
                    s.bodyWaterKg?.toDouble()?.takeIf { it.isFinite() && it > 0.0 && it <= MAX_WEIGHT_KG }?.let { kg ->
                        add(
                            BodyWaterMassRecord(
                                time = start,
                                zoneOffset = startOffset,
                                mass = Mass.kilograms(kg),
                                metadata = activeMeta("hl:rec:bw:${record.id}"),
                            ),
                        )
                    }
                    s.fatFreeMassKg?.toDouble()?.takeIf { it.isFinite() && it > 0.0 && it <= MAX_WEIGHT_KG }?.let { kg ->
                        add(
                            LeanBodyMassRecord(
                                time = start,
                                zoneOffset = startOffset,
                                mass = Mass.kilograms(kg),
                                metadata = activeMeta("hl:rec:lbm:${record.id}"),
                            ),
                        )
                    }
                    s.bmrKcal?.takeIf { it in MIN_BMR_KCAL..MAX_BMR_KCAL }?.let { kcal ->
                        add(
                            BasalMetabolicRateRecord(
                                time = start,
                                zoneOffset = startOffset,
                                basalMetabolicRate = Power.kilocaloriesPerDay(kcal.toDouble()),
                                metadata = activeMeta("hl:rec:bmr:${record.id}"),
                            ),
                        )
                    }
                }
            }
            is RecordSummary.Ecg -> emptyList()
        }
    }

    /** Exact inverse mapping of [fromRecord] clientRecordIds for single-record deletion. */
    fun clientRecordIdsForRecord(record: HealthRecord): Map<KClass<out Record>, List<String>> = when (record.summary) {
        is RecordSummary.HeartRate -> mapOf(HeartRateRecord::class to listOf("hl:rec:hr:${record.id}"))
        is RecordSummary.BloodPressure -> mapOf(BloodPressureRecord::class to listOf("hl:rec:bp:${record.id}"))
        is RecordSummary.Spo2 -> mapOf(OxygenSaturationRecord::class to listOf("hl:rec:spo2:${record.id}"))
        is RecordSummary.SkinTemperature -> mapOf(SkinTemperatureRecord::class to listOf("hl:rec:temp:${record.id}"))
        is RecordSummary.Stress -> mapOf(HeartRateVariabilityRmssdRecord::class to listOf("hl:rec:hrv:${record.id}"))
        is RecordSummary.BodyComposition -> mapOf(
            BodyFatRecord::class to listOf("hl:rec:bf:${record.id}"),
            WeightRecord::class to listOf("hl:rec:wt:${record.id}"),
            HeightRecord::class to listOf("hl:rec:ht:${record.id}"),
            BodyWaterMassRecord::class to listOf("hl:rec:bw:${record.id}"),
            LeanBodyMassRecord::class to listOf("hl:rec:lbm:${record.id}"),
            BasalMetabolicRateRecord::class to listOf("hl:rec:bmr:${record.id}"),
        )
        is RecordSummary.Ecg -> emptyMap()
    }

    fun fromHrHour(hourBucket: Long, minutes: List<HrMinute>, zone: ZoneId = ZoneId.systemDefault()): List<Record> {
        val sorted = minutes
            .groupBy { it.minuteStartMs }
            .values
            .map { group -> group.maxBy { it.sampleCount } }
            .sortedBy { it.minuteStartMs }
        if (sorted.isEmpty()) return emptyList()

        val out = mutableListOf<Record>()
        val validHr = sorted.filter { it.avgBpm in MIN_HR_BPM..MAX_HR_BPM }
        if (validHr.isNotEmpty()) {
            val start = Instant.ofEpochMilli(validHr.first().minuteStartMs)
            val end = Instant.ofEpochMilli(validHr.last().minuteStartMs + MINUTE_MS)
            val version = validHr.sumOf { it.sampleCount.toLong().coerceAtLeast(1L) } + validHr.size.toLong()
            out += HeartRateRecord(
                startTime = start,
                startZoneOffset = offsetAt(zone, start),
                endTime = end,
                endZoneOffset = offsetAt(zone, end),
                samples = validHr.map { m ->
                    HeartRateRecord.Sample(
                        time = Instant.ofEpochMilli(m.minuteStartMs),
                        beatsPerMinute = m.avgBpm.toLong(),
                    )
                },
                metadata = autoMeta("hl:bg:hr:$hourBucket", version = version),
            )
        }

        val totalSteps = sorted.sumOf { (it.steps ?: 0).coerceAtLeast(0).toLong() }
        if (totalSteps in 1L..MAX_STEPS_COUNT) {
            val start = Instant.ofEpochMilli(sorted.first().minuteStartMs)
            val end = Instant.ofEpochMilli(sorted.last().minuteStartMs + MINUTE_MS)
            out += StepsRecord(
                count = totalSteps,
                startTime = start,
                startZoneOffset = offsetAt(zone, start),
                endTime = end,
                endZoneOffset = offsetAt(zone, end),
                metadata = autoMeta("hl:bg:steps:$hourBucket", version = totalSteps),
            )
        }

        sorted.forEach { m ->
            val rmssd = m.rmssdMs ?: return@forEach
            if (rmssd.isFinite() && rmssd in MIN_HRV_MS..MAX_HRV_MS) {
                val t = Instant.ofEpochMilli(m.minuteStartMs)
                out += HeartRateVariabilityRmssdRecord(
                    time = t,
                    zoneOffset = offsetAt(zone, t),
                    heartRateVariabilityMillis = rmssd,
                    metadata = autoMeta("hl:bg:hrv:${m.minuteStartMs}"),
                )
            }
        }
        return out
    }

    fun fromStressSamples(samples: List<StressSample>, zone: ZoneId = ZoneId.systemDefault()): List<Record> {
        val byMinute = LinkedHashMap<Long, StressSample>()
        samples.sortedBy { it.tsMs }.forEach { sample ->
            if (!sample.rmssdMs.isFinite() || sample.rmssdMs !in MIN_HRV_MS..MAX_HRV_MS) return@forEach
            val minuteMs = (sample.tsMs / MINUTE_MS) * MINUTE_MS
            byMinute[minuteMs] = sample
        }
        return byMinute.map { (minuteMs, sample) ->
            val t = Instant.ofEpochMilli(minuteMs)
            HeartRateVariabilityRmssdRecord(
                time = t,
                zoneOffset = offsetAt(zone, t),
                heartRateVariabilityMillis = sample.rmssdMs,
                metadata = autoMeta("hl:bg:hrv:$minuteMs"),
            )
        }
    }

    fun fromSpo2Samples(samples: List<Spo2Sample>, zone: ZoneId = ZoneId.systemDefault()): List<Record> =
        samples
            .filter { !it.lowConfidence && it.percent in 1..100 }
            .distinctBy { it.tsMs }
            .map { s ->
                val t = Instant.ofEpochMilli(s.tsMs)
                OxygenSaturationRecord(
                    time = t,
                    zoneOffset = offsetAt(zone, t),
                    percentage = Percentage(s.percent.toDouble()),
                    metadata = autoMeta("hl:bg:spo2:${s.tsMs}"),
                )
            }

    fun fromTempDay(
        dayBucket: Long,
        samples: List<TempSample>,
        baselineC: Double? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): SkinTemperatureRecord? {
        val valid = samples
            .filter { it.skinC.isFinite() && it.skinC.toDouble() in MIN_TEMP_C..MAX_TEMP_C }
            .distinctBy { it.tsMs }
            .sortedBy { it.tsMs }
        if (valid.isEmpty()) return null

        val resolvedBaseline = baselineC?.takeIf { it.isFinite() && it in MIN_TEMP_C..MAX_TEMP_C }
            ?: valid.map { it.skinC.toDouble() }.sorted().let { it[it.size / 2] }
        val startMs = valid.first().tsMs
        val endMs = valid.last().tsMs + MIN_INTERVAL_MS
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(endMs)
        val deltas = valid.map { sample ->
            val delta = (sample.skinC.toDouble() - resolvedBaseline).coerceIn(MIN_TEMP_DELTA_C, MAX_TEMP_DELTA_C)
            SkinTemperatureRecord.Delta(
                time = Instant.ofEpochMilli(sample.tsMs),
                delta = TemperatureDelta.celsius(delta),
            )
        }
        return SkinTemperatureRecord(
            startTime = start,
            startZoneOffset = offsetAt(zone, start),
            endTime = end,
            endZoneOffset = offsetAt(zone, end),
            deltas = deltas,
            baseline = Temperature.celsius(resolvedBaseline),
            measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST,
            metadata = autoMeta("hl:bg:temp:$dayBucket", version = valid.size.toLong()),
        )
    }

    /** Deduplicates records by (type, clientRecordId), keeping the highest clientRecordVersion (last wins on tie). */
    fun deduplicate(records: List<Record>): List<Record> {
        val byKey = LinkedHashMap<Pair<KClass<out Record>, String>, Record>()
        val unkeyed = mutableListOf<Record>()
        for (record in records) {
            val id = record.metadata.clientRecordId
            if (id == null) {
                unkeyed += record
            } else {
                val key = record::class to id
                val prev = byKey[key]
                if (prev == null || record.metadata.clientRecordVersion >= prev.metadata.clientRecordVersion) {
                    byKey[key] = record
                }
            }
        }
        return unkeyed + byKey.values
    }

    fun fromSleepDay(
        day: SleepDay,
        stageEpochs: List<SleepStageEpoch> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<SleepSessionRecord> {
        val out = mutableListOf<SleepSessionRecord>()
        day.main?.let { main ->
            mapBout(main, stageEpochs, zone)?.let { out += it }
        }
        day.naps.forEach { nap ->
            mapBout(nap, emptyList(), zone)?.let { out += it }
        }
        return out
    }

    fun clientRecordIdForSleepBout(startMs: Long): String = "hl:sleep:$startMs"

    fun legacyClientRecordIdForSleepBout(dayEpoch: Long, startMs: Long): String = "hl:sleep:$dayEpoch:$startMs"

    /** True when at least one ML stage epoch overlaps [bout] and every clamped epoch is [SleepStage.WAKE]. */
    fun isAllWakeStaged(bout: SleepBout, stageEpochs: List<SleepStageEpoch>): Boolean {
        val clamped = clampMlEpochs(bout.startMs, bout.endMs, stageEpochs)
        return clamped.isNotEmpty() && clamped.all { it.third == SleepStage.WAKE }
    }

    /** Stable sync-state key combining record class and clientRecordId, or null for unkeyed records. */
    fun syncKey(record: Record): String? = record.metadata.clientRecordId?.let { "${record::class.simpleName}:$it" }

    /** Deterministic content digest over all semantic record fields, excluding clientRecordVersion. */
    fun fingerprint(record: Record): String {
        val sb = StringBuilder(256)
        sb.append(record::class.simpleName).append('|')
        sb.append(record.metadata.clientRecordId.orEmpty()).append('|')
        sb.append(record.metadata.recordingMethod).append('|')
        sb.append(record.metadata.device?.type ?: -1).append('|')
        when (record) {
            is HeartRateRecord -> {
                sb.append(record.startTime.toEpochMilli()).append('|')
                sb.append(record.startZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.endTime.toEpochMilli()).append('|')
                sb.append(record.endZoneOffset?.totalSeconds ?: 0).append('|')
                record.samples.forEach { s ->
                    sb.append(s.time.toEpochMilli()).append(':').append(s.beatsPerMinute).append(',')
                }
            }
            is BloodPressureRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.systolic.inMillimetersOfMercury.toRawBits()).append('|')
                sb.append(record.diastolic.inMillimetersOfMercury.toRawBits()).append('|')
                sb.append(record.bodyPosition).append('|')
                sb.append(record.measurementLocation)
            }
            is OxygenSaturationRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.percentage.value.toRawBits())
            }
            is SkinTemperatureRecord -> {
                sb.append(record.startTime.toEpochMilli()).append('|')
                sb.append(record.startZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.endTime.toEpochMilli()).append('|')
                sb.append(record.endZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.baseline?.inCelsius?.toRawBits() ?: 0L).append('|')
                sb.append(record.measurementLocation).append('|')
                record.deltas.forEach { d ->
                    sb.append(d.time.toEpochMilli()).append(':').append(d.delta.inCelsius.toRawBits()).append(',')
                }
            }
            is HeartRateVariabilityRmssdRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.heartRateVariabilityMillis.toRawBits())
            }
            is BodyFatRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.percentage.value.toRawBits())
            }
            is WeightRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.weight.inKilograms.toRawBits())
            }
            is HeightRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.height.inMeters.toRawBits())
            }
            is BodyWaterMassRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.mass.inKilograms.toRawBits())
            }
            is LeanBodyMassRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.mass.inKilograms.toRawBits())
            }
            is BasalMetabolicRateRecord -> {
                sb.append(record.time.toEpochMilli()).append('|')
                sb.append(record.zoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.basalMetabolicRate.inKilocaloriesPerDay.toRawBits())
            }
            is StepsRecord -> {
                sb.append(record.startTime.toEpochMilli()).append('|')
                sb.append(record.startZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.endTime.toEpochMilli()).append('|')
                sb.append(record.endZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.count)
            }
            is SleepSessionRecord -> {
                sb.append(record.startTime.toEpochMilli()).append('|')
                sb.append(record.startZoneOffset?.totalSeconds ?: 0).append('|')
                sb.append(record.endTime.toEpochMilli()).append('|')
                sb.append(record.endZoneOffset?.totalSeconds ?: 0).append('|')
                record.stages.forEach { s ->
                    sb.append(s.startTime.toEpochMilli()).append('-')
                        .append(s.endTime.toEpochMilli()).append(':')
                        .append(s.stage).append(',')
                }
            }
            else -> throw IllegalArgumentException("Unsupported Health Connect record type: ${record::class.qualifiedName}")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray(Charsets.UTF_8))
        val hex = CharArray(32)
        val digits = "0123456789abcdef"
        for (i in 0 until 16) {
            val b = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0F]
        }
        return String(hex)
    }

    /** Returns a copy of [record] with [version] as `clientRecordVersion`, preserving payload and metadata. */
    fun withVersion(record: Record, version: Long): Record {
        val id = record.metadata.clientRecordId ?: return record
        val device = record.metadata.device ?: WATCH
        val metadata = if (record.metadata.recordingMethod == Metadata.RECORDING_METHOD_ACTIVELY_RECORDED) {
            Metadata.activelyRecorded(device = device, clientRecordId = id, clientRecordVersion = version)
        } else {
            Metadata.autoRecorded(device = device, clientRecordId = id, clientRecordVersion = version)
        }
        return when (record) {
            is HeartRateRecord -> HeartRateRecord(
                startTime = record.startTime,
                startZoneOffset = record.startZoneOffset,
                endTime = record.endTime,
                endZoneOffset = record.endZoneOffset,
                samples = record.samples,
                metadata = metadata,
            )
            is BloodPressureRecord -> BloodPressureRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                systolic = record.systolic,
                diastolic = record.diastolic,
                bodyPosition = record.bodyPosition,
                measurementLocation = record.measurementLocation,
                metadata = metadata,
            )
            is OxygenSaturationRecord -> OxygenSaturationRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                percentage = record.percentage,
                metadata = metadata,
            )
            is SkinTemperatureRecord -> SkinTemperatureRecord(
                startTime = record.startTime,
                startZoneOffset = record.startZoneOffset,
                endTime = record.endTime,
                endZoneOffset = record.endZoneOffset,
                deltas = record.deltas,
                baseline = record.baseline,
                measurementLocation = record.measurementLocation,
                metadata = metadata,
            )
            is HeartRateVariabilityRmssdRecord -> HeartRateVariabilityRmssdRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                heartRateVariabilityMillis = record.heartRateVariabilityMillis,
                metadata = metadata,
            )
            is BodyFatRecord -> BodyFatRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                percentage = record.percentage,
                metadata = metadata,
            )
            is WeightRecord -> WeightRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                weight = record.weight,
                metadata = metadata,
            )
            is HeightRecord -> HeightRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                height = record.height,
                metadata = metadata,
            )
            is BodyWaterMassRecord -> BodyWaterMassRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                mass = record.mass,
                metadata = metadata,
            )
            is LeanBodyMassRecord -> LeanBodyMassRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                mass = record.mass,
                metadata = metadata,
            )
            is BasalMetabolicRateRecord -> BasalMetabolicRateRecord(
                time = record.time,
                zoneOffset = record.zoneOffset,
                basalMetabolicRate = record.basalMetabolicRate,
                metadata = metadata,
            )
            is StepsRecord -> StepsRecord(
                count = record.count,
                startTime = record.startTime,
                startZoneOffset = record.startZoneOffset,
                endTime = record.endTime,
                endZoneOffset = record.endZoneOffset,
                metadata = metadata,
            )
            is SleepSessionRecord -> SleepSessionRecord(
                startTime = record.startTime,
                startZoneOffset = record.startZoneOffset,
                endTime = record.endTime,
                endZoneOffset = record.endZoneOffset,
                stages = record.stages,
                metadata = metadata,
            )
            else -> throw IllegalArgumentException("Unsupported Health Connect record type: ${record::class.qualifiedName}")
        }
    }

    private fun mapBout(
        bout: SleepBout,
        stageEpochs: List<SleepStageEpoch>,
        zone: ZoneId,
    ): SleepSessionRecord? {
        if (bout.endMs <= bout.startMs) return null
        val mlStages = buildMlStages(bout.startMs, bout.endMs, stageEpochs)
        val hasMlStages = mlStages.isNotEmpty()
        if (bout.ongoing && !hasMlStages) return null
        val start = Instant.ofEpochMilli(bout.startMs)
        val end = if (bout.ongoing && hasMlStages) {
            mlStages.last().endTime
        } else {
            Instant.ofEpochMilli(bout.endMs)
        }
        val stages = if (hasMlStages) mlStages else buildSegmentStages(bout)
        if (stages.none { it.stage != SleepSessionRecord.STAGE_TYPE_AWAKE }) return null
        val version = if (hasMlStages) {
            2_000_000L + stageEpochs.size.toLong()
        } else {
            1_000_000L + bout.segments.size.toLong()
        }
        return SleepSessionRecord(
            startTime = start,
            startZoneOffset = offsetAt(zone, start),
            endTime = end,
            endZoneOffset = offsetAt(zone, end),
            stages = stages,
            metadata = autoMeta(clientRecordIdForSleepBout(bout.startMs), version = version),
        )
    }

    private fun clampMlEpochs(
        boutStartMs: Long,
        boutEndMs: Long,
        epochs: List<SleepStageEpoch>,
    ): List<Triple<Long, Long, SleepStage>> = epochs
        .sortedBy { it.epochStartMs }
        .mapNotNull { ep ->
            val s = maxOf(ep.epochStartMs, boutStartMs)
            val e = minOf(ep.epochStartMs + STAGE_EPOCH_MS, boutEndMs)
            if (e <= s) null else Triple(s, e, ep.stage)
        }

    private fun buildMlStages(
        boutStartMs: Long,
        boutEndMs: Long,
        epochs: List<SleepStageEpoch>,
    ): List<SleepSessionRecord.Stage> {
        val clamped = clampMlEpochs(boutStartMs, boutEndMs, epochs)
        if (clamped.isEmpty()) return emptyList()

        val merged = mutableListOf<SleepSessionRecord.Stage>()
        var curStart = clamped.first().first
        var curEnd = clamped.first().second
        var curStage = clamped.first().third

        for (i in 1 until clamped.size) {
            val (s, e, stage) = clamped[i]
            if (s < curEnd) {
                val adjStart = curEnd
                if (e <= adjStart) continue
                if (stage == curStage) {
                    curEnd = e
                } else {
                    merged += SleepSessionRecord.Stage(
                        startTime = Instant.ofEpochMilli(curStart),
                        endTime = Instant.ofEpochMilli(curEnd),
                        stage = curStage.toHcStage(),
                    )
                    curStart = adjStart
                    curEnd = e
                    curStage = stage
                }
            } else if (s == curEnd && stage == curStage) {
                curEnd = e
            } else {
                merged += SleepSessionRecord.Stage(
                    startTime = Instant.ofEpochMilli(curStart),
                    endTime = Instant.ofEpochMilli(curEnd),
                    stage = curStage.toHcStage(),
                )
                curStart = s
                curEnd = e
                curStage = stage
            }
        }
        merged += SleepSessionRecord.Stage(
            startTime = Instant.ofEpochMilli(curStart),
            endTime = Instant.ofEpochMilli(curEnd),
            stage = curStage.toHcStage(),
        )
        return merged
    }

    private fun buildSegmentStages(bout: SleepBout): List<SleepSessionRecord.Stage> {
        val out = mutableListOf<SleepSessionRecord.Stage>()
        var cursor = bout.startMs
        for (seg in bout.segments.sortedBy { it.startMs }) {
            val s = maxOf(seg.startMs, cursor)
            val e = minOf(seg.endMs, bout.endMs)
            if (e <= s) continue
            val stage = when (seg.kind) {
                SleepSegmentKind.ASLEEP -> SleepSessionRecord.STAGE_TYPE_SLEEPING
                SleepSegmentKind.AWAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
            }
            out += SleepSessionRecord.Stage(
                startTime = Instant.ofEpochMilli(s),
                endTime = Instant.ofEpochMilli(e),
                stage = stage,
            )
            cursor = e
        }
        return out
    }

    private fun SleepStage.toHcStage(): Int = when (this) {
        SleepStage.WAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
        SleepStage.LIGHT -> SleepSessionRecord.STAGE_TYPE_LIGHT
        SleepStage.DEEP -> SleepSessionRecord.STAGE_TYPE_DEEP
        SleepStage.REM -> SleepSessionRecord.STAGE_TYPE_REM
    }
}
