// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import com.heartline.logging.HLog
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.MinuteAggregator
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.model.Symptom
import com.heartline.shared.pots.StandProbe
import com.heartline.shared.pots.StandReading
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepDay
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressSample
import com.heartline.shared.sync.Protocol
import com.heartline.shared.vitals.Spo2Outcome
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer

/** Stored heart or vitals alert exposed by [HeartRepository]. */
data class AlertRecord(
    val id: String,
    val kind: AlertKind,
    val atMs: Long,
    val bpm: Int?,
    val windowCount: Int,
    val read: Boolean = false,
    val threshold: Int? = null,
    val context: HrContext? = null,
    val normal: Int? = null,
    val trend: HeartTrend? = null,
    val vital: VitalAlert? = null,
    val value: Float? = null,
    val watchVersion: String? = null,
    val bpRecordId: String? = null,
    val bpSystolic: Int? = null,
    val bpDiastolic: Int? = null,
    val watchPosted: Boolean? = null,
    val phonePosted: Boolean? = null,
    val pendingSinceMs: Long? = null,
) {
    fun toHealthAlert() = HealthAlert(
        id = id,
        kind = kind,
        atMs = atMs,
        bpm = bpm,
        threshold = threshold,
        context = context,
        normal = normal,
        trend = trend,
        vital = vital,
        value = value,
        bpRecordId = bpRecordId,
        bpSystolic = bpSystolic,
        bpDiastolic = bpDiastolic,
        watchPosted = watchPosted,
    )
}

/** Stored background SpO2 try exposed by [HeartRepository]. */
data class Spo2AttemptRecord(
    val tsMs: Long,
    val outcome: Spo2Outcome,
    val percent: Int? = null,
    val retryAtMs: Long? = null,
)

