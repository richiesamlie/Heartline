// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sample.SyntheticEcg
import com.heartline.shared.sensor.TrackerKind
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.sensor.FakeSensorGateway
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.ui.launcher.LauncherState
import com.heartline.wear.ui.launcher.LauncherViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class WatchStoreTest {
    private lateinit var db: WatchDatabase
    private lateinit var store: WatchRecordStore

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        // viewModelScope uses Dispatchers.Main, whose looper is blocked by runBlocking here.
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = WatchDatabase.inMemory(context)
        store = WatchRecordStore(db.records(), File(context.cacheDir, "store-test").apply { deleteRecursively() })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private fun ecg(id: String, at: Long): Pair<RecordMeta, FloatArray> {
        val wave = SyntheticEcg.generate(30.0)
        return RecordMeta(id, RecordKind.ECG, at, 30_000, 500, wave.size, RecordSummary.Ecg(71, EcgResult.SINUS_RHYTHM, 0f)) to wave
    }

    @Test
    fun outboxKeepsUntilDeliveredThenKeepsHistoryWithoutWave() = runBlocking {
        val (meta, wave) = ecg("a", 1)
        store.add(meta, wave)
        val pending = store.pending().single()
        assertEquals(wave.size, pending.wave!!.size)

        store.markDelivered("a")
        assertTrue(store.pending().isEmpty())
        assertEquals(listOf("a"), store.recent.first().map { it.id })
        assertNull(db.records().get("a")!!.wavePath)
    }

    @Test
    fun launcherShowsOnlySupportedMetricsWithLastValues() = runBlocking {
        val (meta, wave) = ecg("b", 2)
        store.add(meta, wave)
        val gateway = FakeSensorGateway(setOf(TrackerKind.ECG_ON_DEMAND, TrackerKind.HEART_RATE_CONTINUOUS))
        val vm = LauncherViewModel(gateway, store)
        vm.connect()
        val ready = withTimeout(5_000) { vm.state.first { it is LauncherState.Ready } } as LauncherState.Ready
        assertEquals(listOf(Metric.ECG, Metric.HEART_RATE, Metric.STRESS), ready.entries.map { it.metric })
        assertEquals("71 bpm", ready.entries.first().lastValue)
    }

    @Test
    fun launcherReportsGatewayFailure() = runBlocking {
        val vm = LauncherViewModel(FakeSensorGateway(failure = SensorProblem.SDK_POLICY), store)
        vm.connect()
        val state = withTimeout(5_000) { vm.state.first { it is LauncherState.Problem } } as LauncherState.Problem
        assertEquals(SensorProblem.SDK_POLICY, state.problem)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun launcherPrefersSyncedStagedSleepAndFallsBackOnNewerNight() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        app.getSharedPreferences("monitor", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val nowMs = 1_800_000_000_000L
        val zone = java.time.ZoneOffset.UTC
        val bed = nowMs - 9 * 3_600_000L
        val wake = nowMs - 2 * 3_600_000L // 7h coarse ASLEEP
        val day = SleepAnalyzer.dayOf(wake, zone)
        val settings = WatchSettingsStore(app, now = { nowMs }).apply {
            recordActivity(ActivityChange(bed, WatchActivity.ASLEEP))
            recordActivity(ActivityChange(wake, WatchActivity.PASSIVE))
        }
        val vm = LauncherViewModel(
            gateway = FakeSensorGateway(setOf(TrackerKind.HEART_RATE_CONTINUOUS)),
            store = store,
            settings = settings,
            now = { nowMs },
            zone = { zone },
        )
        vm.connect()
        val initial = withTimeout(5_000) { vm.state.first { it is LauncherState.Ready } } as LauncherState.Ready
        assertEquals("7h", initial.sleepSummary)

        settings.updateStagedSleep(
            StagedSleepSummary(
                day = day,
                startMs = bed,
                endMs = wake,
                asleepMinutes = 352,
                awakeMinutes = 68,
                wakeupCount = 1,
            ),
        )
        val synced = withTimeout(5_000) {
            vm.state.first { (it as? LauncherState.Ready)?.sleepSummary == "5h 52m" }
        } as LauncherState.Ready
        assertEquals("5h 52m", synced.sleepSummary)

        // Newer night on next day reverts back to local coarse duration until staged.
        val nextNow = nowMs + 86_400_000L
        settings.recordActivity(ActivityChange(nextNow - 6 * 3_600_000L, WatchActivity.ASLEEP))
        settings.recordActivity(ActivityChange(nextNow - 1 * 3_600_000L, WatchActivity.PASSIVE))
        val vmNext = LauncherViewModel(
            gateway = FakeSensorGateway(setOf(TrackerKind.HEART_RATE_CONTINUOUS)),
            store = store,
            settings = settings,
            now = { nextNow },
            zone = { zone },
        )
        vmNext.connect()
        val nextReady = withTimeout(5_000) { vmNext.state.first { it is LauncherState.Ready } } as LauncherState.Ready
        assertEquals("5h", nextReady.sleepSummary)
    }

    @Test
    fun outboxRejectsPathTraversalOnAddAndAck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.cacheDir, "store-traversal").apply { deleteRecursively(); mkdirs() }
        val isolated = WatchRecordStore(db.records(), root)
        val rawDir = File(root, "raw").apply { mkdirs() }
        val keep = File(rawDir, "keep.hlbp").apply { writeText("keep") }
        isolated.markDelivered("../raw/keep")
        assertTrue(keep.exists())

        val (badMeta, wave) = ecg("../escape", 3)
        assertTrue(runCatching { isolated.add(badMeta, wave) }.isFailure)
        assertTrue(!File(root, "escape.bin").exists())
    }

    @Test
    fun hasPendingAndStreamingOutboxWorkWithoutDecodingFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.cacheDir, "store-stream-test").apply { deleteRecursively(); mkdirs() }
        val streamingStore = WatchRecordStore(db.records(), root, db.messages())
        assertTrue(!streamingStore.hasPending())

        // Corrupt .hlbp session file still reports hasPending() = true without decoding or throwing.
        val sessDir = File(root, WatchRecordStore.SESSIONS).apply { mkdirs() }
        val sessFile = File(sessDir, "raw-1.hlbp").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertTrue(streamingStore.hasPending())
        val stream = streamingStore.pendingSessionStreams().single()
        assertEquals("raw-1", stream.id)
        assertTrue(stream.openStream()!!.use { it.readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)) })
        streamingStore.markDelivered("raw-1")
        assertTrue(!sessFile.exists())
        assertTrue(!streamingStore.hasPending())

        // Pending record with waveform provides an encoded stream lazily.
        val (meta, wave) = ecg("rec-1", 10L)
        streamingStore.add(meta, wave)
        assertTrue(streamingStore.hasPending())
        val rec = streamingStore.pendingRecords().single()
        val decoded = rec.openWave!!.invoke()!!.use { com.heartline.shared.sync.WaveCodec.decode(it.readBytes()) }
        assertEquals(wave.size, decoded.samples.size)
        streamingStore.markDelivered("rec-1")
        assertTrue(!streamingStore.hasPending())
    }

    @Test
    fun markDeliveredKeepsUpToHistoryLimitOfFourHundred() = runBlocking {
        for (i in 1..405) {
            val meta = RecordMeta(
                "m-$i",
                RecordKind.HEART_RATE,
                i.toLong(),
                1000L,
                0,
                0,
                RecordSummary.HeartRate(70, 68, 72, 1),
            )
            store.add(meta, null)
            store.markDelivered(meta.id)
        }
        assertEquals(WatchRecordStore.HISTORY, store.history.first().size)
    }

    @Test
    fun corruptRecordAndWaveAreSkippedWithoutCrashingOutbox() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.cacheDir, "store-corrupt-test").apply { deleteRecursively(); mkdirs() }
        val customStore = WatchRecordStore(db.records(), root, db.messages(), db = db)
        val (goodMeta, goodWave) = ecg("good-1", 20L)
        customStore.add(goodMeta, goodWave)

        // Write corrupt JSON record & corrupt wave binary record directly.
        val outboxDir = File(root, "outbox").apply { mkdirs() }
        File(outboxDir, "corrupt-wave.bin").writeBytes(byteArrayOf(0x01, 0x02))
        db.records().insert(WatchRecordEntity("corrupt-json", "{not-valid-json", 30L, "outbox/corrupt-wave.bin", false))
        val (corruptWaveMeta, _) = ecg("corrupt-wave", 25L)
        db.records().insert(
            WatchRecordEntity(
                "corrupt-wave",
                com.heartline.shared.sync.Protocol.json.encodeToString(corruptWaveMeta),
                25L,
                "outbox/corrupt-wave.bin",
                false,
            ),
        )

        val pending = customStore.pending()
        assertEquals(setOf("good-1", "corrupt-wave"), pending.map { it.meta.id }.toSet())
        assertNull(pending.first { it.meta.id == "corrupt-wave" }.wave)
        assertEquals(goodWave.size, pending.first { it.meta.id == "good-1" }.wave!!.size)
        assertEquals(setOf("good-1", "corrupt-wave"), customStore.pendingRecords().map { it.meta.id }.toSet())
        assertEquals(setOf("good-1", "corrupt-wave"), customStore.historyOnce().map { it.id }.toSet())
        assertEquals(setOf("good-1", "corrupt-wave"), customStore.recent.first().map { it.id }.toSet())
    }

    @Test
    fun pendingCapsDropOldestRecordsAndMessagesWhilePreservingAlerts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.cacheDir, "store-caps-test").apply { deleteRecursively(); mkdirs() }
        var nowMs = 10_000L
        val cappedStore = WatchRecordStore(
            db.records(),
            root,
            db.messages(),
            now = { nowMs },
            db = db,
            maxPendingRecords = 3,
            maxPendingMessages = 3,
        )

        for (i in 1..5) {
            val (meta, wave) = ecg("cap-$i", i.toLong())
            cappedStore.add(meta, wave)
        }
        assertEquals(listOf("cap-3", "cap-4", "cap-5"), cappedStore.pending().map { it.meta.id })
        assertFalse(File(root, "outbox/cap-1.bin").exists())
        assertFalse(File(root, "outbox/cap-2.bin").exists())
        assertTrue(File(root, "outbox/cap-3.bin").exists())

        cappedStore.enqueueMessage("alert-1", com.heartline.shared.sync.Protocol.ALERT, byteArrayOf(1))
        for (i in 1..5) {
            nowMs += 10L
            cappedStore.enqueueMessage("batch-$i", com.heartline.shared.sync.Protocol.HR_BATCH, byteArrayOf(i.toByte()))
        }
        val queuedIds = cappedStore.pendingMessages().map { it.id }.toSet()
        assertEquals(setOf("alert-1", "batch-3", "batch-4", "batch-5"), queuedIds)
    }

    @Test
    fun markDeliveredAndSweepOrphansCleanFilesSafely() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.cacheDir, "store-orphan-test").apply { deleteRecursively(); mkdirs() }
        val nowMs = 1_000_000_000L
        val txStore = WatchRecordStore(db.records(), root, db.messages(), now = { nowMs }, db = db)
        val (meta, wave) = ecg("tx-1", 10L)
        txStore.add(meta, wave)
        txStore.enqueueMessage("tx-1", com.heartline.shared.sync.Protocol.HR_BATCH, byteArrayOf(7))
        val sessDir = File(root, WatchRecordStore.SESSIONS).apply { mkdirs() }
        val sessFile = File(sessDir, "tx-1.hlbp").apply { writeBytes(byteArrayOf(9)) }

        txStore.markDelivered("tx-1")
        assertTrue(db.records().get("tx-1")!!.delivered)
        assertNull(db.records().get("tx-1")!!.wavePath)
        assertTrue(txStore.pendingMessages().isEmpty())
        assertFalse(sessFile.exists())
        assertFalse(File(root, "outbox/tx-1.bin").exists())

        // Re-add a referenced wave plus stale & fresh orphan files.
        val (keptMeta, keptWave) = ecg("kept-1", 20L)
        txStore.add(keptMeta, keptWave)
        val outboxDir = File(root, "outbox").apply { mkdirs() }
        val staleTmp = File(outboxDir, "aborted.tmp").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(nowMs - WatchRecordStore.ORPHAN_TMP_AGE_MS - 60_000L)
        }
        val staleSessionTmp = File(sessDir, "aborted.tmp").apply {
            writeBytes(byteArrayOf(2))
            setLastModified(nowMs - WatchRecordStore.ORPHAN_TMP_AGE_MS - 60_000L)
        }
        val unreferencedOldBin = File(outboxDir, "orphan.bin").apply {
            writeBytes(byteArrayOf(3))
            setLastModified(nowMs - WatchRecordStore.ORPHAN_BIN_AGE_MS - 60_000L)
        }
        val unreferencedFreshBin = File(outboxDir, "in-flight.bin").apply {
            writeBytes(byteArrayOf(4))
            setLastModified(nowMs - 1_000L)
        }
        File(outboxDir, "kept-1.bin").setLastModified(nowMs - WatchRecordStore.ORPHAN_BIN_AGE_MS - 60_000L)

        txStore.sweepOrphans()
        assertFalse(staleTmp.exists())
        assertFalse(staleSessionTmp.exists())
        assertFalse(unreferencedOldBin.exists())
        assertTrue(unreferencedFreshBin.exists())
        assertTrue(File(outboxDir, "kept-1.bin").exists())
    }
}
