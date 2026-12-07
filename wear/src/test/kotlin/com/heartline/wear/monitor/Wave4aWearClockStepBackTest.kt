// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.MonitorState
import com.heartline.shared.irn.IrnState
import com.heartline.shared.sample.SyntheticHr
import com.heartline.wear.bp.WatchBpStore
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.tile.TileUpdates
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

class Wave4aWearClockStepBackTest {
    private class Recorder(initialState: MonitorState = MonitorState()) : MonitorOutput {
        var irn = IrnState()
        var monitorState = initialState
        val batches = mutableListOf<HrBatch>()
        val alerts = mutableListOf<HealthAlert>()

        override suspend fun loadIrnState() = irn

        override suspend fun saveIrnState(state: IrnState) {
            irn = state
        }

        override suspend fun loadMonitorState() = monitorState

        override suspend fun saveMonitorState(state: MonitorState) {
            monitorState = state
        }

        override suspend fun enqueueBatch(batch: HrBatch) {
            batches += batch
        }

        override suspend fun enqueueAlert(alert: HealthAlert) {
            alerts += alert
        }

        override fun notify(alert: HealthAlert) = Unit
    }

    @Test
    fun heartMonitorDoesNotStallIrnWindowWhenClockStepsBackward() = runBlocking {
        val out = Recorder()
        var ids = 0
        val monitor = HeartMonitor(out, { false }, { MonitorSettings() }, newId = { "m${ids++}" })
        // Start a window at T=10_000_000 ms (before pre-NTP correction).
        monitor.onSample(SyntheticHr.samples(10_000_000L, 1, bpm = 88.0, seed = 1).single())
        // Clock steps back to T=1_000_000 ms: collection must reset cleanly and complete a 60 s window.
        val earlier = SyntheticHr.samples(1_000_000L, 65, bpm = 92.0, irregularity = 0.35, seed = 2)
        for (s in earlier) monitor.onSample(s)
        assertNotNull("Expected IRN window to complete after backward clock jump", monitor.lastWindowIrregular)
    }

    @Test
    fun heartMonitorTrendAlertCooldownIgnoresFutureAlertTimestamp() = runBlocking {
        val zone = java.time.ZoneOffset.UTC
        val dayMs = 86_400_000L
        val day0 = 20_000L
        // Put 28 normal sleeping nights (~55 bpm) and last 3 nights raised (~65 bpm) so restingTrend triggers.
        val baseDays = (5..33).map { d ->
            com.heartline.shared.hr.DayStats(day0 - d, sleep = mapOf(55 to 40))
        } + listOf(
            com.heartline.shared.hr.DayStats(day0 - 2, sleep = mapOf(65 to 40)),
            com.heartline.shared.hr.DayStats(day0 - 1, sleep = mapOf(65 to 40)),
            com.heartline.shared.hr.DayStats(day0, sleep = mapOf(65 to 40))
        )
        val atTenAm = day0 * dayMs + 10 * 3_600_000L
        val initial = MonitorState(
            history = com.heartline.shared.hr.HeartHistory(baseDays),
            lastAlerts = mapOf(
                "TREND/ELEVATED_RESTING" to atTenAm + 5 * dayMs,
                "TREND/HIGH_NORMAL" to atTenAm + 5 * dayMs
            )
        )
        val out = Recorder(initial)
        var ids = 0
        val fixedLimits = HeartLimits(
            restNormal = 82,
            sleepNormal = 55,
            high = 110,
            low = 45,
            sleepLow = 40,
            exerciseMax = 180,
            restConfidence = 0.9,
            sleepConfidence = 0.9
        )
        val monitor = HeartMonitor(
            out,
            { false },
            { MonitorSettings() },
            zone = zone,
            limitsFor = { _, _, _, _, _ -> fixedLimits },
            newId = { "t${ids++}" }
        )
        monitor.onSample(com.heartline.shared.hr.HrSample(atTenAm, 66, emptyList(), reliable = true, onBody = true))
        monitor.closeOpenMinutes()
        val trendAlert = out.alerts.firstOrNull { it.trend == HeartTrend.ELEVATED_RESTING }
        assertNotNull("Expected elevated resting trend alert despite future lastAlert timestamp", trendAlert)
    }
}

@RunWith(AndroidJUnit4::class)
class Wave4aTileUpdatesClockStepBackTest {
    @Test
    fun tileUpdatesPushesAgainWhenClockStepsBackward() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = WatchDatabase.inMemory(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val dir = File(context.cacheDir, "tile-stepback-test").apply { deleteRecursively() }
            val records = WatchRecordStore(db.records(), dir, db.messages())
            val settings = WatchSettingsStore(context)
            val bp = WatchBpStore(context)
            var nowMs = 1_800_000_000_000L
            settings.lastHeartTilePushMs = 0L

            val updates = TileUpdates(context, records, bp, settings, now = { nowMs })
            updates.start(scope)

            settings.recordHeartRate(68)
            delay(50)
            assertEquals(1_800_000_000_000L, settings.lastHeartTilePushMs)

            // Step clock backward by 1 hour: elapsed < 0 must trigger an update and refresh lastHeartTilePushMs.
            nowMs = 1_799_996_400_000L
            settings.recordHeartRate(72)
            delay(50)
            assertEquals(1_799_996_400_000L, settings.lastHeartTilePushMs)
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
