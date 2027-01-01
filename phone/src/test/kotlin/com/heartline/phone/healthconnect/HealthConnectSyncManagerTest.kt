// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.test.core.app.ApplicationProvider
import com.heartline.phone.bp.BpRefiner
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.data.WaveStore
import com.heartline.phone.heart.PosturalAlertEvaluator
import com.heartline.phone.sync.HeartIngestionCoordinator
import com.heartline.phone.sync.RecordIngestionCoordinator
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.PhoneSyncSender
import java.io.File
import java.time.ZoneId
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HealthConnectSyncManagerTest {
    private class FakeGateway : HealthConnectGateway {
        var avail: HealthConnectAvailability = HealthConnectAvailability.AVAILABLE
        var skinTempSupported: Boolean = false
        var granted: Set<String> = emptySet()
        val inserted = mutableListOf<Record>()
        val deletedIds = mutableListOf<Pair<KClass<out Record>, List<String>>>()
        val deletedRanges = mutableListOf<KClass<out Record>>()
        var latestWeight: ImportedMeasure? = null
        var latestHeight: ImportedMeasure? = null
        var throwOnDelete: Boolean = false

        override fun availability() = avail

        override suspend fun isSkinTemperatureAvailable() = skinTempSupported

        override suspend fun grantedPermissions() = granted

        override suspend fun insertRecords(records: List<Record>) {
            inserted.addAll(records)
        }

        override suspend fun deleteRecordsByClientIds(recordType: KClass<out Record>, clientRecordIds: List<String>) {
            if (throwOnDelete) error("simulated ipc error")
            deletedIds += recordType to clientRecordIds
        }

        override suspend fun deleteRecordsByTimeRange(recordType: KClass<out Record>, filter: TimeRangeFilter) {
            if (throwOnDelete) error("simulated ipc error")
            deletedRanges += recordType
        }

        override suspend fun readLatestWeight(ownPackageName: String) = latestWeight

        override suspend fun readLatestHeight(ownPackageName: String) = latestHeight

        override fun openHealthConnectSettingsIntent() = Intent("test.hc.settings")

        override fun openProviderStoreIntent() = Intent("test.hc.store")
    }

    private fun withHarness(block: suspend (Application, FakeGateway, HealthConnectSyncManager, RecordRepository, ProfileRepository, HealthConnectPrefs) -> Unit) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "hc-test-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = HeartlineDatabase.inMemory(app)
        try {
            val hcStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "hc.preferences_pb") }
            val settingsStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
            val prefs = HealthConnectPrefs(hcStore)
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val heart = HeartRepository(db.heart())
            val settings = SettingsRepository(settingsStore)
            val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
            val profiles = ProfileRepository(app, sender)
            val gateway = FakeGateway()
            val manager = HealthConnectSyncManager(app, gateway, prefs, records, heart, settings, profiles, now = { 1_760_000_000_000L })
            block(app, gateway, manager, records, profiles, prefs)
        } finally {
            db.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun offByDefaultSkipsWritesAndPartialPermissionsFilterWrites() = withHarness { _, gateway, manager, records, _, _ ->
        val hrPerm = HealthPermission.getWritePermission(HeartRateRecord::class)
        gateway.granted = setOf(hrPerm)
        records.save(RecordMeta("hr-1", RecordKind.HEART_RATE, 1_759_999_000_000L, 30_000L, 1, 30, RecordSummary.HeartRate(70, 68, 72, 30)), null)
        records.save(RecordMeta("bp-1", RecordKind.BLOOD_PRESSURE, 1_759_999_000_000L, 20_000L, 100, 2000, RecordSummary.BloodPressure(120, 80, 70)), null)

        manager.syncAll()
        assertTrue(gateway.inserted.isEmpty())

        manager.setEnabled(true)
        assertEquals(1, gateway.inserted.size)
        assertTrue(gateway.inserted.single() is HeartRateRecord)
        assertFalse(gateway.inserted.any { it is BloodPressureRecord })
    }

    @Test
    fun deniedTwiceSetsRedirectFlag() = withHarness { _, gateway, manager, _, _, _ ->
        gateway.granted = emptySet()
        manager.onPermissionsResult(emptySet())
        assertFalse(manager.status.value.needsSettingsRedirect)
        manager.onPermissionsResult(emptySet())
        assertTrue(manager.status.value.needsSettingsRedirect)
    }

    @Test
    fun importsNewerWeightAndMissingHeightWhenOptedIn() = withHarness { _, gateway, manager, _, profiles, prefs ->
        profiles.save(UserProfile(firstName = "Alex", weightKg = 70f, weightUpdatedAtMs = 1_000L, heightCm = 0f))
        gateway.granted = setOf(
            HealthPermission.getWritePermission(HeartRateRecord::class),
            HealthPermission.getReadPermission(WeightRecord::class),
            HealthPermission.getReadPermission(HeightRecord::class),
        )
        gateway.latestWeight = ImportedMeasure(68.5f, 5_000L)
        gateway.latestHeight = ImportedMeasure(176f, 5_000L)

        // Default is off: enabling Health Connect writes alone must not import into UserProfile.
        assertFalse(prefs.current().importProfile)
        manager.setEnabled(true)
        assertEquals(70f, profiles.profile.first()!!.weightKg, 0.01f)
        assertEquals(0f, profiles.profile.first()!!.heightCm, 0.01f)

        // Out-of-range height (< 100 cm) and future-dated weight (> nowMs) must be rejected.
        manager.setImportProfile(true)
        gateway.latestWeight = ImportedMeasure(62f, 1_760_000_060_000L)
        gateway.latestHeight = ImportedMeasure(75f, 5_000L)
        manager.syncAll(importProfile = true)
        assertEquals(70f, profiles.profile.first()!!.weightKg, 0.01f)
        assertEquals(0f, profiles.profile.first()!!.heightCm, 0.01f)

        // Valid newer weight and missing height import once explicitly opted in.
        gateway.latestWeight = ImportedMeasure(68.5f, 5_000L)
        gateway.latestHeight = ImportedMeasure(176f, 5_000L)
        manager.syncAll(importProfile = true)
        val updated = profiles.profile.first()!!
        assertEquals(68.5f, updated.weightKg, 0.01f)
        assertEquals(176f, updated.heightCm, 0.01f)
    }

    @Test
    fun optionalSyncHooksRunAfterSafetyAndEvaluators() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "hc-order-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = HeartlineDatabase.inMemory(app)
        try {
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val heart = HeartRepository(db.heart())
            val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
            val bp = BpRepository(db.bp(), records, sessionsDir = File(dir, "bp-sessions"), sender = sender)
            val events = mutableListOf<String>()

            val recordCoordinator = RecordIngestionCoordinator(
                records = records,
                bpRefiner = BpRefiner(bp, records),
                onBpSafety = { _, _, _ -> events += "bp_safety" },
                scope = scope,
                enqueueEnrichment = { _, _ -> events += "enqueue_enrichment" },
                onRecordSynced = { events += "hc_record_sync" },
            )
            recordCoordinator.save(
                RecordMeta(
                    id = "bp-high-1",
                    kind = RecordKind.BLOOD_PRESSURE,
                    startedAtMs = 1_760_000_000_000L,
                    durationMs = 20_000L,
                    sampleRateHz = 100,
                    sampleCount = 2000,
                    summary = RecordSummary.BloodPressure(190, 125, 80, confirmed = true),
                ),
                wave = null,
            )
            assertEquals(listOf("bp_safety", "enqueue_enrichment", "hc_record_sync"), events)

            val batchEvents = mutableListOf<String>()
            val evaluator = PosturalAlertEvaluator(
                heart = heart,
                settings = {
                    batchEvents += "postural_eval"
                    MonitorSettings()
                },
            )
            val heartCoordinator = HeartIngestionCoordinator(
                heart = heart,
                evaluator = evaluator,
                onBatchStored = { batchEvents += "hc_batch_sync" },
            )
            heartCoordinator.saveBatch(
                HrBatch(
                    id = "batch-1",
                    minutes = listOf(HrMinute(1_760_000_000_000L, avgBpm = 70, minBpm = 68, maxBpm = 72)),
                ),
            )
            assertEquals(listOf("postural_eval", "hc_batch_sync"), batchEvents)
        } finally {
            db.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteRecordAndDeleteAllMirrorOnlyGrantedTypesAndResetPrefs() = withHarness { _, gateway, manager, _, _, prefs ->
        val bpPerm = HealthPermission.getWritePermission(BloodPressureRecord::class)
        gateway.granted = setOf(bpPerm)
        prefs.setEnabled(true)
        manager.refreshStatus()

        val bpRecord = HealthRecord("bp-9", RecordKind.BLOOD_PRESSURE, 1_759_999_000_000L, 20_000L, 100, 2000, RecordSummary.BloodPressure(120, 80, 70))
        manager.deleteRecord(bpRecord)
        assertEquals(listOf(BloodPressureRecord::class to listOf("hl:rec:bp:bp-9")), gateway.deletedIds)

        // Gateway failures on erase must not throw and must still reset prefs on resetPrefs = true.
        gateway.throwOnDelete = true
        manager.deleteAll(resetPrefs = true)
        assertFalse(prefs.current().enabled)
        assertFalse(manager.isEnabledFast())
    }

    @Test
    fun allRequestedPermissionsAreDeclaredInManifest() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pkgInfo = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val declared = pkgInfo.requestedPermissions.orEmpty().toSet()
        val required = HealthConnectPermissions.requestedPermissions(includeSkinTemp = true, includeProfileRead = true)
        val missing = required - declared
        assertTrue("Missing Health Connect manifest permissions: $missing", missing.isEmpty())
    }

    @Test
    fun allWakeStagedSleepDeletesStaleSessionAndSkipsInsert() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "hc-allwake-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = HeartlineDatabase.inMemory(app)
        try {
            val hcStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "hc.preferences_pb") }
            val settingsStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
            val prefs = HealthConnectPrefs(hcStore).apply { setEnabled(true) }
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val heart = HeartRepository(db.heart())
            val settings = SettingsRepository(settingsStore)
            val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
            val profiles = ProfileRepository(app, sender)
            val gateway = FakeGateway().apply {
                granted = setOf(HealthPermission.getWritePermission(SleepSessionRecord::class))
            }
            val nowMs = 1_760_000_000_000L
            val sleepStart = nowMs - 3 * 3_600_000L
            val sleepEnd = nowMs - 2 * 3_600_000L
            val zone = ZoneId.of("UTC")
            val sleepDay = SleepAnalyzer.dayOf(sleepEnd, zone)
            heart.storeBatch(
                HrBatch(
                    id = "all-wake-hc",
                    minutes = emptyList(),
                    activities = listOf(
                        ActivityChange(sleepStart, WatchActivity.ASLEEP),
                        ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                    ),
                ),
            )
            val allWakeStages = List(120) { i ->
                SleepStageEpoch(sleepStart + i * 30_000L, SleepStage.WAKE, 1f, 0f, 0f, 0f)
            }
            heart.replaceSleepStagesForDay(sleepDay, allWakeStages)

            val manager = HealthConnectSyncManager(
                app,
                gateway,
                prefs,
                records,
                heart,
                settings,
                profiles,
                now = { nowMs },
                zone = { zone },
            )
            val expectedId = HealthConnectMapper.clientRecordIdForSleepBout(sleepStart)

            manager.syncSleepDay(sleepDay)
            assertTrue(gateway.inserted.isEmpty())
            assertTrue(
                "expected deletion of $expectedId, got ${gateway.deletedIds}",
                gateway.deletedIds.any { it.first == SleepSessionRecord::class && expectedId in it.second },
            )
            assertTrue(prefs.isLegacySleepMigrated())

            gateway.deletedIds.clear()
            manager.syncRecentBackground()
            assertTrue(gateway.inserted.isEmpty())
            assertEquals(listOf(SleepSessionRecord::class to listOf(expectedId)), gateway.deletedIds)
        } finally {
            db.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun syncSkipsUnchangedRecordsAndAdvancesMonotonicVersionOnMutationsEvenWithFixedClock() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "hc-versions-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = HeartlineDatabase.inMemory(app)
        try {
            val hcStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "hc.preferences_pb") }
            val settingsStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
            val prefs = HealthConnectPrefs(hcStore).apply { setEnabled(true) }
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val heart = HeartRepository(db.heart())
            val settings = SettingsRepository(settingsStore)
            val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
            val profiles = ProfileRepository(app, sender)
            val gateway = FakeGateway().apply {
                granted = HealthConnectPermissions.writePermissions(includeSkinTemp = true)
            }
            val nowMs = 1_760_000_000_000L
            val zone = ZoneId.of("UTC")
            val hourStart = ((nowMs - 3 * 3_600_000L) / 3_600_000L) * 3_600_000L
            val sleepStart = nowMs - 6 * 3_600_000L
            val sleepEnd = nowMs - 4 * 3_600_000L
            val sleepDay = SleepAnalyzer.dayOf(sleepEnd, zone)
            val tempTs = nowMs - 2 * 3_600_000L

            heart.storeBatch(
                HrBatch(
                    id = "b1",
                    minutes = listOf(HrMinute(hourStart, avgBpm = 62, minBpm = 60, maxBpm = 65, rmssdMs = 45.0, steps = 120)),
                    activities = listOf(
                        ActivityChange(sleepStart, WatchActivity.ASLEEP),
                        ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                    ),
                    skinTemp = listOf(com.heartline.shared.vitals.TempSample(tempTs, 33.4f, 22.0f, com.heartline.shared.hr.HrContext.REST)),
                ),
            )
            heart.replaceSleepStagesForDay(
                sleepDay,
                List(4) { i -> SleepStageEpoch(sleepStart + i * 30_000L, SleepStage.LIGHT, 0f, 1f, 0f, 0f) },
            )
            settings.saveVitalsLimits(
                com.heartline.shared.vitals.VitalsLimits(
                    spo2Low = 90,
                    spo2DayNormal = 97,
                    spo2NightNormal = 96,
                    spo2NightDrop = 4,
                    tempBaseline = 33.0f,
                    tempRise = 0.8f,
                ),
            )

            val manager = HealthConnectSyncManager(app, gateway, prefs, records, heart, settings, profiles, now = { nowMs }, zone = { zone })

            manager.syncRecentBackground()
            val firstCount = gateway.inserted.size
            assertTrue(firstCount >= 4)
            val firstSleep = gateway.inserted.filterIsInstance<SleepSessionRecord>().single()
            val firstSteps = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.StepsRecord>().single()
            val firstHrv = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord>().single()
            val firstTemp = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.SkinTemperatureRecord>().single()
            assertTrue(firstSleep.metadata.clientRecordVersion >= nowMs)
            assertTrue(firstSteps.metadata.clientRecordVersion >= nowMs)

            // Unchanged sync must perform zero Health Connect inserts.
            gateway.inserted.clear()
            manager.syncRecentBackground()
            assertTrue("unchanged background sync should write 0 records", gateway.inserted.isEmpty())

            // Mutate sleep (same epoch count, LIGHT -> DEEP), steps (0-step extension), HRV (StressSample), and temp baseline.
            heart.replaceSleepStagesForDay(
                sleepDay,
                List(4) { i -> SleepStageEpoch(sleepStart + i * 30_000L, SleepStage.DEEP, 0f, 0f, 1f, 0f) },
            )
            heart.storeBatch(
                HrBatch(
                    id = "b2",
                    minutes = listOf(HrMinute(hourStart + 60_000L, avgBpm = 64, minBpm = 62, maxBpm = 66, steps = 0)),
                    stress = listOf(com.heartline.shared.stress.StressSample(hourStart + 5_000L, 52.0, 62, 25, com.heartline.shared.hr.HrContext.REST)),
                ),
            )
            settings.saveVitalsLimits(
                com.heartline.shared.vitals.VitalsLimits(
                    spo2Low = 90,
                    spo2DayNormal = 97,
                    spo2NightNormal = 96,
                    spo2NightDrop = 4,
                    tempBaseline = 33.2f,
                    tempRise = 0.8f,
                ),
            )

            manager.syncRecentBackground()
            val updatedSleep = gateway.inserted.filterIsInstance<SleepSessionRecord>().single()
            val updatedSteps = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.StepsRecord>().single()
            val updatedHrv = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord>().single()
            val updatedTemp = gateway.inserted.filterIsInstance<androidx.health.connect.client.records.SkinTemperatureRecord>().single()
            assertTrue(updatedSleep.metadata.clientRecordVersion > firstSleep.metadata.clientRecordVersion)
            assertTrue(updatedSteps.metadata.clientRecordVersion > firstSteps.metadata.clientRecordVersion)
            assertTrue(updatedHrv.metadata.clientRecordVersion > firstHrv.metadata.clientRecordVersion)
            assertTrue(updatedTemp.metadata.clientRecordVersion > firstTemp.metadata.clientRecordVersion)

            // Manual forceRewrite re-inserts unchanged records with strictly higher versions.
            gateway.inserted.clear()
            manager.syncAll(forceRewrite = true)
            val forcedSleep = gateway.inserted.filterIsInstance<SleepSessionRecord>().single()
            assertTrue(forcedSleep.metadata.clientRecordVersion > updatedSleep.metadata.clientRecordVersion)

            // deleteAll(resetPrefs = false) clears syncState so a subsequent sync writes again.
            gateway.inserted.clear()
            manager.deleteAll(resetPrefs = false)
            manager.syncAll(forceRewrite = false)
            assertTrue(gateway.inserted.isNotEmpty())
        } finally {
            db.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacySleepMigrationIsGatedOnWriteSleepAndDeleteSuccess() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "hc-migrate-${System.nanoTime()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = HeartlineDatabase.inMemory(app)
        try {
            val hcStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "hc.preferences_pb") }
            val settingsStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
            val prefs = HealthConnectPrefs(hcStore).apply { setEnabled(true) }
            val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
            val heart = HeartRepository(db.heart())
            val settings = SettingsRepository(settingsStore)
            val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
            val profiles = ProfileRepository(app, sender)
            val nowMs = 1_760_000_000_000L
            val zone = ZoneId.of("UTC")
            val sleepStart = nowMs - 5 * 86_400_000L
            val sleepEnd = sleepStart + 7 * 3_600_000L
            val sleepDay = SleepAnalyzer.dayOf(sleepEnd, zone)
            heart.storeBatch(
                HrBatch(
                    id = "mig-1",
                    minutes = emptyList(),
                    activities = listOf(
                        ActivityChange(sleepStart, WatchActivity.ASLEEP),
                        ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                    ),
                ),
            )
            val gateway = FakeGateway()
            val manager = HealthConnectSyncManager(app, gateway, prefs, records, heart, settings, profiles, now = { nowMs }, zone = { zone })

            // Without WRITE_SLEEP, migration must not run or mark complete.
            gateway.granted = setOf(HealthPermission.getWritePermission(HeartRateRecord::class))
            manager.syncRecentBackground()
            assertFalse(prefs.isLegacySleepMigrated())

            // When delete throws, new record may be written first, but migration flag must remain false.
            gateway.granted = setOf(HealthPermission.getWritePermission(SleepSessionRecord::class))
            gateway.throwOnDelete = true
            manager.syncRecentBackground()
            assertFalse(prefs.isLegacySleepMigrated())
            assertTrue(gateway.inserted.any { it is SleepSessionRecord && it.metadata.clientRecordId == "hl:sleep:$sleepStart" })

            // Once delete succeeds on a clean migration run, all boundary legacy IDs are deleted,
            // marker is committed, and migration writes are reported in lastSyncMs/lastSyncedCount.
            gateway.throwOnDelete = false
            gateway.deletedIds.clear()
            prefs.clearSyncState()
            manager.syncRecentBackground()
            assertTrue(prefs.isLegacySleepMigrated())
            assertEquals(nowMs, prefs.current().lastSyncMs)
            assertTrue(prefs.current().lastSyncedCount >= 1)
            val deleted = gateway.deletedIds.filter { it.first == SleepSessionRecord::class }.flatMap { it.second }.toSet()
            assertTrue(deleted.contains(HealthConnectMapper.legacyClientRecordIdForSleepBout(sleepDay - 1L, sleepStart)))
            assertTrue(deleted.contains(HealthConnectMapper.legacyClientRecordIdForSleepBout(sleepDay, sleepStart)))
            assertTrue(deleted.contains(HealthConnectMapper.legacyClientRecordIdForSleepBout(sleepDay + 1L, sleepStart)))

            // Subsequent sync does not repeat legacy deletion.
            gateway.deletedIds.clear()
            manager.syncRecentBackground()
            assertTrue(gateway.deletedIds.isEmpty())
        } finally {
            db.close()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
