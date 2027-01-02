// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.heartline.phone.data.EmergencyRepository
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.data.WaveStore
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.PhoneSyncSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowSubscriptionManager
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EmergencyDispatchTest {
    @Test
    fun replayCancelRecoveryAndRevocation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = HeartlineDatabase.inMemory(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dsJob = Job()
        val dsScope = CoroutineScope(dsJob + Dispatchers.IO)
        val dir = File(app.cacheDir, "emergency-dispatch-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val settingsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val settings = SettingsRepository(settingsStore)
            settings.acceptTerms()
            settings.setOnboarded()
            shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)
            val person = Contact(number = "+12025550101")
            val config = Protection(true, listOf(person), triggers = setOf(Trigger.HIGH), direct = true, sim = 3)
            val transport = InMemoryTransport.pair().first
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val profiles = ProfileRepository(app, PhoneSyncSender(transport, records))
            val emergencyRepo = EmergencyRepository(db)
            fun center() = EmergencyCenter(
                app = app,
                repository = emergencyRepo,
                profiles = profiles,
                settings = settings,
                transport = transport,
                scope = scope,
                readProtection = { config },
            )
            val phone = center()
            val dao = db.emergency()
            val repo = HeartRepository(db.heart(), persistAlert = phone::store)
            fun alert(id: String) = HealthAlert(id, AlertKind.HIGH_HEART_RATE, System.currentTimeMillis(), 141, threshold = 120)
            assertEquals(EmergencyReadiness.AUTOMATIC_READY, phone.readiness(config))
            val testConfig = config.copy(direct = false)
            val manualCenter = EmergencyCenter(
                app = app,
                repository = emergencyRepo,
                profiles = profiles,
                settings = settings,
                transport = transport,
                scope = scope,
                readProtection = { testConfig },
            )
            assertEquals(EmergencyPhase.CONFIRM_ON_PHONE, manualCenter.manual(testConfig, Trigger.TEST, setOf(person.id), null, "draft"))
            assertTrue(requireNotNull(dao.event("draft")).toEpisode().canDraft())
            assertTrue(dao.parts("draft").isEmpty())
            dao.save(com.heartline.phone.data.EmergencyDirectoryEntity(payload = byteArrayOf(1, 2, 3)))
            val unavailable = EmergencyCenter(
                app = app,
                repository = emergencyRepo,
                profiles = profiles,
                settings = settings,
                transport = transport,
                scope = scope,
                readProtection = { throw java.security.ProviderException() },
            )
            HeartRepository(db.heart(), persistAlert = unavailable::store).storeAlert(alert("locked"))
            assertEquals(EmergencyPhase.WAITING_FOR_SETTINGS, dao.event("locked")?.phase)
            dao.reset()
            assertTrue(dao.parts("locked").isEmpty())
            repo.storeAlert(alert("first"))
            val pending = requireNotNull(dao.pending())
            phone.cancel(pending.id)
            repo.storeAlert(alert("first"))
            phone.expire("first", true)
            assertTrue(dao.parts("first").isEmpty())
            assertEquals(EmergencyPhase.CANCELLED, dao.event("first")?.phase)
            repo.storeAlert(alert("second"))
            assertEquals("second", dao.pending()?.id)
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(4)
            phone.expire("second", true)
            assertEquals(EmergencyPhase.MANUAL_ONLY, dao.event("second")?.phase)
            assertTrue(dao.parts("second").isEmpty())
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
            repo.storeAlert(alert("third"))
            val third = requireNotNull(dao.pending())
            dao.update(third.copy(due = SystemClock.elapsedRealtime() - 31_000L))
            center().recover()
            assertEquals(EmergencyPhase.MANUAL_ONLY, dao.event("third")?.phase)
            assertTrue(dao.parts("third").isEmpty())
            repo.storeAlert(alert("fourth"))
            val fourth = requireNotNull(dao.pending())
            dao.update(fourth.copy(due = SystemClock.elapsedRealtime() - 15_000L))
            val restarted = center()
            restarted.recover()
            assertEquals(EmergencyPhase.SUBMITTED, dao.event("fourth")?.phase)
            val parts = dao.parts("fourth")
            assertTrue(parts.isNotEmpty())
            restarted.expire("fourth")
            assertEquals(parts, dao.parts("fourth"))
            for (part in parts) restarted.receipt(part.event, part.person, part.part, DeliveryState.DELIVERED)
            assertEquals(EmergencyPhase.DELIVERED, dao.event("fourth")?.phase)
            repo.storeAlert(alert("fifth"))
            assertNull(dao.pending())
        } finally {
            scope.cancel()
            dsJob.cancelAndJoin()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun multiContactPartialRankSupersedesSentAndSyncFailureMarksFailed() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = HeartlineDatabase.inMemory(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dsJob = Job()
        val dsScope = CoroutineScope(dsJob + Dispatchers.IO)
        val dir = File(app.cacheDir, "emergency-rank-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val settingsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val settings = SettingsRepository(settingsStore)
            settings.acceptTerms()
            settings.setOnboarded()
            shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)

            val p1 = Contact(id = "c1", number = "+12025550101")
            val p2 = Contact(id = "c2", number = "+12025550102")
            val config = Protection(true, listOf(p1, p2), triggers = setOf(Trigger.HIGH), direct = true, sim = 3)
            val (phoneTransport, watchTransport) = InMemoryTransport.pair()
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val profiles = ProfileRepository(app, PhoneSyncSender(phoneTransport, records))
            val emergencyRepo = EmergencyRepository(db)
            val center = EmergencyCenter(
                app = app,
                repository = emergencyRepo,
                profiles = profiles,
                settings = settings,
                transport = phoneTransport,
                scope = scope,
                readProtection = { config },
            )
            val sentMessages = mutableListOf<String>()
            val collectJob = launch {
                watchTransport.incoming.collect { env ->
                    if (env.path == EmergencyCenter.HELP_PATH) sentMessages += env.data.decodeToString()
                }
            }
            try {
                assertEquals(
                    EmergencyPhase.SUBMITTED,
                    center.manual(config, Trigger.SOS, setOf(p1.id, p2.id), null, "multi-1"),
                )
                val parts = db.emergency().parts("multi-1")
                assertTrue(parts.isNotEmpty())
                for (part in parts) center.receipt(part.event, part.person, part.part, DeliveryState.SENT)
                assertEquals(EmergencyPhase.SENT, db.emergency().event("multi-1")?.phase)

                val p1Part = parts.first { it.person == p1.id }
                center.receipt(p1Part.event, p1Part.person, p1Part.part, DeliveryState.UNDELIVERABLE)
                assertEquals(EmergencyPhase.PARTIAL, db.emergency().event("multi-1")?.phase)

                // Wait briefly for fire-and-forget watch() launches to emit.
                delay(150L)
                val sentMsg = sentMessages.lastOrNull { it.startsWith("end|multi-1|Sent|") }
                val partialMsg = sentMessages.lastOrNull { it.startsWith("end|multi-1|Partial|") }
                assertTrue("expected Sent message in $sentMessages", sentMsg != null)
                assertTrue("expected Partial message in $sentMessages", partialMsg != null)
                val sentRank = sentMsg!!.substringAfterLast('|').toInt()
                val partialRank = partialMsg!!.substringAfterLast('|').toInt()
                assertTrue("expected Partial rank ($partialRank) > Sent rank ($sentRank)", partialRank > sentRank)

                // Invalid blank number causes SmsManager.sendMultipartTextMessage to throw synchronously.
                val bad = Contact(id = "bad", number = "")
                val badConfig = Protection(true, listOf(bad), triggers = setOf(Trigger.HIGH), direct = true, sim = 3)
                val badCenter = EmergencyCenter(
                    app = app,
                    repository = emergencyRepo,
                    profiles = profiles,
                    settings = settings,
                    transport = phoneTransport,
                    scope = scope,
                    readProtection = { badConfig },
                )
                assertEquals(
                    EmergencyPhase.FAILED,
                    badCenter.manual(badConfig, Trigger.SOS, setOf(bad.id), null, "bad-1"),
                )
                val badParts = db.emergency().parts("bad-1")
                assertTrue(badParts.isNotEmpty())
                assertTrue(badParts.all { it.status == DeliveryState.FAILED })
            } finally {
                collectJob.cancel()
            }
        } finally {
            scope.cancel()
            dsJob.cancelAndJoin()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun watchGpsHandoffValidatesPeerAndStopsCleanly() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = HeartlineDatabase.inMemory(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dsJob = Job()
        val dsScope = CoroutineScope(dsJob + Dispatchers.IO)
        val dir = File(app.cacheDir, "emergency-watch-gps-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val settingsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val settings = SettingsRepository(settingsStore)
            settings.acceptTerms()
            settings.setOnboarded()
            shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)

            val person = Contact(id = "c1", number = "+12025550101")
            val config = Protection(
                enabled = true,
                contacts = listOf(person),
                defaults = Fields(location = true, link = true, followUp = true),
                triggers = setOf(Trigger.HIGH),
                direct = true,
                sim = 3,
            )
            val phoneTransport = InMemoryTransport.pair().first
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val profiles = ProfileRepository(app, PhoneSyncSender(phoneTransport, records))
            val emergencyRepo = EmergencyRepository(db)
            val gpsRequests = mutableListOf<Pair<String, String>>()
            val center = EmergencyCenter(
                app = app,
                repository = emergencyRepo,
                profiles = profiles,
                settings = settings,
                transport = phoneTransport,
                scope = scope,
                readProtection = { config },
                sendWatchGpsRequest = { peer, payload -> gpsRequests += peer to payload.decodeToString() },
            )

            val id = java.util.UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val sosJob = launch {
                center.command("sos|$id|$now|gps", peer = "watch-1")
            }
            val waitUntil = System.currentTimeMillis() + 5_000L
            while (gpsRequests.isEmpty() && System.currentTimeMillis() < waitUntil) delay(20L)
            assertEquals(1, gpsRequests.size)
            assertEquals("watch-1", gpsRequests.first().first)
            assertTrue(gpsRequests.first().second.startsWith("$id|"))

            // Set an active status so acceptWatchPoint updates locationStatus.
            center.locationStatus.value = EmergencyLocationStatus.SearchingPhone
            val sentAt = System.currentTimeMillis() - 1_000L
            // Wrong peer and invalid coordinates are ignored.
            center.acceptWatchPoint("watch-other", "$id|$sentAt|-6.2|106.8|12")
            center.acceptWatchPoint("watch-1", "$id|$sentAt|NaN|106.8|12")
            assertEquals(EmergencyLocationStatus.SearchingPhone, center.locationStatus.value)
            // Valid fix from matching peer is accepted and unblocks manual().
            center.acceptWatchPoint("watch-1", "$id|$sentAt|-6.2|106.8|12")
            assertEquals(EmergencyLocationStatus.WatchFix(12), center.locationStatus.value)
            sosJob.join()

            // Wrong peer cannot stop the active refinement session; matching peer stops it and marks WatchOff.
            center.command("gps-stop|$id", peer = "watch-other")
            assertEquals(EmergencyLocationStatus.WatchFix(12), center.locationStatus.value)
            center.command("gps-stop|$id", peer = "watch-1")
            assertEquals(EmergencyLocationStatus.WatchOff, center.locationStatus.value)

            // After permanent failure of all opted-in recipients, refine must not crash or send an update.
            val parts = db.emergency().parts(id)
            assertTrue(parts.isNotEmpty())
            for (part in parts) center.receipt(part.event, part.person, part.part, DeliveryState.FAILED)
            delay(150L)
            assertNull(db.emergency().event("location-$id"))
        } finally {
            scope.cancel()
            dsJob.cancelAndJoin()
            db.close()
            dir.deleteRecursively()
        }
    }
}
