// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.data.BackgroundLatest
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.summary.BackgroundReadings
import com.heartline.phone.summary.BackgroundVitals
import com.heartline.phone.summary.HeartSummaries
import com.heartline.phone.summary.MetricFormat
import com.heartline.phone.summary.TileValue
import com.heartline.phone.ui.ecg.EcgRecordUi
import com.heartline.phone.ui.ecg.ecg
import com.heartline.phone.ui.sleep.SleepFormat
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.bp.BpEstimator
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.StressIndex
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import com.heartline.shared.vitals.VitalsLimits
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

data class HomeBpMeta(
    val category: BpCategory?,
    val pulse: Int? = null,
    val uncertainty: Int? = null,
)

data class HomeHrMeta(
    val restingBpm: Int? = null,
    val minBpm: Int? = null,
    val maxBpm: Int? = null,
    val unreadAlerts: Int = 0,
)

data class HomeSpo2Meta(
    val lastNightLow: Int? = null,
    val asleep: Boolean? = null,
)

data class HomeTempMeta(
    val vsUsual: Boolean = false,
    val learning: Boolean = false,
)

data class HomeBodyMeta(
    val weightKg: Float? = null,
    val muscleKg: Float? = null,
)

data class HomeStressMeta(
    val level: StressLevel,
    val rmssdMs: Int? = null,
)

data class HomeSleepMeta(
    val deepMinutes: Int,
    val lightMinutes: Int,
    val remMinutes: Int,
    val wakeMinutes: Int,
) {
    val totalMinutes: Int get() = deepMinutes + lightMinutes + remMinutes + wakeMinutes
}

data class HomeState(
    val watchName: String? = null,
    val latestEcg: EcgRecordUi? = null,
    val tiles: Map<Metric, TileValue> = emptyMap(),
    val sleepTile: TileValue? = null,
    /** Greeting on top of Home: the user's name (when set) and the part of the day. */
    val name: String? = null,
    val dayPart: com.heartline.shared.profile.DayPart = com.heartline.shared.profile.DayPart.MORNING,
    val birthday: Boolean = false,
    /** The watch app's version when it differs from this phone's (watch, phone), or null. */
    val versionMismatch: Pair<String, String>? = null,
    /** A downloaded update waiting to be installed. */
    val updateReady: String? = null,
    val bpMeta: HomeBpMeta? = null,
    val hrMeta: HomeHrMeta? = null,
    val spo2Meta: HomeSpo2Meta? = null,
    val tempMeta: HomeTempMeta? = null,
    val bodyMeta: HomeBodyMeta? = null,
    val stressMeta: HomeStressMeta? = null,
    val sleepMeta: HomeSleepMeta? = null,
)

/** Pure formatting helpers for enriched Home tiles (JVM testable without Room/Flow). */
object HomeTileFormat {
    fun bp(
        record: HealthRecord?,
        calibration: BpCalibration?,
        formatter: RecordFormatter,
        nowMs: Long,
    ): Pair<TileValue, HomeBpMeta>? {
        val r = record ?: return null
        val s = r.summary as? RecordSummary.BloodPressure ?: return null
        val detail = if (calibration?.isValid(nowMs) == true) {
            formatter.calibrationDaysLeft(calibration.daysLeft(nowMs))
        } else {
            formatter.calibrationNeeded
        }
        val wide = (s.uncertainty ?: 0) > BpEstimator.RANGE_ONLY_SD
        val category = if (wide) null else BpCategory.of(s.systolic, s.diastolic)
        val tile = TileValue(
            value = "${s.systolic}/${s.diastolic}",
            unit = "mmHg",
            caption = "${formatter.date(r.startedAtMs)} ${formatter.time(r.startedAtMs)}",
            detail = detail,
        )
        return tile to HomeBpMeta(category = category, pulse = s.pulse, uncertainty = s.uncertainty)
    }

    fun heartRate(
        latestMinute: HrMinute?,
        todaysMinutes: List<HrMinute>,
        unreadAlerts: Int,
        formatter: RecordFormatter,
    ): Pair<TileValue, HomeHrMeta>? {
        val minute = latestMinute ?: return null
        val tile = TileValue(
            value = "${minute.avgBpm}",
            unit = "bpm",
            caption = "${formatter.date(minute.minuteStartMs)} ${formatter.time(minute.minuteStartMs)}",
        )
        val meta = HomeHrMeta(
            restingBpm = HeartSummaries.resting(todaysMinutes),
            minBpm = todaysMinutes.minOfOrNull { it.minBpm },
            maxBpm = todaysMinutes.maxOfOrNull { it.maxBpm },
            unreadAlerts = unreadAlerts,
        )
        return tile to meta
    }

