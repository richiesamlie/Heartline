// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.Metric
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.sleep.SleepEpochAccumulator
import com.heartline.shared.sync.Protocol
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.sensor.SyncScheduler
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class SleepEpochCollectorTest {
    private fun utcMs(hour: Int, minute: Int = 0, day: Int = 3): Long =
        LocalDateTime.of(2026, 12, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun collects20HzAccelAndPassiveHrIntoCompletedEpochsAndAttachesToBatch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var fakeNowMs = 1_800_000_045_000L
        val collector = SleepEpochCollector(clockMs = { fakeNowMs })

        // Robolectric has no physical accel by default, so sync(active) must be no-throw and track flags.
        collector.sync(context, active = true)
        assertTrue(collector.isCollectingWindow)
        collector.sync(context, active = false)
        assertFalse(collector.isCollectingWindow)
        assertFalse(collector.isArmed)
        collector.sync(context, active = true)
        assertTrue(collector.isCollectingWindow)

        val base = 1_800_000_000_000L // exact multiple of 30_000 ms
        for (i in 0 until 600) {
            collector.recordAccelMs2(
                base + i * 50L,
                0.0f,
                0.0f,
                SleepEpochAccumulator.STANDARD_GRAVITY.toFloat(),
            )
        }
        collector.recordAccelMs2(base + 32_000L, 0.2f, 0.0f, SleepEpochAccumulator.STANDARD_GRAVITY.toFloat())
        collector.recordHrSamples(
            listOf(
                HrSample(base + 1_000L, bpm = 58, ibiMs = emptyList()),
                HrSample(base + 15_000L, bpm = 60, ibiMs = emptyList()),
                HrSample(base + 35_000L, bpm = 62, ibiMs = emptyList()),
            ),
        )

        val db = WatchDatabase.inMemory(context)
        try {
            val store = WatchRecordStore(db.records(), context.filesDir, db.messages())
            val settings = WatchSettingsStore(context, now = { fakeNowMs })
            val output = WatchMonitorOutput(
                store = store,
                settings = settings,
                notifier = WatchNotifier(context),
                sync = SyncScheduler {},
                backgroundSync = {},
                drainSleepEpochs = { collector.drainCompleted() },
            )

            output.enqueueBatch(HrBatch("b-epochs-1", emptyList()))
            val queued = store.pendingMessages()
            assertEquals(1, queued.size)
            val decoded = Protocol.json.decodeFromString<HrBatch>(queued.single().payload.decodeToString())
            assertEquals(1, decoded.sleepEpochs.size)
            val ep0 = decoded.sleepEpochs.single()
            assertEquals(base, ep0.epochStartMs)
            assertEquals(600, ep0.nMot)
            assertEquals(2, ep0.nHr)
            assertNotNull(ep0.hrMean)
            assertEquals(59.0f, ep0.hrMean!!, 0.01f)

            fakeNowMs = base + 60_000L
            output.enqueueBatch(HrBatch("b-epochs-2", emptyList()))
            val decoded2 = Protocol.json.decodeFromString<HrBatch>(store.pendingMessages()[1].payload.decodeToString())
            assertEquals(1, decoded2.sleepEpochs.size)
            assertEquals(base + 30_000L, decoded2.sleepEpochs.single().epochStartMs)
            assertEquals(1, decoded2.sleepEpochs.single().nMot)
            assertEquals(1, decoded2.sleepEpochs.single().nHr)

            assertTrue(collector.drainCompleted().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun alwaysArmedWhenWornDisarmsOffWristAndDrainsAllDay() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val settings = MonitorSettings(sleepStartMinute = 23 * 60, sleepEndMinute = 7 * 60)
        val dayNowMs = utcMs(14, 0)

        // Armed at any daytime or irregular sleep hour when worn (including fresh install with null HR).
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(9, 0), WatchActivity.PASSIVE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = null,
                nowMs = dayNowMs,
            ),
        )
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(9, 0), WatchActivity.PASSIVE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs - 10 * 60_000L,
                nowMs = dayNowMs,
            ),
        )
        // Boundary: exactly NOT_WORN_MS (60 min) still armed; 61 min stale -> off-wrist disarmed.
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(9, 0), WatchActivity.PASSIVE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs - SleepEpochCollector.NOT_WORN_MS,
                nowMs = dayNowMs,
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(9, 0), WatchActivity.PASSIVE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs - SleepEpochCollector.NOT_WORN_MS - 60_000L,
                nowMs = dayNowMs,
            ),
        )
        // Fresh passive HR sample immediately re-arms collection.
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(9, 0), WatchActivity.PASSIVE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs,
                nowMs = dayNowMs,
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(2, 0), WatchActivity.ASLEEP)),
                charging = true,
                throttled = false,
                lastPassiveHrMs = utcMs(2, 0),
                nowMs = utcMs(2, 5),
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(2, 0), WatchActivity.ASLEEP)),
                charging = false,
                throttled = true,
                lastPassiveHrMs = utcMs(2, 0),
                nowMs = utcMs(2, 5),
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = listOf(ActivityChange(utcMs(23, 30), WatchActivity.EXERCISE)),
                charging = false,
                throttled = false,
                lastPassiveHrMs = utcMs(23, 35),
                nowMs = utcMs(23, 40),
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = false,
                settings = settings,
                activityChanges = emptyList(),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs,
                nowMs = dayNowMs,
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings.copy(backgroundHeartRate = false, heartMonitoring = false),
                activityChanges = emptyList(),
                charging = false,
                throttled = false,
                lastPassiveHrMs = dayNowMs,
                nowMs = dayNowMs,
            ),
        )

        // All-day piggyback sync: completed daytime epochs drain immediately with zero suppression.
        val base = 1_800_000_000_000L
        val nowMs = base + 20 * 30_000L
        val collector = SleepEpochCollector(clockMs = { nowMs })
        collector.sync(context, active = true)
        for (i in 0 until 15) {
            collector.recordHrSamples(listOf(HrSample(base + i * 30_000L + 1_000L, bpm = 68, ibiMs = emptyList())))
        }
        val drained = collector.drainCompleted()
        assertEquals(15, drained.size)
        assertEquals(base, drained.first().epochStartMs)
        assertEquals(base + 14 * 30_000L, drained.last().epochStartMs)
        assertTrue(collector.drainCompleted().isEmpty())
    }

    @Test
    fun enqueueBatchChunksLargeSleepEpochDrainsUnderMessageLimit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val base = 1_800_000_000_000L
        val fakeNowMs = base + 330 * 30_000L
        val collector = SleepEpochCollector(clockMs = { fakeNowMs })
        for (i in 0 until 320) {
            collector.recordAccelMs2(base + i * 30_000L + 500L, 0.1f, 0.2f, 9.8f)
            collector.recordHrSamples(listOf(HrSample(base + i * 30_000L + 1_000L, bpm = 60 + (i % 10), ibiMs = emptyList())))
        }

        val db = WatchDatabase.inMemory(context)
        try {
            val store = WatchRecordStore(db.records(), context.filesDir, db.messages())
            val settings = WatchSettingsStore(context, now = { fakeNowMs })
            val output = WatchMonitorOutput(
                store = store,
                settings = settings,
                notifier = WatchNotifier(context),
                sync = SyncScheduler {},
                backgroundSync = {},
                drainSleepEpochs = { collector.drainCompleted() },
            )
            output.enqueueBatch(HrBatch("b-chunked", emptyList()))

            val queued = store.pendingMessages()
            assertEquals(3, queued.size)
            assertTrue(queued.all { it.payload.size < 80_000 })
            val decoded = queued.map { Protocol.json.decodeFromString<HrBatch>(it.payload.decodeToString()) }
            assertEquals(listOf(150, 150, 20), decoded.map { it.sleepEpochs.size })
            val allEpochs = decoded.flatMap { it.sleepEpochs }
            assertEquals(320, allEpochs.size)
            assertEquals(base, allEpochs.first().epochStartMs)
            assertEquals(base + 319 * 30_000L, allEpochs.last().epochStartMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun enforcesNullHrGraceWindowAndCapsBucketsWithoutDraining() = runBlocking {
        val t0 = utcMs(10, 0)
        val settings = MonitorSettings()
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = emptyList(),
                charging = false,
                throttled = false,
                lastPassiveHrMs = null,
                nowMs = t0 + SleepEpochCollector.NULL_HR_GRACE_MS,
                noHrSinceMs = t0,
            ),
        )
        assertFalse(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = emptyList(),
                charging = false,
                throttled = false,
                lastPassiveHrMs = null,
                nowMs = t0 + SleepEpochCollector.NULL_HR_GRACE_MS + 60_000L,
                noHrSinceMs = t0,
            ),
        )
        assertTrue(
            SleepEpochCollector.shouldCollect(
                hasPermission = true,
                settings = settings,
                activityChanges = emptyList(),
                charging = false,
                throttled = false,
                lastPassiveHrMs = t0 + SleepEpochCollector.NULL_HR_GRACE_MS + 30_000L,
                nowMs = t0 + SleepEpochCollector.NULL_HR_GRACE_MS + 60_000L,
                noHrSinceMs = t0,
            ),
        )

        val base = 1_800_000_000_000L
        val count = SleepEpochCollector.MAX_RETAINED_BUCKETS + 35
        val collector = SleepEpochCollector(clockMs = { base + (count + 5) * 30_000L })
        for (i in 0 until count) {
            collector.recordAccelMs2(base + i * 30_000L + 500L, 0f, 0f, 9.8f)
        }
        val drained = collector.flushAndDrain(flushTimeoutMs = 50L)
        assertEquals(SleepEpochCollector.MAX_RETAINED_BUCKETS, drained.size)
        assertEquals(base + 35 * 30_000L, drained.first().epochStartMs)
    }

    @Test
    fun powerStateBroadcastImmediatelyDisarmsSleepCollector() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val perms = (
            PermissionPolicy.permissionsFor(Metric.HEART_RATE, Build.VERSION.SDK_INT) +
                Manifest.permission.ACTIVITY_RECOGNITION
            ).distinct().toTypedArray()
        shadowOf(context).grantPermissions(*perms)
        context.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().clear().commit()
        val settingsStore = WatchSettingsStore(context).apply {
            update(MonitorSettings(heartMonitoring = true, updatedAtMs = 1L))
            lastPassiveHeartRateMs = System.currentTimeMillis()
        }
        val collector = SleepEpochCollector()
        startKoin {
            modules(
                module {
                    single { collector }
                    single { settingsStore }
                },
            )
        }
        try {
            BackgroundMonitoring.syncSleepCollector(context, settingsStore.settings.value.normalized())
            assertTrue(collector.isCollectingWindow)

            BackgroundMonitoring.onPowerStateBroadcast(context, Intent.ACTION_POWER_CONNECTED)
            assertFalse(collector.isCollectingWindow)

            BackgroundMonitoring.onPowerStateBroadcast(context, Intent.ACTION_POWER_DISCONNECTED)
            assertTrue(collector.isCollectingWindow)

            shadowOf(context.getSystemService(PowerManager::class.java)!!).setIsPowerSaveMode(true)
            BackgroundMonitoring.onPowerStateBroadcast(context, PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            assertFalse(collector.isCollectingWindow)
        } finally {
            shadowOf(context.getSystemService(PowerManager::class.java)!!).setIsPowerSaveMode(false)
            stopKoin()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun batteryLowBroadcastMatchesPowerGuardThresholdWithoutBounce() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val perms = (
            PermissionPolicy.permissionsFor(Metric.HEART_RATE, Build.VERSION.SDK_INT) +
                Manifest.permission.ACTIVITY_RECOGNITION
            ).distinct().toTypedArray()
        shadowOf(context).grantPermissions(*perms)
        context.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().clear().commit()
        val settingsStore = WatchSettingsStore(context).apply {
            update(MonitorSettings(heartMonitoring = true, updatedAtMs = 1L))
            lastPassiveHeartRateMs = System.currentTimeMillis()
        }
        val collector = SleepEpochCollector()
        startKoin {
            modules(
                module {
                    single { collector }
                    single { settingsStore }
                },
            )
        }
        try {
            fun sendBattery(percent: Int) {
                context.sendStickyBroadcast(
                    Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                        putExtra(android.os.BatteryManager.EXTRA_LEVEL, percent)
                        putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                    },
                )
            }

            // At 15%, PowerGuard.isLowBattery is false (< 15), so ACTION_BATTERY_LOW must not disarm and bounce back.
            sendBattery(15)
            BackgroundMonitoring.syncSleepCollector(context, settingsStore.settings.value.normalized())
            assertTrue(collector.isCollectingWindow)

            BackgroundMonitoring.onPowerStateBroadcast(context, Intent.ACTION_BATTERY_LOW)
            assertTrue(collector.isCollectingWindow)
            BackgroundMonitoring.syncSleepCollector(context, settingsStore.settings.value.normalized())
            assertTrue(collector.isCollectingWindow)

            // At 14%, ACTION_BATTERY_LOW disarms cleanly and stays disarmed on subsequent syncs.
            sendBattery(14)
            BackgroundMonitoring.onPowerStateBroadcast(context, Intent.ACTION_BATTERY_LOW)
            assertFalse(collector.isCollectingWindow)
            BackgroundMonitoring.syncSleepCollector(context, settingsStore.settings.value.normalized())
            assertFalse(collector.isCollectingWindow)
        } finally {
            context.removeStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED))
            stopKoin()
        }
    }

    @Test
    fun recordHrValuesPreservesFractionalPassiveBpmIntoSleepEpoch() {
        val base = 1_800_000_000_000L
        val collector = SleepEpochCollector(clockMs = { base + 45_000L })
        collector.recordHrValues(
            listOf(
                base + 1_000L to 58.2,
                base + 2_000L to 58.7,
                base + 3_000L to 58.1,
            ),
        )
        val ep = collector.drainCompleted().single()
        assertEquals(3, ep.nHr)
        assertTrue((ep.hrStd ?: 0f) > 0f)
        assertTrue((ep.hrRmssdProxy ?: 0f) > 0f)
        assertTrue(ep.hrRmssdProxy!! < 0.6f)

        assertEquals(62.4, PassiveHeartRateService.sanitizePassiveBpmDouble(62.4)!!, 1e-6)
        assertNull(PassiveHeartRateService.sanitizePassiveBpmDouble(Double.NaN))
        assertNull(PassiveHeartRateService.sanitizePassiveBpmDouble(24.9))
    }
}
