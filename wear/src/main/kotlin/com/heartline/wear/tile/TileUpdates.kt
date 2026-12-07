// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.tile

import com.heartline.logging.HLog
import android.content.ComponentName
import android.content.Context
import androidx.glance.wear.GlanceWearWidget
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.heartline.wear.bp.WatchBpStore
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.monitor.WatchSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * Pushes fresh data to the tiles and watch-face complications: a new record or calibration
 * updates everything at once; heart rate (a new value every minute) at most every 5 minutes.
 */
class TileUpdates(
    private val context: Context,
    private val records: WatchRecordStore,
    private val bp: WatchBpStore,
    private val settings: WatchSettingsStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        this.scope = scope
        combine(
            records.recent.map { list -> list.firstOrNull()?.id },
            bp.calibration.map { it?.id },
            settings.settings.map { it.temperatureFahrenheit }.distinctUntilChanged(),
        ) { a, b, c -> Triple(a, b, c) }
            .distinctUntilChanged()
            .drop(1)
            .debounce(1_000)
            .onEach { requestAll("data") }
            .launchIn(scope)
        settings.heart
            .drop(1)
            .onEach {
                val at = now()
                val elapsed = at - settings.lastHeartTilePushMs
                if (elapsed < 0L || elapsed >= HEART_EVERY_MS) {
                    settings.lastHeartTilePushMs = at
                    requestHeart()
                }
            }
            .launchIn(scope)
    }

    fun requestAll(reason: String, scope: CoroutineScope = this.scope) =
        request(ALL_CARDS, COMPLICATIONS, reason, scope)

    fun requestHeart(reason: String = "heart", scope: CoroutineScope = this.scope) =
        request(listOf { HeartCard(null) }, listOf(HeartRateComplicationService::class.java), reason, scope)

    private fun request(
        cards: List<() -> GlanceWearWidget>,
        complications: List<Class<*>>,
        reason: String,
        scope: CoroutineScope
    ) {
        HLog.i(TAG, "update cards (${cards.size}) and complications (${complications.size}) ($reason)")
        scope.launch {
            cards.forEach { card -> runCatching { card().triggerUpdateAll(context) }.onFailure { HLog.w(TAG, "card update failed", it) } }
        }
        complications.forEach { cls ->
            runCatching { ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, cls)).requestUpdateAll() }
        }
    }

    companion object {
        private const val TAG = "Heartline/Tiles"
        private const val HEART_EVERY_MS = 5 * 60_000L

        val COMPLICATIONS: List<Class<*>> = listOf(
            HeartRateComplicationService::class.java,
            EcgComplicationService::class.java,
            BpComplicationService::class.java,
            StressComplicationService::class.java,
            Spo2ComplicationService::class.java,
            BodyComplicationService::class.java,
            TemperatureComplicationService::class.java,
            TodayComplicationService::class.java,
        )
    }
}