    fun spo2(
        records: List<HealthRecord>,
        samples: List<Spo2Sample>,
        limits: VitalsLimits?,
        background: BackgroundLatest,
        formatter: RecordFormatter,
        todayEpoch: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<TileValue, HomeSpo2Meta>? {
        val manual = MetricFormat.readings(records.take(8), formatter).firstOrNull()
        val manualMs = records.firstOrNull()?.startedAtMs ?: 0L
        val bgTile = BackgroundReadings.tile(Metric.SPO2, background, manualMs, formatter)
        val tile = bgTile ?: manual?.let {
            TileValue(it.value, it.unit, "${it.date} ${it.time}", it.details.firstOrNull()?.second)
        } ?: return null
        val bgSummary = BackgroundVitals.spo2(samples, limits, todayEpoch, formatter, zone)
        val asleep = if (bgTile != null) background.spo2?.context == HrContext.SLEEP else null
        return tile to HomeSpo2Meta(
            lastNightLow = bgSummary?.lastNightLow?.roundToInt(),
            asleep = asleep,
        )
    }

    fun temperature(
        records: List<HealthRecord>,
        samples: List<TempSample>,
        limits: VitalsLimits?,
        background: BackgroundLatest,
        formatter: RecordFormatter,
        todayEpoch: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        fahrenheit: Boolean = false,
    ): Pair<TileValue, HomeTempMeta>? {
        val manual = MetricFormat.readings(records.take(8), formatter, fahrenheit).firstOrNull()
        val manualMs = records.firstOrNull()?.startedAtMs ?: 0L
        val bgTile = BackgroundReadings.tile(Metric.SKIN_TEMPERATURE, background, manualMs, formatter, fahrenheit)
        if (bgTile != null) {
            val bgSummary = BackgroundVitals.temperature(samples, limits, todayEpoch, formatter, zone, fahrenheit)
            val unit = if (fahrenheit) "°F" else "°C"
            if (bgSummary != null && !bgSummary.learning && bgSummary.lastNight != null) {
                val delta = String.format(Locale.US, "%+.1f", bgSummary.lastNight)
                return bgTile.copy(value = delta, unit = unit) to HomeTempMeta(vsUsual = true, learning = false)
            }
            return bgTile to HomeTempMeta(vsUsual = false, learning = bgSummary?.learning == true)
        }
        val m = manual ?: return null
        val tile = TileValue(m.value, m.unit, "${m.date} ${m.time}", m.details.firstOrNull()?.second)
        return tile to HomeTempMeta()
    }

    fun bodyComposition(
        records: List<HealthRecord>,
        profileWeightKg: Float?,
        formatter: RecordFormatter,
    ): Pair<TileValue, HomeBodyMeta>? {
        val first = records.firstOrNull() ?: return null
        val reading = MetricFormat.readings(listOf(first), formatter).firstOrNull() ?: return null
        val summary = first.summary as? RecordSummary.BodyComposition
        val weightKg = summary?.weightKg ?: profileWeightKg?.takeIf { it > 0f }
        val muscleKg = summary?.skeletalMuscleKg
        val tile = TileValue(reading.value, reading.unit, "${reading.date} ${reading.time}", reading.details.firstOrNull()?.second)
        return tile to HomeBodyMeta(weightKg = weightKg, muscleKg = muscleKg)
    }

    fun stress(
        records: List<HealthRecord>,
        background: BackgroundLatest,
        formatter: RecordFormatter,
    ): Pair<TileValue, HomeStressMeta>? {
        val manualRecord = records.firstOrNull()
        val manualMs = manualRecord?.startedAtMs ?: 0L
        val bgTile = BackgroundReadings.tile(Metric.STRESS, background, manualMs, formatter)
        if (bgTile != null && background.stress?.score != null) {
            val score = background.stress.score!!
            val rmssd = background.stress.rmssdMs.roundToInt().takeIf { it > 0 }
            return bgTile to HomeStressMeta(StressIndex.level(score), rmssd)
        }
        val r = manualRecord ?: return null
        val s = r.summary as? RecordSummary.Stress ?: return null
        val formatted = MetricFormat.reading(r, emptyList(), formatter) ?: return null
        val tile = TileValue(formatted.value, formatted.unit, "${formatted.date} ${formatted.time}", formatted.details.firstOrNull()?.second)
        val rmssd = s.rmssdMs?.roundToInt()?.takeIf { it > 0 }
        return tile to HomeStressMeta(StressIndex.level(s.score), rmssd)
    }

    fun sleep(
        activities: List<ActivityChange>,
        minutes: List<HrMinute>,
        stagesByDay: Map<Long, List<SleepStageEpoch>>,
        formatter: RecordFormatter,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<TileValue, HomeSleepMeta?>? {
        val bouts = SleepAnalyzer.extractBouts(activities, minutes, nowMs)
        val day = SleepAnalyzer.groupByDay(bouts, zone)
            .lastOrNull { it.main != null && it.main!!.endMs >= nowMs - 48 * 3_600_000L }
        val main = day?.main ?: return null
        val dayStages = stagesByDay[day.day]?.takeIf { it.isNotEmpty() }
        if (dayStages != null) {
            val summary = SleepFormat.buildStageSummary(dayStages, emptyList(), formatter)
            val effectiveEnd = SleepAnalyzer.effectiveEndMs(main, activities, summary.endMs)
            val range = "${formatter.time(main.startMs)}–${formatter.time(effectiveEnd)}"
            val tile = TileValue(
                value = SleepFormat.durationMinutes(summary.asleepMinutes),
                unit = null,
                caption = formatter.date(effectiveEnd),
                detail = range,
            )
            val meta = HomeSleepMeta(
                deepMinutes = summary.deepMinutes,
                lightMinutes = summary.lightMinutes,
                remMinutes = summary.remMinutes,
                wakeMinutes = summary.wakeMinutes,
            )
            return tile to meta
        }
        val range = "${formatter.time(main.startMs)}–${formatter.time(main.endMs)}"
        val tile = TileValue(
            value = SleepFormat.durationMs(main.asleepMs),
            unit = null,
            caption = formatter.date(main.endMs),
            detail = range,
        )
        return tile to null
    }
}

private data class HomeOthers(
    val tiles: Map<Metric, TileValue>,
    val spo2Meta: HomeSpo2Meta?,
    val tempMeta: HomeTempMeta?,
    val bodyMeta: HomeBodyMeta?,
    val stressMeta: HomeStressMeta?,
)

private data class HomeCore(
    val ecg: EcgRecordUi?,
    val tiles: Map<Metric, TileValue>,
    val sleep: TileValue?,
    val bpMeta: HomeBpMeta?,
    val hrMeta: HomeHrMeta?,
    val others: HomeOthers,
    val sleepMeta: HomeSleepMeta?,
)

class HomeViewModel(
    repository: RecordRepository,
    heart: HeartRepository,
    settings: SettingsRepository,
    bp: BpRepository,
    formatter: RecordFormatter,
    profiles: com.heartline.phone.data.ProfileRepository? = null,
    updates: com.heartline.phone.update.UpdateRepository? = null,
    private val appVersion: String = "",
    private val now: () -> Long = System::currentTimeMillis,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val profile = profiles?.profile ?: kotlinx.coroutines.flow.flowOf(null)
    private val zone = ZoneId.systemDefault()
    private val startMs = now()
    private val vitalsSinceMs = startMs - 35 * 86_400_000L
    private val sleepSinceMs = startMs - 3 * 86_400_000L
    private val sleepFromDay = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate().minusDays(4).toEpochDay()

    private val others = combine(
        combine(
            repository.observeLatest(RecordKind.SPO2, 8),
            repository.observeLatest(RecordKind.SKIN_TEMPERATURE, 8),
            repository.observeLatest(RecordKind.BODY_COMPOSITION, 1),
            repository.observeLatest(RecordKind.STRESS, 1),
            heart.backgroundLatest
        ) { spo2, temp, body, stress, background ->
            Triple(spo2 to temp, body to stress, background)
        },
        combine(
            heart.spo2Since(vitalsSinceMs),
            heart.tempsSince(vitalsSinceMs),
            settings.vitalsLimits,
            settings.monitor.map { it.temperatureFahrenheit },
            profile.map { it?.weightKg },
        ) { spo2Samples, tempSamples, vitalsLimits, fahrenheit, weightKg ->
            Triple(spo2Samples to tempSamples, vitalsLimits, fahrenheit to weightKg)
        },
    ) { (pairsA, pairsB, background), (samples, vitalsLimits, prefs) ->
        val (spo2Records, tempRecords) = pairsA
        val (bodyRecords, stressRecords) = pairsB
        val (spo2Samples, tempSamples) = samples
        val (fahrenheit, profileWeight) = prefs
        val todayEpoch = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate().toEpochDay()

        val spo2Res = HomeTileFormat.spo2(spo2Records, spo2Samples, vitalsLimits, background, formatter, todayEpoch, zone)
        val tempRes = HomeTileFormat.temperature(tempRecords, tempSamples, vitalsLimits, background, formatter, todayEpoch, zone, fahrenheit)
        val bodyRes = HomeTileFormat.bodyComposition(bodyRecords, profileWeight, formatter)
        val stressRes = HomeTileFormat.stress(stressRecords, background, formatter)

        val tiles = buildMap {
            spo2Res?.let { put(Metric.SPO2, it.first) }
            tempRes?.let { put(Metric.SKIN_TEMPERATURE, it.first) }
            bodyRes?.let { put(Metric.BODY_COMPOSITION, it.first) }
            stressRes?.let { put(Metric.STRESS, it.first) }
        }
        HomeOthers(
            tiles = tiles,
            spo2Meta = spo2Res?.second,
            tempMeta = tempRes?.second,
            bodyMeta = bodyRes?.second,
            stressMeta = stressRes?.second,
        )
    }

    private val latestEcg = repository.observeLatest(RecordKind.ECG, 1)
        .map { it.firstOrNull() }
        .distinctUntilChangedBy { r -> r?.let { Triple(it.id, it.hasWave, it.summary) } }
        .map { r -> r?.let { formatter.ecg(it, repository.displayWave(it)) } }

    private val recentMinutes = heart.minutes(sleepSinceMs, Long.MAX_VALUE)

    private val sleepTile = combine(
        heart.activitiesSince(sleepSinceMs),
        recentMinutes,
        heart.sleepStagesSinceDay(sleepFromDay),
    ) { activities, minutes, stagesByDay ->
        HomeTileFormat.sleep(activities, minutes, stagesByDay, formatter, now(), zone)
    }

    private val hrFlow = combine(
        heart.latestMinute,
        recentMinutes,
        heart.unreadAlertCount
    ) { minute, minutes, unreadAlerts ->
        val nowMs = now()
        val dayStartMs = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val todaysMinutes = minutes.filter { it.minuteStartMs >= dayStartMs }
        HomeTileFormat.heartRate(minute, todaysMinutes, unreadAlerts, formatter)
    }

    val state: StateFlow<HomeState> = combine(
        latestEcg,
        hrFlow,
        sleepTile,
        combine(bp.latestReading, bp.calibration) { r, c -> HomeTileFormat.bp(r, c, formatter, now()) },
        others,
    ) { ecg, hrRes, sleepRes, bpRes, otherRes ->
        val tiles = buildMap {
            putAll(otherRes.tiles)
            bpRes?.let { put(Metric.BLOOD_PRESSURE, it.first) }
            hrRes?.let { put(Metric.HEART_RATE, it.first) }
        }
        HomeCore(
            ecg = ecg,
            tiles = tiles,
            sleep = sleepRes?.first,
            bpMeta = bpRes?.second,
            hrMeta = hrRes?.second,
            others = otherRes,
            sleepMeta = sleepRes?.second,
        )
    }.combine(profile) { core, p ->
        val local = Instant.ofEpochMilli(now()).atZone(zone)
        HomeState(
            latestEcg = core.ecg,
            tiles = core.tiles,
            sleepTile = core.sleep,
            name = p?.displayName?.takeIf { it.isNotBlank() },
            dayPart = com.heartline.shared.profile.DayPart.of(local.hour),
            birthday = p?.isBirthday(local.toLocalDate()) == true,
            bpMeta = core.bpMeta,
            hrMeta = core.hrMeta,
            spo2Meta = core.others.spo2Meta,
            tempMeta = core.others.tempMeta,
            bodyMeta = core.others.bodyMeta,
            stressMeta = core.others.stressMeta,
            sleepMeta = core.sleepMeta,
        )
    }.combine(updates?.prefs ?: kotlinx.coroutines.flow.flowOf(null)) { home, prefs ->
        home.copy(
            versionMismatch = if (appVersion.isEmpty()) null else prefs?.watchVersion?.takeIf { it != appVersion }?.let { it to appVersion },
            updateReady = if (appVersion.isEmpty()) null else prefs?.ready?.version?.takeIf { it != appVersion },
        )
    }.flowOn(computeDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeState())
}
