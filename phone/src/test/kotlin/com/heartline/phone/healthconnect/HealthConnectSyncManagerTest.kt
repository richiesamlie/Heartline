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
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.test.core.app.ApplicationProvider
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.data.WaveStore
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.PhoneSyncSender
import java.io.File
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
    fun importsNewerWeightAndMissingHeightWhenOptedIn() = withHarness { _, gateway, manager, _, profiles, _ ->
        profiles.save(UserProfile(firstName = "Alex", weightKg = 70f, weightUpdatedAtMs = 1_000L, heightCm = 0f))
        gateway.granted = setOf(
            HealthPermission.getWritePermission(HeartRateRecord::class),
            HealthPermission.getReadPermission(WeightRecord::class),
            HealthPermission.getReadPermission(HeightRecord::class),
        )
        gateway.latestWeight = ImportedMeasure(68.5f, 5_000L)
        gateway.latestHeight = ImportedMeasure(176f, 5_000L)

        manager.setEnabled(true)
        val updated = profiles.profile.first()!!
        assertEquals(68.5f, updated.weightKg, 0.01f)
        assertEquals(176f, updated.heightCm, 0.01f)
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
}
