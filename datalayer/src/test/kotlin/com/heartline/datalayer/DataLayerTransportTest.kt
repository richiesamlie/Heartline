// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.datalayer

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.Node
import com.heartline.shared.sync.PeerBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DataLayerTransportTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun fakeNode(id: String = "phone-1") = object : Node {
        override fun getId() = id
        override fun getDisplayName() = "Phone"
        override fun isNearby() = true
    }

    @Test
    fun cancellingLookupRethrowsAndDoesNotTriggerPeerBackoff() = runBlocking {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val transport = DataLayerTransport(context, "heartline_phone", backoff).apply {
            findOverride = {
                started.complete(Unit)
                gate.await()
                emptySet()
            }
        }

        var caughtCancellation = false
        val job = launch {
            try {
                transport.send("/hl/v1/record/meta", byteArrayOf(1))
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        started.await()
        job.cancel()
        job.join()

        assertTrue(caughtCancellation)
        assertTrue("cancellation must not poison PeerBackoff", backoff.shouldTry())
        assertEquals(0L, backoff.waitLeftMs())
    }

    @Test
    fun cancellingSendMessageRethrows() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            findOverride = { setOf(fakeNode()) }
            sendOverride = { _, _, _ ->
                started.complete(Unit)
                gate.await()
            }
        }

        var caughtCancellation = false
        val job = launch {
            try {
                transport.send("/hl/v1/measure/result", byteArrayOf(1))
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        started.await()
        job.cancel()
        job.join()

        assertTrue(caughtCancellation)
    }

    @Test
    fun sendImmediateBypassesActiveBackoffAndResetsItWhenPeerIsReachable() = runBlocking {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        backoff.onLookup(found = false)
        assertFalse(backoff.shouldTry())

        val sentPaths = mutableListOf<String>()
        var lookups = 0
        val transport = DataLayerTransport(context, "heartline_phone", backoff).apply {
            findOverride = {
                lookups++
                setOf(fakeNode())
            }
            sendOverride = { _, path, _ -> sentPaths += path }
        }

        // Routine send is blocked by backoff.
        assertFalse(transport.send("/hl/v1/hr/batch", byteArrayOf(1)))
        assertEquals(0, lookups)

        // Immediate interactive send bypasses backoff and resets it once the peer is found.
        assertTrue(transport.sendImmediate("/hl/v1/measure/result", byteArrayOf(2)))
        assertEquals(1, lookups)
        assertTrue(backoff.shouldTry())
        assertTrue(transport.send("/hl/v1/record/meta", byteArrayOf(3)))
        assertEquals(listOf("/hl/v1/measure/result", "/hl/v1/record/meta"), sentPaths)
    }

    @Test
    fun deliverNeverSuspendsWhenInboxBufferOverflows() = runBlocking {
        val transport = DataLayerTransport(context, "heartline_phone")
        val collected = mutableListOf<String>()
        val firstCollected = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val slowCollector = launch {
            transport.incoming.collect { env ->
                collected += env.path
                firstCollected.complete(Unit)
                gate.await()
            }
        }
        kotlinx.coroutines.yield()
        transport.deliver(com.heartline.shared.sync.Envelope("/hl/v1/test/first", byteArrayOf(0)))
        firstCollected.await()

        // Emit more than extraBufferCapacity (64) while collector is suspended on first item.
        repeat(100) { i ->
            transport.deliver(com.heartline.shared.sync.Envelope("/hl/v1/test/$i", byteArrayOf(1)))
        }
        assertEquals(listOf("/hl/v1/test/first"), collected)
        gate.complete(Unit)
        slowCollector.cancel()
    }

    @Test
    fun onPeerReachableResetsActiveBackoffImmediately() {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        backoff.onLookup(found = false)
        assertFalse(backoff.shouldTry())
        assertTrue(backoff.waitLeftMs() > 0L)

        val transport = DataLayerTransport(context, "heartline_phone", backoff)
        transport.onPeerReachable()

        assertTrue(backoff.shouldTry())
        assertEquals(0L, backoff.waitLeftMs())
    }

    @Test
    fun probePeerReturnsReachableNodeWithSingleLookup() = runBlocking {
        var lookups = 0
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            findOverride = {
                lookups++
                setOf(fakeNode("phone-1"))
            }
        }

        val (probe, nodeId) = transport.probePeer()
        assertEquals(com.heartline.shared.sync.PeerProbe.REACHABLE, probe)
        assertEquals("phone-1", nodeId)
        assertEquals(1, lookups)
    }

    @Test
    fun staleNodeSendFailureEngagesPeerBackoff() = runBlocking {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        val transport = DataLayerTransport(context, "heartline_phone", backoff).apply {
            findOverride = { setOf(fakeNode("stale-1")) }
            sendOverride = { _, _, _ -> throw java.io.IOException("node unreachable") }
        }

        assertFalse(transport.send("/hl/v1/hr/batch", byteArrayOf(1)))
        assertFalse(backoff.shouldTry())
        assertEquals(30_000L, backoff.waitLeftMs())
    }

    @Test
    fun boundedInputStreamEnforcesMaxBytesWithoutDoubleCounting() {
        val raw = byteArrayOf(1, 2, 3, 4, 5).inputStream()
        val bounded = DataLayerTransport.BoundedInputStream(raw, maxBytes = 4L)
        assertEquals(1, bounded.read())
        val buf = ByteArray(3)
        assertEquals(3, bounded.read(buf, 0, 3))
        val overflow = runCatching { bounded.read() }.exceptionOrNull()
        assertTrue(overflow is java.io.IOException)
    }

    @Test
    fun idleTimeoutOutputStreamClosesStalledUnderlyingStream() {
        val monoMs = java.util.concurrent.atomic.AtomicLong(0L)
        val enteredWrite = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val raw = object : java.io.OutputStream() {
            override fun write(b: Int) {
                enteredWrite.countDown()
                closed.await()
                throw java.io.IOException("closed")
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                enteredWrite.countDown()
                closed.await()
                throw java.io.IOException("closed")
            }

            override fun close() = closed.countDown()
        }
        val out = DataLayerTransport.IdleTimeoutOutputStream(raw, idleMs = 500L, clockMs = { monoMs.get() })
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val writer = Thread {
            failure.set(runCatching { out.write(byteArrayOf(1, 2, 3)) }.exceptionOrNull())
        }
        writer.start()
        assertTrue(enteredWrite.await(5, java.util.concurrent.TimeUnit.SECONDS))
        monoMs.set(600L)
        out.checkIdle()
        writer.join(5_000)
        assertFalse(writer.isAlive)
        assertTrue(out.timedOut)
        assertTrue(failure.get() is java.io.IOException)
        out.close()
    }

    @Test
    fun playServicesFailureReportsUnavailableOrUpdateOrLimitedWithoutCallingAppMissing() = runBlocking {
        var gmsCode = com.google.android.gms.common.ConnectionResult.SERVICE_INVALID
        var mono = 10_000L
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            playServicesStatusOverride = { gmsCode }
            elapsedClockMs = { mono }
            findOverride = { emptySet() }
            connectedNodesOverride = { emptyList() }
        }
        assertEquals(com.heartline.shared.sync.PeerProbe.SERVICES_UNAVAILABLE, transport.probePeer().first)

        // Recent inbound traffic downgrades an outage to LIMITED rather than SERVICES_UNAVAILABLE.
        transport.deliver(com.heartline.shared.sync.Envelope("/hl/v1/test", byteArrayOf(1)))
        assertEquals(com.heartline.shared.sync.PeerProbe.LIMITED, transport.probePeer().first)

        // Advancing monotonic clock past 5 min clears the recent-input flag.
        mono += 300_001L
        assertEquals(com.heartline.shared.sync.PeerProbe.SERVICES_UNAVAILABLE, transport.probePeer().first)

        gmsCode = com.google.android.gms.common.ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED
        assertEquals(com.heartline.shared.sync.PeerProbe.UPDATE_REQUIRED, transport.probePeer().first)
    }

    @Test
    fun failedRecordAckQueuesForRetryAndClearAcksRemovesIt() = runBlocking {
        var reachable = false
        val sentPaths = mutableListOf<String>()
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            clearAcks()
            findOverride = { if (reachable) setOf(fakeNode()) else emptySet() }
            connectedNodesOverride = { emptyList() }
            sendOverride = { _, path, _ -> sentPaths += path }
        }
        val payload = """{"id":"rec-1","ok":true}""".encodeToByteArray()
        assertFalse(transport.send(com.heartline.shared.sync.Protocol.RECORD_ACK, payload))
        assertTrue(transport.needsRetry)
        assertEquals(1, transport.diagnosticsSnapshot().pendingAcks)

        reachable = true
        transport.retryAcks()
        assertEquals(listOf(com.heartline.shared.sync.Protocol.RECORD_ACK), sentPaths)
        assertEquals(0, transport.diagnosticsSnapshot().pendingAcks)
        assertFalse(transport.needsRetry)

        reachable = false
        assertFalse(transport.send(com.heartline.shared.sync.Protocol.RECORD_ACK, payload))
        assertEquals(1, transport.diagnosticsSnapshot().pendingAcks)
        transport.clearAcks()
        assertEquals(0, transport.diagnosticsSnapshot().pendingAcks)
    }

    @Test
    fun testLinkCompletesWhenPongEchoesMatchingToken() = runBlocking {
        lateinit var transport: DataLayerTransport
        transport = DataLayerTransport(context, "heartline_phone").apply {
            findOverride = { setOf(fakeNode()) }
            sendOverride = { _, path, data ->
                if (path == com.heartline.shared.sync.Protocol.LINK_PING) {
                    launch { transport.deliver(com.heartline.shared.sync.Envelope(com.heartline.shared.sync.Protocol.LINK_PONG, data)) }
                }
            }
        }
        assertTrue(transport.testLink())
        assertTrue(transport.diagnosticsSnapshot().lastRoundTripMs > 0L)
    }

    @Test
    fun noteInboundUpdatesDiagnosticsAndLimitedRecencyWindow() = runBlocking {
        var mono = 10_000L
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            elapsedClockMs = { mono }
            findOverride = { throw java.io.IOException("SERVICE_INVALID") }
            connectedNodesOverride = { emptyList() }
            playServicesStatusOverride = { com.google.android.gms.common.ConnectionResult.SUCCESS }
        }
        transport.noteInbound()
        val snap = transport.diagnosticsSnapshot()
        assertEquals(1L, snap.received)
        assertTrue(snap.lastInputMs > 0L)
        assertEquals(com.heartline.shared.sync.PeerProbe.LIMITED, transport.probePeer().first)

        mono += 300_001L
        assertEquals(com.heartline.shared.sync.PeerProbe.SERVICES_UNAVAILABLE, transport.probePeer().first)
    }

    @Test
    fun urgentLookupDoesNotBlockBehindStalledRoutineLookup() = runBlocking {
        val routineEntered = CompletableDeferred<Unit>()
        val releaseRoutine = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val transport = DataLayerTransport(context, "heartline_phone").apply {
            findOverride = {
                val n = calls.incrementAndGet()
                if (n == 1) {
                    routineEntered.complete(Unit)
                    releaseRoutine.await()
                }
                setOf(fakeNode("node-$n"))
            }
            sendOverride = { _, _, _ -> }
        }

        val routineJob = launch {
            transport.send("/hl/v1/hr/batch", byteArrayOf(1))
        }
        routineEntered.await()

        val urgentOk = kotlinx.coroutines.withTimeout(1_000L) {
            transport.sendHelp("sos|req-1|123".encodeToByteArray()) {}
        }
        assertTrue(urgentOk)

        releaseRoutine.complete(Unit)
        routineJob.join()
    }

    @Test
    fun idleTimeoutOutputStreamCloseSkipsFlushAfterWriteError() {
        var flushed = false
        var closed = false
        val raw = object : java.io.OutputStream() {
            override fun write(b: Int) {
                throw java.io.IOException("broken pipe")
            }

            override fun flush() {
                flushed = true
            }

            override fun close() {
                closed = true
            }
        }
        val out = DataLayerTransport.IdleTimeoutOutputStream(raw, idleMs = 5_000L)
        assertTrue(runCatching { out.write(1) }.exceptionOrNull() is java.io.IOException)
        out.close()
        assertFalse("flush must be skipped after write error", flushed)
        assertTrue(closed)
    }

    @Test
    fun stalledRoutineLookupDoesNotOverwriteNewerUrgentLookup() = runBlocking {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        val routineEntered = CompletableDeferred<Unit>()
        val releaseRoutine = CompletableDeferred<Unit>()
        var throwInRoutine = false
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val urgentNode = object : Node {
            override fun getId() = "urgent-1"
            override fun getDisplayName() = "UrgentPhone"
            override fun isNearby() = true
        }
        val transport = DataLayerTransport(context, "heartline_phone", backoff).apply {
            findOverride = {
                val n = calls.incrementAndGet()
                if (n == 1 || n == 3) {
                    routineEntered.complete(Unit)
                    releaseRoutine.await()
                    if (throwInRoutine) throw java.io.IOException("SERVICE_INVALID")
                    emptySet()
                } else {
                    setOf(urgentNode)
                }
            }
            sendOverride = { _, _, _ -> }
        }

        // Case 1: stalled routine returns emptySet() after newer urgent lookup succeeded.
        val routineEmpty = launch { transport.send("/hl/v1/hr/batch", byteArrayOf(1)) }
        routineEntered.await()
        assertEquals(setOf(urgentNode), transport.peers())
        assertEquals("UrgentPhone", transport.peerName)
        releaseRoutine.complete(Unit)
        routineEmpty.join()
        assertEquals("UrgentPhone", transport.peerName)
        assertTrue(backoff.shouldTry())

        // Case 2: stalled routine throws after newer urgent lookup succeeded.
        throwInRoutine = true
        val routineFailEntered = CompletableDeferred<Unit>()
        val releaseRoutineFail = CompletableDeferred<Unit>()
        transport.findOverride = {
            val n = calls.incrementAndGet()
            if (n == 3) {
                routineFailEntered.complete(Unit)
                releaseRoutineFail.await()
                throw java.io.IOException("SERVICE_INVALID")
            } else {
                setOf(urgentNode)
            }
        }
        val routineFail = launch { transport.send("/hl/v1/hr/batch", byteArrayOf(2)) }
        routineFailEntered.await()
        assertEquals(setOf(urgentNode), transport.peers())
        releaseRoutineFail.complete(Unit)
        routineFail.join()
        assertEquals("UrgentPhone", transport.peerName)
        assertEquals(null, transport.diagnosticsSnapshot().wearableApiReason)
        assertTrue(backoff.shouldTry())
    }
}
