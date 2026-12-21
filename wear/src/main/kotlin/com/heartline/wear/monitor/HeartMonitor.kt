// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.BackgroundWindow
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HealthContext
import com.heartline.shared.hr.HeartBaseline
import com.heartline.shared.hr.HeartHistory
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MinuteAggregator
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.MonitorState
import com.heartline.shared.irn.HeartRateAlertRules
import com.heartline.shared.irn.IrnState
import com.heartline.shared.irn.IrregularRhythmDetector
import com.heartline.shared.profile.Sex
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Where the monitor keeps state between runs and sends its output. */
interface MonitorOutput {
    suspend fun loadIrnState(): IrnState

    suspend fun saveIrnState(state: IrnState)

    /** Recent minutes and alert times; kept in memory only when null. */
    suspend fun loadMonitorState(): MonitorState? = null

    suspend fun saveMonitorState(state: MonitorState) {}

    /** Atomically transforms persisted monitor state when supported; returns null to fall back to load/save. */
    suspend fun updatePersistedMonitorState(transform: (MonitorState) -> MonitorState): MonitorState? = null

    suspend fun enqueueBatch(batch: HrBatch)

    /** Post first, then include the outcome in the durable outbox message. */
    suspend fun deliver(alert: HealthAlert)

    /** Latest completed minute, for complications/tiles. */
    fun latestMinute(bpm: Int) {}
}

/**
 * Background heart logic: aggregates samples into minutes (each labelled rest, sleep, moving or
 * exercise via [activity]), runs the irregular-rhythm check on still one-minute windows every
 * [windowEveryMs], evaluates the high/low heart-rate rules, and batches minutes to the phone every
 * [batchEveryMinutes]. Recent minutes and alert times are persisted through [output], so a new
 * process neither forgets a sustained rate nor repeats an alert.
 */
