// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.bp

import com.heartline.logging.HLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.bp.BpDatasetExporter
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.BpValidation
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.share.BpShareReading
import com.heartline.phone.share.BpShareSummary
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpPair
import com.heartline.shared.bp.BpAccuracy
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.bp.BpConformal
import com.heartline.shared.bp.BpDrift
import com.heartline.shared.bp.BpProfile
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.bp.CalibrationPoint
import com.heartline.shared.bp.PpgFeatureVector
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.CaptureRequest
import com.heartline.shared.sync.Protocol
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.math.roundToInt

private const val BP_TAG = "Heartline/BP"

data class BpReadingUi(
    val id: String,
    val date: String,
    val time: String,
    val systolic: Int,
    val diastolic: Int,
    val pulse: Int?,
    val uncertainty: Int? = null,
    /** Outside what the calibration covered: an extrapolation. */
    val beyondCalibration: Boolean = false,
    val confirmed: Boolean = false,
    /** Refined by the phone's personal model; [watchSystolic]/[watchDiastolic] is what the watch showed. */
    val watchSystolic: Int? = null,
    val watchDiastolic: Int? = null,
    /** Algorithm 6: the channels fused (comma-separated BpChannel names) and the body's state. */
    val channels: String? = null,
    val bodyState: String? = null,
    val heartRateDominated: Boolean = false,
    val atMs: Long = 0L,
) {
    val category get() = BpCategory.of(systolic, diastolic)

    val pulsePressure: Int get() = systolic - diastolic

    val mapMmHg: Int get() = ((systolic + 2.0 * diastolic) / 3.0).roundToInt()

    /** The ± is too wide for a category (algorithm 6.5): the number and ± are shown without one. */
    val wideRange get() = (uncertainty ?: 0) > com.heartline.shared.bp.BpEstimator.RANGE_ONLY_SD
    val safety get() = BpSafety.of(systolic, diastolic).let {
        if (it == BpSafety.VERY_HIGH && heartRateDominated) BpSafety.NONE else it
    }
    val refined get() = watchSystolic != null
}

data class BpCategoryShare(
    val normal: Int = 0,
    val elevated: Int = 0,
    val stage1: Int = 0,
    val stage2OrCrisis: Int = 0,
) {
    val total: Int get() = normal + elevated + stage1 + stage2OrCrisis
}

data class BpWindowSummary(
    val average7: Pair<Int, Int>? = null,
    val average30: Pair<Int, Int>? = null,
    val morningAverage: Pair<Int, Int>? = null,
    val eveningAverage: Pair<Int, Int>? = null,
    val categoryShare30: BpCategoryShare? = null,
)

/** Pure 7/30-day window, morning/evening split, and category breakdown summaries for BP. */
object BpSummaryFormat {
    fun summarize(
        readings: List<BpReadingUi>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): BpWindowSummary {
        fun averageOf(list: List<BpReadingUi>): Pair<Int, Int>? {
            if (list.isEmpty()) return null
            return list.map { it.systolic }.average().roundToInt() to list.map { it.diastolic }.average().roundToInt()
        }
        fun window(days: Int) = readings.filter { it.atMs > 0L && nowMs - it.atMs <= days * BpCalibration.DAY_MS }
        val w7 = window(7)
        val w30 = window(30)
        val morning = w30.filter { Instant.ofEpochMilli(it.atMs).atZone(zone).hour in 4..11 }
        val evening = w30.filter { Instant.ofEpochMilli(it.atMs).atZone(zone).hour in 17..23 }
        val categorized = w30.filter { !it.wideRange }
        val share = if (categorized.size >= 2) {
            BpCategoryShare(
                normal = categorized.count { it.category == BpCategory.NORMAL },
                elevated = categorized.count { it.category == BpCategory.ELEVATED },
                stage1 = categorized.count { it.category == BpCategory.HIGH_STAGE_1 },
                stage2OrCrisis = categorized.count { it.category == BpCategory.HIGH_STAGE_2 || it.category == BpCategory.CRISIS },
            )
        } else {
            null
        }
        return BpWindowSummary(
            average7 = averageOf(w7),
            average30 = averageOf(w30),
            morningAverage = averageOf(morning),
            eveningAverage = averageOf(evening),
            categoryShare30 = share,
        )
    }
}

