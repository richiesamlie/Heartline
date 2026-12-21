// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.bp

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.Icons
import com.heartline.bubbles.icons.PhoneAndroid
import com.heartline.bubbles.icons.Sensors
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.heartline.wear.ui.setup.CheckingScreen
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.shared.model.Metric
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.sync.CaptureRequest
import com.heartline.wear.R
import com.heartline.wear.ui.components.Buzz
import com.heartline.wear.ui.components.rememberBuzz
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.ui.SensorErrorScreen
import com.heartline.wear.ui.theme.WearColors
import org.koin.androidx.compose.koinViewModel
import com.heartline.shared.sync.MeasureHint
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureStage
import com.heartline.wear.remote.REMOTE_RESULT_MS
import com.heartline.wear.remote.RemoteMeasureReporter
import kotlinx.coroutines.flow.collectLatest

/**
 * Blood pressure on the watch. With [calibrationSession] the screen stays open for the whole
 * phone-driven calibration: each round the phone starts begins measuring here automatically.
 */
@Composable
fun BpFlow(
    onExit: () -> Unit,
    calibrationSession: Boolean = false,
    onStartCalibration: () -> Unit = {},
    remote: RemoteMeasureReporter? = null,
    vm: BpMeasureViewModel = koinViewModel(key = remote?.link?.sessionId?.let { "bp:$it" }),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val prefs by vm.settings.collectAsStateWithLifecycle()
    val buzz = prefs.haptics
    val capture by vm.pendingCapture.collectAsStateWithLifecycle()
    val remoteCapture = remember(remote) {
        remote?.link?.let { link ->
            val r = link.round
            val cid = link.captureId
            if (r != null && cid != null) CaptureRequest(cid, r) else null
        }
    }
    val activeCapture = remoteCapture ?: capture
    val opened by vm.phoneOpened.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val haptics = LocalHapticFeedback.current
    val permissions = PermissionPolicy.permissionsFor(Metric.BLOOD_PRESSURE, Build.VERSION.SDK_INT).toTypedArray()
    var mode by remember { mutableStateOf(BpMode.QUICK) }
    fun activeRemoteSessionId(): String? = remote?.takeUnless { it.finished }?.link?.sessionId
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it.values.all { ok -> ok }) {
            vm.start(mode, calibrationSession, remoteCapture, activeRemoteSessionId())
        } else {
            vm.onPermissionDenied()
        }
    }
    fun start(chosen: BpMode = BpMode.QUICK, captureRequest: CaptureRequest? = remoteCapture) {
        mode = chosen
        val missing = permissions.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            vm.start(chosen, calibrationSession, captureRequest, activeRemoteSessionId())
        } else {
            launcher.launch(missing.toTypedArray())
        }
    }

    LaunchedEffect(Unit) { if (!calibrationSession) vm.checkReady() }
    val recording = state is BpState.Preparing || state is BpState.Measuring
    if (remote != null) {
        // Started from the phone: a measurement starts at once (a calibration round carrying
        // its capture id also starts at once; older phones still trigger via pendingCapture),
        // and every step goes to the phone.
        LaunchedEffect(Unit) {
            if (vm.isRemoteCancelled(remote.link.sessionId)) {
                remote.finish(MeasureOutcome.CANCELLED)
                onExit()
                return@LaunchedEffect
            }
            if (vm.state.value is BpState.Idle) {
                if (remote.finished) {
                    onExit()
                    return@LaunchedEffect
                }
                if (!remote.hasReported) remote.report(MeasureStage.ACCEPTED)
                if (!calibrationSession || remoteCapture != null) start(captureRequest = remoteCapture)
            }
        }
        LaunchedEffect(remote) {
            vm.remoteCancels.collect { id ->
                if (id == remote.link.sessionId) {
                    vm.cancel()
                    remote.finish(MeasureOutcome.CANCELLED)
                    onExit()
                }
            }
        }
        // From the view model, not the screen's state: the phone hears every step even while the
        // watch screen is off and the screen doesn't update.
        LaunchedEffect(remote) {
            vm.state.collectLatest { s -> when (s) {
                BpState.Idle -> Unit
                BpState.Preparing -> remote.report(MeasureStage.PREPARING)
                is BpState.Measuring -> remote.report(
                    MeasureStage.MEASURING,
                    s.progress,
                    s.secondsLeft,
                    if (s.contact) MeasureHint.NONE else MeasureHint.WRIST_CONTACT,
                    live = s.bpm,
                )
                is BpState.Done -> {
                    val record = vm.lastRecord
                    remote.finish(MeasureOutcome.OK, recordId = record?.id, summary = record?.summary)
                    if (!s.requiresAttention) {
                        kotlinx.coroutines.delay(REMOTE_RESULT_MS)
                        if (vm.state.value === s) {
                            vm.reset()
                            onExit()
                        }
                    }
                }
                is BpState.CalibrationRecorded -> {
                    remote.finish(MeasureOutcome.OK)
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
                BpState.NeedsCalibration -> {
                    remote.reject(MeasureProblem.NEEDS_CALIBRATION)
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
                BpState.OutOfRange, BpState.PoorSignal -> {
                    remote.finish(MeasureOutcome.FAILED, MeasureProblem.LOW_SIGNAL)
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
                BpState.Moving -> {
                    remote.finish(MeasureOutcome.FAILED, MeasureProblem.MOVING)
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
                is BpState.CalibrationRetry -> {
                    remote.finish(MeasureOutcome.FAILED, MeasureProblem.LOW_SIGNAL)
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
                is BpState.Failed -> {
                    remote.finish(MeasureOutcome.FAILED, RemoteMeasureReporter.problem(s.problem))
                    kotlinx.coroutines.delay(REMOTE_RESULT_MS / 2)
                    vm.reset()
                    onExit()
                }
            } }
        }
    }
    // A round requested by the phone via /bp/calib-capture starts right away while this screen is open.
    LaunchedEffect(calibrationSession, capture, remoteCapture, state is BpState.Idle || state is BpState.CalibrationRecorded) {
        if (calibrationSession && remoteCapture == null && capture != null && (state is BpState.Idle || state is BpState.CalibrationRecorded)) {
            start(if (capture?.precise == true) BpMode.PRECISE else BpMode.QUICK, captureRequest = null)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        // Started from the phone, it goes on while the watch screen is off (the wrist lowered to
        // look at the phone); leaving the screen (back) still cancels it, below.
        if (remote != null) {
            if (activity?.isChangingConfigurations != true && !remote.finished) vm.logRemoteHidden(remote.link)
        } else if (activity?.isChangingConfigurations != true && recording) {
            vm.cancel()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                vm.cancel()
                remote?.finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
            }
        }
    }
    val measuring = state as? BpState.Measuring
    val view = LocalView.current
    DisposableEffect(recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }
    val vibrate = rememberBuzz(buzz)
    LaunchedEffect(measuring != null) { if (measuring != null) vibrate(Buzz.STARTED) }
    LaunchedEffect(state is BpState.Done || state is BpState.CalibrationRecorded) {
        when (val s = state) {
            is BpState.Done -> vibrate(
                if (s.requiresAttention) Buzz.ATTENTION else Buzz.DONE,
            )
            is BpState.CalibrationRecorded -> vibrate(Buzz.DONE)
            else -> Unit
        }
    }
    val done = {
        vm.reset()
        onExit()
    }

    when (val s = state) {
        BpState.Idle -> if (calibrationSession && activeCapture == null) {
            CheckingScreen(Icons.Rounded.PhoneAndroid, stringResource(R.string.bp_waiting_phone_title), stringResource(R.string.bp_waiting_phone_body))
        } else {
            BpInstructionScreen(
                activeCapture?.round,
                onStart = { start() },
                onPrecise = if (vm.preciseAvailable && activeCapture == null) ({ start(BpMode.PRECISE) }) else null,
                precise = activeCapture?.precise == true,
            )
        }
        BpState.NeedsCalibration -> BpNeedsCalibrationScreen(
            onOpenOnPhone = { vm.openCalibrationOnPhone(onStartCalibration) },
            opened = opened,
        )
        is BpState.Measuring -> BpMeasuringScreen(
            progress = s.progress,
            secondsLeft = s.secondsLeft,
            trace = s.trace,
            contact = s.contact,
            bpm = s.bpm,
            endIndex = s.endIndex,
            calibrationRound = activeCapture?.round,
            showWave = prefs.liveWave,
            settling = s.settling,
            phase = s.phase,
            fromPhone = remote != null,
        )
        BpState.Preparing -> CheckingScreen(Icons.Rounded.Sensors, stringResource(R.string.metric_bp), stringResource(R.string.bp_preparing))
        is BpState.Done -> BpResultScreen(
            s.systolic,
            s.diastolic,
            s.pulse,
            s.category,
            s.uncertainty,
            beyondCalibration = s.beyondCalibration,
            confirmed = s.confirmed,
            safety = s.safety,
            notValidated = s.notValidated,
            ectopicBeats = s.ectopicBeats,
            bodyState = s.bodyState,
            channels = s.channels,
            postureDiffers = s.postureDiffers,
            wideRange = s.wideRange,
            onMeasureAgain = { start(mode) },
            onDone = done,
        )
        BpState.OutOfRange -> BpOutOfRangeScreen(onRetry = { start(mode) })
        BpState.Moving -> BpOutOfRangeScreen(moving = true, onRetry = { start(mode) })
        is BpState.CalibrationRecorded -> BpCalibrationRecordedScreen(s.round, onDone = done)
        is BpState.CalibrationRetry -> BpCalibrationRetryScreen(s.round, onRetry = { start() })
        BpState.PoorSignal -> SensorErrorScreen(SensorProblem.OFF_BODY, onAction = { vm.reset() })
        is BpState.Failed -> SensorErrorScreen(s.problem, onAction = {
            when {
                s.problem == SensorProblem.SERVICE_MISSING || s.problem == SensorProblem.SERVICE_OUTDATED ->
                    activity?.let(vm::resolveSensors)
                s.problem == SensorProblem.PERMISSION && remote == null -> {
                    vm.reset()
                    start(mode)
                }
                else -> done()
            }
        })
    }
}

internal val BpState.Done.requiresAttention: Boolean
    get() = wideRange || beyondCalibration || safety != com.heartline.shared.bp.BpSafety.NONE || postureDiffers || notValidated ||
        category !in setOf(com.heartline.shared.bp.BpCategory.NORMAL, com.heartline.shared.bp.BpCategory.ELEVATED)
