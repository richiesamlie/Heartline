// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.tile

import android.content.Context
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.Severity
import com.heartline.shared.profile.StressLevel
import com.heartline.wear.R
import com.heartline.wear.bp.WatchBpStore
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.format.label
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.nav.WatchRoutes
import com.heartline.wear.quick.WatchProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Watch routes the tiles open (MainActivity.EXTRA_ROUTE); must match the watch nav graph. */
internal typealias TileRoutes = WatchRoutes

/** The app's metric icons (vector drawables), used by the cards and complications. */
internal object TileIcons {
    fun drawable(metric: Metric) = when (metric) {
        Metric.ECG -> R.drawable.ic_metric_ecg
        Metric.BLOOD_PRESSURE -> R.drawable.ic_metric_bp
        Metric.HEART_RATE -> R.drawable.ic_metric_heart
        Metric.SPO2 -> R.drawable.ic_metric_spo2
        Metric.SKIN_TEMPERATURE -> R.drawable.ic_metric_temp
        Metric.BODY_COMPOSITION -> R.drawable.ic_metric_body
        Metric.STRESS -> R.drawable.ic_metric_stress
    }

    /** The same icons for the cards: copies without arc commands, which Remote Compose can't draw yet. */
    fun card(metric: Metric) = when (metric) {
        Metric.BLOOD_PRESSURE -> R.drawable.ic_card_bp
        Metric.STRESS -> R.drawable.ic_card_stress
        else -> drawable(metric)
    }
}

internal fun BpCategory.severity() = when (this) {
    BpCategory.NORMAL -> Severity.NORMAL
    BpCategory.ELEVATED, BpCategory.HIGH_STAGE_1 -> Severity.WARN
    BpCategory.HIGH_STAGE_2, BpCategory.CRISIS -> Severity.ALERT
}

internal fun StressLevel.severity() = when (this) {
    StressLevel.LOW -> Severity.NORMAL
    StressLevel.MEDIUM -> Severity.WARN
    StressLevel.HIGH -> Severity.ALERT
}

internal val StressLevel.label: Int
    get() = when (this) {
        StressLevel.LOW -> R.string.stress_low
        StressLevel.MEDIUM -> R.string.stress_medium
        StressLevel.HIGH -> R.string.stress_high
    }

/** Reads what tiles and complications show from the watch's own stores (works without the phone). */
class TileDataLoader(
    private val context: Context,
    private val records: WatchRecordStore,
    private val settings: WatchSettingsStore,
    private val bp: WatchBpStore,
    private val profiles: WatchProfileStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(): TileData = withContext(Dispatchers.Default) {
        val nowMs = now()
        val monitor = settings.settings.value
        val showName = monitor.showNameOnWatch
        val zone = java.time.ZoneId.systemDefault()
        val history = records.historyOnce()
        val streak = com.heartline.shared.profile.Streak.of(
            com.heartline.shared.profile.DailyGoal.byDay(history, zone),
            monitor.dailyGoal,
            java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate(),
        )
        TileData.from(
            history.take(RECENT_LIMIT),
            settings.latestHeartRate,
            bp.calibration.value?.takeIf { it.isValid(nowMs) }?.daysLeft(nowMs),
            settings.heartToday(),
            nowMs = nowMs,
            name = profiles?.profile?.value?.displayName?.takeIf { showName },
            fahrenheit = monitor.temperatureFahrenheit,
        ) { ecg -> ecg.result?.let { context.getString(it.label) } }.copy(goal = monitor.dailyGoal, streak = streak, accent = monitor.accent)
    }

    /** Lightweight loader for heart-rate cards and complications (skips full 400-row history and streak work). */
    suspend fun loadHeart(includeLastEcg: Boolean = true): TileData = withContext(Dispatchers.Default) {
        val monitor = settings.settings.value
        val ecg = if (includeLastEcg) {
            records.latestOnce(RECENT_LIMIT).firstOrNull { it.summary is RecordSummary.Ecg }
        } else {
            null
        }
        val ecgSummary = ecg?.summary as? RecordSummary.Ecg
        val heart = settings.heartToday()
        val now = java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneId.systemDefault())
        val hours = heart?.hours.orEmpty().let { h ->
            if (h.isEmpty()) h else h.subList((now.hour - 11).coerceAtLeast(0), now.hour + 1)
        }
        TileData(
            heartRate = heart?.bpm ?: settings.latestHeartRate,
            lastEcg = ecgSummary?.result?.let { context.getString(it.label) },
            lastBp = null,
            bpDaysLeft = null,
            heartMin = heart?.min,
            heartMax = heart?.max,
            ecgResult = ecgSummary?.result,
            ecgAtMs = ecg?.startedAtMs,
            heartHours = hours,
            accent = monitor.accent,
        )
    }

    private companion object {
        const val RECENT_LIMIT = 50
    }
}
