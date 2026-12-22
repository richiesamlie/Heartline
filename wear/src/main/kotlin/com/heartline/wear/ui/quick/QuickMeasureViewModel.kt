// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.quick

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.logging.HLog
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.UserProfile
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.diag.RawCapture
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.remote.RemoteMeasureCoordinator
import com.heartline.wear.sensor.QuickEvent
import com.heartline.wear.sensor.QuickHint
import com.heartline.wear.sensor.QuickSource
import com.heartline.wear.sensor.SensorException
import com.heartline.wear.sensor.SensorGateway
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.sensor.SyncScheduler
import com.heartline.wear.ui.remote.cancelsFlow
import com.heartline.wear.ui.remote.settingsFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface QuickState {
    data object Idle : QuickState

    data object NeedsProfile : QuickState

    data object Contraindicated : QuickState

    data class Measuring(val progress: Float, val secondsLeft: Int, val hint: QuickHint?, val bpm: Int? = null, val hrvMs: Double? = null) : QuickState

    /** Body composition: today's weight is asked when the last one is over a month old. */
    data class ConfirmWeight(val weightKg: Float) : QuickState

    /** [previous]: the last result of the same kind (for changes); [profile]: for reference ranges. */
    data class Done(val summary: RecordSummary, val previous: RecordSummary? = null, val profile: UserProfile? = null, val recordId: String? = null) : QuickState

    data class Failed(val problem: SensorProblem?, val hint: QuickHint?) : QuickState
}

/** This state for a session file: without the user profile (names, birth date, height, weight). */
internal fun QuickState.forLog(): QuickState = if (this is QuickState.Done) copy(profile = null) else this

