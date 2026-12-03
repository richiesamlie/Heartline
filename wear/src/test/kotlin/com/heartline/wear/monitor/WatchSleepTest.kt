// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.WatchActivity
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
}
