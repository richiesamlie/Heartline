// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.remote

import com.heartline.logging.HLog
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.MeasureHint
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureResult
import com.heartline.shared.sync.MeasureStage
import com.heartline.shared.sync.MeasureState
import com.heartline.wear.sensor.QuickHint
import com.heartline.wear.sensor.SensorProblem
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/** How long a result the phone asked for stays on the watch before the screen closes by itself. */
internal const val REMOTE_RESULT_MS = 8_000L

/**
 * Measurements started from the phone: knows whether the watch is already measuring (then the
 * phone is told [MeasureProblem.BUSY]), passes the phone's cancels on, and gives each session a
 * [RemoteMeasureReporter].
 */
class RemoteMeasureCoordinator(
    private val sendState: suspend (MeasureState) -> Boolean,
    private val sendResult: suspend (MeasureResult) -> Unit,
    private val scope: CoroutineScope,
    private val onBusy: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val stateLock = Any()
    private var localMeasuring = 0
    private val remoteMeasuring = mutableMapOf<String, Int>()
    private val open = mutableSetOf<String>()
    private val cancelledIds = ArrayDeque<String>()
    private val finishedIds = ArrayDeque<String>()
    private val cancelled = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Session ids the phone cancelled. */
    val cancels: SharedFlow<String> = cancelled.asSharedFlow()

    /** True while any measurement screen on the watch is recording. */
    val busy: Boolean
        get() = synchronized(stateLock) { localMeasuring > 0 || remoteMeasuring.isNotEmpty() }

    /**
     * True while an uncancelled measurement (other than [sessionId]) is active or open.
     * Cancelled remote sessions still tearing down in UI do not block a replacement request.
     */
    fun isBusyFor(sessionId: String?): Boolean = synchronized(stateLock) {
        localMeasuring > 0 ||
            remoteMeasuring.keys.any { it != sessionId && it !in cancelledIds } ||
            open.any { it != sessionId && it !in cancelledIds }
    }

    /** A measurement started (true) or stopped (false) recording. */
    fun recording(on: Boolean, sessionId: String? = null) {
        val becameBusy = synchronized(stateLock) {
            val wasBusy = localMeasuring > 0 || remoteMeasuring.isNotEmpty()
            if (sessionId == null) {
                localMeasuring = if (on) localMeasuring + 1 else (localMeasuring - 1).coerceAtLeast(0)
            } else if (on) {
                remoteMeasuring[sessionId] = (remoteMeasuring[sessionId] ?: 0) + 1
            } else {
                val next = (remoteMeasuring[sessionId] ?: 0) - 1
                if (next > 0) remoteMeasuring[sessionId] = next else remoteMeasuring.remove(sessionId)
            }
            !wasBusy && (localMeasuring > 0 || remoteMeasuring.isNotEmpty())
        }
        if (becameBusy) onBusy()
    }

    fun onCancel(sessionId: String) {
        HLog.i(TAG, "phone cancelled $sessionId")
        synchronized(stateLock) {
            if (sessionId !in cancelledIds) {
                if (cancelledIds.size >= MAX_CANCELLED_IDS) cancelledIds.removeFirst()
                cancelledIds.addLast(sessionId)
            }
        }
        cancelled.tryEmit(sessionId)
    }

    /** True if the phone already cancelled [sessionId] (e.g. before the launch intent arrived). */
    fun isCancelled(sessionId: String): Boolean = synchronized(stateLock) { sessionId in cancelledIds }

    fun reporter(link: RemoteMeasureLink): RemoteMeasureReporter {
        synchronized(stateLock) { open += link.sessionId }
        return RemoteMeasureReporter(link, sendState, sendResult, scope, now) {
            synchronized(stateLock) {
                open -= link.sessionId
                markFinishedLocked(link.sessionId)
            }
        }
    }

    private fun markFinishedLocked(sessionId: String) {
        if (sessionId !in finishedIds) {
            if (finishedIds.size >= MAX_FINISHED_IDS) finishedIds.removeFirst()
            finishedIds.addLast(sessionId)
        }
    }

    /** True once [sessionId] has finished (so delayed deep-link intents can never re-run it). */
    fun isFinished(sessionId: String): Boolean = synchronized(stateLock) { sessionId in finishedIds }

    /**
     * True while [sessionId] is being measured: the phone asks again when it hears nothing for a
     * few seconds, and that repeat must not start a second measurement.
     */
    fun isOpen(sessionId: String): Boolean = synchronized(stateLock) { sessionId in open }

    /** Tells the phone at once that [link] cannot start (the watch app isn't ready or is busy). */
    fun reject(link: RemoteMeasureLink, problem: MeasureProblem) {
        HLog.i(TAG, "rejected ${link.metric} ${link.sessionId}: $problem")
        RemoteMeasureReporter(link, sendState, sendResult, scope, now) {
            synchronized(stateLock) { markFinishedLocked(link.sessionId) }
        }.reject(problem)
    }

    companion object {
        const val TAG = "Heartline/Measure"
        private const val MAX_CANCELLED_IDS = 32
        private const val MAX_FINISHED_IDS = 64

        /** The watch screen went off (or another app came up) during a phone's measurement, which goes on. */
        fun logHidden(link: RemoteMeasureLink) = HLog.i(TAG, "${link.metric} ${link.sessionId}: watch screen hidden, still measuring")
    }
}

/**
 * Reports one session to the phone: progress at most once a second (any change of stage, hint or
 * live value goes at once) and the outcome exactly once, through the outbox.
 */
