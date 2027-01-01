// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.export.pruneCacheDir
import com.heartline.phone.update.UpdateRepository
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.sync.EraseScope
import com.heartline.shared.sync.Erasure
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.PhoneSyncSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PrivacyManagerTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        app.getSharedPreferences("erasure", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("notification_prompt", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private suspend fun awaitTerminal(manager: PrivacyManager) {
        withTimeout(5_000L) {
            manager.state.first { it == PrivacyManager.State.CLEARED || it == PrivacyManager.State.FAILED }
        }
    }

    private data class Harness(
        val db: HeartlineDatabase,
        val dir: File,
        val scope: CoroutineScope,
        val dsJob: Job,
        val queue: ErasureQueue,
        val records: RecordRepository,
        val heart: HeartRepository,
        val bp: BpRepository,
        val settings: SettingsRepository,
        val profile: ProfileRepository,
        val diagnostics: DiagnosticsRepository,
        val updates: UpdateRepository,
        val engine: PhoneSyncEngine,
        val deletedEmergencyReadings: MutableList<String>,
        val erasedEmergencyResets: MutableList<Boolean>,
        val sleepCacheClears: IntArray,
        val pendingAckClears: IntArray,
        val manager: PrivacyManager,
    ) {
        suspend fun close() {
            scope.cancel()
            dsJob.cancelAndJoin()
            db.close()
            dir.deleteRecursively()
        }
    }

    private fun newHarness(): Harness {
        val db = HeartlineDatabase.inMemory(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsJob = Job()
        val dsScope = CoroutineScope(dsJob + Dispatchers.IO)
        val dir = File(app.cacheDir, "privacy-test-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        val settingsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
        val updatesStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "updates.preferences_pb") }
        val diagStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "diagnostics.preferences_pb") }
        val transport = InMemoryTransport.pair().first
        val records = RecordRepository(db.records(), WaveStore(File(dir, "waves")))
        val sender = PhoneSyncSender(transport, records)
        val heart = HeartRepository(db.heart())
        val bp = BpRepository(db.bp(), records, sessionsDir = File(dir, "bp-sessions"), sender = sender)
        val settings = SettingsRepository(settingsStore)
        val profile = ProfileRepository(app, sender)
        val updates = UpdateRepository(updatesStore, "0.0.2.552-dev.1")
        val queue = ErasureQueue(app)
        val diagnostics = DiagnosticsRepository(
            store = diagStore,
            settings = settings,
            updates = updates,
            installedVersion = "0.0.2.552-dev.1",
            remote = RemoteLogs(send = { false }),
            sendSettings = {},
            queue = queue,
        )
        val deletedReadings = mutableListOf<String>()
        val erasedResets = mutableListOf<Boolean>()
        val sleepClears = intArrayOf(0)
        val ackClears = intArrayOf(0)
        lateinit var engine: PhoneSyncEngine
        val manager = PrivacyManager(
            context = app,
            scope = scope,
            queue = queue,
            records = records,
            heart = heart,
            bp = bp,
            settings = settings,
            profile = profile,
            diagnostics = diagnostics,
            updates = updates,
            sync = { engine },
            onDeleteEmergencyReading = { deletedReadings += it },
            onEraseEmergency = { erasedResets += it },
            onClearSleepCache = { sleepClears[0]++ },
            onClearPendingAcks = { ackClears[0]++ },
        )
        engine = PhoneSyncEngine(
            transport = transport,
            sink = records,
            heart = null,
            erasures = queue,
            onEraseAck = queue::acknowledge,
            onDeleteRecord = manager::deleteRecord,
            sender = sender,
        )
        return Harness(
            db = db,
            dir = dir,
            scope = scope,
            dsJob = dsJob,
            queue = queue,
            records = records,
            heart = heart,
            bp = bp,
            settings = settings,
            profile = profile,
            diagnostics = diagnostics,
            updates = updates,
            engine = engine,
            deletedEmergencyReadings = deletedReadings,
            erasedEmergencyResets = erasedResets,
            sleepCacheClears = sleepClears,
            pendingAckClears = ackClears,
            manager = manager,
        )
    }

    @Test
    fun deleteRecordOnBloodPressureCancelsEmergencyCountdownAndCleansRelatedData() = runBlocking {
        val h = newHarness()
        try {
            val now = 1_750_000_000_000L
            val summary = RecordSummary.BloodPressure(
                systolic = 186,
                diastolic = 106,
                pulse = 74,
                confirmed = true,
                sessionId = "sess-1",
            )
            val meta = RecordMeta(
                id = "bp-1",
                kind = RecordKind.BLOOD_PRESSURE,
                startedAtMs = now,
                durationMs = 30_000L,
                sampleRateHz = 100,
                sampleCount = 0,
                summary = summary,
            )
            h.records.save(meta, null)
            assertTrue(h.heart.pressureAlert("bp-1", now, summary))
            assertTrue(h.heart.alerts.first().any { it.bpRecordId == "bp-1" })
            val exportsDir = File(app.cacheDir, "exports").apply { mkdirs() }
            val exportFile = File(exportsDir, "old.csv").apply { writeText("csv") }

            h.engine.requestDelete("bp-1")

            assertEquals(listOf("bp-1"), h.deletedEmergencyReadings)
            assertNull(h.records.get("bp-1"))
            assertTrue(h.heart.alerts.first().none { it.bpRecordId == "bp-1" })
            assertFalse(exportFile.exists())
            assertTrue(h.queue.removed("bp-1"))
            assertTrue(h.queue.removed("sess-1"))
            assertEquals(1, h.queue.pending.value)
        } finally {
            h.close()
        }
    }

    @Test
    fun clearHistoryWipesHealthTablesExportsAndSleepMlCacheWhileKeepingContacts() = runBlocking {
        val h = newHarness()
        try {
            val now = 1_750_000_000_000L
            h.records.save(
                RecordMeta(
                    id = "ecg-1",
                    kind = RecordKind.ECG,
                    startedAtMs = now,
                    durationMs = 30_000L,
                    sampleRateHz = 500,
                    sampleCount = 0,
                    summary = RecordSummary.Ecg(68, com.heartline.shared.model.EcgResult.SINUS_RHYTHM, 0f),
                ),
                null,
            )
            h.db.bp().insert(BpCalibrationEntity("cal-1", now, "{}"))
            h.heart.storeAlert(HealthAlert("a-1", AlertKind.HIGH_HEART_RATE, now, 138, threshold = 120))
            h.heart.storeBatch(
                HrBatch(
                    id = "b-1",
                    minutes = emptyList(),
                    activities = listOf(ActivityChange(now - 30_000_000L, WatchActivity.ASLEEP)),
                    sleepEpochs = listOf(SleepEpoch(epochStartMs = now - 30_000_000L, nMot = 600, enmoMean = 0.01f, nHr = 30, hrMean = 56f)),
                ),
            )
            h.heart.replaceSleepStagesForDay(
                20_000L,
                listOf(SleepStageEpoch(epochStartMs = now - 30_000_000L, stage = SleepStage.DEEP, wakeProb = 0.05f, lightProb = 0.1f, deepProb = 0.8f, remProb = 0.05f)),
            )
            h.settings.saveHeartLimits(
                HeartLimits(restNormal = 62, sleepNormal = 54, high = 120, low = 45, sleepLow = 40, exerciseMax = 185),
            )
            h.settings.setOnboarded()
            val reportsFile = File(File(app.cacheDir, "reports").apply { mkdirs() }, "r.pdf").apply { writeText("pdf") }
            val exportsFile = File(File(app.cacheDir, "exports").apply { mkdirs() }, "e.csv").apply { writeText("csv") }

            h.manager.clear(EraseScope.HISTORY)
            awaitTerminal(h.manager)

            assertEquals(PrivacyManager.State.CLEARED, h.manager.state.value)
            assertEquals(listOf(false), h.erasedEmergencyResets)
            assertEquals(1, h.sleepCacheClears[0])
            assertEquals(1, h.pendingAckClears[0])
            assertTrue(h.records.all().isEmpty())
            assertNull(h.bp.calibration.first())
            assertTrue(h.heart.alerts.first().isEmpty())
            assertTrue(h.heart.sleepStagesForDay(20_000L).isEmpty())
            assertFalse(reportsFile.exists())
            assertFalse(exportsFile.exists())
            assertTrue(h.settings.onboarded.first())
            assertEquals(1, h.queue.pending.value)
            assertEquals(EraseScope.HISTORY, h.queue.requests().single().scope)
        } finally {
            h.close()
        }
    }

    @Test
    fun clearResetWipesProfileSettingsAndEmergencyDirectory() = runBlocking {
        val h = newHarness()
        try {
            h.settings.setOnboarded()
            h.settings.acceptTerms()
            app.getSharedPreferences("notification_prompt", Context.MODE_PRIVATE).edit().putBoolean("asked", true).commit()

            h.manager.clear(EraseScope.RESET)
            awaitTerminal(h.manager)

            assertEquals(PrivacyManager.State.CLEARED, h.manager.state.value)
            assertEquals(listOf(true), h.erasedEmergencyResets)
            assertEquals(1, h.sleepCacheClears[0])
            assertEquals(1, h.pendingAckClears[0])
            assertFalse(h.settings.onboarded.first())
            assertNull(h.profile.profile.first())
            assertTrue(app.getSharedPreferences("notification_prompt", Context.MODE_PRIVATE).all.isEmpty())
            assertEquals(1, h.queue.pending.value)
            assertEquals(EraseScope.RESET, h.queue.requests().single().scope)
        } finally {
            h.close()
        }
    }

    @Test
    fun erasureQueuePersistsFiltersAndClearsOnAck() {
        val queue = ErasureQueue(app)
        val rec = Erasure("t-rec", EraseScope.RECORD, throughMs = 1_000L, recordId = "r-1", sessionId = "s-1")
        val hist = Erasure("t-hist", EraseScope.HISTORY, throughMs = 5_000L)
        val logs = Erasure("t-logs", EraseScope.LOGS, throughMs = 6_000L)
        queue.remember(rec)
        queue.remember(hist)
        queue.remember(logs)

        assertEquals(3, queue.pending.value)
        assertEquals(5_000L, queue.throughMs)
        assertTrue(queue.removed("r-1"))
        assertTrue(queue.removed("s-1"))
        assertFalse(queue.removed("other"))
        assertFalse(queue.canStoreLogs())

        val reloaded = ErasureQueue(app)
        assertEquals(3, reloaded.pending.value)
        assertEquals(listOf("t-rec", "t-hist", "t-logs"), reloaded.requests().map { it.token })

        reloaded.acknowledge("t-logs")
        assertTrue(reloaded.canStoreLogs())
        reloaded.acknowledge("t-rec")
        reloaded.acknowledge("t-hist")
        assertEquals(0, reloaded.pending.value)
        assertEquals(5_000L, reloaded.throughMs)
    }

    @Test
    fun pruneCacheDirDeletesExpiredReviewSubdirectoriesAndKeepsFreshOnes() {
        val root = File(app.cacheDir, "prune-test-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val now = 10_000_000L
            val oldFile = File(root, "old.csv").apply {
                writeText("old")
                setLastModified(now - 4_000_000L)
            }
            val freshFile = File(root, "fresh.csv").apply {
                writeText("fresh")
                setLastModified(now - 100_000L)
            }
            val oldDir = File(root, "review-old").apply { mkdirs() }
            File(oldDir, "report.pdf").apply {
                writeText("pdf")
                setLastModified(now - 4_000_000L)
            }
            oldDir.setLastModified(now - 4_000_000L)

            val freshDir = File(root, "review-fresh").apply { mkdirs() }
            val freshNested = File(freshDir, "report.pdf").apply {
                writeText("pdf")
                setLastModified(now - 100_000L)
            }
            freshDir.setLastModified(now - 4_000_000L)

            pruneCacheDir(root, maxAgeMs = 3_600_000L, nowMs = now)

            assertFalse(oldFile.exists())
            assertTrue(freshFile.exists())
            assertFalse(oldDir.exists())
            assertTrue(freshDir.exists())
            assertTrue(freshNested.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun erasureOrderingCancelsWorkAndDeletesUpdatesOnReset() = runBlocking {
        val h = newHarness()
        val cancelCalls = mutableListOf<Boolean>()
        val filesUpdates = File(app.filesDir, "updates").apply { mkdirs() }
        val cacheUpdates = File(app.cacheDir, "updates").apply { mkdirs() }
        val stagedFile = File(filesUpdates, "phone.apk").apply { writeText("apk") }
        val cachedFile = File(cacheUpdates, "tmp.part").apply { writeText("part") }
        try {
            val resetManager = PrivacyManager(
                context = app,
                scope = h.scope,
                queue = h.queue,
                records = h.records,
                heart = h.heart,
                bp = h.bp,
                settings = h.settings,
                profile = h.profile,
                diagnostics = h.diagnostics,
                updates = h.updates,
                sync = { h.engine },
                onCancelWork = { resetCalls -> cancelCalls += resetCalls },
            )
            resetManager.clear(EraseScope.RESET)
            awaitTerminal(resetManager)
            assertEquals(PrivacyManager.State.CLEARED, resetManager.state.value)
            assertEquals(listOf(true), cancelCalls)
            assertFalse(stagedFile.exists())
            assertFalse(cachedFile.exists())

            // History erasure persists the Erasure + throughMs before downstream steps even if one fails.
            app.getSharedPreferences("erasure", Context.MODE_PRIVATE).edit().clear().commit()
            val historyQueue = ErasureQueue(app)
            val historyCancelCalls = mutableListOf<Boolean>()
            val failingManager = PrivacyManager(
                context = app,
                scope = h.scope,
                queue = historyQueue,
                records = h.records,
                heart = h.heart,
                bp = h.bp,
                settings = h.settings,
                profile = h.profile,
                diagnostics = h.diagnostics,
                updates = h.updates,
                sync = { h.engine },
                onEraseEmergency = { error("simulated crash before local delete") },
                onCancelWork = { historyCancelCalls += it },
            )
            failingManager.clear(EraseScope.HISTORY)
            awaitTerminal(failingManager)
            assertEquals(PrivacyManager.State.FAILED, failingManager.state.value)
            assertEquals(1, historyQueue.requests().size)
            assertEquals(EraseScope.HISTORY, historyQueue.requests().single().scope)
            assertTrue(historyQueue.throughMs > 0L)
            assertEquals(listOf(false), historyCancelCalls)
        } finally {
            filesUpdates.deleteRecursively()
            cacheUpdates.deleteRecursively()
            h.close()
        }
    }

    @Test
    fun healthConnectDeletionRunsAfterWorkCancelAndRoomErasure() = runBlocking {
        val h = newHarness()
        val events = mutableListOf<String>()
        var recordPresentDuringHcDelete: Boolean? = null
        var roomEmptyDuringHcErase: Boolean? = null
        val manager = PrivacyManager(
            context = app,
            scope = h.scope,
            queue = h.queue,
            records = h.records,
            heart = h.heart,
            bp = h.bp,
            settings = h.settings,
            profile = h.profile,
            diagnostics = h.diagnostics,
            updates = h.updates,
            sync = { h.engine },
            onCancelWork = { events += "cancel_all:$it" },
            onCancelRecordWork = { events += "cancel_record:$it" },
            onDeleteHealthConnectRecord = { rec ->
                events += "hc_delete:${rec.id}"
                recordPresentDuringHcDelete = h.records.get(rec.id) != null
            },
            onEraseHealthConnect = { reset ->
                events += "hc_erase:$reset"
                roomEmptyDuringHcErase = h.records.all().isEmpty() &&
                    h.bp.calibration.first() == null &&
                    h.heart.alerts.first().isEmpty()
            },
        )
        try {
            val now = 1_750_000_000_000L
            h.records.save(
                RecordMeta("hr-del", RecordKind.HEART_RATE, now, 30_000L, 1, 30, RecordSummary.HeartRate(70, 68, 72, 30)),
                null,
            )
            manager.deleteRecord("hr-del")
            assertEquals(listOf("cancel_record:hr-del", "hc_delete:hr-del"), events)
            assertFalse("Room record must be deleted before Health Connect delete", recordPresentDuringHcDelete!!)

            events.clear()
            roomEmptyDuringHcErase = null
            h.records.save(
                RecordMeta("hr-hist", RecordKind.HEART_RATE, now, 30_000L, 1, 30, RecordSummary.HeartRate(72, 70, 74, 30)),
                null,
            )
            h.db.bp().insert(BpCalibrationEntity("cal-hist", now, "{}"))
            h.heart.storeAlert(HealthAlert("a-hist", AlertKind.HIGH_HEART_RATE, now, 130, threshold = 120))

            manager.clear(EraseScope.HISTORY)
            awaitTerminal(manager)
            assertEquals(PrivacyManager.State.CLEARED, manager.state.value)
            assertEquals(listOf("cancel_all:false", "hc_erase:false"), events)
            assertTrue("Room tables must be empty before Health Connect erase", roomEmptyDuringHcErase!!)
        } finally {
            h.close()
        }
    }
}
