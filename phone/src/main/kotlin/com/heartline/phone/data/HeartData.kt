// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStage
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "hr_minutes")
internal data class HrMinuteEntity(
    @PrimaryKey val minuteStartMs: Long,
    val avgBpm: Int,
    val minBpm: Int,
    val maxBpm: Int,
    val rmssdMs: Double?,
    val resting: Boolean,
    /** Rest, moving about, exercise or sleep (rest for minutes from older watch versions). */
    @ColumnInfo(defaultValue = "REST") val activity: HrContext = if (resting) HrContext.REST else HrContext.ACTIVE,
    /** Steps the watch counted in the minute (v12); null from older watches and older rows. */
    val steps: Int? = null,
)

@Entity(
    tableName = "alerts",
    indices = [Index("atMs"), Index("trend", "atMs")],
)
internal data class AlertEntity(
    @PrimaryKey val id: String,
    val kind: AlertKind,
    val atMs: Long,
    val bpm: Int?,
    val windowCount: Int,
    val read: Boolean = false,
    /** The limit that was crossed, and what the wearer was doing (high/low alerts from newer watches). */
    val threshold: Int? = null,
    val context: HrContext? = null,
    /** The wearer's usual heart rate then, and whether this is a several-day trend notice (v6). */
    val normal: Int? = null,
    val trend: HeartTrend? = null,
    /** A blood-oxygen, temperature, combined or stress notice and its value (v8). */
    val vital: VitalAlert? = null,
    val value: Float? = null,
    /** The watch app version that sent it (v9): another version than the phone's runs other algorithms. */
    val watchVersion: String? = null,
    val bpRecordId: String? = null,
    val bpSystolic: Int? = null,
    val bpDiastolic: Int? = null,
    val watchPosted: Boolean? = null,
    val phonePosted: Boolean? = null,
    /** Set only on new, undispatched events. Historical rows must never trigger a new alert. */
    val pendingSinceMs: Long? = null,
) {
    fun toHealthAlert() = com.heartline.shared.hr.HealthAlert(
        id,
        kind,
        atMs,
        bpm,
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

/** A background stress reading from the watch's rhythm windows (v8); [score] is null in sleep. */
@Entity(tableName = "stress_samples")
internal data class StressSampleEntity(
    @PrimaryKey val tsMs: Long,
    val rmssdMs: Double,
    val bpm: Int,
    val score: Int?,
    val context: HrContext,
)

/** A background blood-oxygen reading from the watch (v7). */
@Entity(tableName = "spo2_samples")
internal data class Spo2SampleEntity(
    @PrimaryKey val tsMs: Long,
    val percent: Int,
    val context: HrContext,
    val confirmation: Boolean,
    @ColumnInfo(defaultValue = "0") val lowConfidence: Boolean = false,
)

/** A background SpO2 try and how it ended (v10), for the oxygen screen's "today" card. Kept 14 days. */
@Entity(tableName = "spo2_attempts")
internal data class Spo2AttemptEntity(
    @PrimaryKey val tsMs: Long,
    val outcome: com.heartline.shared.vitals.Spo2Outcome,
    val percent: Int?,
    val retryAtMs: Long?,
)

/** A background skin-temperature reading from the watch (v7); [counted] belongs to the night's value. */
@Entity(tableName = "skin_temp_samples")
internal data class TempSampleEntity(
    @PrimaryKey val tsMs: Long,
    val skinC: Float,
    val ambientC: Float?,
    val context: HrContext,
    val counted: Boolean,
)

/** A measurement the watch took right after the wearer got up (v13); [readingsJson] is the StandReading list. */
@Entity(tableName = "stand_probes")
internal data class StandProbeEntity(
    @PrimaryKey val startMs: Long,
    val readingsJson: String,
    val stepsPerMinute: Int?,
)

/** How the wearer felt at a rise after getting up (v13): Symptom names, comma separated, keyed by the rise's start. */
@Entity(tableName = "rise_symptoms")
internal data class RiseSymptomsEntity(
    @PrimaryKey val startMs: Long,
    val symptoms: String,
)

/** Watch activity state transition (v15): ASLEEP, PASSIVE, EXERCISE, UNKNOWN. */
@Entity(tableName = "activity_changes")
internal data class ActivityChangeEntity(
    @PrimaryKey val atMs: Long,
    val activity: WatchActivity,
)

/** 30-second motion and HR epoch summary for sleep ML staging (v16). */
@Entity(tableName = "sleep_epochs")
internal data class SleepEpochEntity(
    @PrimaryKey val epochStartMs: Long,
    val nMot: Int,
    val enmoMean: Float?,
    val enmoStd: Float?,
    val enmoP90: Float?,
    val enmoMax: Float?,
    val vmStd: Float?,
    val madVm: Float?,
    val axisStdSum: Float?,
    val anglezMean: Float?,
    val anglezStd: Float?,
    val nHr: Int,
    val hrMean: Float?,
    val hrStd: Float?,
    val hrMin: Float?,
    val hrMax: Float?,
    val hrRmssdProxy: Float?,
)

/** 4-class sleep stage prediction per 30-second epoch of a completed night (v16). */
@Entity(
    tableName = "sleep_stages",
    indices = [Index("sleepDay", "epochStartMs")],
)
internal data class SleepStageEntity(
    @PrimaryKey val epochStartMs: Long,
    val sleepDay: Long,
    val stage: SleepStage,
    val wakeProb: Float,
    val lightProb: Float,
    val deepProb: Float,
    val remProb: Float,
)

@Dao
internal interface HeartDao {
    @Query("SELECT * FROM spo2_samples WHERE tsMs >= :fromMs AND tsMs < :untilMs ORDER BY tsMs DESC")
    fun oxygenBetween(fromMs: Long, untilMs: Long): Flow<List<Spo2SampleEntity>>

    @Query("SELECT * FROM skin_temp_samples WHERE tsMs >= :fromMs AND tsMs < :untilMs ORDER BY tsMs DESC")
    fun temperaturesBetween(fromMs: Long, untilMs: Long): Flow<List<TempSampleEntity>>

    @Query("SELECT * FROM stress_samples WHERE tsMs >= :fromMs AND tsMs < :untilMs ORDER BY tsMs DESC")
    fun stressBetween(fromMs: Long, untilMs: Long): Flow<List<StressSampleEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStandProbes(probes: List<StandProbeEntity>)

    @Query("SELECT * FROM stand_probes WHERE startMs >= :fromMs AND startMs < :toMs ORDER BY startMs")
    suspend fun standProbesBetween(fromMs: Long, toMs: Long): List<StandProbeEntity>

    @Query("SELECT * FROM stand_probes WHERE startMs >= :from AND startMs < :until ORDER BY startMs DESC")
    fun observeStandProbes(from: Long, until: Long): Flow<List<StandProbeEntity>>

    @Query("SELECT * FROM stand_probes WHERE startMs >= :fromMs ORDER BY startMs")
    fun standProbesSince(fromMs: Long): Flow<List<StandProbeEntity>>

    @Query("SELECT MAX(startMs) FROM stand_probes")
    suspend fun newestStandProbeMs(): Long?

    @Query("SELECT MAX(minuteStartMs) FROM hr_minutes")
    suspend fun newestMinuteMs(): Long?

    @Query("DELETE FROM stand_probes")
    suspend fun deleteStandProbes()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun setRiseSymptoms(entry: RiseSymptomsEntity)

    @Query("DELETE FROM rise_symptoms WHERE startMs = :startMs")
    suspend fun clearRiseSymptoms(startMs: Long)

    @Query("SELECT * FROM rise_symptoms")
    fun riseSymptoms(): Flow<List<RiseSymptomsEntity>>

    @Query("SELECT * FROM rise_symptoms WHERE startMs >= :fromMs")
    suspend fun riseSymptomsSince(fromMs: Long): List<RiseSymptomsEntity>

    @Query("DELETE FROM rise_symptoms")
    suspend fun deleteRiseSymptoms()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSpo2(samples: List<Spo2SampleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTemps(samples: List<TempSampleEntity>)

    @Query("SELECT * FROM spo2_samples WHERE tsMs >= :fromMs ORDER BY tsMs")
    fun spo2Since(fromMs: Long): Flow<List<Spo2SampleEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSpo2Attempts(attempts: List<Spo2AttemptEntity>)

    @Query("SELECT * FROM spo2_attempts WHERE tsMs >= :fromMs ORDER BY tsMs")
    fun spo2AttemptsSince(fromMs: Long): Flow<List<Spo2AttemptEntity>>

    @Query("DELETE FROM spo2_attempts WHERE tsMs < :beforeMs")
    suspend fun deleteSpo2AttemptsBefore(beforeMs: Long)

    @Query("DELETE FROM spo2_attempts")
    suspend fun deleteSpo2Attempts()

    @Query("SELECT * FROM skin_temp_samples WHERE tsMs >= :fromMs ORDER BY tsMs")
    fun tempsSince(fromMs: Long): Flow<List<TempSampleEntity>>

    @Query("SELECT * FROM spo2_samples ORDER BY tsMs DESC LIMIT 1")
    fun latestSpo2(): Flow<Spo2SampleEntity?>

    @Query("SELECT * FROM skin_temp_samples ORDER BY tsMs DESC LIMIT 1")
    fun latestTemp(): Flow<TempSampleEntity?>

    @Query("SELECT * FROM spo2_samples ORDER BY tsMs")
    suspend fun allSpo2(): List<Spo2SampleEntity>

    @Query("SELECT * FROM skin_temp_samples ORDER BY tsMs")
    suspend fun allTemps(): List<TempSampleEntity>

    @Query("SELECT * FROM stress_samples ORDER BY tsMs")
    suspend fun allStress(): List<StressSampleEntity>

    @Query("DELETE FROM spo2_samples")
    suspend fun deleteSpo2()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStress(samples: List<StressSampleEntity>)

    @Query("SELECT * FROM stress_samples WHERE tsMs >= :fromMs ORDER BY tsMs")
    fun stressSince(fromMs: Long): Flow<List<StressSampleEntity>>

    @Query("SELECT * FROM stress_samples WHERE score IS NOT NULL ORDER BY tsMs DESC LIMIT 1")
    fun latestStress(): Flow<StressSampleEntity?>

    @Query("DELETE FROM stress_samples")
    suspend fun deleteStress()

    @Query("DELETE FROM skin_temp_samples")
    suspend fun deleteTemps()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMinutes(minutes: List<HrMinuteEntity>)

    @Query("SELECT * FROM hr_minutes WHERE minuteStartMs >= :fromMs AND minuteStartMs < :toMs ORDER BY minuteStartMs")
    fun minutes(fromMs: Long, toMs: Long): Flow<List<HrMinuteEntity>>

    @Query("SELECT * FROM hr_minutes WHERE minuteStartMs IN (:starts)")
    suspend fun minutesAt(starts: List<Long>): List<HrMinuteEntity>

    @Query("SELECT * FROM hr_minutes ORDER BY minuteStartMs DESC LIMIT 1")
    fun latestMinute(): Flow<HrMinuteEntity?>

    /** @return the new row id, or -1 when the alert was already stored (a resend). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlert(alert: AlertEntity): Long

    @Query("SELECT * FROM alerts ORDER BY atMs DESC")
    fun alerts(): Flow<List<AlertEntity>>

    @Query("SELECT * FROM alerts WHERE atMs >= :from AND atMs < :until ORDER BY atMs DESC")
    fun alertsBetween(from: Long, until: Long): Flow<List<AlertEntity>>

    @Query("SELECT * FROM spo2_attempts WHERE tsMs >= :from AND tsMs < :until ORDER BY tsMs DESC")
    fun attemptsBetween(from: Long, until: Long): Flow<List<Spo2AttemptEntity>>

    @Query("SELECT COUNT(*) FROM alerts WHERE read = 0")
    fun unreadAlertCount(): Flow<Int>

    @Query("SELECT MAX(atMs) FROM alerts WHERE trend = :trend")
    suspend fun lastTrendAlert(trend: String): Long?

    @Query("SELECT * FROM hr_minutes WHERE minuteStartMs >= :fromMs AND minuteStartMs < :toMs ORDER BY minuteStartMs")
    suspend fun minutesBetween(fromMs: Long, toMs: Long): List<HrMinuteEntity>

    @Query("DELETE FROM alerts WHERE bpRecordId = :recordId")
    suspend fun deleteReadingAlerts(recordId: String)

    @Query("SELECT * FROM alerts WHERE pendingSinceMs IS NOT NULL AND read = 0")
    suspend fun pendingAlerts(): List<AlertEntity>

    @Query("SELECT * FROM alerts WHERE id = :id")
    suspend fun alertById(id: String): AlertEntity?

    @Query("UPDATE alerts SET watchPosted = :watchPosted, phonePosted = :phonePosted, pendingSinceMs = NULL WHERE id = :id AND read = 0")
    suspend fun finishDelivery(id: String, watchPosted: Boolean?, phonePosted: Boolean): Int

    @Query("UPDATE alerts SET read = 1, pendingSinceMs = NULL WHERE id = :id")
    suspend fun markAlertRead(id: String): Int

    @Query("SELECT id FROM alerts WHERE read = 0")
    suspend fun unreadAlertIds(): List<String>

    @Query("UPDATE alerts SET read = 1, pendingSinceMs = NULL WHERE id IN (:ids)")
    suspend fun markRead(ids: List<String>)

    @Query("DELETE FROM hr_minutes")
    suspend fun deleteMinutes()

    @Query("DELETE FROM alerts WHERE id LIKE 'demo-%'")
    suspend fun deleteDemoAlerts(): Int

    @Query("DELETE FROM alerts")
    suspend fun deleteAlerts()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertActivities(changes: List<ActivityChangeEntity>)

    @Query("SELECT * FROM activity_changes WHERE atMs >= :fromMs ORDER BY atMs")
    fun activitiesSince(fromMs: Long): Flow<List<ActivityChangeEntity>>

    @Query("SELECT * FROM activity_changes WHERE atMs >= :fromMs ORDER BY atMs")
    suspend fun activitiesSinceOnce(fromMs: Long): List<ActivityChangeEntity>

    @Query("SELECT * FROM activity_changes ORDER BY atMs")
    suspend fun allActivities(): List<ActivityChangeEntity>

    @Query("SELECT * FROM hr_minutes ORDER BY minuteStartMs")
    suspend fun allMinutes(): List<HrMinuteEntity>

    @Query("DELETE FROM activity_changes")
    suspend fun deleteActivities()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSleepEpochs(epochs: List<SleepEpochEntity>)

    @Query("SELECT * FROM sleep_epochs WHERE epochStartMs IN (:starts)")
    suspend fun sleepEpochsAt(starts: List<Long>): List<SleepEpochEntity>

    @Query("SELECT * FROM sleep_epochs WHERE epochStartMs >= :fromMs AND epochStartMs < :toMs ORDER BY epochStartMs")
    suspend fun sleepEpochsBetween(fromMs: Long, toMs: Long): List<SleepEpochEntity>

    @Query("SELECT * FROM sleep_epochs ORDER BY epochStartMs")
    suspend fun allSleepEpochs(): List<SleepEpochEntity>

    @Query("DELETE FROM sleep_epochs WHERE epochStartMs < :beforeMs")
    suspend fun deleteSleepEpochsBefore(beforeMs: Long)

    @Query("DELETE FROM sleep_epochs")
    suspend fun deleteSleepEpochs()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSleepStages(stages: List<SleepStageEntity>)

    @Query("DELETE FROM sleep_stages WHERE sleepDay = :sleepDay")
    suspend fun deleteSleepStagesForDay(sleepDay: Long)

    @Query("SELECT * FROM sleep_stages WHERE sleepDay >= :fromDay ORDER BY sleepDay, epochStartMs")
    fun sleepStagesSinceDay(fromDay: Long): Flow<List<SleepStageEntity>>

    @Query("SELECT * FROM sleep_stages WHERE sleepDay = :sleepDay ORDER BY epochStartMs")
    suspend fun sleepStagesForDay(sleepDay: Long): List<SleepStageEntity>

    @Query("SELECT * FROM sleep_stages ORDER BY sleepDay, epochStartMs")
    suspend fun allSleepStages(): List<SleepStageEntity>

    @Query("DELETE FROM sleep_stages WHERE sleepDay < :beforeDay")
    suspend fun deleteSleepStagesBeforeDay(beforeDay: Long)

    @Query("DELETE FROM sleep_stages")
    suspend fun deleteSleepStages()

    @Transaction
    suspend fun replaceSleepStagesForDay(
        sleepDay: Long,
        stages: List<SleepStageEntity>,
        pruneBeforeDay: Long? = null,
    ) {
        deleteSleepStagesForDay(sleepDay)
        if (stages.isNotEmpty()) insertSleepStages(stages)
        if (pruneBeforeDay != null) deleteSleepStagesBeforeDay(pruneBeforeDay)
    }

    @Transaction
    suspend fun storeBatchTransaction(
        incoming: List<HrMinuteEntity>,
        spo2: List<Spo2SampleEntity>,
        temps: List<TempSampleEntity>,
        stress: List<StressSampleEntity>,
        spo2Attempts: List<Spo2AttemptEntity>,
        pruneAttemptsBeforeMs: Long?,
        stands: List<StandProbeEntity>,
        activities: List<ActivityChangeEntity> = emptyList(),
        sleepEpochs: List<SleepEpochEntity> = emptyList(),
        pruneSleepEpochsBeforeMs: Long? = null,
    ): Long? {
        if (incoming.isNotEmpty()) {
            val byMinute = incoming.map { it.minuteStartMs }.distinct().chunked(500).flatMap { minutesAt(it) }
                .associate { it.minuteStartMs to with(HeartRepository) { it.toMinute() } }.toMutableMap()
            for (e in incoming) {
                val m = with(HeartRepository) { e.toMinute() }
                val merged = byMinute[e.minuteStartMs]?.let { HeartRepository.merge(it, m) } ?: m
                byMinute[e.minuteStartMs] = merged
            }
            val incomingKeys = incoming.mapTo(LinkedHashSet(incoming.size)) { it.minuteStartMs }
            insertMinutes(incomingKeys.mapNotNull { k -> byMinute[k]?.let { with(HeartRepository) { it.toEntity() } } })
        }
        if (spo2.isNotEmpty()) insertSpo2(spo2)
        if (temps.isNotEmpty()) insertTemps(temps)
        if (stress.isNotEmpty()) insertStress(stress)
        if (spo2Attempts.isNotEmpty()) {
            insertSpo2Attempts(spo2Attempts)
            if (pruneAttemptsBeforeMs != null) deleteSpo2AttemptsBefore(pruneAttemptsBeforeMs)
        }
        if (stands.isNotEmpty()) insertStandProbes(stands)
        if (activities.isNotEmpty()) insertActivities(activities)
        if (sleepEpochs.isNotEmpty()) {
            val byEpoch = sleepEpochs.map { it.epochStartMs }.distinct().chunked(500).flatMap { sleepEpochsAt(it) }
                .associate { it.epochStartMs to with(HeartRepository) { it.toEpoch() } }.toMutableMap()
            for (e in sleepEpochs) {
                val incomingEpoch = with(HeartRepository) { e.toEpoch() }
                val merged = byEpoch[e.epochStartMs]?.let { SleepEpoch.merge(it, incomingEpoch) } ?: incomingEpoch
                byEpoch[e.epochStartMs] = merged
            }
            val incomingKeys = sleepEpochs.map { it.epochStartMs }.toSet()
            insertSleepEpochs(incomingKeys.mapNotNull { k -> byEpoch[k]?.let { with(HeartRepository) { it.toEntity() } } })
            if (pruneSleepEpochsBeforeMs != null) deleteSleepEpochsBefore(pruneSleepEpochsBeforeMs)
        }
        // As of the newest data stored: a probe can arrive before the still minutes it needs.
        return if (incoming.isNotEmpty() || stands.isNotEmpty()) {
            listOfNotNull(newestMinuteMs()?.plus(60_000L), newestStandProbeMs()).maxOrNull()
        } else {
            null
        }
    }

    @Transaction
    suspend fun deleteAllTransaction() {
        deleteSpo2()
        deleteSpo2Attempts()
        deleteTemps()
        deleteStress()
        deleteMinutes()
        deleteStandProbes()
        deleteRiseSymptoms()
        deleteAlerts()
        deleteActivities()
        deleteSleepEpochs()
        deleteSleepStages()
    }
}