data class BpHomeUi(
    val calibrated: Boolean = false,
    val daysLeft: Int = 0,
    val latest: BpReadingUi? = null,
    val readings: List<BpReadingUi> = emptyList(),
    val average7: Pair<Int, Int>? = null,
    val average30: Pair<Int, Int>? = null,
    /** Watch-vs-cuff agreement from validation checks, if any were done. */
    val accuracy: BpAccuracy? = null,
    /** The latest reading can still be compared with a cuff (recent and not yet compared). */
    val canValidateLatest: Boolean = false,
    /** Recent readings suggest pressure has moved away from the calibration: ask for a cuff check. */
    val drift: BpDrift.Direction? = null,
    /** Cuff checks keep disagreeing the same way: a fresh calibration is due. */
    val recalibrate: Boolean = false,
    /** Cuff systolic range the calibration has seen (base rounds plus cuff checks). */
    val calibrationSpan: IntRange? = null,
    val cuffChecksInCalibration: Int = 0,
    /** ± that covered 80 % of this user's cuff checks (split-conformal), once there are enough. */
    val personalRange80: Int? = null,
    /** Conditions and medicines that change the model (algorithm 5), stored with the calibration. */
    val profile: BpProfile = BpProfile.NONE,
    val morningAverage: Pair<Int, Int>? = null,
    val eveningAverage: Pair<Int, Int>? = null,
    val categoryShare30: BpCategoryShare? = null,
) {
    fun toShareSummary() = BpShareSummary(
        readings = readings.map { r ->
            BpShareReading(
                date = r.date,
                time = r.time,
                systolic = r.systolic,
                diastolic = r.diastolic,
                pulse = r.pulse,
                uncertainty = r.uncertainty,
                beyondCalibration = r.beyondCalibration,
                confirmed = r.confirmed,
                refined = r.refined,
                watchSystolic = r.watchSystolic,
                watchDiastolic = r.watchDiastolic,
                channels = r.channels,
                bodyState = r.bodyState,
                category = r.category,
                wideRange = r.wideRange,
                safety = r.safety,
            )
        },
        average7 = average7,
        average30 = average30,
        accuracy = accuracy,
    )
}

