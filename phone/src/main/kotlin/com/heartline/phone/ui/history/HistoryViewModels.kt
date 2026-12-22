// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.history

import android.content.Context
import android.content.res.Resources
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.BpValidation
import com.heartline.phone.data.EmergencyRepository
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.measure.MeasureSessionManager
import com.heartline.phone.report.EcgReportBuilder
import com.heartline.phone.report.PosturalReportBuilder
import com.heartline.phone.summary.EcgSummary
import com.heartline.phone.summary.PosturalReportSummary
import com.heartline.phone.summary.PosturalSummaries
import com.heartline.phone.ui.share.ShareRequest
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.model.Metric
import com.heartline.shared.pots.OrthostaticEventDetector
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sync.PhoneSyncSender
import com.heartline.shared.vitals.VitalsLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import java.io.File

internal data class TodayUiState(
    val goal: List<Metric>,
    val latest: Map<Metric, HealthRecord>,
    val fahrenheit: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
class TodayViewModel(
    private val records: RecordRepository,
    settings: SettingsRepository,
) : ViewModel() {
    private val day = MutableStateFlow<Period?>(null)

    internal fun setDay(period: Period) {
        day.value = period
    }

    internal val state: StateFlow<TodayUiState?> = day.flatMapLatest { period ->
        if (period == null) {
            flowOf(null)
        } else {
            combine(records.observeRange(period.from, period.until), settings.monitor) { rows, prefs ->
                val latest = rows
                    .filter { it.startedAtMs in period.from until period.until }
                    .groupBy { it.kind.metric }
                    .mapValues { (_, group) -> group.maxBy { it.startedAtMs } }
                TodayUiState(prefs.dailyGoal.distinct(), latest, prefs.temperatureFahrenheit)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

class HistoryViewModel(
    private val records: RecordRepository,
    private val heart: HeartRepository,
    private val bp: BpRepository,
    private val settings: SettingsRepository,
    private val emergency: EmergencyRepository,
) : ViewModel() {
    internal fun observe(period: Period, filter: HistoryFilter): Flow<Result<HistoryPage>> {
        val sleepFrom = period.from - 2 * 86_400_000L
        val sleepDayFrom = SleepAnalyzer.dayOf(period.from - 86_400_000L, period.zone)
        val measurements = timeline(records, heart, period.from, period.until)
        val baseEvents = combine(
            heart.alertsBetween(period.from, period.until),
            heart.attemptsBetween(period.from, period.until),
            heart.standProbesBetweenFlow(period.from, period.until),
            bp.validationsBetween(period.from, period.until),
            bp.calibrationsBetween(period.from, period.until),
        ) { alerts, attempts, probes, cuff, calibrations ->
            HistoryEvents(alerts, attempts, probes, cuff, calibrations)
        }
        val sleepInputs = combine(
            heart.activitiesSince(sleepFrom),
            heart.minutes(sleepFrom, period.until),
            heart.sleepStagesSinceDay(sleepDayFrom),
            settings.vitalsLimits,
        ) { activities, minutes, stages, vitals ->
            SleepInputs(activities, minutes, stages, vitals?.tempBaseline)
        }
        val emergencies = if (filter.includesEmergency) {
            emergency.between(period.from, period.until)
        } else {
            flowOf(emptyList())
        }
        val base = combine(measurements, baseEvents, sleepInputs, records.previousReading(period.from)) { readings, events, sleep, prior ->
            HistoryInputs(readings, events, sleep, prior)
        }
        return combine(base, emergencies, settings.monitor) { input, alerts, prefs ->
            val (nights, _) = buildSleepTimeline(
                activities = input.sleep.activities,
                minutes = input.sleep.minutes,
                oxygen = input.readings.oxygen,
                temperatures = input.readings.temperatures,
                stress = input.readings.stress,
                stagesByDay = input.sleep.stages,
                zone = period.zone,
                nowMs = minOf(System.currentTimeMillis(), period.until),
                hrvUnreadable = prefs.health.hrvUnreadable,
                skinTempBaselineC = input.sleep.tempBaseline,
            )
            val rows = input.readings.history(period, filter)
                .withEvents(period, filter, input.events.alerts, input.events.attempts, input.events.probes, input.events.cuff, input.events.calibrations, nights)
            Result.success(HistoryPage(rows, input.prior?.let(period::date), prefs.temperatureFahrenheit, alerts))
        }.catch { emit(Result.failure(it)) }.flowOn(Dispatchers.Default)
    }

    private data class HistoryInputs(
        val readings: Timeline,
        val events: HistoryEvents,
        val sleep: SleepInputs,
        val prior: Long?,
    )

    private data class HistoryEvents(
        val alerts: List<com.heartline.phone.data.AlertRecord>,
        val attempts: List<com.heartline.phone.data.Spo2AttemptRecord>,
        val probes: List<com.heartline.shared.pots.StandProbe>,
        val cuff: List<BpValidation>,
        val calibrations: List<Long>,
    )

    private data class SleepInputs(
        val activities: List<com.heartline.shared.hr.ActivityChange>,
        val minutes: List<com.heartline.shared.hr.HrMinute>,
        val stages: Map<Long, List<com.heartline.shared.sleep.SleepStageEpoch>>,
        val tempBaseline: Float?,
    )
}

internal data class ReportsLoaded(
    val report: HealthReport,
    val snapshot: ExportSnapshot,
)

class ReportsViewModel(
    private val records: RecordRepository,
    private val heart: HeartRepository,
    private val bp: BpRepository,
    private val profile: ProfileRepository,
    private val settings: SettingsRepository,
    private val formatter: RecordFormatter,
    private val ecgReports: EcgReportBuilder,
) : ViewModel() {
    internal fun observe(res: Resources, period: Period, selected: Metric?): Flow<Result<ReportsLoaded>> {
        val all = HistoryFilter(null, Source.ALL, ResultFilter.ALL)
        val events = combine(
            heart.alertsBetween(period.from, period.until),
            heart.attemptsBetween(period.from, period.until),
            heart.standProbesBetweenFlow(period.from, period.until),
            bp.validationsBetween(period.from, period.until),
            bp.calibrationsBetween(period.from, period.until),
        ) { alerts, attempts, probes, cuff, calibrations ->
            { readings: Timeline ->
                readings.inPeriod(period).history(period, all)
                    .withEvents(period, all, alerts, attempts, probes, cuff, calibrations)
                    .values.flatten()
            }
        }
        val rises = combine(
            heart.minutes(period.previous.from - 900_000L, period.until + 600_000L),
            heart.standProbesBetweenFlow(period.previous.from - 900_000L, period.until + 600_000L),
            heart.riseSymptoms,
            profile.profile,
        ) { minutes, probes, symptoms, user ->
            val minimum = OrthostaticEventDetector.minRiseFor(user?.age())
            val found = PosturalSummaries.events(minutes, probes, minOf(System.currentTimeMillis(), period.until + 600_000L), minimum)
            Rises(found.filter { it.startMs in period.from until period.until }, symptoms, found.count { it.startMs in period.previous.from until period.previous.until })
        }
        val sleepFrom = period.from - 2 * 86_400_000L
        val sleepDayFrom = SleepAnalyzer.dayOf(period.from - 86_400_000L, period.zone)
        val sleepInputs = combine(
            heart.activitiesSince(sleepFrom),
            heart.minutes(sleepFrom, period.until),
            heart.sleepStagesSinceDay(sleepDayFrom),
            settings.vitalsLimits,
        ) { activities, minutes, stages, vitals ->
            SleepData(activities, minutes, stages, vitals?.tempBaseline)
        }
        val bpState = combine(bp.validations, bp.calibration) { checks, calibration -> checks to calibration }
        return combine(
            timeline(records, heart, period.previous.from, period.until),
            combine(events, rises, sleepInputs) { entries, detected, sleep -> Triple(entries, detected, sleep) },
            bpState,
            settings.monitor,
        ) { readings, (entryBuilder, detectedRises, sleep), (checks, calibration), prefs ->
            val rows = entryBuilder(readings)
            val (sleepNights, sri) = buildSleepTimeline(
                activities = sleep.activities,
                minutes = sleep.minutes,
                oxygen = readings.oxygen,
                temperatures = readings.temperatures,
                stress = readings.stress,
                stagesByDay = sleep.stages,
                zone = period.zone,
                nowMs = minOf(System.currentTimeMillis(), period.until),
                hrvUnreadable = prefs.health.hrvUnreadable,
                skinTempBaselineC = sleep.tempBaseline,
            )
            val filteredNights = sleepNights.filter { it.endMs in period.from until period.until }
            val inputs = ReportInputs(readings, rows.flatMap { it.attempts }, checks, calibration?.isValid(System.currentTimeMillis()) == true)
            val previous = readings.inPeriod(period.previous).history(period.previous, all).values.flatten()
            val snapshot = ExportSnapshot(
                period = period,
                rows = rows,
                fahrenheit = prefs.temperatureFahrenheit,
                rises = detectedRises,
                previous = previous,
                sleepNights = filteredNights,
                sleepRegularitySri = sri,
                sleepGoalMinutes = prefs.sleepGoalMinutes,
            )
            Result.success(ReportsLoaded(inputs.buildReport(res, period, selected, prefs.dailyGoal, prefs.temperatureFahrenheit), snapshot))
        }.catch { emit(Result.failure(it)) }.flowOn(Dispatchers.Default)
    }

    internal fun request(context: Context, snapshot: ExportSnapshot, selected: Metric?, sleepOnly: Boolean = false): ShareRequest =
        snapshot.request(context, records, formatter, ecgReports, selected, sleepOnly = sleepOnly)

    private data class SleepData(
        val activities: List<com.heartline.shared.hr.ActivityChange>,
        val minutes: List<com.heartline.shared.hr.HrMinute>,
        val stages: Map<Long, List<com.heartline.shared.sleep.SleepStageEpoch>>,
        val tempBaseline: Float?,
    )
}

class RecordViewModel(
    private val records: RecordRepository,
    bp: BpRepository,
    settings: SettingsRepository,
) : ViewModel() {
    val monitor: StateFlow<MonitorSettings?> = settings.monitor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val validations: StateFlow<List<BpValidation>> = bp.validations.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun observe(id: String): Flow<HealthRecord?> = records.observe(id)

    fun observeHistory(atMs: Long): Flow<List<HealthRecord>> = records.observeRange(atMs - 7L * 86_400_000L, atMs + 1L)
}

class AppShellViewModel(
    private val session: MeasureSessionManager,
    private val sync: PhoneSyncSender,
    settings: SettingsRepository,
    private val ecgReports: EcgReportBuilder,
    private val posturalReports: PosturalReportBuilder,
) : ViewModel() {
    val activeMeasureSession: Boolean get() = session.state.value?.active == true
    val monitor: StateFlow<MonitorSettings?> = settings.monitor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val heartLimits: StateFlow<HeartLimits?> = settings.heartLimits.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val vitalsLimits: StateFlow<VitalsLimits?> = settings.vitalsLimits.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    suspend fun requestDelete(id: String) = sync.requestDelete(id)

    fun exportEcgPdf(record: EcgSummary, profile: UserProfile?, name: String?, fileName: String): File =
        ecgReports.export(record, profile, name, fileName)

    fun exportEcgImage(record: EcgSummary, profile: UserProfile?, name: String?, fileName: String): File =
        ecgReports.exportImage(record, profile, name, fileName)

    fun exportPostural(state: PosturalReportSummary, profile: UserProfile?, name: String?, fileName: String): File =
        posturalReports.export(state, profile, name, fileName)
}