class RemoteMeasureReporter(
    val link: RemoteMeasureLink,
    private val sendState: suspend (MeasureState) -> Boolean,
    private val sendResult: suspend (MeasureResult) -> Unit,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val onFinished: () -> Unit = {},
) {
    private val stateLock = Any()
    private val sendQueue = ArrayDeque<suspend () -> Unit>()
    private var draining = false
    private var seq = 0
    private var last: MeasureState? = null
    private var lastSentAt = Long.MIN_VALUE
    private var hintSince = 0L
    private val startedAt = now()

    @Volatile
    var finished = false
        private set

    val hasReported: Boolean
        get() = synchronized(stateLock) { last != null }

    private fun enqueueSendLocked(block: suspend () -> Unit): Boolean {
        sendQueue.addLast(block)
        if (draining) return false
        draining = true
        return true
    }

    private fun startDrain() {
        scope.launch {
            while (true) {
                val next = synchronized(stateLock) {
                    if (sendQueue.isEmpty()) {
                        draining = false
                        null
                    } else {
                        sendQueue.removeFirst()
                    }
                } ?: return@launch
                try {
                    next()
                } catch (e: CancellationException) {
                    synchronized(stateLock) { draining = false }
                    throw e
                } catch (t: Throwable) {
                    HLog.w(RemoteMeasureCoordinator.TAG, "${link.metric} ${link.sessionId}: send failed", t)
                }
            }
        }
    }

    fun report(
        stage: MeasureStage,
        progress: Float = 0f,
        secondsLeft: Int? = null,
        hint: MeasureHint = MeasureHint.NONE,
        live: Int? = null,
        reason: MeasureProblem? = null,
    ) {
        val state: MeasureState
        val changed: Boolean
        val shouldDrain: Boolean
        synchronized(stateLock) {
            if (finished) return
            val previous = last
            val t = now()
            // A hint stays at least HINT_HOLD_MS, so the phone doesn't flicker when the sensor
            // alternates between "moved" and "fine" every few hundred milliseconds.
            @Suppress("NAME_SHADOWING")
            val hint = if (hint == MeasureHint.NONE && previous != null && previous.hint != MeasureHint.NONE && t - hintSince < HINT_HOLD_MS) previous.hint else hint
            if (hint != MeasureHint.NONE && previous?.hint != hint) hintSince = t
            changed = previous == null || previous.stage != stage || previous.hint != hint || previous.reason != reason
            if (!changed && t - lastSentAt < INTERVAL_MS) return
            state = MeasureState(link.sessionId, link.metric, stage, ++seq, progress.coerceIn(0f, 1f), secondsLeft, hint, live, reason, link.round)
            last = state
            lastSentAt = t
            shouldDrain = enqueueSendLocked { sendState(state) }
        }
        if (changed) HLog.i(RemoteMeasureCoordinator.TAG, "${link.metric} ${link.sessionId}: $stage hint=$hint${reason?.let { " reason=$it" } ?: ""}")
        if (shouldDrain) startDrain()
    }

    fun reject(problem: MeasureProblem) {
        report(MeasureStage.REJECTED, reason = problem)
        finish(MeasureOutcome.FAILED, problem)
    }

    fun finish(outcome: MeasureOutcome, problem: MeasureProblem? = null, recordId: String? = null, summary: RecordSummary? = null) {
        val result: MeasureResult
        val shouldDrain: Boolean
        synchronized(stateLock) {
            if (finished) return
            finished = true
            result = MeasureResult(UUID.randomUUID().toString(), link.sessionId, link.metric, outcome, problem, recordId, summary, startedAt, link.round)
            shouldDrain = enqueueSendLocked { sendResult(result) }
        }
        onFinished()
        HLog.i(RemoteMeasureCoordinator.TAG, "${link.metric} ${link.sessionId} ended: $outcome${problem?.let { " ($it)" } ?: ""}")
        if (shouldDrain) startDrain()
    }

    companion object {
        const val INTERVAL_MS = 1_000L

        /** The shortest time a hint is shown (on the watch and the phone). */
        const val HINT_HOLD_MS = 1_500L

        fun hint(hint: QuickHint?): MeasureHint = when (hint) {
            null -> MeasureHint.NONE
            QuickHint.HOLD_STILL, QuickHint.MEASURING_AGAIN -> MeasureHint.HOLD_STILL
            QuickHint.WRIST_CONTACT -> MeasureHint.WRIST_CONTACT
            else -> MeasureHint.LOW_SIGNAL
        }

        fun problem(problem: SensorProblem?, hint: QuickHint? = null): MeasureProblem = when (problem) {
            SensorProblem.PERMISSION -> MeasureProblem.PERMISSION
            SensorProblem.SDK_POLICY -> MeasureProblem.SDK_POLICY
            SensorProblem.SERVICE_MISSING, SensorProblem.SERVICE_OUTDATED, SensorProblem.NOT_SUPPORTED -> MeasureProblem.SENSOR
            SensorProblem.OFF_BODY -> MeasureProblem.WRIST_CONTACT
            null -> when (hint) {
                QuickHint.HOLD_STILL -> MeasureProblem.MOVING
                QuickHint.WRIST_CONTACT -> MeasureProblem.WRIST_CONTACT
                null -> MeasureProblem.OTHER
                else -> MeasureProblem.LOW_SIGNAL
            }
        }

        fun newSessionId(): String = UUID.randomUUID().toString()
    }
}
