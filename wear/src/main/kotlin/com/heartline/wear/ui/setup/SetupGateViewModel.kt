// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.setup

import com.heartline.logging.HLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.shared.sync.LinkStage
import com.heartline.shared.sync.PhoneStatus
import com.heartline.shared.sync.SetupTarget
import com.heartline.shared.sync.WatchLinkChecker
import com.heartline.wear.link.PhoneOpener
import com.heartline.wear.link.WatchLinkStore
import com.heartline.wear.sensor.SensorGateway
import com.heartline.wear.sensor.SensorProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** Everything the watch checks before showing its features, in order. */
sealed interface GateState {
    data object CheckingPhone : GateState

    /** No usable link to the phone app (and the watch was never set up with one). */
    data class PhoneProblem(val stage: LinkStage) : GateState

    /** The phone is connected but its onboarding/profile isn't finished. */
    data class SetupIncomplete(val status: PhoneStatus) : GateState

    data object NeedsPermissions : GateState

    data object CheckingSensors : GateState

    /** Health Platform problem found by the probe; SDK_POLICY means developer mode is off. */
    data class SensorIssue(val problem: SensorProblem) : GateState

    /** [offline]: the phone is away right now, but this watch was set up with it before. */
    data class Ready(val offline: Boolean) : GateState
}

/**
 * Runs the watch's setup checks: phone link and handshake, phone-side setup, sensor permissions,
 * then a Health Platform probe (catches developer mode being off before any feature is opened).
 */
class SetupGateViewModel(
    private val checker: WatchLinkChecker,
    private val store: WatchLinkStore,
    private val gateway: SensorGateway,
    private val phone: PhoneOpener,
    private val permissionsGranted: () -> Boolean
) : ViewModel() {
    private val mutable = MutableStateFlow<GateState>(GateState.CheckingPhone)
    val state: StateFlow<GateState> = mutable.asStateFlow()

    private val opened = MutableStateFlow<Boolean?>(null)

    /** Result of the last "Open on phone" tap: true = opened there, false = couldn't reach the phone. */
    val openedOnPhone: StateFlow<Boolean?> = opened.asStateFlow()

    private var job: Job? = null
    private var sensorJob: Job? = null
    private var openJob: Job? = null

    /** Whether the last link check ran without the phone (set up before, phone away now). */
    private var offline = false

    init {
        // Finishing setup on the phone pushes a new status: continue without the user doing anything here.
        viewModelScope.launch {
            store.latest.filterNotNull().collect { stamped ->
                if (mutable.value is GateState.SetupIncomplete && stamped.status.setupComplete) {
                    offline = false
                    launchAfterPhone()
                }
            }
        }
    }

    /** Runs all checks. When already [GateState.Ready], re-checks quietly and only interrupts for a real problem. */
    fun check() {
        if (job?.isActive == true) return
        val quiet = mutable.value is GateState.Ready
        sensorJob?.cancel()
        sensorJob = null
        job = viewModelScope.launch {
            if (!quiet) mutable.value = GateState.CheckingPhone
            val preProbe = if (!quiet && store.wasSetUp && permissionsGranted()) {
                async { safeProbeHealth() }
            } else {
                null
            }
            val link = checker.check(reuseRecent = quiet)
            HLog.i(TAG, "link=${link.stage} status=${link.status?.describe()}")
            val status = link.status
            when {
                link.stage == LinkStage.CONNECTED && status != null && !status.setupComplete -> {
                    preProbe?.cancel()
                    mutable.value = GateState.SetupIncomplete(status)
                }
                link.stage == LinkStage.CONNECTED -> proceed(quiet, offline = false, preProbe = preProbe)
                // Set up before: let the user measure; results wait in the outbox until the phone is back.
                store.wasSetUp && link.stage != LinkStage.INCOMPATIBLE -> proceed(quiet, offline = true, preProbe = preProbe)
                else -> {
                    preProbe?.cancel()
                    mutable.value = GateState.PhoneProblem(link.stage)
                }
            }
        }
    }

    private fun proceed(quiet: Boolean, offline: Boolean, preProbe: Deferred<SensorProblem?>? = null) {
        this.offline = offline
        if (quiet) {
            preProbe?.cancel()
            mutable.value = GateState.Ready(offline)
        } else {
            launchAfterPhone(preProbe)
        }
    }

    private fun launchAfterPhone(preProbe: Deferred<SensorProblem?>? = null) {
        sensorJob?.cancel()
        sensorJob = viewModelScope.launch { afterPhone(preProbe) }
    }

    private suspend fun afterPhone(preProbe: Deferred<SensorProblem?>? = null) {
        if (!permissionsGranted()) {
            preProbe?.cancel()
            mutable.value = GateState.NeedsPermissions
            return
        }
        mutable.value = GateState.CheckingSensors
        val problem = try {
            preProbe?.await() ?: safeProbeHealth()
        } finally {
            preProbe?.cancel()
        }
        mutable.value = if (problem == null) GateState.Ready(offline) else GateState.SensorIssue(problem)
    }

    private suspend fun safeProbeHealth(): SensorProblem? = try {
        gateway.probeHealth()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        HLog.w(TAG, "sensor probe failed unexpectedly", e)
        SensorProblem.NOT_SUPPORTED
    }

    /** After the system permission dialog. */
    fun onPermissionsResult() = launchAfterPhone()

    /** "Check again" on the developer-mode guide and other sensor problems. */
    fun recheckSensors() = launchAfterPhone()

    fun resolveSensors(activity: android.app.Activity) = gateway.resolve(activity)

    fun openOnPhone(target: SetupTarget) {
        openJob?.cancel()
        openJob = viewModelScope.launch {
            opened.value = phone.open(target)
            // Opening the phone app is what fixes "no response": look again once it has started.
            if (opened.value == true && mutable.value is GateState.PhoneProblem) {
                delay(RECHECK_AFTER_OPEN_MS)
                check()
            }
        }
    }

    fun clearOpened() {
        opened.value = null
    }

    private companion object {
        const val TAG = "Heartline/Setup"
        const val RECHECK_AFTER_OPEN_MS = 4_000L
    }
}