/** Heart-rate trends, vitals, stress samples, and alerts stored in Room on the phone. */
class HeartRepository internal constructor(
    private val dao: HeartDao,
    private val onRead: (String) -> Unit = {},
    private val persistAlert: suspend (HealthAlert, suspend () -> Long) -> Long = { _, insert -> insert() },
    private val onStored: suspend (HealthAlert) -> Unit = {},
) {
    /** Background stress readings since [fromMs], and the latest awake one. */
    fun stressSince(fromMs: Long): Flow<List<StressSample>> = dao.stressSince(fromMs).map { list -> list.map { it.toSample() } }

    fun stressBetween(fromMs: Long, untilMs: Long): Flow<List<StressSample>> =
        dao.stressBetween(fromMs, untilMs).map { list -> list.map { it.toSample() } }

    val latestStress: Flow<StressSample?> = dao.latestStress().map { it?.toSample() }

    /** Background blood oxygen and skin temperature since [fromMs]. */
    fun spo2Since(fromMs: Long): Flow<List<Spo2Sample>> = dao.spo2Since(fromMs).map { list -> list.map { it.toSample() } }

    fun oxygenBetween(fromMs: Long, untilMs: Long): Flow<List<Spo2Sample>> =
        dao.oxygenBetween(fromMs, untilMs).map { list -> list.map { it.toSample() } }

    fun tempsSince(fromMs: Long): Flow<List<TempSample>> = dao.tempsSince(fromMs).map { list -> list.map { it.toSample() } }

    fun temperaturesBetween(fromMs: Long, untilMs: Long): Flow<List<TempSample>> =
        dao.temperaturesBetween(fromMs, untilMs).map { list -> list.map { it.toSample() } }

    /** The watch's background SpO2 tries since [fromMs]. */
    fun spo2AttemptsSince(fromMs: Long): Flow<List<Spo2AttemptRecord>> =
        dao.spo2AttemptsSince(fromMs).map { list -> list.map { it.toRecord() } }

    fun attemptsBetween(fromMs: Long, untilMs: Long): Flow<List<Spo2AttemptRecord>> =
        dao.attemptsBetween(fromMs, untilMs).map { list -> list.map { it.toRecord() } }

    fun standProbesBetweenFlow(fromMs: Long, untilMs: Long): Flow<List<StandProbe>> =
        dao.observeStandProbes(fromMs, untilMs).map { list -> list.map { it.toProbe() } }

    fun alertsBetween(fromMs: Long, untilMs: Long): Flow<List<AlertRecord>> =
        dao.alertsBetween(fromMs, untilMs).map { list -> list.map { it.toRecord() } }

    /** The newest background reading of each kind (Home tiles, widgets). */
    val backgroundLatest: Flow<BackgroundLatest> =
        kotlinx.coroutines.flow.combine(dao.latestSpo2(), dao.latestTemp(), dao.latestStress()) { o, t, s ->
            BackgroundLatest(o?.toSample(), t?.toSample(), s?.toSample())
        }

    /** Exact watch activity transitions since [fromMs], for sleep tracking. */
    fun activitiesSince(fromMs: Long): Flow<List<ActivityChange>> =
        dao.activitiesSince(fromMs).map { list -> list.map { ActivityChange(it.atMs, it.activity) } }

    /** 4-class sleep stage predictions per sleep day since [fromDay] (`LocalDate.toEpochDay`). */
    fun sleepStagesSinceDay(fromDay: Long): Flow<Map<Long, List<SleepStageEpoch>>> =
        dao.sleepStagesSinceDay(fromDay).map { list ->
            list.groupBy(
                keySelector = { it.sleepDay },
                valueTransform = { it.toStageEpoch() },
            )
        }

    /** Every background reading, for the data export. */
    suspend fun backgroundAll(
        nowMs: Long = System.currentTimeMillis(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): BackgroundAll {
        val activities = dao.allActivities().map { ActivityChange(it.atMs, it.activity) }
        val minutes = dao.allMinutes().map { it.toMinute() }
        val sleep = SleepAnalyzer.groupByDay(SleepAnalyzer.extractBouts(activities, minutes, nowMs), zone)
        return BackgroundAll(
            dao.allSpo2().map { it.toSample() },
            dao.allTemps().map { it.toSample() },
            dao.allStress().map { it.toSample() },
            sleep,
        )
    }

    internal suspend fun recentSleepDays(
        days: Int,
        nowMs: Long = System.currentTimeMillis(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): List<SleepDay> {
        val fromMs = nowMs - days * 86_400_000L
        val activities = dao.activitiesSinceOnce(fromMs).map { ActivityChange(it.atMs, it.activity) }
        val minutes = dao.minutesBetween(fromMs, Long.MAX_VALUE).map { it.toMinute() }
        return SleepAnalyzer.groupByDay(SleepAnalyzer.extractBouts(activities, minutes, nowMs), zone)
    }

    fun minutes(fromMs: Long, toMs: Long): Flow<List<HrMinute>> = dao.minutes(fromMs, toMs).map { list -> list.map { it.toMinute() } }

    val latestMinute: Flow<HrMinute?> = dao.latestMinute().map { it?.toMinute() }

    val alerts: Flow<List<AlertRecord>> = dao.alerts().map { list -> list.map { it.toRecord() } }

    /**
     * The same minute can arrive twice: from the all-day stream and from a rhythm check (which alone
     * has HRV), or closed early and then completed. Both are combined rather than one replacing the other.
     *
     * @return the newest data timestamp across stored minutes/probes when any minute or stand probe arrived.
     */
    suspend fun storeBatch(batch: HrBatch): Long? {
        val attempts = batch.spo2Attempts
        val pruneBefore = attempts.maxOfOrNull { it.tsMs }?.minus(ATTEMPTS_KEPT_MS)
        val foldedMinutes = batch.minutes.groupBy { it.minuteStartMs }.values.map { list ->
            list.reduce { acc, m -> com.heartline.shared.hr.MinuteAggregator.merge(acc, m) }
        }
        val foldedEpochs = batch.sleepEpochs.groupBy { it.epochStartMs }.values.map { list ->
            list.reduce { acc, ep -> SleepEpoch.merge(acc, ep) }
        }
        val pruneSleepBefore = foldedEpochs.maxOfOrNull { it.epochStartMs }?.minus(SLEEP_EPOCHS_KEPT_MS)
        return dao.storeBatchTransaction(
            incoming = foldedMinutes.map { it.toEntity() },
            spo2 = batch.spo2.map { Spo2SampleEntity(it.tsMs, it.percent, it.context, it.confirmation, it.lowConfidence) },
            temps = batch.skinTemp.map { TempSampleEntity(it.tsMs, it.skinC, it.ambientC, it.context, it.counted) },
            stress = batch.stress.map { StressSampleEntity(it.tsMs, it.rmssdMs, it.bpm, it.score, it.context) },
            spo2Attempts = attempts.map { Spo2AttemptEntity(it.tsMs, it.outcome, it.percent, it.retryAtMs) },
            pruneAttemptsBeforeMs = pruneBefore,
            stands = batch.stands.map { it.toEntity() },
            activities = batch.activities.map { ActivityChangeEntity(it.atMs, it.activity) },
            sleepEpochs = foldedEpochs.map { it.toEntity() },
            pruneSleepEpochsBeforeMs = pruneSleepBefore,
        )
    }

    /** The minutes and stand probes from [fromMs] on, for the report of rises after getting up. */
    fun posturalSince(fromMs: Long): Flow<Pair<List<HrMinute>, List<StandProbe>>> =
        kotlinx.coroutines.flow.combine(dao.minutes(fromMs, Long.MAX_VALUE), dao.standProbesSince(fromMs)) { m, p ->
            m.map { it.toMinute() } to p.map { it.toProbe() }
        }

    /** How the wearer felt at each rise after getting up, by the rise's start. */
    val riseSymptoms: Flow<Map<Long, List<Symptom>>> = dao.riseSymptoms().map { list -> list.associate { it.startMs to decodeSymptoms(it.symptoms) } }

    suspend fun setRiseSymptoms(startMs: Long, symptoms: List<Symptom>) {
        if (symptoms.isEmpty()) dao.clearRiseSymptoms(startMs) else dao.setRiseSymptoms(RiseSymptomsEntity(startMs, symptoms.joinToString(",") { it.name }))
    }

    internal suspend fun lastPosturalAlertMs(): Long? = dao.lastTrendAlert(HeartTrend.POSTURAL_RISE.name)

    internal suspend fun newestMinuteMs(): Long? = dao.newestMinuteMs()

    internal suspend fun minutesBetween(fromMs: Long, toMs: Long): List<HrMinute> =
        dao.minutesBetween(fromMs, toMs).map { it.toMinute() }

    internal suspend fun standProbesBetween(fromMs: Long, toMs: Long): List<StandProbe> =
        dao.standProbesBetween(fromMs, toMs).map { it.toProbe() }

    internal suspend fun feltRiseSymptomsSince(fromMs: Long): List<Long> =
        dao.riseSymptomsSince(fromMs).filter { r -> decodeSymptoms(r.symptoms).any { it in FELT } }.map { it.startMs }

    internal suspend fun activitiesSinceOnce(fromMs: Long): List<ActivityChange> =
        dao.activitiesSinceOnce(fromMs).map { ActivityChange(it.atMs, it.activity) }

    internal suspend fun sleepEpochsBetween(fromMs: Long, toMs: Long): List<SleepEpoch> =
        dao.sleepEpochsBetween(fromMs, toMs).map { it.toEpoch() }

    internal suspend fun allSleepEpochs(): List<SleepEpoch> =
        dao.allSleepEpochs().map { it.toEpoch() }

    internal suspend fun sleepStagesForDay(sleepDay: Long): List<SleepStageEpoch> =
        dao.sleepStagesForDay(sleepDay).map { it.toStageEpoch() }

    internal suspend fun allSleepStages(): List<Pair<Long, SleepStageEpoch>> =
        dao.allSleepStages().map { it.sleepDay to it.toStageEpoch() }

    internal suspend fun replaceSleepStagesForDay(sleepDay: Long, stages: List<SleepStageEpoch>) =
        dao.replaceSleepStagesForDay(
            sleepDay,
            stages.map { it.toEntity(sleepDay) },
            pruneBeforeDay = sleepDay - SLEEP_STAGES_KEPT_DAYS,
        )

    suspend fun pressureAlert(recordId: String, atMs: Long, reading: com.heartline.shared.model.RecordSummary.BloodPressure, pendingSinceMs: Long? = System.currentTimeMillis()): Boolean {
        if (!reading.confirmed || reading.safety == com.heartline.shared.bp.BpSafety.NONE) return false
        val kind = if (reading.safety == com.heartline.shared.bp.BpSafety.VERY_HIGH) AlertKind.HIGH_HEART_RATE else AlertKind.LOW_HEART_RATE
        return storeAlert(
            HealthAlert(
                id = "bp-$recordId",
                kind = kind,
                atMs = atMs,
                bpm = null,
                bpRecordId = recordId,
                bpSystolic = reading.systolic,
                bpDiastolic = reading.diastolic,
            ),
            pendingSinceMs = pendingSinceMs,
        )
    }

    /**
     * Stores an alert idempotently (the watch resends alerts until acknowledged).
     *
     * @return true when [alert] is newly stored and should notify; false when already stored.
     */
    suspend fun storeAlert(alert: HealthAlert, watchVersion: String? = null, pendingSinceMs: Long? = null): Boolean {
        val delivered = alert.watchPosted == true
        val entity = AlertEntity(
            id = alert.id,
            kind = alert.kind,
            atMs = alert.atMs,
            bpm = alert.bpm,
            windowCount = alert.windowStartsMs.size,
            threshold = alert.threshold,
            context = alert.context,
            normal = alert.normal,
            trend = alert.trend,
            vital = alert.vital,
            value = alert.value,
            watchVersion = watchVersion,
            bpRecordId = alert.bpRecordId,
            bpSystolic = alert.bpSystolic,
            bpDiastolic = alert.bpDiastolic,
            watchPosted = alert.watchPosted,
            phonePosted = if (delivered) false else null,
            pendingSinceMs = if (delivered) null else pendingSinceMs,
        )
        val row = persistAlert(alert) { dao.insertAlert(entity) }
        if (row != -1L) onStored(alert)
        return row != -1L
    }

    suspend fun deleteReadingAlerts(recordId: String) = dao.deleteReadingAlerts(recordId)

    suspend fun pendingAlerts(): List<AlertRecord> = dao.pendingAlerts().map { it.toRecord() }

    suspend fun alertById(id: String): AlertRecord? = dao.alertById(id)?.toRecord()

    suspend fun finishDelivery(id: String, watchPosted: Boolean?, phonePosted: Boolean): Int =
        dao.finishDelivery(id, watchPosted, phonePosted)

    suspend fun markAlertRead(id: String): Int = dao.markAlertRead(id).also { updated ->
        if (updated > 0) onRead(id)
    }

    val unreadAlertCount: Flow<Int> = dao.unreadAlertCount()

    suspend fun markAlertsRead(): List<String> {
        val ids = dao.unreadAlertIds()
        ids.chunked(500).forEach { dao.markRead(it) }
        ids.forEach(onRead)
        return ids
    }

    companion object {
        /** The SpO2 tries are for the "today" card and a look back; two weeks is plenty. */
        const val ATTEMPTS_KEPT_MS = 14 * 86_400_000L

        /** 30-second sleep epochs are kept across a 35-day trend window alongside minutes. */
        const val SLEEP_EPOCHS_KEPT_MS = 35 * 86_400_000L

        /** Predicted sleep stages are kept across a 90-day window. */
        const val SLEEP_STAGES_KEPT_DAYS = 90L
        private const val MINUTE = 60_000L

        /** The pattern's two weeks, and the still minutes before its first day's rise. */
        const val PATTERN_LOOKBACK_MS = 14 * 86_400_000L + 15 * MINUTE

        /** How the wearer may feel at a rise; tagged on a rise or on an ECG, they describe the notice. */
        val FELT = setOf(Symptom.DIZZINESS, Symptom.PALPITATIONS, Symptom.FAINTING, Symptom.FATIGUE, Symptom.SHORTNESS_OF_BREATH)

        internal fun HrMinuteEntity.toMinute() = HrMinute(minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity, steps)

        internal fun HrMinute.toEntity() =
            HrMinuteEntity(minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity, steps)

        internal fun Spo2SampleEntity.toSample() = Spo2Sample(tsMs, percent, context, confirmation, lowConfidence)

        internal fun TempSampleEntity.toSample() = TempSample(tsMs, skinC, ambientC, context, counted)

        internal fun StressSampleEntity.toSample() = StressSample(tsMs, rmssdMs, bpm, score, context)

        internal fun Spo2AttemptEntity.toRecord() = Spo2AttemptRecord(tsMs, outcome, percent, retryAtMs)

        internal fun AlertEntity.toRecord() = AlertRecord(
            id = id,
            kind = kind,
            atMs = atMs,
            bpm = bpm,
            windowCount = windowCount,
            read = read,
            threshold = threshold,
            context = context,
            normal = normal,
            trend = trend,
            vital = vital,
            value = value,
            watchVersion = watchVersion,
            bpRecordId = bpRecordId,
            bpSystolic = bpSystolic,
            bpDiastolic = bpDiastolic,
            watchPosted = watchPosted,
            phonePosted = phonePosted,
            pendingSinceMs = pendingSinceMs,
        )

        internal fun StandProbe.toEntity() = StandProbeEntity(startMs, Protocol.json.encodeToString(ListSerializer(StandReading.serializer()), readings), stepsPerMinute)

        internal fun StandProbeEntity.toProbe() = StandProbe(
            startMs,
            runCatching { Protocol.json.decodeFromString(ListSerializer(StandReading.serializer()), readingsJson) }
                .onFailure { HLog.w("Heartline/Data", "corrupt stand probe readings at $startMs", it) }
                .getOrDefault(emptyList()),
            stepsPerMinute,
        )

        internal fun SleepEpochEntity.toEpoch() = SleepEpoch(
            epochStartMs = epochStartMs,
            nMot = nMot,
            enmoMean = enmoMean,
            enmoStd = enmoStd,
            enmoP90 = enmoP90,
            enmoMax = enmoMax,
            vmStd = vmStd,
            madVm = madVm,
            axisStdSum = axisStdSum,
            anglezMean = anglezMean,
            anglezStd = anglezStd,
            nHr = nHr,
            hrMean = hrMean,
            hrStd = hrStd,
            hrMin = hrMin,
            hrMax = hrMax,
            hrRmssdProxy = hrRmssdProxy,
        )

        internal fun SleepEpoch.toEntity() = SleepEpochEntity(
            epochStartMs = epochStartMs,
            nMot = nMot,
            enmoMean = enmoMean,
            enmoStd = enmoStd,
            enmoP90 = enmoP90,
            enmoMax = enmoMax,
            vmStd = vmStd,
            madVm = madVm,
            axisStdSum = axisStdSum,
            anglezMean = anglezMean,
            anglezStd = anglezStd,
            nHr = nHr,
            hrMean = hrMean,
            hrStd = hrStd,
            hrMin = hrMin,
            hrMax = hrMax,
            hrRmssdProxy = hrRmssdProxy,
        )

        internal fun SleepStageEntity.toStageEpoch() = SleepStageEpoch(
            epochStartMs = epochStartMs,
            stage = stage,
            wakeProb = wakeProb,
            lightProb = lightProb,
            deepProb = deepProb,
            remProb = remProb,
        )

        internal fun SleepStageEpoch.toEntity(sleepDay: Long) = SleepStageEntity(
            epochStartMs = epochStartMs,
            sleepDay = sleepDay,
            stage = stage,
            wakeProb = wakeProb,
            lightProb = lightProb,
            deepProb = deepProb,
            remProb = remProb,
        )

        fun decodeSymptoms(text: String): List<Symptom> = text.split(',').mapNotNull { name -> Symptom.entries.firstOrNull { it.name == name } }

        internal fun merge(old: HrMinute, new: HrMinute) = com.heartline.shared.hr.MinuteAggregator.merge(old, new)
    }

    suspend fun deleteDemoData() {
        dao.deleteDemoAlerts()
        // Demo minutes have no ids; no real minute could have arrived before this fix (the link never worked).
        dao.deleteMinutes()
        dao.deleteActivities()
        dao.deleteSleepEpochs()
        dao.deleteSleepStages()
    }

    suspend fun deleteAll() = dao.deleteAllTransaction()
}

/** The newest background blood oxygen, skin temperature and stress reading, if any. */
data class BackgroundLatest(val spo2: Spo2Sample? = null, val temp: TempSample? = null, val stress: StressSample? = null)

data class BackgroundAll(
    val spo2: List<Spo2Sample> = emptyList(),
    val temps: List<TempSample> = emptyList(),
    val stress: List<StressSample> = emptyList(),
    val sleep: List<SleepDay> = emptyList(),
)