/** Runs one SpO2 / skin temperature / body composition / stress measurement and stores it. */
class QuickMeasureViewModel(
    private val source: QuickSource,
    private val profiles: WatchProfileStore,
    private val store: WatchRecordStore,
    private val sync: SyncScheduler,
    private val now: () -> Long = System::currentTimeMillis,
    private val gateway: SensorGateway? = null,
    private val settingsStore: WatchSettingsStore? = null,
    private val coordinator: RemoteMeasureCoordinator? = null,
) : ViewModel() {
    private val mutable = MutableStateFlow<QuickState>(QuickState.Idle)
    val state: StateFlow<QuickState> = mutable.asStateFlow()
    private var job: Job? = null
    @Volatile private var activeRelease: (() -> Unit)? = null
    private var activeSessionId: String? = null

    val metric get() = source.metric

    /** How long the measurement takes, for the countdown before it starts. */
    val seconds: Int get() = source.seconds

    fun start(remoteSessionId: String? = null) {
        if (job?.isActive == true) return
        activeSessionId = remoteSessionId
        if (source.metric == Metric.BODY_COMPOSITION && settingsStore?.settings?.value?.health?.device == true) {
            mutable.value = QuickState.Contraindicated
            return
        }
        val profile = profiles.profile.value
        if (source.metric == Metric.BODY_COMPOSITION && (profile?.isComplete != true || profile.calcSex == null)) {
            mutable.value = QuickState.NeedsProfile
            return
        }
        if (source.metric == Metric.BODY_COMPOSITION && profile != null && profile.weightIsStale(now())) {
            mutable.value = QuickState.ConfirmWeight(profile.weightKg)
            return
        }
        measure(profile)
    }

    /** Saves today's weight (it reaches the phone with the result) and starts the measurement. */
    fun confirmWeight(weightKg: Float) {
        val profile = profiles.profile.value ?: return
        val updated = profile.copy(
            weightKg = weightKg.coerceIn(UserProfile.WEIGHT_KG.start, UserProfile.WEIGHT_KG.endInclusive),
            weightUpdatedAtMs = now(),
        )
        profiles.update(updated)
        measure(updated)
    }

    fun onPermissionDenied() {
        mutable.value = QuickState.Failed(SensorProblem.PERMISSION, null)
    }

    private fun measure(profile: UserProfile?) {
        val startedAt = now()
        val sessionId = activeSessionId
        mutable.value = QuickState.Measuring(0f, source.seconds, null)
        val raw = RawCapture.begin(source.kind.name.lowercase(), mapOf("metric" to source.metric.name))
        coordinator?.recording(true, sessionId)
        val released = AtomicBoolean(false)
        lateinit var release: () -> Unit
        release = {
            if (released.compareAndSet(false, true)) coordinator?.recording(false, sessionId)
            if (activeRelease === release) activeRelease = null
        }
        activeRelease = release
        job = try {
            viewModelScope.launch {
                try {
                    collect(profile, startedAt, release)
                } finally {
                    release()
                    // Every value of every sensor in this measurement, whatever the outcome.
                    RawCapture.end(raw, notes = mapOf("result" to mutable.value.forLog().toString().take(4000)))
                }
            }
        } catch (t: Throwable) {
            release()
            RawCapture.end(raw, notes = mapOf("result" to mutable.value.forLog().toString().take(4000)))
            throw t
        }
    }

    private suspend fun collect(profile: UserProfile?, startedAt: Long, onTerminal: () -> Unit) {
        // SpO2: the sensor gives up near 30 s after an early movement (weak signal, out of time); one
        // more go usually works, as the watch's own app does, so it starts again once by itself.
        var tries = 0
        while (true) {
            tries++
            val failed = measureOnce(profile, startedAt, onTerminal) ?: return
            val again = source.metric == Metric.SPO2 && tries < SPO2_TRIES && failed.problem == null &&
                failed.hint in RETRY_HINTS
            if (!again) {
                onTerminal()
                mutable.value = QuickState.Failed(failed.problem, failed.hint)
                return
            }
            HLog.i(TAG, "SpO2 ended without a result (${failed.hint}): measuring again")
            val current = mutable.value as? QuickState.Measuring
            // The ring starts over: this is a new run of the sensor.
            mutable.value = QuickState.Measuring(0f, source.seconds, QuickHint.MEASURING_AGAIN, current?.bpm, current?.hrvMs)
        }
    }

    /** One run of the sensor; the failure it ended with, or null when it gave a result. */
    private suspend fun measureOnce(profile: UserProfile?, startedAt: Long, onTerminal: () -> Unit): QuickEvent.Failed? {
        var failure: QuickEvent.Failed? = null
        var gotResult = false
        run {
            source.measure(profile)
                .catch { e -> emit(QuickEvent.Failed((e as? SensorException)?.problem ?: SensorProblem.NOT_SUPPORTED)) }
                // A result or a failure ends this run, whether or not the source closes.
                .transformWhile { event ->
                    emit(event)
                    event !is QuickEvent.Result && event !is QuickEvent.Failed
                }
                .collect { event ->
                    when (event) {
                        is QuickEvent.Progress -> {
                            val current = mutable.value as? QuickState.Measuring
                            // Only a real restart moves the ring back (body composition starts over when
                            // a finger is lifted); a hint holds it, it never jumps to the start.
                            val previous = current?.progress ?: 0f
                            val restart = source.metric == Metric.BODY_COMPOSITION && event.hint != null
                            val fraction = if (restart) event.fraction else maxOf(event.fraction, previous)
                            // "Measuring again" stays up for the start of the second run, not one tick.
                            val keepAgain = current?.hint == QuickHint.MEASURING_AGAIN && event.hint == null && fraction < AGAIN_SHOWN_UNTIL
                            mutable.value = QuickState.Measuring(
                                fraction,
                                ((1 - fraction) * source.seconds).toInt().coerceAtLeast(1),
                                if (keepAgain) QuickHint.MEASURING_AGAIN else event.hint,
                                current?.bpm,
                                current?.hrvMs,
                            )
                        }
                        is QuickEvent.Live -> (mutable.value as? QuickState.Measuring)?.let { m ->
                            mutable.value = m.copy(bpm = event.bpm ?: m.bpm, hrvMs = event.hrvMs ?: m.hrvMs)
                        }
                        is QuickEvent.Failed -> failure = event
                        is QuickEvent.Result -> {
                            gotResult = true
                            val previous = store.recent.first().firstOrNull { it.kind == source.kind }?.summary
                            val meta = RecordMeta(UUID.randomUUID().toString(), source.kind, startedAt, now() - startedAt, 0, 0, event.summary)
                            store.add(meta, null)
                            sync.schedule()
                            onTerminal()
                            mutable.value = QuickState.Done(event.summary, previous, profile, meta.id)
                        }
                    }
                }
        }
        if (gotResult) return null
        return failure ?: QuickEvent.Failed(null, QuickHint.LOW_SIGNAL)
    }

    fun cancel() {
        activeRelease?.invoke()
        activeRelease = null
        activeSessionId = null
        job?.cancel()
        mutable.value = QuickState.Idle
    }

    override fun onCleared() {
        if (job?.isActive == true || activeRelease != null) cancel()
        super.onCleared()
    }

    fun reset() {
        mutable.value = QuickState.Idle
    }

    val settings: StateFlow<MonitorSettings> get() = settingsStore.settingsFlow()
    val remoteCancels: SharedFlow<String> get() = coordinator.cancelsFlow()

    fun isRemoteCancelled(sessionId: String): Boolean = coordinator?.isCancelled(sessionId) == true

    fun logRemoteHidden(link: RemoteMeasureLink) {
        RemoteMeasureCoordinator.logHidden(link)
    }

    fun resolveSensors(activity: Activity) {
        gateway?.resolve(activity)
    }

    private companion object {
        const val TAG = "Heartline/Measure"

        /** SpO2 runs at most this often in one measurement (the second after a give-up). */
        const val SPO2_TRIES = 2

        /** Give-ups worth one more go: the sensor's weak signal and out of time. */
        val RETRY_HINTS = setOf(QuickHint.LOW_SIGNAL, QuickHint.TIMED_OUT)

        /** Progress up to which the second run keeps saying "measuring again". */
        const val AGAIN_SHOWN_UNTIL = 0.15f
    }
}
