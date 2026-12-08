// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.shared.sync.Protocol
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.sensor.SyncScheduler
import com.heartline.wear.ui.sleep.WatchSleepViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class WatchSleepTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun batchSyncAttachesStoredActivities() = runBlocking {
        val db = WatchDatabase.inMemory(context)
        try {
            val store = WatchRecordStore(db.records(), context.filesDir, db.messages())
            val settings = WatchSettingsStore(context, now = { 1_800_000_000_000L })
            settings.recordActivity(ActivityChange(1_799_970_000_000L, WatchActivity.ASLEEP))
            settings.recordActivity(ActivityChange(1_799_995_000_000L, WatchActivity.PASSIVE))
            val output = WatchMonitorOutput(store, settings, WatchNotifier(context), SyncScheduler {}, backgroundSync = {})

            output.enqueueBatch(HrBatch("b1", emptyList()))
            val queued = store.pendingMessages()
            assertEquals(1, queued.size)
            val decoded = Protocol.json.decodeFromString<HrBatch>(queued.single().payload.decodeToString())
            assertEquals(2, decoded.activities.size)

            output.enqueueActivities(settings.activity.changes)
            assertEquals(2, store.pendingMessages().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun batchSyncDeduplicatesUnchangedActivitiesAndResendsOnChangeHelloAndReconnect() = runBlocking {
        val db = WatchDatabase.inMemory(context)
        var nowMs = 1_800_000_000_000L
        try {
            val store = WatchRecordStore(db.records(), context.filesDir, db.messages())
            val settings = WatchSettingsStore(context, now = { nowMs })
            settings.recordActivity(ActivityChange(1_799_970_000_000L, WatchActivity.ASLEEP))
            settings.recordActivity(ActivityChange(1_799_995_000_000L, WatchActivity.PASSIVE))
            val output = WatchMonitorOutput(store, settings, WatchNotifier(context), SyncScheduler {}, backgroundSync = {})

            suspend fun decodeBatch(id: String): HrBatch =
                Protocol.json.decodeFromString(store.pendingMessages().first { it.id == id }.payload.decodeToString())

            // 1. First batch sends full activities.
            output.enqueueBatch(HrBatch("b1", emptyList()))
            assertEquals(2, decodeBatch("b1").activities.size)

            // 2. Unchanged activities on next batch are omitted.
            output.enqueueBatch(HrBatch("b2", emptyList()))
            assertTrue(decodeBatch("b2").activities.isEmpty())

            // 3. New activity change flips signature and re-attaches full timeline.
            settings.recordActivity(ActivityChange(1_800_000_000_000L, WatchActivity.EXERCISE))
            output.enqueueBatch(HrBatch("b3", emptyList()))
            assertEquals(3, decodeBatch("b3").activities.size)

            // 4. Subsequent unchanged batch is omitted again.
            output.enqueueBatch(HrBatch("b4", emptyList()))
            assertTrue(decodeBatch("b4").activities.isEmpty())

            // 5. Resend trigger (e.g. HELLO) clears dedupe state so next batch re-attaches.
            settings.requestActivityResend()
            output.enqueueBatch(HrBatch("b5", emptyList()))
            assertEquals(3, decodeBatch("b5").activities.size)

            // 6. Reconnect push returns stored activities at most once per 30-min throttle window.
            assertEquals(3, settings.reconnectActivitiesToSend(nowMs).size)
            nowMs += 5 * 60_000L
            assertTrue(settings.reconnectActivitiesToSend(nowMs).isEmpty())
            nowMs += 30 * 60_000L
            assertEquals(3, settings.reconnectActivitiesToSend(nowMs).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun watchSleepViewModelFormatsRecentNightAndNaps() {
        val zone = ZoneOffset.UTC
        val bed = LocalDateTime.of(2026, 9, 25, 23, 10).toInstant(zone).toEpochMilli()
        val wake = LocalDateTime.of(2026, 9, 26, 6, 50).toInstant(zone).toEpochMilli()
        val now = LocalDateTime.of(2026, 9, 26, 9, 0).toInstant(zone).toEpochMilli()
        val ui = WatchSleepViewModel.format(
            listOf(
                ActivityChange(bed, WatchActivity.ASLEEP),
                ActivityChange(bed + 3 * 3_600_000L, WatchActivity.PASSIVE),
                ActivityChange(bed + 3 * 3_600_000L + 16 * 60_000L, WatchActivity.ASLEEP),
                ActivityChange(wake, WatchActivity.PASSIVE),
            ),
            nowMs = now,
            zone = zone,
            locale = Locale.US,
        )
        assertEquals("7h 24m", ui.duration)
        assertNotNull(ui.range)
        assertEquals(16, ui.awakeMinutes)
        assertEquals(1, ui.wakeups)

        val empty = WatchSleepViewModel.format(emptyList(), now, zone, Locale.US)
        assertNull(empty.duration)
        assertFalse(empty.needsActivityPermission)

        val missingPerm = WatchSleepViewModel.format(emptyList(), now, zone, Locale.US, needsActivityPermission = true)
        assertNull(missingPerm.duration)
        assertTrue(missingPerm.needsActivityPermission)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchSleepViewModelRefreshPermissionUpdatesState() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val settings = WatchSettingsStore(context, now = { 1_800_000_000_000L })
            var granted = false
            val vm = WatchSleepViewModel(
                store = settings,
                now = { 1_800_000_000_000L },
                zone = { ZoneOffset.UTC },
                hasActivityPermission = { granted },
            )
            assertTrue(vm.state.first().needsActivityPermission)
            granted = true
            vm.refreshPermission()
            assertFalse(vm.state.first { !it.needsActivityPermission }.needsActivityPermission)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun watchSleepViewModelPrefersMatchingStagedSummaryAndIgnoresStaleDay() {
        val zone = ZoneOffset.UTC
        val bed = LocalDateTime.of(2026, 9, 25, 23, 0).toInstant(zone).toEpochMilli()
        val wake = LocalDateTime.of(2026, 9, 26, 6, 30).toInstant(zone).toEpochMilli()
        val now = LocalDateTime.of(2026, 9, 26, 9, 0).toInstant(zone).toEpochMilli()
        val day = SleepAnalyzer.dayOf(wake, zone)
        val changes = listOf(
            ActivityChange(bed, WatchActivity.ASLEEP),
            ActivityChange(wake, WatchActivity.PASSIVE),
            // Afternoon nap on same sleep day preserved alongside staged main sleep.
            ActivityChange(LocalDateTime.of(2026, 9, 26, 13, 0).toInstant(zone).toEpochMilli(), WatchActivity.ASLEEP),
            ActivityChange(LocalDateTime.of(2026, 9, 26, 13, 40).toInstant(zone).toEpochMilli(), WatchActivity.PASSIVE),
        )
        val stagedSegments = listOf(
            SleepSegment(bed, bed + 3 * 3_600_000L, SleepSegmentKind.ASLEEP),
            SleepSegment(bed + 3 * 3_600_000L, bed + 3 * 3_600_000L + 45 * 60_000L, SleepSegmentKind.AWAKE),
            SleepSegment(bed + 3 * 3_600_000L + 45 * 60_000L, wake - 15 * 60_000L, SleepSegmentKind.ASLEEP),
        )
        val staged = StagedSleepSummary(
            day = day,
            startMs = bed,
            endMs = wake - 15 * 60_000L,
            asleepMinutes = 352,
            awakeMinutes = 83,
            wakeupCount = 2,
            segments = stagedSegments,
        )
        val uiWithStaged = WatchSleepViewModel.format(
            changes = changes,
            nowMs = now,
            zone = zone,
            locale = Locale.US,
            stagedSleep = staged,
        )
        assertEquals("5h 52m", uiWithStaged.duration)
        assertEquals(83, uiWithStaged.awakeMinutes)
        assertEquals(2, uiWithStaged.wakeups)
        assertEquals(stagedSegments, uiWithStaged.segments)
        assertEquals(1, uiWithStaged.naps.size)

        // Older day summary is ignored once a newer night is present on the watch.
        val staleUi = WatchSleepViewModel.format(
            changes = changes,
            nowMs = now,
            zone = zone,
            locale = Locale.US,
            stagedSleep = staged.copy(day = day - 1),
        )
        assertEquals("7h 30m", staleUi.duration)
        assertEquals(0, staleUi.awakeMinutes)
    }

    @Test
    fun watchSettingsStorePersistsStagedSleepAndRejectsOlderDay() = runBlocking {
        context.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = WatchSettingsStore(context, now = { 1_800_000_000_000L })
        val summary = StagedSleepSummary(day = 20_720L, startMs = 1_790_204_400_000L, endMs = 1_790_229_600_000L, asleepMinutes = 360, awakeMinutes = 60, wakeupCount = 1)
        settings.updateStagedSleep(summary)
        assertEquals(summary, settings.stagedSleepFlow.first())

        // Stale older summary is ignored.
        settings.updateStagedSleep(summary.copy(day = 20_719L, asleepMinutes = 120))
        assertEquals(summary, settings.stagedSleepFlow.first())

        // Persisted across fresh store instance.
        val reloaded = WatchSettingsStore(context, now = { 1_800_000_000_000L })
        assertEquals(summary, reloaded.stagedSleep)
    }
}