class BpHomeViewModel(
    private val repository: BpRepository,
    formatter: RecordFormatter,
    private val exporter: BpDatasetExporter,
    private val exportsDir: java.io.File? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    val state: StateFlow<BpHomeUi> = combine(repository.calibration, repository.readings, repository.validations) { calibration, records, validations ->
        val readings = records.mapNotNull { r ->
            val s = r.summary as? RecordSummary.BloodPressure ?: return@mapNotNull null
            BpReadingUi(
                r.id,
                formatter.date(r.startedAtMs),
                formatter.time(r.startedAtMs),
                s.systolic,
                s.diastolic,
                s.pulse,
                s.uncertainty,
                s.beyondCalibration,
                s.confirmed,
                s.watchSystolic,
                s.watchDiastolic,
                s.channels,
                s.bodyState,
                s.heartRateDominated,
                atMs = r.startedAtMs,
            ) to r.startedAtMs
        }
        val nowMs = now()
        val uiReadings = readings.map { it.first }
        val latest = readings.firstOrNull()
        val windowSummary = BpSummaryFormat.summarize(uiReadings, nowMs, zone)
        BpHomeUi(
            calibrated = calibration?.isValid(nowMs) == true,
            daysLeft = calibration?.daysLeft(nowMs) ?: 0,
            latest = readings.firstOrNull()?.first,
            readings = uiReadings,
            average7 = windowSummary.average7,
            average30 = windowSummary.average30,
            accuracy = BpAccuracy.of(validations.map { BpPair(it.watchSystolic, it.watchDiastolic, it.cuffSystolic, it.cuffDiastolic) }),
            canValidateLatest = latest != null && nowMs - latest.second <= VALIDATION_WINDOW_MS && validations.none { it.readingId == latest.first.id },
            drift = calibration?.takeIf { it.isValid(nowMs) }?.let { cal ->
                // Readings since the last cuff point that keep landing beyond the calibration, the same way.
                val since = cal.timedPoints().maxOf { it.second }
                val reference = cal.timedPoints().map { it.first.cuffSystolic }.average()
                BpDrift.fromReadings(readings.filter { it.second > since }.reversed().map { (ui, _) -> ui.beyondCalibration to ui.systolic - reference })
            },
            recalibrate = calibration?.takeIf { it.isValid(nowMs) }?.let { cal ->
                // Cuff checks that keep disagreeing the same way although each one was added to the calibration.
                BpDrift.fromResiduals(validations.filter { it.atMs >= cal.createdAtMs }.sortedBy { it.atMs }.map { (it.watchSystolic - it.cuffSystolic).toDouble() }) != null
            } ?: false,
            calibrationSpan = calibration?.takeIf { it.isValid(nowMs) }?.systolicSpan,
            cuffChecksInCalibration = calibration?.extraPoints?.size ?: 0,
            personalRange80 = BpConformal.halfWidth(validations.map { (it.watchSystolic - it.cuffSystolic).toDouble() })?.roundToInt(),
            profile = calibration?.profile ?: BpProfile.NONE,
            morningAverage = windowSummary.morningAverage,
            eveningAverage = windowSummary.eveningAverage,
            categoryShare30 = windowSummary.categoryShare30,
        )
    }.flowOn(computeDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BpHomeUi())

    /** Updates the health profile on the current calibration and sends it to the watch. */
    fun saveProfile(profile: BpProfile) {
        viewModelScope.launch { repository.saveProfile(profile) }
    }

    /** Stores a cuff reading taken right after the latest watch reading. @return false for implausible values. */
    fun validateLatest(systolic: Int?, diastolic: Int?): Boolean {
        val latest = state.value.latest ?: return false
        if (systolic == null || diastolic == null || systolic !in 70..250 || diastolic !in 40..150 || systolic <= diastolic + 10) return false
        val watchSys = latest.watchSystolic ?: latest.systolic
        val watchDia = latest.watchDiastolic ?: latest.diastolic
        HLog.i(
            BP_TAG,
            "BP cuff check: watch=$watchSys/$watchDia ±${latest.uncertainty} cuff=$systolic/$diastolic " +
                "diff=${"%+d".format(watchSys - systolic)}/${"%+d".format(watchDia - diastolic)}",
        )
        viewModelScope.launch {
            repository.addValidation(BpValidation(newId(), latest.id, now(), watchSys, watchDia, systolic, diastolic))
        }
        return true
    }

    /** The user's BP data (calibration and cuff-checked readings with raw PPG) as JSON, for offline analysis. */
    /** Every raw session log with the calibration and cuff checks, as a zip (see [BpDatasetExporter.exportSessions]). */
    suspend fun exportSessions(fileName: String): java.io.File = exportSessions(checkNotNull(exportsDir) { "exportsDir missing" }, fileName)

    suspend fun exportDataset(fileName: String): java.io.File = exportDataset(checkNotNull(exportsDir) { "exportsDir missing" }, fileName)

    /** Every raw session log with the calibration and cuff checks, as a zip (see [BpDatasetExporter.exportSessions]). */
    suspend fun exportSessions(dir: java.io.File, fileName: String): java.io.File = exporter.exportSessions(java.io.File(dir, fileName))

    suspend fun exportDataset(dir: java.io.File, fileName: String): java.io.File = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val data = exporter.dataset()
        java.io.File(dir.apply { mkdirs() }, fileName).apply { writeText(data?.let { Protocol.json.encodeToString(it) } ?: "{}") }
    }

    private companion object {
        /** A cuff reading only says something about a watch reading taken within the last half hour. */
        const val VALIDATION_WINDOW_MS = 30 * 60_000L
    }
}

