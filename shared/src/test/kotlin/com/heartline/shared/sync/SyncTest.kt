// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sync

import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sample.SyntheticEcg
import com.heartline.shared.sensor.MetricRequirements
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.sensor.TrackerKind
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.Hello
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.Outbox
import com.heartline.shared.sync.OutboxItem
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.RecordSink
import com.heartline.shared.sync.WatchSyncEngine
import com.heartline.shared.sync.WaveCodec
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class SyncTest {
    private class MemoryOutbox(items: List<OutboxItem>) : Outbox {
        val items = items.toMutableList()

        override suspend fun pending() = items.toList()

        override suspend fun markDelivered(id: String) {
            items.removeAll { it.meta.id == id }
        }
    }

    private class MemorySink : RecordSink {
        val saved = mutableMapOf<String, Pair<RecordMeta, FloatArray?>>()
        var saveCount = 0

        override suspend fun contains(id: String) = id in saved

        override suspend fun save(meta: RecordMeta, wave: FloatArray?) {
            saveCount++
            saved[meta.id] = meta to wave
        }

        override suspend fun delete(id: String) {
            saved.remove(id)
        }
    }

    private fun ecgItem(id: String): OutboxItem {
        val wave = SyntheticEcg.generate(30.0)
        return OutboxItem(
            RecordMeta(
                id,
                RecordKind.ECG,
                startedAtMs = 1_000,
                durationMs = 30_000,
                sampleRateHz = 500,
                sampleCount = wave.size,
                summary = RecordSummary.Ecg(72, EcgResult.SINUS_RHYTHM, 0f)
            ),
            wave
        )
    }

    private fun bpItem(id: String) = OutboxItem(
        RecordMeta(id, RecordKind.BLOOD_PRESSURE, 5_000, 20_000, 0, 0, RecordSummary.BloodPressure(118, 76, 64)),
        null
    )

    @Test
    fun waveCodecRoundTrips() {
        val samples = floatArrayOf(0f, 1.5f, -0.25f, 3.75f)
        val decoded = WaveCodec.decode(WaveCodec.encode(2, 500, samples))
        assertEquals(2, decoded.kindOrdinal)
        assertEquals(500, decoded.sampleRateHz)
        assertArrayEquals(samples, decoded.samples, 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun waveCodecRejectsTruncatedPayload() {
        WaveCodec.decode(WaveCodec.encode(0, 500, FloatArray(10)).copyOf(30))
    }

    @Test(expected = IllegalArgumentException::class)
    fun waveCodecRejectsIntOverflowCount() {
        val headerAndOneFloat = java.nio.ByteBuffer.allocate(20).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x31574C48).putInt(0).putInt(500).putInt(0x40000001).putFloat(1f).array()
        WaveCodec.decode(headerAndOneFloat)
    }

    @Test
    fun duplicateWaveIsAckedWithoutResaving() = runTest {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val sink = MemorySink()
        val item = ecgItem("dup")
        sink.save(item.meta, item.wave)
        val phone = PhoneSyncEngine(phoneSide, sink)
        val ack = async(start = CoroutineStart.UNDISPATCHED) { watchSide.incoming.first() }
        phone.handle(Envelope(Protocol.wavePath("dup"), WaveCodec.encode(0, 500, item.wave!!)))
        assertEquals(Protocol.RECORD_ACK, ack.await().path)
        assertEquals(1, sink.saveCount)
    }

    @Test
    fun helloDoesNotWaitBehindSlowSessionUpload() = runTest {
        val (_, phoneSide) = InMemoryTransport.pair()
        val sessionStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseSession = kotlinx.coroutines.CompletableDeferred<Unit>()
        val helloHandled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val phone = PhoneSyncEngine(
            phoneSide,
            MemorySink(),
            onSessionLog = { _, _ ->
                sessionStarted.complete(Unit)
                releaseSession.await()
            },
            onHello = { helloHandled.complete(Unit) }
        )
        val upload = async(start = CoroutineStart.UNDISPATCHED) {
            phone.handle(Envelope(Protocol.sessionPath("s-slow"), ByteArray(0)))
        }
        sessionStarted.await()
        phone.handle(Envelope(Protocol.HELLO, Protocol.json.encodeToString(Hello(appVersion = "1")).encodeToByteArray()))
        assertTrue(helloHandled.isCompleted)
        releaseSession.complete(Unit)
        upload.await()
    }

    @Test
    fun recordMetaSerializesPolymorphicSummary() {
        val meta = ecgItem("a").meta
        val json = Protocol.json.encodeToString(meta)
        assertTrue(json.contains("\"type\""))
        assertEquals(meta, Protocol.json.decodeFromString<RecordMeta>(json))
    }

    @Test
    fun helloChecksProtocolVersion() {
        assertTrue(Hello(appVersion = "1").isCompatible())
        assertFalse(Hello(protocol = 99, appVersion = "1").isCompatible())
    }

    @Test
    fun endToEndDeliversAndClearsOutbox() = runBlocking {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val outbox = MemoryOutbox(listOf(ecgItem("e1"), bpItem("b1")))
        val sink = MemorySink()
        val watch = WatchSyncEngine(watchSide, outbox)
        val phone = PhoneSyncEngine(phoneSide, sink)
        val jobs = listOf(
            phoneSide.incoming.onEach { phone.handle(it) }.launchIn(this),
            watchSide.incoming.onEach { watch.handle(it) }.launchIn(this)
        )
        yield()

        assertEquals(2, watch.flush())
        repeat(20) { yield() }

        assertEquals(setOf("e1", "b1"), sink.saved.keys)
        assertEquals(15_000, sink.saved.getValue("e1").second!!.size)
        assertTrue(outbox.items.isEmpty())
        jobs.forEach { it.cancel() }
    }

    @Test
    fun offlineRecordsStayQueuedAndResendIsIdempotent() = runBlocking {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val outbox = MemoryOutbox(listOf(ecgItem("e1")))
        val sink = MemorySink()
        val watch = WatchSyncEngine(watchSide, outbox)
        val phone = PhoneSyncEngine(phoneSide, sink)
        val jobs = listOf(
            phoneSide.incoming.onEach { phone.handle(it) }.launchIn(this),
            watchSide.incoming.onEach { watch.handle(it) }.launchIn(this)
        )
        yield()

        phoneSide.connected = false
        assertEquals(0, watch.flush())
        assertEquals(1, outbox.items.size)

        phoneSide.connected = true
        watch.flush()
        repeat(20) { yield() }
        // Simulate a lost ack: the watch sends the same record again.
        outbox.items.add(ecgItem("e1"))
        watch.flush()
        repeat(20) { yield() }

        assertEquals(1, sink.saveCount)
        assertTrue(outbox.items.isEmpty())
        jobs.forEach { it.cancel() }
    }

    @Test
    fun waveBeforeMetaIsJoined() = runTest {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val sink = MemorySink()
        val phone = PhoneSyncEngine(phoneSide, sink)
        val ack = async(start = CoroutineStart.UNDISPATCHED) { watchSide.incoming.first() }
        val item = ecgItem("x")
        phone.handle(Envelope(Protocol.wavePath("x"), WaveCodec.encode(0, 500, item.wave!!)))
        assertTrue(sink.saved.isEmpty())
        phone.handle(Envelope(Protocol.RECORD_META, Protocol.json.encodeToString(item.meta).encodeToByteArray()))
        assertTrue("x" in sink.saved)
        assertEquals(Protocol.RECORD_ACK, ack.await().path)
    }

    @Test
    fun aMessageThatCannotBeReadIsReported() = runTest {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val failed = mutableListOf<String>()
        val phone = PhoneSyncEngine(phoneSide, MemorySink(), onError = { path, _ -> failed += path })
        val watch = WatchSyncEngine(watchSide, MemoryOutbox(emptyList()), onError = { path, _ -> failed += path })
        // Not acknowledged, so it comes again: without a report it would be retried forever unseen.
        phone.handle(Envelope(Protocol.HR_BATCH, "{not json".encodeToByteArray()))
        watch.handle(Envelope(Protocol.SETTINGS, "{not json".encodeToByteArray()))
        assertEquals(listOf(Protocol.HR_BATCH, Protocol.SETTINGS), failed)
    }

    @Test
    fun capabilitiesGateMetrics() {
        val watch4 =
            setOf(TrackerKind.ECG_ON_DEMAND, TrackerKind.HEART_RATE_CONTINUOUS, TrackerKind.PPG_ON_DEMAND, TrackerKind.SPO2_ON_DEMAND)
        val metrics = MetricRequirements.supportedMetrics(watch4)
        assertTrue(Metric.ECG in metrics)
        assertFalse(Metric.SKIN_TEMPERATURE in metrics)
        assertFalse(Metric.BODY_COMPOSITION in metrics)
    }

    @Test
    fun permissionsFollowTargetSdk() {
        assertEquals(setOf(PermissionPolicy.BODY_SENSORS), PermissionPolicy.permissionsFor(TrackerKind.ECG_ON_DEMAND, 35))
        assertEquals(setOf(PermissionPolicy.READ_ADDITIONAL_HEALTH_DATA), PermissionPolicy.permissionsFor(TrackerKind.ECG_ON_DEMAND, 36))
        assertEquals(setOf(PermissionPolicy.READ_HEART_RATE), PermissionPolicy.permissionsFor(Metric.HEART_RATE, 36))
    }

    @Test
    fun wearableListenerServicesAreBindableByPlayServices() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val android = "http://schemas.android.com/apk/res/android"
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val expected = listOf(
            Triple("phone/src/main/AndroidManifest.xml", ".sync.PhoneSyncService", "/heartline_watch"),
            Triple("wear/src/main/AndroidManifest.xml", ".sync.WatchSyncService", "/heartline_phone")
        )
        expected.forEach { (manifestPath, serviceName, capPrefix) ->
            val doc = factory.newDocumentBuilder().parse(File(root, manifestPath))
            val services = doc.getElementsByTagName("service")
            val service = (0 until services.length)
                .map { services.item(it) as Element }
                .firstOrNull { it.getAttributeNS(android, "name") == serviceName }
            requireNotNull(service) { "Missing service $serviceName in $manifestPath" }
            assertEquals("$serviceName must be exported", "true", service.getAttributeNS(android, "exported"))
            assertEquals("$serviceName must not set android:permission", "", service.getAttributeNS(android, "permission"))
            val actions = service.getElementsByTagName("action").let { list ->
                (0 until list.length).map { (list.item(it) as Element).getAttributeNS(android, "name") }.toSet()
            }
            assertTrue("com.google.android.gms.wearable.MESSAGE_RECEIVED" in actions)
            assertTrue("com.google.android.gms.wearable.CHANNEL_EVENT" in actions)
            assertTrue("com.google.android.gms.wearable.CAPABILITY_CHANGED" in actions)
            val data = service.getElementsByTagName("data").let { list ->
                (0 until list.length).map { list.item(it) as Element }
            }
            assertTrue(
                "$serviceName must filter wear://*/hl/v1",
                data.any {
                    it.getAttributeNS(android, "scheme") == "wear" &&
                        it.getAttributeNS(android, "host") == "*" &&
                        it.getAttributeNS(android, "pathPrefix") == "/hl/v1"
                }
            )
            assertTrue(
                "$serviceName must filter wear://*$capPrefix for CAPABILITY_CHANGED",
                data.any {
                    it.getAttributeNS(android, "scheme") == "wear" &&
                        it.getAttributeNS(android, "host") == "*" &&
                        it.getAttributeNS(android, "pathPrefix") == capPrefix
                }
            )
        }
    }

    @Test
    fun calibrationAndLargeOutboxMessagesUseChannelTransport() = runBlocking {
        val largePaths = mutableListOf<String>()
        val smallPaths = mutableListOf<String>()
        val (phoneSide, watchSide) = InMemoryTransport.pair()
        val recordingPhone = object : SyncTransport by phoneSide {
            override suspend fun send(path: String, data: ByteArray): Boolean {
                smallPaths += path
                return phoneSide.send(path, data)
            }

            override suspend fun sendLarge(path: String, data: ByteArray): Boolean {
                largePaths += path
                return phoneSide.sendLarge(path, data)
            }
        }
        val recordingWatch = object : SyncTransport by watchSide {
            override suspend fun send(path: String, data: ByteArray): Boolean {
                smallPaths += path
                return watchSide.send(path, data)
            }

            override suspend fun sendLarge(path: String, data: ByteArray): Boolean {
                largePaths += path
                return watchSide.sendLarge(path, data)
            }
        }
        val sender = PhoneSyncSender(recordingPhone, MemorySink())
        assertTrue(sender.sendCalibration(null))

        val hugePayload = ByteArray(WatchSyncEngine.LARGE_MESSAGE_BYTES + 1) { 'x'.code.toByte() }
        val box = object : Outbox {
            override suspend fun pending() = emptyList<OutboxItem>()
            override suspend fun pendingMessages() = listOf(PendingMessage("big-1", Protocol.BP_CALIBRATION_CAPTURE, hugePayload))
            override suspend fun markDelivered(id: String) {}
        }
        val watch = WatchSyncEngine(recordingWatch, box)
        assertEquals(1, watch.flush())
        assertEquals(listOf(Protocol.BP_CALIBRATION, Protocol.BP_CALIBRATION_CAPTURE), largePaths)
        assertTrue(smallPaths.isEmpty())
    }

    @Test
    fun syncMessageQueueRunsSubmittedTasksInFifoOrder() = runTest {
        val observed = mutableListOf<Int>()
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseFirst = kotlinx.coroutines.CompletableDeferred<Unit>()
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        val queue = SyncMessageQueue(backgroundScope)

        queue.submit {
            observed += 1
            firstStarted.complete(Unit)
            releaseFirst.await()
        }
        queue.submit { observed += 2 }
        queue.submit {
            observed += 3
            done.complete(Unit)
        }
        firstStarted.await()
        // Subsequent tasks wait behind task 1 rather than reordering concurrently.
        assertEquals(listOf(1), observed)
        releaseFirst.complete(Unit)
        done.await()
        assertEquals(listOf(1, 2, 3), observed)
    }

    @Test
    fun structuralEqualityForByteAndFloatPayloads() {
        val envA = Envelope(Protocol.RECORD_META, byteArrayOf(1, 2, 3))
        val envB = Envelope(Protocol.RECORD_META, byteArrayOf(1, 2, 3))
        val envC = Envelope(Protocol.RECORD_META, byteArrayOf(1, 2, 4))
        assertEquals(envA, envB)
        assertEquals(envA.hashCode(), envB.hashCode())
        assertFalse(envA == envC)

        val waveA = WaveCodec.Wave(0, 500, floatArrayOf(0.1f, -0.2f))
        val waveB = WaveCodec.Wave(0, 500, floatArrayOf(0.1f, -0.2f))
        val waveC = WaveCodec.Wave(0, 500, floatArrayOf(0.1f, 0.2f))
        assertEquals(waveA, waveB)
        assertEquals(waveA.hashCode(), waveB.hashCode())
        assertFalse(waveA == waveC)

        val meta = bpItem("bp-1").meta
        val itemA = OutboxItem(meta, floatArrayOf(1f, 2f))
        val itemB = OutboxItem(meta, floatArrayOf(1f, 2f))
        val itemC = OutboxItem(meta, floatArrayOf(1f, 3f))
        assertEquals(itemA, itemB)
        assertEquals(itemA.hashCode(), itemB.hashCode())
        assertFalse(itemA == itemC)
        assertFalse(itemA == bpItem("bp-1"))

        val msgA = PendingMessage("m1", Protocol.HR_BATCH, byteArrayOf(7, 8))
        val msgB = PendingMessage("m1", Protocol.HR_BATCH, byteArrayOf(7, 8))
        val msgC = PendingMessage("m1", Protocol.HR_BATCH, byteArrayOf(7, 9))
        assertEquals(msgA, msgB)
        assertEquals(msgA.hashCode(), msgB.hashCode())
        assertFalse(msgA == msgC)
    }

    @Test
    fun sendSleepSummaryDeliversStagedSummaryToWatch() = runBlocking {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val received = kotlinx.coroutines.CompletableDeferred<StagedSleepSummary>()
        val watch = WatchSyncEngine(
            watchSide,
            MemoryOutbox(emptyList()),
            onSleepSummary = { received.complete(it) }
        )
        val pump = watchSide.incoming.onEach { watch.handle(it) }.launchIn(this)
        yield()
        val sender = PhoneSyncSender(phoneSide, MemorySink())
        val expected = StagedSleepSummary(
            day = 20_795L,
            startMs = 1_796_655_600_000L,
            endMs = 1_796_680_800_000L,
            asleepMinutes = 352,
            awakeMinutes = 68,
            wakeupCount = 2,
            deepMinutes = 90,
            lightMinutes = 190,
            remMinutes = 72,
            segments = listOf(
                SleepSegment(1_796_655_600_000L, 1_796_680_800_000L, SleepSegmentKind.ASLEEP)
            )
        )
        assertTrue(sender.sendSleepSummary(expected))
        assertEquals(expected, received.await())
        pump.cancel()
    }
}