class HeartMonitor(
    private val output: MonitorOutput,
    private val motion: MotionMonitor,
    private val settings: () -> MonitorSettings,
    private val activity: (minuteStartMs: Long) -> HrContext? = { null },
    private val age: () -> Int? = { null },
    private val sex: () -> Sex? = { null },
    private val zone: ZoneId? = null,
    /** How limits come from the history; replaced only to compare with fixed limits (simulation). */
    private val limitsFor: (history: HeartHistory, today: Long, settings: MonitorSettings, age: Int?, sex: Sex?) -> HeartLimits =
        { h, day, cfg, a, x -> HeartBaseline.limits(h, day, cfg.alertSensitivity, a, x, cfg.health) },
    private val detector: IrregularRhythmDetector = IrregularRhythmDetector(),
    private val rules: HeartRateAlertRules = HeartRateAlertRules(),
    private val windowEveryMs: Long = 15 * 60_000L,
    private val batchEveryMinutes: Int = 15,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Steps the watch counted in a minute, if it knows; the phone uses them for rises after getting up. */
    private val steps: (minuteStartMs: Long) -> Int? = { null },
) {
    private val open = sortedMapOf<Long, MutableList<HrSample>>()
    private val window = mutableListOf<HrSample>()
    private val unsent = sortedMapOf<Long, HrMinute>()
    private var lastWindowStart = Long.MIN_VALUE / 2
    private var state: MonitorState? = null

    /** Result of the last rhythm window: true irregular, false regular, null not readable (or none yet). */
    var lastWindowIrregular: Boolean? = null
        private set

    /** The personal limits used for the latest minutes (null before the first minute). */
    var limits: HeartLimits? = null
        private set

    /** Why the last rhythm window could not be read, for the log. */
    val lastSkipReason: String? get() = detector.lastSkipReason

    suspend fun onSample(raw: HrSample) {
        val sample = addToMinute(raw)

        val cfg = settings()
        if (!cfg.irregularRhythmEnabled) return
        if (window.isEmpty() && sample.tsMs >= lastWindowStart && sample.tsMs - lastWindowStart < windowEveryMs) return
        // A window only starts on a good reading: the tracker's first seconds are often still searching.
        if (window.isEmpty() && !(sample.reliable && sample.onBody)) return
        if (window.isNotEmpty() && sample.tsMs < window.first().tsMs) {
            window.clear()
            if (!(sample.reliable && sample.onBody)) {
                lastWindowStart = Long.MIN_VALUE / 2
                return
            }
            lastWindowStart = sample.tsMs
        } else if (window.isEmpty()) {
            lastWindowStart = sample.tsMs
        }
        window += sample
        if (sample.tsMs - window.first().tsMs >= 60_000) {
            val read = judge(window.toList(), cfg)
            window.clear()
            // A window spoiled by motion or a poor signal is retried on the next minute instead of waiting.
            if (!read) lastWindowStart = Long.MIN_VALUE / 2
        }
    }

    /**
     * A background rhythm window: every reading joins its minute, and only [picked] (the stretch
     * BackgroundWindow.rhythm chose by the readings' own times) is judged, all at once.
     */
    suspend fun onWindow(all: List<HrSample>, picked: List<HrSample>?) {
        window.clear()
        lastWindowIrregular = null
        all.sortedBy { it.tsMs }.forEach { addToMinute(it) }
        val cfg = settings()
        if (cfg.irregularRhythmEnabled && picked != null) judge(picked, cfg)
    }

    private suspend fun addToMinute(raw: HrSample): HrSample {
        val sample = raw.copy(moving = raw.moving || motion.movedBetween(raw.tsMs - 60_000, raw.tsMs))
        val minuteStart = sample.tsMs / MINUTE * MINUTE
        if (open.keys.any { it < minuteStart }) closeMinutes(before = minuteStart)
        open.getOrPut(minuteStart) { mutableListOf() } += sample
        return sample
    }

    /** Judges one window's rhythm; returns whether it could be read. */
    private suspend fun judge(samples: List<HrSample>, cfg: MonitorSettings): Boolean {
        // Read fresh every time: an ECG result is noted in the same stored state between windows.
        val before = output.loadIrnState()
        val (next, alert) = detector.onWindow(before, samples, newId, cfg.irnSensitivity)
        output.saveIrnState(next)
        val read = alert != null || next.windows.lastOrNull()?.startMs == samples.first().tsMs
        lastWindowIrregular = if (alert != null) true else next.windows.lastOrNull()?.takeIf { read }?.irregular
        alert?.let { emit(it) }
        return read
    }

    /** Closes every minute still collecting samples (the end of a passive delivery or a short window). */
    suspend fun closeOpenMinutes() = closeMinutes(before = Long.MAX_VALUE)

    private fun zoneId(): ZoneId = zone ?: ZoneId.systemDefault()

    private suspend fun closeMinutes(before: Long) {
        val rawClosing = open.headMap(before).values.flatten()
        open.headMap(before).clear()
        val closing = BackgroundWindow.unpack(rawClosing.sortedBy { it.tsMs })
        val closed = MinuteAggregator.aggregate(closing, activity, steps)
        if (closed.isEmpty()) return
        val z = zoneId()
        val cfg = settings()
        val wearerAge = age()
        val wearerSex = sex()
        fun applyClosed(current: MonitorState): CloseResult {
            val prevByStart = current.minutes.associateBy { it.minuteStartMs }
            val byStart = prevByStart.toMutableMap()
            val touched = mutableListOf<Pair<HrMinute, HrMinute?>>()
            val mergedMinutes = mutableListOf<HrMinute>()
            closed.forEach { minute ->
                val prev = prevByStart[minute.minuteStartMs]
                val merged = prev?.let { MinuteAggregator.merge(it, minute) } ?: minute
                byStart[minute.minuteStartMs] = merged
                mergedMinutes += merged
                touched += merged to prev
            }
            val newest = byStart.keys.max()
            val kept = byStart.values.filter { newest - it.minuteStartMs <= KEEP_MS }.sortedBy { it.minuteStartMs }
            val latestBpm = byStart.getValue(newest).avgBpm.takeIf { closed.any { it.minuteStartMs == newest } }

            // Learn the wearer's normal from minutes within the current limits (never from an episode).
            val today = HeartBaseline.dayOf(newest, HrContext.REST, z)
            val beforeLimits = limitsFor(current.history, today, cfg, wearerAge, wearerSex)
            // Nor from recovery: a "still" minute soon after moving or a workout is still raised.
            val movedAt = kept.filter { it.activity == HrContext.EXERCISE || it.activity == HrContext.ACTIVE }.map { it.minuteStartMs }
            fun recovering(m: HrMinute) = m.activity == HrContext.REST && movedAt.any { it < m.minuteStartMs && m.minuteStartMs - it <= LEARN_AFTER_MOVING_MS }
            var history = touched.fold(current.history) { h, (merged, prev) ->
                val prevRecorded = prev?.takeIf { it.withinLimits(beforeLimits) && !recovering(it) }
                val nextRecorded = merged.takeIf { it.withinLimits(beforeLimits) && !recovering(it) }
                when {
                    nextRecorded != null -> h.record(nextRecorded, z, previous = prevRecorded)
                    prevRecorded != null -> h.record(merged.copy(activity = HrContext.ACTIVE), z, previous = prevRecorded)
                    else -> h
                }
            }
            val now = limitsFor(history, today, cfg, wearerAge, wearerSex)
            val alerts = rules.evaluate(kept, cfg, now, current.lastAlerts, newId).toMutableList()
            val local = Instant.ofEpochMilli(newest).atZone(z)
            if (cfg.heartMonitoring &&
                cfg.heartRateAlertsEnabled &&
                history.lastTrendDay != today &&
                local.hour >= TREND_HOUR &&
                !cfg.isQuiet(local.hour * 60 + local.minute)
            ) {
                trendAlerts(history, today, now, current.lastAlerts, newest + MINUTE, cfg.health).let { (h, found) ->
                    history = h
                    alerts += found
                }
            }
            val lastAlerts = current.lastAlerts + alerts.associate { HeartRateAlertRules.key(it) to it.atMs }
            return CloseResult(
                next = current.copy(minutes = kept, lastAlerts = lastAlerts, history = history),
                merged = mergedMinutes,
                latestBpm = latestBpm,
                limits = now,
                alerts = alerts,
            )
        }
        var applied: CloseResult? = null
        val persisted = output.updatePersistedMonitorState { current ->
            applyClosed(current).also { applied = it }.next
        }
        val result = if (persisted != null) {
            state = persisted
            applied!!
        } else {
            val current = output.loadMonitorState() ?: state ?: MonitorState()
            applyClosed(current).also { save(it.next) }
        }
        result.merged.forEach { unsent[it.minuteStartMs] = it }
        result.latestBpm?.let { output.latestMinute(it) }
        limits = result.limits
        result.alerts.forEach { emit(it) }
        if (unsent.size >= batchEveryMinutes) flushBatch()
    }

    /** Once a day, after the night: the resting-trend and high-normal notices. */
    private fun trendAlerts(
        history: HeartHistory,
        today: Long,
        limits: HeartLimits,
        last: Map<String, Long>,
        atMs: Long,
        health: HealthContext = HealthContext()
    ): Pair<HeartHistory, List<HealthAlert>> {
        var h = history.copy(lastTrendDay = today)
        val found = mutableListOf<HealthAlert>()
        HeartBaseline.restingTrend(h, today, health)?.let { trend ->
            // Raised nights never become the new normal.
            h = h.markUnusual(trend.days)
            if (last[TREND_KEY]?.let { atMs >= it && atMs - it < TREND_COOLDOWN_MS } != true) {
                found += HealthAlert(newId(), AlertKind.HIGH_HEART_RATE, atMs, trend.latestNight, threshold = trend.threshold, context = HrContext.SLEEP, normal = trend.usual, trend = HeartTrend.ELEVATED_RESTING)
            }
        }
        if (HeartBaseline.highNormal(h, today, limits) && last[HIGH_NORMAL_KEY]?.let { atMs >= it && atMs - it < HIGH_NORMAL_COOLDOWN_MS } != true) {
            found += HealthAlert(newId(), AlertKind.HIGH_HEART_RATE, atMs, limits.restNormal, threshold = HeartBaseline.HIGH_NORMAL, context = HrContext.REST, normal = limits.restNormal, trend = HeartTrend.HIGH_NORMAL)
        }
        return h to found
    }

    private fun HrMinute.withinLimits(l: HeartLimits) = when (activity) {
        HrContext.REST -> avgBpm in l.low..l.high
        HrContext.SLEEP -> avgBpm in l.sleepLow..l.high
        HrContext.EXERCISE -> avgBpm in 25..l.exerciseMax
        HrContext.ACTIVE -> true
    }

    fun clearHistory() {
        resetWindow()
        open.clear()
        unsent.clear()
        lastWindowStart = Long.MIN_VALUE / 2
        state = null
        limits = null
    }

    /** Drops a partly collected rhythm window (e.g. when a short background window ends). */
    fun resetWindow() {
        window.clear()
        lastWindowIrregular = null
    }

    suspend fun flushBatch() {
        if (unsent.isEmpty()) return
        output.enqueueBatch(HrBatch(newId(), unsent.values.toList(), limits))
        unsent.clear()
    }

    private class CloseResult(
        val next: MonitorState,
        val merged: List<HrMinute>,
        val latestBpm: Int?,
        val limits: HeartLimits,
        val alerts: List<HealthAlert>,
    )

    private suspend fun save(next: MonitorState) {
        state = next
        output.saveMonitorState(next)
    }

    private suspend fun emit(alert: HealthAlert) {
        output.deliver(alert)
    }

    private companion object {
        const val MINUTE = 60_000L

        /** Enough history for the rules: the sustain spans plus the recovery time after exercise. */
        const val KEEP_MS = 90 * MINUTE

        /** Minutes after moving or a workout that are not learnt from (heart rate still coming down). */
        const val LEARN_AFTER_MOVING_MS = 15 * MINUTE

        /** The night is over: look at it from 10:00 local time. */
        const val TREND_HOUR = 10
        const val TREND_KEY = "TREND/ELEVATED_RESTING"
        const val HIGH_NORMAL_KEY = "TREND/HIGH_NORMAL"
        const val TREND_COOLDOWN_MS = 3 * 24 * 3_600_000L
        const val HIGH_NORMAL_COOLDOWN_MS = 7 * 24 * 3_600_000L
    }
}
