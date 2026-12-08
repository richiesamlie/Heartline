// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.remote

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.Metric
import com.heartline.shared.sync.MeasureHint
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureStage
import com.heartline.wear.remote.RemoteMeasureReporter
import com.heartline.wear.ui.bp.BpFlow
import com.heartline.wear.remote.REMOTE_RESULT_MS
import com.heartline.wear.ui.quick.QuickFlow
import com.heartline.wear.ui.components.Buzz
import com.heartline.wear.ui.components.rememberBuzz
import com.heartline.wear.ui.heart.HeartRateCheckResultScreen
import com.heartline.wear.ui.heart.HeartRateCheckScreen
import com.heartline.wear.ui.heart.HeartRateCheckState
import com.heartline.wear.ui.heart.HeartRateCheckViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.koin.androidx.compose.koinViewModel

/**
 * A measurement the phone started ([link]): it begins at once, shows the same steps as the phone
 * and closes by itself after the result. If the watch is already measuring, the phone is told.
 */
@Composable
fun RemoteMeasureFlow(
    link: RemoteMeasureLink,
    onExit: () -> Unit,
    remoteVm: RemoteMeasureViewModel = koinViewModel(key = "remote:${link.sessionId}"),
) {
    val alreadyEnded = remember(link) {
        !remoteVm.hasActiveReporter && (remoteVm.isCancelled(link.sessionId) || remoteVm.isFinished(link.sessionId))
    }
    if (alreadyEnded) {
        LaunchedEffect(link) { onExit() }
        return
    }
    val busy = remember(link) { !remoteVm.hasActiveReporter && remoteVm.isBusyFor(link.sessionId) }
    if (busy) {
        LaunchedEffect(link) {
            remoteVm.reject(link, MeasureProblem.BUSY)
            onExit()
        }
        return
    }
    val reporter = remember(link) { remoteVm.acquireReporter(link) }
    when (link.metric) {
        Metric.HEART_RATE -> HeartRateCheckFlow(reporter, onExit, remoteVm)
        Metric.BLOOD_PRESSURE -> BpFlow(onExit = onExit, calibrationSession = link.round != null, remote = reporter)
        else -> QuickFlow(link.metric, onExit, remote = reporter)
    }
}

@Composable
private fun HeartRateCheckFlow(
    remote: RemoteMeasureReporter,
    onExit: () -> Unit,
    remoteVm: RemoteMeasureViewModel,
    vm: HeartRateCheckViewModel = koinViewModel(key = "hr:${remote.link.sessionId}"),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val prefs by remoteVm.settings.collectAsStateWithLifecycle()
    val vibrate = rememberBuzz(prefs.haptics)
    val recording = state is HeartRateCheckState.Measuring
    val view = LocalView.current
    val activity = LocalActivity.current
    DisposableEffect(recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(Unit) {
        if (remoteVm.isCancelled(remote.link.sessionId)) {
            remote.finish(MeasureOutcome.CANCELLED)
            onExit()
            return@LaunchedEffect
        }
        if (vm.state.value is HeartRateCheckState.Idle) {
            if (remote.finished) {
                onExit()
                return@LaunchedEffect
            }
            if (!remote.hasReported) remote.report(MeasureStage.ACCEPTED)
            vm.start(remote.link.sessionId)
            vibrate(Buzz.STARTED)
        }
    }
    LaunchedEffect(remote) {
        remoteVm.cancels.collect { id ->
            if (id == remote.link.sessionId) {
                vm.cancel()
                remote.finish(MeasureOutcome.CANCELLED)
                onExit()
            }
        }
    }
    // Started from the phone, the check goes on while the watch screen is off (the wrist lowered
    // to look at the phone); leaving the screen (back) still cancels it, below.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true && !remote.finished) remoteVm.logHidden(remote.link)
    }
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                vm.cancel()
                remote.finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
            }
        }
    }
    // From the view model, not the screen's state: the phone hears every step even while the
    // watch screen is off and the screen doesn't update.
    LaunchedEffect(remote) {
        vm.state.collectLatest { s -> when (s) {
            HeartRateCheckState.Idle -> Unit
            is HeartRateCheckState.Measuring -> remote.report(
                MeasureStage.MEASURING,
                s.progress,
                s.secondsLeft,
                when {
                    s.offWrist -> MeasureHint.WRIST_CONTACT
                    s.weak -> MeasureHint.HOLD_STILL
                    else -> MeasureHint.NONE
                },
                live = s.bpm,
            )
            is HeartRateCheckState.Done -> {
                remote.finish(MeasureOutcome.OK, recordId = s.recordId, summary = s.summary)
                vibrate(Buzz.DONE)
                delay(REMOTE_RESULT_MS)
                onExit()
            }
            HeartRateCheckState.TooFewReadings -> {
                remote.finish(MeasureOutcome.FAILED, MeasureProblem.LOW_SIGNAL)
                vibrate(Buzz.ATTENTION)
                delay(REMOTE_RESULT_MS / 2)
                onExit()
            }
        } }
    }
    when (val s = state) {
        is HeartRateCheckState.Done -> HeartRateCheckResultScreen(s.summary.bpm, s.summary.minBpm, s.summary.maxBpm, onDone = onExit)
        is HeartRateCheckState.Measuring -> HeartRateCheckScreen(s.progress, s.secondsLeft, s.bpm, s.offWrist, weak = s.weak)
        else -> HeartRateCheckScreen(0f, 30, null, hint = state is HeartRateCheckState.TooFewReadings)
    }
}
