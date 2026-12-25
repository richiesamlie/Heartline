// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.measure

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.measure.MeasureIssue
import com.heartline.phone.measure.MeasureSessionManager
import com.heartline.phone.measure.MeasureStep
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.Features
import com.heartline.shared.sync.MeasureHint
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureResult
import com.heartline.shared.sync.MeasureStage
import com.heartline.shared.sync.MeasureState
import com.heartline.shared.sync.PeerProbe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class MeasureSessionTest {
    private val scope = TestScope(StandardTestDispatcher())
    private var probe = PeerProbe.REACHABLE
    private var features: List<String>? = listOf(Features.REMOTE_MEASURE)
    private var calibrated = true
    private var opens = true
    private val opened = mutableListOf<String>()
    private val cancelled = mutableListOf<String>()
    private var record: Pair<String, RecordSummary>? = null
    private var ids = 0

    private val manager = MeasureSessionManager(
        probe = { probe },
        features = { features },
        calibrated = { calibrated },
        open = { opened += it; opens },
        cancelOnWatch = { cancelled += it; true },
        recordSince = { _, _ -> record },
        scope = scope,
        now = { scope.testScheduler.currentTime },
        newId = { "s${++ids}" },
    )

    private fun state(stage: MeasureStage, seq: Int, progress: Float = 0f, hint: MeasureHint = MeasureHint.NONE, live: Int? = null, reason: MeasureProblem? = null) =
        MeasureState("s1", Metric.SPO2, stage, seq, progress, 10, hint, live, reason)

    @Test fun opensTheRemoteRouteAndFollowsTheWatch() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(listOf("remote/SPO2?session=s1"), opened)
        assertEquals(MeasureStep.WAITING_WATCH, manager.state.value!!.step)

        manager.onState(state(MeasureStage.ACCEPTED, 1))
        assertEquals(MeasureStep.PREPARING, manager.state.value!!.step)
        manager.onState(state(MeasureStage.MEASURING, 3, 0.5f, MeasureHint.HOLD_STILL))
        manager.onState(state(MeasureStage.MEASURING, 2, 0.2f))
        val ui = manager.state.value!!
        assertEquals(MeasureStep.MEASURING, ui.step)
        assertEquals("a late state is ignored", 0.5f, ui.progress, 0f)
        assertEquals(MeasureHint.HOLD_STILL, ui.hint)

        val summary = RecordSummary.Spo2(97, 66, false)
        manager.onResult(MeasureResult("r", "s1", Metric.SPO2, MeasureOutcome.OK, recordId = "rec", summary = summary))
        assertEquals(MeasureStep.RESULT, manager.state.value!!.step)
        assertEquals(summary, manager.state.value!!.summary)
        assertEquals("rec", manager.state.value!!.recordId)
    }

    @Test fun serviceFailureIsNotReportedAsAnUnpairedWatch() {
        probe = PeerProbe.SERVICES_UNAVAILABLE
        manager.start(Metric.HEART_RATE)
        scope.runCurrent()
        assertEquals(MeasureIssue.LINK_UNAVAILABLE, manager.state.value!!.issue)
        assertTrue(opened.isEmpty())
    }

    @Test fun noWatchIsSaidAtOnce() {
        probe = PeerProbe.NO_DEVICE
        manager.start(Metric.HEART_RATE)
        scope.runCurrent()
        assertEquals(MeasureIssue.NO_WATCH, manager.state.value!!.issue)
        assertTrue(opened.isEmpty())
    }

    @Test fun anOlderWatchAppIsSentToTheOldWay() {
        features = emptyList()
        manager.start(Metric.STRESS)
        scope.runCurrent()
        assertEquals(MeasureIssue.WATCH_OUTDATED, manager.state.value!!.issue)
        assertEquals("quick/STRESS", manager.state.value!!.watchRoute)
    }

    @Test fun unknownFeaturesStillTry() {
        features = null
        manager.start(Metric.STRESS)
        scope.runCurrent()
        assertEquals(1, opened.size)
    }

    @Test fun bloodPressureNeedsACalibrationButARoundDoesNot() {
        calibrated = false
        manager.start(Metric.BLOOD_PRESSURE)
        scope.runCurrent()
        assertEquals(MeasureIssue.NEEDS_CALIBRATION, manager.state.value!!.issue)
        manager.start(Metric.BLOOD_PRESSURE, round = 2)
        scope.runCurrent()
        assertEquals(listOf("remote/BLOOD_PRESSURE?session=s2&round=2"), opened)
        assertEquals("bp_calibration", manager.state.value!!.watchRoute)
    }

    @Test fun aWatchThatDoesntAnswerTimesOut() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        scope.advanceTimeBy(MeasureSessionManager.ACCEPT_TIMEOUT_MS + 1)
        assertEquals(MeasureIssue.NO_RESPONSE, manager.state.value!!.issue)
    }

    /** The first request was lost (the watch app was restarting): asked once more, then given up. */
    @Test fun aWatchThatDoesntAnswerIsAskedOnceMore() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        scope.advanceTimeBy(MeasureSessionManager.REOPEN_AFTER_MS + 1)
        assertEquals(listOf("remote/SPO2?session=s1", "remote/SPO2?session=s1"), opened)
        scope.advanceTimeBy(MeasureSessionManager.ACCEPT_TIMEOUT_MS)
        assertEquals(2, opened.size)
        assertEquals(MeasureIssue.NO_RESPONSE, manager.state.value!!.issue)
    }

    @Test fun anAnsweringWatchIsNotAskedAgain() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.onState(state(MeasureStage.ACCEPTED, 1))
        scope.advanceTimeBy(MeasureSessionManager.REOPEN_AFTER_MS + 1)
        assertEquals(1, opened.size)
    }

    @Test fun openingFailureIsNoResponse() {
        opens = false
        manager.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(MeasureIssue.NO_RESPONSE, manager.state.value!!.issue)
    }

    @Test fun rejectionCarriesTheWatchReason() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.onState(state(MeasureStage.REJECTED, 1, reason = MeasureProblem.BUSY))
        assertEquals(MeasureIssue.BUSY, manager.state.value!!.issue)
    }

    @Test fun silenceWhileMeasuringIsLostUnlessTheRecordCame() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.onState(state(MeasureStage.MEASURING, 1, 0.4f))
        scope.advanceTimeBy(MeasureSessionManager.SILENCE_TIMEOUT_MS + 1)
        assertEquals(MeasureIssue.LOST, manager.state.value!!.issue)

        manager.retry()
        scope.runCurrent()
        manager.onState(MeasureState("s2", Metric.SPO2, MeasureStage.MEASURING, 1, 0.9f))
        record = "rec" to RecordSummary.Spo2(96, null, false)
        scope.advanceTimeBy(MeasureSessionManager.SILENCE_TIMEOUT_MS + 1)
        assertEquals(MeasureStep.RESULT, manager.state.value!!.step)
        assertEquals("rec", manager.state.value!!.recordId)
    }

    @Test fun cancelStopsTheWatchToo() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.cancel()
        scope.runCurrent()
        assertEquals(listOf("s1"), cancelled)
        assertEquals(MeasureIssue.CANCELLED, manager.state.value!!.issue)
        manager.dismiss()
        assertNull(manager.state.value)
    }

    @Test fun outcomesFromTheWatchMapToIssues() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.onResult(MeasureResult("r", "s1", Metric.SPO2, MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT))
        assertEquals(MeasureIssue.WATCH_LEFT, manager.state.value!!.issue)
        manager.retry()
        scope.runCurrent()
        manager.onResult(MeasureResult("r2", "s2", Metric.SPO2, MeasureOutcome.FAILED, MeasureProblem.MOVING))
        assertEquals(MeasureIssue.MOVING, manager.state.value!!.issue)
    }

    @Test fun startingTheSameMeasurementAgainKeepsTheSession() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(1, opened.size)
        manager.start(Metric.STRESS)
        scope.runCurrent()
        assertEquals(listOf("s1"), cancelled)
        assertEquals(Metric.STRESS, manager.state.value!!.metric)
    }

    @Test fun ecgAndBodyCompositionNeverMeasureFromThePhone() {
        manager.start(Metric.ECG)
        scope.runCurrent()
        assertEquals(MeasureIssue.OTHER, manager.state.value!!.issue)
        assertTrue(opened.isEmpty())
    }

    @Test fun progressIsPredictedBetweenMessagesButNotFarAhead() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        manager.onState(state(MeasureStage.MEASURING, 1, 0.10f))
        scope.advanceTimeBy(1_000)
        manager.onState(state(MeasureStage.MEASURING, 2, 0.13f))
        val ui = manager.state.value!!
        val at = ui.progressAtMs
        // A message delayed by Bluetooth: the shown progress goes on at about 3 % a second.
        assertEquals(0.16f, ui.progressAt(at + 1_000), 0.01f)
        // …but never more than 8 % ahead of what the watch said.
        assertEquals(0.13f + com.heartline.phone.measure.MeasureUi.MAX_LEAD, ui.progressAt(at + 60_000), 0.001f)
        // A hint stops it.
        manager.onState(state(MeasureStage.MEASURING, 3, 0.13f, MeasureHint.HOLD_STILL))
        val held = manager.state.value!!
        assertEquals(0.13f, held.progressAt(held.progressAtMs + 5_000), 0f)
    }

    @Test fun stateArrivingDuringOpenIsNotOverwrittenByWaitingWatch() {
        lateinit var racer: MeasureSessionManager
        racer = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = {
                racer.onState(MeasureState("s-race", Metric.BLOOD_PRESSURE, MeasureStage.ACCEPTED, 1))
                true
            },
            cancelOnWatch = { true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { 1_000L },
            newId = { "s-race" },
        )
        racer.start(Metric.BLOOD_PRESSURE)
        scope.runCurrent()
        assertEquals(MeasureStep.PREPARING, racer.state.value!!.step)
    }

    @Test fun staleSessionFailureDoesNotCancelNewerSessionWatchdog() {
        val firstOpenGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        lateinit var racer: MeasureSessionManager
        var nextId = 0
        racer = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = { route ->
                if (route.contains("session=s1")) {
                    firstOpenGate.await()
                } else {
                    true
                }
            },
            cancelOnWatch = { true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { scope.testScheduler.currentTime },
            newId = { "s${++nextId}" },
        )

        racer.start(Metric.SPO2)
        scope.runCurrent()
        // s1 is suspended in open(); now start s2 which opens immediately and arms its watchdog.
        racer.start(Metric.HEART_RATE)
        scope.runCurrent()
        assertEquals("s2", racer.state.value!!.sessionId)
        assertEquals(MeasureStep.WAITING_WATCH, racer.state.value!!.step)

        // s1's open() now fails: it must NOT disturb s2 or cancel s2's watchdog.
        firstOpenGate.complete(false)
        scope.runCurrent()
        assertEquals("s2", racer.state.value!!.sessionId)
        assertEquals(MeasureStep.WAITING_WATCH, racer.state.value!!.step)

        scope.advanceTimeBy(MeasureSessionManager.ACCEPT_TIMEOUT_MS + 1)
        assertEquals(MeasureStep.FAILED, racer.state.value!!.step)
        assertEquals(MeasureIssue.NO_RESPONSE, racer.state.value!!.issue)
    }

    @Test fun hungOpenTimesOutToNoResponseViaWatchdog() {
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val hanging = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = { gate.await() },
            cancelOnWatch = { true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { scope.testScheduler.currentTime },
            newId = { "s-hang" },
        )
        hanging.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(MeasureStep.OPENING, hanging.state.value!!.step)
        scope.advanceTimeBy(MeasureSessionManager.OPEN_TIMEOUT_MS + MeasureSessionManager.ACCEPT_TIMEOUT_MS + 1)
        assertEquals(MeasureStep.FAILED, hanging.state.value!!.step)
        assertEquals(MeasureIssue.NO_RESPONSE, hanging.state.value!!.issue)
    }

    @Test fun remoteCalibrationRequiresRemoteCalibrationFeatureAndCarriesCaptureId() {
        features = listOf(Features.REMOTE_MEASURE)
        manager.start(Metric.BLOOD_PRESSURE, round = 2, captureId = "cap-1")
        scope.runCurrent()
        assertEquals(MeasureIssue.WATCH_OUTDATED, manager.state.value!!.issue)
        assertTrue(opened.isEmpty())

        features = listOf(Features.REMOTE_MEASURE, Features.REMOTE_CALIBRATION)
        manager.start(Metric.BLOOD_PRESSURE, round = 2, captureId = "cap-1")
        scope.runCurrent()
        assertEquals(listOf("remote/BLOOD_PRESSURE?session=s2&round=2&capture=cap-1"), opened)
    }

    @Test fun openFastAcceptSkipsRemoteActivityOpener() {
        val fastOpened = mutableListOf<String>()
        lateinit var fastManager: MeasureSessionManager
        fastManager = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = { opened += it; true },
            cancelOnWatch = { cancelled += it; true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { scope.testScheduler.currentTime },
            newId = { "fast-1" },
            openFast = { fastOpened += it; true },
        )

        fastManager.start(Metric.HEART_RATE)
        scope.runCurrent()
        assertEquals(listOf("remote/HEART_RATE?session=fast-1"), fastOpened)
        assertTrue(opened.isEmpty())

        fastManager.onState(MeasureState("fast-1", Metric.HEART_RATE, MeasureStage.ACCEPTED, 1))
        scope.advanceTimeBy(MeasureSessionManager.ACCEPT_TIMEOUT_MS)
        assertTrue(opened.isEmpty())
        assertEquals(1, fastOpened.size)
        assertEquals(MeasureStep.PREPARING, fastManager.state.value!!.step)
    }

    @Test fun openFastFallsBackToOpenWhenWatchSilentThenReopensViaFast() {
        val fastOpened = mutableListOf<String>()
        val remoteOpened = mutableListOf<String>()
        var remoteResult = false
        val fastManager = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = { remoteOpened += it; remoteResult },
            cancelOnWatch = { cancelled += it; true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { scope.testScheduler.currentTime },
            newId = { "fast-2" },
            openFast = { fastOpened += it; true },
        )

        fastManager.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(1, fastOpened.size)
        assertTrue(remoteOpened.isEmpty())
        assertEquals(MeasureStep.WAITING_WATCH, fastManager.state.value!!.step)

        scope.advanceTimeBy(MeasureSessionManager.FAST_ACCEPT_WAIT_MS + 1)
        assertEquals(1, remoteOpened.size)
        // Even if RemoteActivityHelper fails, WAITING_WATCH stays alive because openFast succeeded.
        assertEquals(MeasureStep.WAITING_WATCH, fastManager.state.value!!.step)

        scope.advanceTimeBy(MeasureSessionManager.REOPEN_AFTER_MS)
        assertEquals(2, fastOpened.size)
        assertEquals("open() must not queue a second RemoteActivityHelper intent", 1, remoteOpened.size)
        // Make sure unused var remoteResult is false as tested.
        assertEquals(false, remoteResult)
    }

    @Test fun openFastFailureAndOpenFailureIsImmediateNoResponse() {
        val fastOpened = mutableListOf<String>()
        val remoteOpened = mutableListOf<String>()
        val fastManager = MeasureSessionManager(
            probe = { PeerProbe.REACHABLE },
            features = { listOf(Features.REMOTE_MEASURE) },
            calibrated = { true },
            open = { remoteOpened += it; false },
            cancelOnWatch = { cancelled += it; true },
            recordSince = { _, _ -> null },
            scope = scope,
            now = { scope.testScheduler.currentTime },
            newId = { "fast-fail" },
            openFast = { fastOpened += it; false },
        )

        fastManager.start(Metric.SPO2)
        scope.runCurrent()
        assertEquals(1, fastOpened.size)
        assertEquals(1, remoteOpened.size)
        assertEquals(MeasureIssue.NO_RESPONSE, fastManager.state.value!!.issue)
    }

    @Test fun noResponseTimeoutCancelsSessionOnWatch() {
        manager.start(Metric.SPO2)
        scope.runCurrent()
        scope.advanceTimeBy(MeasureSessionManager.ACCEPT_TIMEOUT_MS + 1)
        assertEquals(MeasureIssue.NO_RESPONSE, manager.state.value!!.issue)
        assertEquals(listOf("s1"), cancelled)
    }
}
