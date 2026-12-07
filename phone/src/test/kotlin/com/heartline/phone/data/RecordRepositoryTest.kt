// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.WaveStore
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.sync.RecordIngestionCoordinator
import com.heartline.phone.ui.ecg.ecg
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.Symptom
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.Outbox
import com.heartline.shared.sync.OutboxItem
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.WatchSyncEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class RecordRepositoryTest {
    private lateinit var db: HeartlineDatabase
    private lateinit var repo: RecordRepository
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = HeartlineDatabase.inMemory(context)
        dir = File(context.cacheDir, "waves-test").apply { deleteRecursively() }
        repo = RecordRepository(db.records(), WaveStore(dir), now = { 42L })
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun saveStoresMetaAndWaveformFile() = runBlocking {
        val (meta, wave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
        repo.save(meta, wave)

        val stored = repo.observe(RecordKind.ECG).first().single()
        assertEquals(meta.id, stored.id)
        assertEquals(meta.summary, stored.summary)
        assertEquals(wave.size, repo.wave(stored)!!.size)
        assertTrue(File(dir, "waves/${meta.id}.bin").exists())
    }

    @Test
    fun deleteRemovesWaveformFile() = runBlocking {
        val (meta, wave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
        repo.save(meta, wave)
        repo.delete(meta.id)
        assertTrue(repo.isEmpty())
        assertTrue(!File(dir, "waves/${meta.id}.bin").exists())
    }

    @Test
    fun updateSymptomsRewritesSummary() = runBlocking {
        val (meta, wave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
        repo.save(meta, wave)
        repo.updateEcgSymptoms(meta.id, listOf(Symptom.FATIGUE), null)
        val summary = repo.observe(meta.id).first()!!.summary as RecordSummary.Ecg
        assertEquals(listOf(Symptom.FATIGUE), summary.symptoms)
    }

    @Test
    fun watchToPhoneSyncLandsInRoom() = runBlocking {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val (meta, wave) = TestDemoData.ecgRecords(now = 1_000_000L)[1]
        val queue = mutableListOf(OutboxItem(meta, wave))
        val outbox = object : Outbox {
            override suspend fun pending() = queue.toList()

            override suspend fun markDelivered(id: String) {
                queue.removeAll { it.meta.id == id }
            }
        }
        val watch = WatchSyncEngine(watchSide, outbox)
        val phone = PhoneSyncEngine(phoneSide, repo)
        val jobs = listOf(
            phoneSide.incoming.onEach { phone.handle(it) }.launchIn(this),
            watchSide.incoming.onEach { watch.handle(it) }.launchIn(this),
        )
        yield()
        watch.flush()
        // Room writes on its own executor, so wait for the result rather than yielding.
        withTimeout(5_000) { repo.observe(meta.id).first { it != null } }
        withTimeout(5_000) { while (queue.isNotEmpty()) delay(10) }

        assertNotNull(repo.observe(meta.id).first())
        assertTrue(queue.isEmpty())

        phone.requestDelete(meta.id)
        assertNull(repo.observe(meta.id).first())
        jobs.forEach { it.cancel() }
    }

    @Test
    fun formatterUsesRelativeDates() = runBlocking {
        val zone = ZoneOffset.UTC
        val formatter = RecordFormatter("Today", "Yesterday", zone = zone, locale = Locale.US) { LocalDate.of(2026, 9, 24) }
        val today = LocalDate.of(2026, 9, 24).atTime(9, 41).toInstant(zone).toEpochMilli()
        val earlier = LocalDate.of(2026, 9, 21).atTime(22, 15).toInstant(zone).toEpochMilli()
        assertEquals("Today", formatter.date(today))
        assertEquals("Sep 21", formatter.date(earlier))
        assertEquals("September 2026", formatter.month(earlier))

        val (meta, wave) = TestDemoData.ecgRecords(now = today).first()
        repo.save(meta, wave)
        val ui = formatter.ecg(repo.observe(meta.id).first()!!)
        assertEquals(EcgResult.SINUS_RHYTHM, ui.result)
        assertEquals(30, ui.durationSec)
    }

    @Test
    fun waveStoreRejectsPathTraversal() {
        val store = WaveStore(dir)
        val escape = File(dir, "escape.bin")
        val failed = runCatching { store.write("../escape", 0, 500, floatArrayOf(1f)) }.isFailure
        assertTrue(failed)
        assertTrue(!escape.exists())
        assertNull(store.read("../escape.bin"))
    }

    @Test
    fun deletedRecordTombstoneBlocksResurrectionAndIndexedQueriesWork() = runBlocking {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val older = TestDemoData.ecgRecords(now = 1_000_000L).first()
        val newer = TestDemoData.ecgRecords(now = 2_000_000L).first().let { (m, w) ->
            m.copy(id = "ecg-newer", startedAtMs = 2_500_000L) to w
        }
        repo.save(older.first, older.second)
        repo.save(newer.first, newer.second)

        assertEquals(listOf("ecg-newer"), repo.since(RecordKind.ECG, 2_000_000L).map { it.id })
        assertEquals("ecg-newer", repo.latestSince(RecordKind.ECG, 0L)?.id)

        // Delete while watch is offline, then watch resends the deleted item: phone acks without resurrecting it.
        repo.delete(older.first.id)
        val queue = mutableListOf(OutboxItem(older.first, older.second))
        val outbox = object : Outbox {
            override suspend fun pending() = queue.toList()
            override suspend fun markDelivered(id: String) {
                queue.removeAll { it.meta.id == id }
            }
        }
        val watch = WatchSyncEngine(watchSide, outbox)
        val phone = PhoneSyncEngine(phoneSide, repo)
        val jobs = listOf(
            phoneSide.incoming.onEach { phone.handle(it) }.launchIn(this),
            watchSide.incoming.onEach { watch.handle(it) }.launchIn(this),
        )
        yield()
        watch.flush()
        withTimeout(5_000) { while (queue.isNotEmpty()) delay(10) }

        assertNull(repo.get(older.first.id))
        assertTrue(repo.contains(older.first.id))
        assertTrue(!File(dir, "waves/${older.first.id}.bin").exists())
        jobs.forEach { it.cancel() }
    }

    @Test
    fun deleteDemoAlsoRemovesWaveFiles() = runBlocking {
        val (baseMeta, wave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
        val demo = baseMeta.copy(id = "demo-ecg-1")
        repo.save(demo, wave)
        assertTrue(File(dir, "waves/demo-ecg-1.bin").exists())
        assertEquals(1, repo.deleteDemo())
        assertTrue(!File(dir, "waves/demo-ecg-1.bin").exists())
    }

    @Test
    fun ingestionCoordinatorRejectsDemoPrefixedRecords() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            val bpRepo = BpRepository(
                db.bp(),
                repo,
                sender = com.heartline.shared.sync.PhoneSyncSender(InMemoryTransport.pair().first, repo),
            )
            val coordinator = RecordIngestionCoordinator(repo, com.heartline.phone.bp.BpRefiner(bpRepo, repo), scope = scope)
            val (baseMeta, wave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
            coordinator.save(baseMeta.copy(id = "demo-ecg-blocked"), wave)
            coordinator.save(baseMeta.copy(id = "DEMO-ecg-blocked"), wave)
            assertNull(repo.get("demo-ecg-blocked"))
            assertNull(repo.get("DEMO-ecg-blocked"))
            assertTrue(repo.all().isEmpty())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun corruptSummaryJsonRowIsSkippedGracefullyAcrossQueries() = runBlocking {
        val (baseMeta, validWave) = TestDemoData.ecgRecords(now = 1_000_000L).first()
        val validMeta = baseMeta.copy(startedAtMs = 1_000_000L)
        repo.save(validMeta, validWave)
        db.records().insert(
            RecordEntity(
                id = "corrupt-rec",
                kind = RecordKind.ECG,
                startedAtMs = 2_000_000L,
                durationMs = 30_000L,
                sampleRateHz = 500,
                sampleCount = 15_000,
                summaryJson = "{not-valid-summary-json",
                wavePath = null,
                note = null,
                receivedAtMs = 2_000_000L,
            ),
        )

        assertEquals(listOf(validMeta.id), repo.observe(RecordKind.ECG).first().map { it.id })
        assertEquals(listOf(validMeta.id), repo.since(RecordKind.ECG, 0L).map { it.id })
        assertEquals(listOf(validMeta.id), repo.all().map { it.id })
        assertEquals(listOf(validMeta.id), repo.latest(RecordKind.ECG, 10).map { it.id })
        assertEquals(listOf(validMeta.id), repo.observeLatest(RecordKind.ECG, 10).first().map { it.id })
        assertNull(repo.observe("corrupt-rec").first())
        assertNull(repo.get("corrupt-rec"))
        assertNull(repo.latestSince(RecordKind.ECG, 1_500_000L))
    }

    @Test
    fun latestQueriesRespectLimitAndDescendingOrder() = runBlocking {
        val base = TestDemoData.ecgRecords(now = 1_000_000L).first()
        for (i in 1..4) {
            repo.save(base.first.copy(id = "ecg-$i", startedAtMs = i * 1_000_000L), base.second)
        }
        assertEquals(listOf("ecg-4", "ecg-3"), repo.latest(RecordKind.ECG, 2).map { it.id })
        assertEquals(listOf("ecg-4", "ecg-3", "ecg-2"), repo.observeLatest(RecordKind.ECG, 3).first().map { it.id })
    }
}
