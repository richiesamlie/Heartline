// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.irn.IrnState
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.Sex
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.shared.sync.EraseScope
import com.heartline.shared.sync.Erasure
import com.heartline.shared.sync.PhoneStatus
import com.heartline.wear.bp.LastBpReading
import com.heartline.wear.bp.WatchBpStore
import com.heartline.wear.link.WatchLinkStore
import com.heartline.wear.monitor.BackgroundHeart
import com.heartline.wear.monitor.MonitorOutput
import com.heartline.wear.monitor.SleepEpochCollector
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.tile.TileUpdates
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class WatchErasureTest {
    private val noopOutput = object : MonitorOutput {
        override suspend fun loadIrnState() = IrnState()

        override suspend fun saveIrnState(state: IrnState) = Unit

        override suspend fun enqueueBatch(batch: HrBatch) = Unit

        override suspend fun deliver(alert: HealthAlert) = Unit
    }

    @Test
    fun historyErasureClearsSleepAndRecordsWhilePreservingUpdaterAndSettings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = WatchDatabase.inMemory(context)
        try {
            val dir = File(context.cacheDir, "erasure-history-test").apply { deleteRecursively() }
            val records = WatchRecordStore(db.records(), dir, db.messages())
            val settings = WatchSettingsStore(context)
            val sleepCollector = SleepEpochCollector()
            val bp = WatchBpStore(context)
            val profile = WatchProfileStore(context)
            val link = WatchLinkStore(context)
            val launcher = LauncherPrefs(context)
            val tiles = TileUpdates(context, records, bp, settings)
            val heart = BackgroundHeart(noopOutput) { settings.settings.value }
            var synced: MonitorSettings? = null
            val erasure = WatchErasure(context, records, heart, settings, sleepCollector, bp, profile, link, launcher, tiles) { synced = it }

            val updatesPrefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            updatesPrefs.edit().putString("track", "beta").putString("version", "1.2.3").commit()
            context.getSharedPreferences("watch_alerts", Context.MODE_PRIVATE).edit().putString("a1", "payload").commit()

            val nowMs = 1_750_000_000_000L
            records.add(
                RecordMeta("ecg-1", RecordKind.ECG, nowMs - 1_000L, 30_000, 500, 0, RecordSummary.Ecg(68, EcgResult.SINUS_RHYTHM, 0f)),
                null,
            )
            bp.lastReading = LastBpReading(nowMs - 1_000L, 118, 76, 68, 6, beyondCalibration = false, deltaSystolic = 0.0)
            bp.setCalibration(BpCalibration(id = "cal-1", createdAtMs = nowMs - 2_000L, points = emptyList()))
            settings.update(MonitorSettings(haptics = false, temperatureFahrenheit = true))
            settings.stagedSleep = StagedSleepSummary(day = 20_000L, startMs = nowMs - 28_800_000L, endMs = nowMs, asleepMinutes = 420, awakeMinutes = 20, wakeupCount = 2)
            sleepCollector.recordHrSamples(listOf(HrSample(0L, 60, emptyList())))
            profile.update(UserProfile(firstName = "Alex", birthDate = "1990-01-01", sex = Sex.FEMALE, heightCm = 165f, weightKg = 62f))
            launcher.toggle(Metric.SPO2)
            link.update(PhoneStatus(onboarded = true, termsAccepted = true, profileComplete = true, displayName = "Alex"))

            erasure.apply(Erasure(token = "tok-history", scope = EraseScope.HISTORY, throughMs = nowMs))

            assertTrue(records.historyOnce().isEmpty())
            assertNull(bp.lastReading)
            assertNull(bp.calibration.value)
            assertNull(settings.stagedSleep)
            assertTrue(sleepCollector.drainCompleted(cutoffMs = 120_000L).isEmpty())
            assertTrue(context.getSharedPreferences("watch_alerts", Context.MODE_PRIVATE).all.isEmpty())
            assertNull(synced)

            // History erasure keeps user preferences, profile, launcher pins, and updater prefs.
            assertFalse(settings.settings.value.haptics)
            assertTrue(settings.settings.value.temperatureFahrenheit)
            assertNotNull(profile.profile.value)
            assertEquals("beta", updatesPrefs.getString("track", null))
            assertEquals("1.2.3", updatesPrefs.getString("version", null))
        } finally {
            db.close()
        }
    }

    @Test
    fun resetErasureWipesProfileSettingsSleepAndLauncherWhilePreservingUpdater() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = WatchDatabase.inMemory(context)
        try {
            val dir = File(context.cacheDir, "erasure-reset-test").apply { deleteRecursively() }
            val records = WatchRecordStore(db.records(), dir, db.messages())
            val settings = WatchSettingsStore(context)
            val sleepCollector = SleepEpochCollector()
            val bp = WatchBpStore(context)
            val profile = WatchProfileStore(context)
            val link = WatchLinkStore(context)
            val launcher = LauncherPrefs(context)
            val tiles = TileUpdates(context, records, bp, settings)
            val heart = BackgroundHeart(noopOutput) { settings.settings.value }
            var synced: MonitorSettings? = null
            val erasure = WatchErasure(context, records, heart, settings, sleepCollector, bp, profile, link, launcher, tiles) { synced = it }

            val updatesPrefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            updatesPrefs.edit().putString("track", "stable").putBoolean("auto_check", true).commit()
            val helpPrefs = context.getSharedPreferences(com.heartline.wear.help.WatchHelpStore.PREFS_NAME, Context.MODE_PRIVATE)
            helpPrefs.edit()
                .putBoolean(com.heartline.wear.help.WatchHelpStore.KEY_GUIDE, true)
                .putBoolean(com.heartline.wear.help.WatchHelpStore.KEY_LEARNED, true)
                .putString(com.heartline.wear.help.WatchHelpStore.KEY_ID, "e1")
                .commit()

            val nowMs = 1_750_000_000_000L
            settings.update(MonitorSettings(haptics = false, temperatureFahrenheit = true))
            settings.stagedSleep = StagedSleepSummary(day = 20_001L, startMs = nowMs - 25_000_000L, endMs = nowMs, asleepMinutes = 390, awakeMinutes = 15, wakeupCount = 1)
            sleepCollector.recordHrSamples(listOf(HrSample(0L, 58, emptyList())))
            profile.update(UserProfile(firstName = "Alex", birthDate = "1990-01-01", sex = Sex.FEMALE, heightCm = 165f, weightKg = 62f))
            launcher.toggle(Metric.SPO2)
            link.update(PhoneStatus(onboarded = true, termsAccepted = true, profileComplete = true, displayName = "Alex"))

            erasure.apply(Erasure(token = "tok-reset", scope = EraseScope.RESET, throughMs = nowMs))

            assertNull(settings.stagedSleep)
            assertTrue(sleepCollector.drainCompleted(cutoffMs = 120_000L).isEmpty())
            assertNull(profile.profile.value)
            assertFalse(settings.settings.value.temperatureFahrenheit)
            assertTrue(settings.settings.value.haptics)
            assertTrue(launcher.pinned.value.isEmpty())
            assertTrue(helpPrefs.all.isEmpty())
            assertFalse(link.latest.value?.status?.setupComplete ?: true)
            assertNotNull(synced)
            assertFalse(synced!!.temperatureFahrenheit)

            // Updater state must survive full reset.
            assertEquals("stable", updatesPrefs.getString("track", null))
            assertTrue(updatesPrefs.getBoolean("auto_check", false))
        } finally {
            db.close()
        }
    }
}
