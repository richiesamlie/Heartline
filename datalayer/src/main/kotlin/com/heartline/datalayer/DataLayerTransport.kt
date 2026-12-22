// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.datalayer

import com.heartline.logging.HLog
import android.content.Context
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.heartline.shared.diag.IdleTimeoutInputStream
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.PeerBackoff
import com.heartline.shared.sync.PeerDirectory
import com.heartline.shared.sync.PeerProbe
import com.heartline.shared.sync.SyncTransport
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * [SyncTransport] over the Wearable Data Layer. Small payloads use MessageClient; waveforms use
 * ChannelClient streams. Inbound data is pushed in by the app's WearableListenerService through
 * [deliver], so it arrives even when no UI is running.
 *
 * Everything is logged under [TAG] (successes too) so a device log shows exactly where a link breaks.
 *
 * @param peerCapability capability advertised by the other app (see Protocol.CAPABILITY_*).
 * @param backoff when set, routine sends stop looking the other app up for a while after it
 *   wasn't reachable (the watch: it sends on every background heart-rate delivery).
 */
class DataLayerTransport(context: Context, private val peerCapability: String, private val backoff: PeerBackoff? = null) :
    SyncTransport,
    PeerDirectory {
    private val appContext = context.applicationContext
    private val messages = Wearable.getMessageClient(appContext)
    private val channels = Wearable.getChannelClient(appContext)
    private val capabilities = Wearable.getCapabilityClient(appContext)
    private val nodes = Wearable.getNodeClient(appContext)
    private val inbox = MutableSharedFlow<Envelope>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val routineLookupLock = Mutex()

    internal var findOverride: (suspend () -> Set<Node>)? = null
    internal var sendOverride: (suspend (nodeId: String, path: String, data: ByteArray) -> Unit)? = null
    internal var openChannelWriteOverride: (suspend (nodeId: String, path: String, write: suspend (OutputStream) -> Unit) -> Unit)? = null

    override val incoming: Flow<Envelope> = inbox.asSharedFlow()

    suspend fun deliver(envelope: Envelope) {
        backoff?.reset()
        HLog.i(TAG, "received ${envelope.path} (${envelope.data.size} B)")
        if (inbox.subscriptionCount.value > 0) inbox.tryEmit(envelope)
    }

    /** Clears routine peer backoff when Play Services reports the peer capability reachable again. */
    fun onPeerReachable() {
        backoff?.reset()
    }

    /** Nodes running the other Heartline app (looked up now, whatever the [backoff]). */
    suspend fun peers(): Set<Node> = lookup(routine = false, recordFound = true).orEmpty()

    /** null: a [routine] lookup while the [backoff] waits (nothing asked, nothing logged). */
    private suspend fun lookup(routine: Boolean, recordFound: Boolean): Set<Node>? {
        suspend fun probeAndUpdate(): Set<Node> {
            val found = find()
            if (found.isEmpty()) {
                backoff?.onLookup(false)
            } else if (recordFound) {
                backoff?.onLookup(true)
            }
            return found
        }
        return if (routine) {
            routineLookupLock.withLock {
                if (backoff?.shouldTry() == false) return@withLock null
                probeAndUpdate()
            }
        } else {
            probeAndUpdate()
        }
    }

    private suspend fun find(): Set<Node> = safeDataLayer(
        emptySet(),
        onError = { HLog.w(TAG, "capability lookup '$peerCapability' failed", it) },
    ) {
        findOverride?.invoke() ?: capabilities.getCapability(peerCapability, CapabilityClient.FILTER_REACHABLE).await().nodes
    }.also { found ->
        // Looked up for every message: logged only when the answer changes (it was most of the log).
        val text = found.joinToString { it.id }.ifEmpty { "none" }
        if (text != lastPeers) HLog.i(TAG, "capability '$peerCapability' -> $text")
        lastPeers = text
    }

    @Volatile private var lastPeers: String? = null

    /** Every device connected over Bluetooth/Wi-Fi, Heartline or not. */
    suspend fun connectedNodes(): List<Node> = safeDataLayer(
        emptyList(),
        onError = { HLog.w(TAG, "connectedNodes failed", it) },
    ) {
        nodes.connectedNodes.await()
    }.also { found -> HLog.i(TAG, "connected nodes -> ${found.joinToString { "${it.id}(nearby=${it.isNearby})" }.ifEmpty { "none" }}") }

    /** Checks reachability and returns the first reachable peer node id in a single capability lookup. */
    suspend fun probePeer(): Pair<PeerProbe, String?> {
        val found = peers()
        return when {
            found.isNotEmpty() -> PeerProbe.REACHABLE to found.first().id
            connectedNodes().isNotEmpty() -> PeerProbe.APP_MISSING to null
            else -> PeerProbe.NO_DEVICE to null
        }
    }

    override suspend fun probe(): PeerProbe = probePeer().first

    /** First peer running Heartline, for remote activity launches. */
    suspend fun peerNodeId(): String? = peers().firstOrNull()?.id

    override suspend fun send(path: String, data: ByteArray): Boolean = sendMessage(path, data, routine = true, single = false)

    override suspend fun sendToOne(path: String, data: ByteArray): Boolean = sendMessage(path, data, routine = false, single = true)

    override suspend fun sendImmediate(path: String, data: ByteArray): Boolean = sendMessage(path, data, routine = false, single = false)

    private suspend fun sendMessage(path: String, data: ByteArray, routine: Boolean, single: Boolean): Boolean {
        val targets = lookup(routine = routine, recordFound = false) ?: return false
        if (targets.isEmpty()) {
            HLog.w(TAG, "send $path: no peer${nextLookup()}")
            return false
        }
        val selected = if (single) {
            listOf(targets.sortedBy { it.id }.firstOrNull { it.isNearby } ?: targets.minBy { it.id })
        } else {
            targets
        }
        val ok = selected.map { node ->
            safeDataLayer(
                false,
                onError = { HLog.w(TAG, "sendMessage $path to ${node.id} failed", it) },
            ) {
                sendOverride?.invoke(node.id, path, data) ?: messages.sendMessage(node.id, path, data).await()
                HLog.i(TAG, "sent $path (${data.size} B) to ${node.id}")
                true
            }
        }.any { it }
        backoff?.onLookup(ok)
        return ok
    }

    private suspend fun writeChunked(out: OutputStream, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            coroutineContext.ensureActive()
            val len = minOf(64 * 1024, data.size - offset)
            out.write(data, offset, len)
            offset += len
        }
        out.flush()
    }

    private suspend fun closeChannel(channel: ChannelClient.Channel) {
        withContext(NonCancellable) {
            runCatching {
                withTimeout(CHANNEL_CLOSE_TIMEOUT_MS) { channels.close(channel).await() }
            }
        }
    }

    override suspend fun sendLarge(path: String, data: ByteArray): Boolean {
        val targets = lookup(routine = true, recordFound = false) ?: return false
        if (targets.isEmpty()) {
            HLog.w(TAG, "sendLarge $path: no peer${nextLookup()}")
            return false
        }
        for (node in targets) {
            val ok = safeDataLayer(
                false,
                onError = { HLog.w(TAG, "channel $path to ${node.id} failed", it) },
            ) {
                val override = openChannelWriteOverride
                if (override != null) {
                    override(node.id, path) { writeChunked(it, data) }
                } else {
                    val channel = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.openChannel(node.id, path).await() }
                    var rawOut: OutputStream? = null
                    val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                        if (it != null) runCatching { rawOut?.close() }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val openedOut = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getOutputStream(channel).await() }
                            rawOut = openedOut
                            if (coroutineContext[Job]?.isCancelled == true) {
                                runCatching { openedOut.close() }
                                coroutineContext.ensureActive()
                            }
                            IdleTimeoutOutputStream(openedOut, CHANNEL_IDLE_MS).use { out ->
                                writeChunked(out, data)
                            }
                        }
                    } finally {
                        cancelHandle?.dispose()
                        closeChannel(channel)
                    }
                }
                HLog.i(TAG, "streamed $path (${data.size} B)")
                true
            }
            if (ok) {
                backoff?.onLookup(true)
                return true
            }
        }
        backoff?.onLookup(false)
        return false
    }

    /** Streams [input] on a channel without holding it in memory (the watch's log segments). */
    override suspend fun sendStream(path: String, input: InputStream): Boolean = input.use { from ->
        val targets = lookup(routine = true, recordFound = false) ?: return@use false
        if (targets.isEmpty()) {
            HLog.w(TAG, "sendStream $path: no peer${nextLookup()}")
            return@use false
        }
        var sent = 0L
        for (node in targets) {
            val ok = safeDataLayer(
                false,
                onError = { HLog.w(TAG, "stream $path to ${node.id} failed after $sent B", it) },
            ) {
                val channel = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.openChannel(node.id, path).await() }
                var rawOut: OutputStream? = null
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                    if (it != null) runCatching { rawOut?.close() }
                }
                try {
                    withContext(Dispatchers.IO) {
                        val openedOut = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getOutputStream(channel).await() }
                        rawOut = openedOut
                        if (coroutineContext[Job]?.isCancelled == true) {
                            runCatching { openedOut.close() }
                            coroutineContext.ensureActive()
                        }
                        IdleTimeoutOutputStream(openedOut, CHANNEL_IDLE_MS).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = from.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                sent += n
                            }
                            out.flush()
                        }
                    }
                } finally {
                    cancelHandle?.dispose()
                    closeChannel(channel)
                }
                HLog.i(TAG, "streamed $path ($sent B)")
                true
            }
            if (ok) {
                backoff?.onLookup(true)
                return@use true
            }
            if (sent > 0L) break
        }
        backoff?.onLookup(false)
        false
    }

    /**
     * Runs a Play Services Data Layer call, returning [fallback] on transport failure while
     * propagating [CancellationException] so coroutine cancellation never triggers [PeerBackoff].
     */
    private inline fun <T> safeDataLayer(fallback: T, onError: (Throwable) -> Unit, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        onError(e)
        fallback
    }

    /**
     * Hands an inbound channel's stream to [read] (called from WearableListenerService
     * .onChannelOpened for large transfers that shouldn't be held in memory), then closes it.
     */
    suspend fun readChannelStream(
        channel: ChannelClient.Channel,
        maxBytes: Long = MAX_STREAM_BYTES,
        idleMs: Long = CHANNEL_IDLE_MS,
        read: suspend (InputStream) -> Unit,
    ) {
        backoff?.reset()
        var raw: InputStream? = null
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
            if (it != null) runCatching { raw?.close() }
        }
        try {
            withContext(Dispatchers.IO) {
                val opened = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getInputStream(channel).await() }
                raw = opened
                if (coroutineContext[Job]?.isCancelled == true) {
                    runCatching { opened.close() }
                    coroutineContext.ensureActive()
                }
                HLog.i(TAG, "receiving stream ${channel.path}")
                BoundedInputStream(IdleTimeoutInputStream(opened, idleMs), maxBytes).use { read(it) }
            }
        } finally {
            cancelHandle?.dispose()
            closeChannel(channel)
        }
    }

    /** Reads a whole inbound channel (called from WearableListenerService.onChannelOpened). */
    suspend fun readChannel(channel: ChannelClient.Channel): ByteArray {
        backoff?.reset()
        var raw: InputStream? = null
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
            if (it != null) runCatching { raw?.close() }
        }
        try {
            return withContext(Dispatchers.IO) {
                val opened = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getInputStream(channel).await() }
                raw = opened
                if (coroutineContext[Job]?.isCancelled == true) {
                    runCatching { opened.close() }
                    coroutineContext.ensureActive()
                }
                IdleTimeoutInputStream(opened, CHANNEL_IDLE_MS).use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_CHANNEL_BYTES) throw IOException("Channel ${channel.path} exceeded $MAX_CHANNEL_BYTES B")
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }.also {
                    HLog.i(TAG, "received stream ${channel.path} (${it.size} B)")
                }
            }
        } finally {
            cancelHandle?.dispose()
            closeChannel(channel)
        }
    }

    private fun nextLookup(): String = backoff?.waitLeftMs()?.takeIf { it > 0 }?.let { ", next look in ${it / 1000} s" }.orEmpty()

    internal class BoundedInputStream(input: InputStream, private val maxBytes: Long) : FilterInputStream(input) {
        private var readBytes = 0L

        override fun read(): Int {
            val b = `in`.read()
            if (b >= 0) {
                readBytes++
                if (readBytes > maxBytes) throw IOException("Channel stream exceeded $maxBytes B")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = `in`.read(b, off, len)
            if (n > 0) {
                readBytes += n
                if (readBytes > maxBytes) throw IOException("Channel stream exceeded $maxBytes B")
            }
            return n
        }
    }

    internal class IdleTimeoutOutputStream(
        output: OutputStream,
        private val idleMs: Long = CHANNEL_IDLE_MS,
        private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ) : FilterOutputStream(output) {
        @Volatile private var writeStartMs = clockMs()

        @Volatile private var writing = false

        @Volatile var timedOut = false
            private set

        private val check: ScheduledFuture<*> = WRITE_WATCHDOG.scheduleWithFixedDelay(::checkIdle, CHECK_MS, CHECK_MS, TimeUnit.MILLISECONDS)
        private val activeCheck = AtomicReference<ScheduledFuture<*>?>(check)

        internal fun checkIdle() {
            if (timedOut || !writing || clockMs() - writeStartMs < idleMs) return
            timedOut = true
            activeCheck.getAndSet(null)?.cancel(false)
            runCatching { out.close() }
        }

        private inline fun <T> guarded(block: () -> T): T {
            if (timedOut) throw IOException("write timed out after $idleMs ms")
            writeStartMs = clockMs()
            writing = true
            return try {
                block()
            } catch (e: IOException) {
                throw if (timedOut) IOException("write stalled for $idleMs ms", e) else e
            } finally {
                writing = false
            }
        }

        override fun write(b: Int) = guarded { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = guarded { out.write(b, off, len) }

        override fun flush() = guarded { out.flush() }

        override fun close() {
            activeCheck.getAndSet(null)?.cancel(false)
            var thrown: Throwable? = null
            if (!timedOut) {
                try {
                    out.flush()
                } catch (t: Throwable) {
                    thrown = t
                }
            }
            try {
                out.close()
            } catch (t: Throwable) {
                if (thrown == null) thrown = t else thrown.addSuppressed(t)
            }
            if (thrown != null) throw thrown
        }

        private companion object {
            const val CHECK_MS = 1_000L
            val WRITE_WATCHDOG = Executors.newSingleThreadScheduledExecutor {
                Thread(it, "heartline-write-watchdog").apply { isDaemon = true }
            }
        }
    }

    companion object {
        const val TAG = "Heartline/Sync"
        private const val CHANNEL_IDLE_MS = 60_000L
        private const val CHANNEL_OP_TIMEOUT_MS = 30_000L
        private const val CHANNEL_CLOSE_TIMEOUT_MS = 5_000L
        private const val MAX_CHANNEL_BYTES = 32 * 1024 * 1024
        private const val MAX_STREAM_BYTES = 64L * 1024 * 1024
    }
}