/**
 * State of the cuff calibration wizard: 3 seated rounds, then an optional standing round
 * ([Phase.OFFER_STANDING]) so the model also sees how this user's pulse and pressure respond to
 * standing (algorithm 5). [profile]: the user's conditions and medicines, saved with it.
 */
data class CalibrationUi(
    val round: Int = 1,
    val phase: Phase = Phase.INTRO,
    val completedRounds: Int = 0,
    val inputError: Boolean = false,
    val savingCuff: Boolean = false,
    val cuffSaveError: Boolean = false,
    val profile: BpProfile = BpProfile.NONE,
    /** How the watch is doing with the current round, when the phone runs it ([MeasureUi]). */
    val watch: com.heartline.phone.measure.MeasureUi? = null,
) {
    enum class Phase { INTRO, WAITING_FOR_WATCH, ENTER_CUFF, OFFER_STANDING, DONE }

    val standingRound: Boolean get() = round == BpCalibration.STANDING_ROUND
}

class CalibrationViewModel(
    private val repository: BpRepository,
    /** Opens the calibration screen on the watch right away (it then runs each round by itself). */
    private val openOnWatch: suspend (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Runs each round from the phone (the watch measures at once and reports every step). */
    private val measure: com.heartline.phone.measure.MeasureSessionManager? = null,
) : ViewModel() {
    private val mutable = MutableStateFlow(CalibrationUi())
    val state: StateFlow<CalibrationUi> = mutable.asStateFlow()
    private val captureId = newId()
    private val points = mutableListOf<CalibrationPoint>()
    private var captured: PpgFeatureVector? = null
    private var capturedPpg: List<Float>? = null
    private var capturedGravity: List<Double>? = null
    private var capturedChannels: com.heartline.shared.bp.ChannelCapture? = null
    private var capturedSessionId: String? = null
    private var fallbackSessionId: String? = null
    private var lastCaptureResultId: String? = null

    init {
        // A recalibration keeps the profile the user already entered.
        viewModelScope.launch {
            repository.calibration.first()?.profile?.let { p -> if (mutable.value.phase == CalibrationUi.Phase.INTRO) mutable.value = mutable.value.copy(profile = p) }
        }
        viewModelScope.launch {
            repository.captureResults.collect { result ->
                val ui = mutable.value
                if (result.id != lastCaptureResultId && result.captureId == captureId && result.round == ui.round && ui.phase == CalibrationUi.Phase.WAITING_FOR_WATCH) {
                    lastCaptureResultId = result.id
                    captured = result.features
                    capturedPpg = result.ppg
                    capturedGravity = result.gravity
                    capturedChannels = result.capture
                    capturedSessionId = result.sessionId
                    mutable.value = ui.copy(phase = CalibrationUi.Phase.ENTER_CUFF, watch = null)
                }
            }
        }
    }

    init {
        measure?.let { manager ->
            viewModelScope.launch {
                manager.state.collect { session ->
                    val ui = mutable.value
                    if (ui.phase != CalibrationUi.Phase.WAITING_FOR_WATCH) return@collect
                    val ours = session?.takeIf { it.metric == com.heartline.shared.model.Metric.BLOOD_PRESSURE && it.round == ui.round }
                    if (ours?.issue == com.heartline.phone.measure.MeasureIssue.WATCH_OUTDATED) {
                        // An older watch app runs the round itself once its calibration screen is open.
                        if (fallbackSessionId != ours.sessionId) {
                            fallbackSessionId = ours.sessionId
                            repository.requestCapture(CaptureRequest(captureId, ui.round))
                            openOnWatch(CALIBRATION_ROUTE)
                        }
                        mutable.value = ui.copy(watch = null)
                    } else {
                        mutable.value = ui.copy(watch = ours)
                    }
                }
            }
        }
    }

    /** Asks the watch for round [round]: run from the phone when it can, else the watch's calibration screen. */
    private suspend fun requestRound(round: Int) {
        if (measure != null) {
            measure.start(com.heartline.shared.model.Metric.BLOOD_PRESSURE, round, captureId = captureId)
        } else {
            repository.requestCapture(CaptureRequest(captureId, round))
            openOnWatch(CALIBRATION_ROUTE)
        }
    }

    /** The round didn't work out on the watch: ask for it again. */
    fun retryRound() = viewModelScope.launch { requestRound(mutable.value.round) }

    /** Measure this round the old way: open the calibration screen on the watch. */
    fun openRoundOnWatch() = viewModelScope.launch {
        measure?.cancel()
        repository.requestCapture(CaptureRequest(captureId, mutable.value.round))
        openOnWatch(CALIBRATION_ROUTE)
        mutable.value = mutable.value.copy(watch = null)
    }

    /** Leaving the wizard stops a round still measuring. */
    override fun onCleared() {
        if (mutable.value.watch?.active == true) measure?.cancel()
        measure?.dismiss()
        super.onCleared()
    }

    fun setProfile(profile: BpProfile) {
        mutable.value = mutable.value.copy(profile = profile)
    }


    /** Asks the watch to record this round; the open calibration screen there starts measuring at once. */
    fun startRound() = viewModelScope.launch {
        mutable.value = mutable.value.copy(phase = CalibrationUi.Phase.WAITING_FOR_WATCH, inputError = false)
        requestRound(mutable.value.round)
    }

    fun submitCuff(systolic: Int?, diastolic: Int?, pulse: Int?) = viewModelScope.launch {
        val ui = mutable.value
        if (ui.savingCuff || ui.phase != CalibrationUi.Phase.ENTER_CUFF) return@launch
        val features = captured
        val pulseValid = pulse == null || pulse in 30..220
        val valid = systolic != null && diastolic != null && systolic in 70..250 && diastolic in 40..150 && systolic > diastolic + 10 && pulseValid
        if (features == null || !valid) {
            mutable.value = ui.copy(inputError = true)
            return@launch
        }
        mutable.value = ui.copy(savingCuff = true, inputError = false, cuffSaveError = false)
        val sessionId = capturedSessionId
        try {
            // Complete the raw session before accepting the round.
            sessionId?.let { repository.annotateSession(it, systolic, diastolic, pulse) }
        } catch (_: java.io.IOException) {
            mutable.value = ui.copy(savingCuff = false, inputError = false, cuffSaveError = true)
            return@launch
        }
        HLog.i(BP_TAG, "Saved cuff input for calibration round ${ui.round}")
        // Full captures preserve the cuff reference across all available channels.
        points += capturedChannels?.let { CalibrationPoint.of(it, systolic, diastolic, pulse, standing = ui.standingRound, sessionId = sessionId) }
            ?: CalibrationPoint(features, systolic, diastolic, pulse, capturedPpg, gravity = capturedGravity, standing = ui.standingRound, sessionId = sessionId)
        captured = null
        capturedPpg = null
        capturedGravity = null
        capturedChannels = null
        capturedSessionId = null
        when {
            points.size < BpCalibration.REQUIRED_POINTS -> {
                mutable.value = ui.copy(
                    round = ui.round + 1,
                    phase = CalibrationUi.Phase.WAITING_FOR_WATCH,
                    completedRounds = points.size,
                    inputError = false,
                    savingCuff = false,
                    cuffSaveError = false,
                    watch = null,
                )
                requestRound(ui.round + 1)
            }
            else -> save()
        }
    }

    /** The optional 4th round: standing, watch arm across the chest at heart level. */
    fun addStandingRound() = viewModelScope.launch {
        mutable.value = mutable.value.copy(round = BpCalibration.STANDING_ROUND, phase = CalibrationUi.Phase.WAITING_FOR_WATCH, inputError = false, watch = null)
        requestRound(BpCalibration.STANDING_ROUND)
    }

    /** Saves the calibration without the standing round. */
    fun finish() = viewModelScope.launch { save() }

    private suspend fun save() {
        repository.saveCalibration(BpCalibration(newId(), now(), points.toList(), profile = mutable.value.profile))
        mutable.value = mutable.value.copy(phase = CalibrationUi.Phase.DONE, completedRounds = points.size, inputError = false, savingCuff = false, cuffSaveError = false)
    }

    private companion object {
        const val CALIBRATION_ROUTE = "bp_calibration"
    }
}
