// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.datalayer

import com.heartline.logging.HLog
import android.content.Context
import android.os.SystemClock
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.heartline.shared.diag.IdleTimeoutInputStream
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.PeerBackoff
import com.heartline.shared.sync.PeerDirectory
import com.heartline.shared.sync.PeerProbe
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.ServiceRetry
import com.heartline.shared.sync.SyncTransport
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

enum class PlayStoreState {
    ENABLED,
    DISABLED,
    NOT_VISIBLE,
}

data class LinkDiagnostics(
    val wearableApiReason: String? = null,
    val wearableApiChecked: Boolean = false,
    val playServicesStatus: String = "Unavailable",
    val playStore: PlayStoreState = PlayStoreState.NOT_VISIBLE,
    val lastFailure: String? = null,
    val reconnectSeconds: Int = 0,
    val received: Long = 0L,
    val sent: Long = 0L,
    val failed: Long = 0L,
    val lastInputMs: Long = 0L,
    val lastOutputMs: Long = 0L,
    val lastRoundTripMs: Long = 0L,
    val pendingAcks: Int = 0,
)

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
    private val retry = ServiceRetry(SystemClock::elapsedRealtime)
    private val lookupStateLock = Any()
    private val routineLookupLock = Mutex()
    private var nextLookupSeq = 0L
    private var committedLookupSeq = 0L
    val restored = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    @Volatile private var observedFailure = false
    @Volatile private var lastFailure: String? = null
    private val pending by lazy { appContext.getSharedPreferences("pending_record_acks", Context.MODE_PRIVATE) }
    private val received = AtomicLong()
    private val sent = AtomicLong()
    private val failed = AtomicLong()
    @Volatile private var lastInput = 0L
    @Volatile private var lastInputElapsed = 0L
    @Volatile private var lastOutput = 0L
    @Volatile private var lastRoundTrip = 0L
    @Volatile var peerName: String? = null
        private set
    val waitMs get() = retry.remaining()
    val needsRetry get() = retry.reason != null || pending.all.isNotEmpty()
    val recovering = Channel<Unit>(Channel.CONFLATED)
    private val replies = MutableStateFlow("")

    private val messages = Wearable.getMessageClient(appContext)
    private val channels = Wearable.getChannelClient(appContext)
    private val capabilities = Wearable.getCapabilityClient(appContext)
    private val nodes = Wearable.getNodeClient(appContext)
    private val inbox = MutableSharedFlow<Envelope>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    internal var findOverride: (suspend () -> Set<Node>)? = null
    internal var sendOverride: (suspend (nodeId: String, path: String, data: ByteArray) -> Unit)? = null
    internal var sendAsyncOverride: ((nodeId: String, path: String, data: ByteArray, onFailure: (() -> Unit)?) -> Unit)? = null
    internal var openChannelWriteOverride: (suspend (nodeId: String, path: String, write: suspend (OutputStream) -> Unit) -> Unit)? = null
    internal var playServicesStatusOverride: (() -> Int)? = null
    internal var connectedNodesOverride: (suspend () -> List<Node>)? = null
    internal var elapsedClockMs: () -> Long = SystemClock::elapsedRealtime

    override val incoming: Flow<Envelope> = inbox.asSharedFlow()

    fun diagnosticsSnapshot(): LinkDiagnostics {
        val gms = runCatching {
            val api = GoogleApiAvailabilityLight.getInstance()
            val code = playServicesStatusOverride?.invoke() ?: api.isGooglePlayServicesAvailable(appContext)
            api.getErrorString(code)
        }.getOrDefault("Unavailable")
        val store = when (runCatching { appContext.packageManager.getApplicationInfo("com.android.vending", 0).enabled }.getOrNull()) {
            true -> PlayStoreState.ENABLED
            false -> PlayStoreState.DISABLED
            null -> PlayStoreState.NOT_VISIBLE
        }
        val remaining = waitMs
        return LinkDiagnostics(
            wearableApiReason = retry.reason,
            wearableApiChecked = lastPeers != null,
            playServicesStatus = gms,
            playStore = store,
            lastFailure = lastFailure,
            reconnectSeconds = if (remaining > 0L) ((remaining + 999L) / 1000L).toInt() else 0,
            received = received.get(),
            sent = sent.get(),
            failed = failed.get(),
            lastInputMs = lastInput,
            lastOutputMs = lastOutput,
            lastRoundTripMs = lastRoundTrip,
            pendingAcks = pending.all.size,
        )
    }

    /** Clean English snapshot intended strictly for diagnostic log exports. */
    fun diagnosticsForLog(): String {
        fun stamp(ms: Long) = if (ms == 0L) {
            "—"
        } else {
            Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString().replace('T', ' ')
        }
        val snap = diagnosticsSnapshot()
        val apiState = snap.wearableApiReason ?: if (snap.wearableApiChecked) "Available" else "Unchecked"
        val storeState = when (snap.playStore) {
            PlayStoreState.ENABLED -> "Enabled"
            PlayStoreState.DISABLED -> "Disabled"
            PlayStoreState.NOT_VISIBLE -> "Not visible"
        }
        return buildString {
            appendLine("Wearable API · $apiState")
            appendLine("Play services · ${snap.playServicesStatus}")
            appendLine("Play Store · $storeState")
            snap.lastFailure?.let { appendLine("Last error · $it") }
            if (snap.reconnectSeconds > 0) appendLine("Reconnecting · ${snap.reconnectSeconds}s")
            appendLine("Received ${snap.received} · Sent ${snap.sent} · Failed ${snap.failed}")
            appendLine("Last received · ${stamp(snap.lastInputMs)}")
            appendLine("Last sent · ${stamp(snap.lastOutputMs)}")
            appendLine("Last round trip · ${stamp(snap.lastRoundTripMs)}")
            append("Pending acknowledgements · ${snap.pendingAcks}")
        }
    }

    private fun unavailable(error: Throwable, seq: Long? = null) {
        if (error is CancellationException) throw error
        val code = (error as? ApiException)?.statusCode
        val reason = when {
            error.message?.contains("SERVICE_INVALID") == true -> "SERVICE_INVALID"
            error.message?.contains("SERVICE_VERSION_UPDATE_REQUIRED") == true -> "SERVICE_VERSION_UPDATE_REQUIRED"
            else -> "Wearable API error"
        }
        val shouldLog = synchronized(lookupStateLock) {
            if (seq != null && seq < committedLookupSeq) return
            if (seq != null) committedLookupSeq = seq
            lastFailure = "$reason ($code)"
            observedFailure = true
            retry.failed(reason)
        }
        if (shouldLog) HLog.w(TAG, "Lookup failed: $reason ($code)")
        recovering.trySend(Unit)
    }

    fun clearAcks() {
        pending.edit().clear().apply()
    }

    suspend fun retryAcks() {
        for ((key, raw) in pending.all) {
            if (raw !is String || !pending.contains(key)) continue
            if (!send(Protocol.RECORD_ACK, raw.encodeToByteArray())) break
        }
    }

    suspend fun testLink(): Boolean {
        val token = UUID.randomUUID().toString()
        if (!sendToOne(Protocol.LINK_PING, token.encodeToByteArray())) return false
        val ok = withTimeoutOrNull(5_000L) { replies.first { it == token } } != null
        if (ok) lastRoundTrip = System.currentTimeMillis()
        return ok
    }

    /** Records inbound peer activity for link diagnostics and the 5-minute recency check. */
    fun noteInbound() {
        if (retry.reason == null) backoff?.reset()
        received.incrementAndGet()
        lastInput = System.currentTimeMillis()
        lastInputElapsed = elapsedClockMs()
    }

    suspend fun deliver(envelope: Envelope) {
        noteInbound()
        HLog.i(TAG, "received ${envelope.path} (${envelope.data.size} B)")
        if (envelope.path == Protocol.LINK_PONG) replies.value = envelope.data.decodeToString()
        if (inbox.subscriptionCount.value > 0) inbox.tryEmit(envelope)
    }

    /** Clears routine peer backoff when Play Services reports the peer capability reachable again. */
    fun onPeerReachable() {
        if (retry.reason == null) backoff?.reset()
        if (needsRetry) recovering.trySend(Unit)
    }

    /** Nodes running the other Heartline app (looked up now, whatever the [backoff]). */
    suspend fun peers(): Set<Node> = lookup(routine = false, recordFound = true).orEmpty()

    /** null: a [routine] lookup while the [backoff] or [retry] waits (nothing asked, nothing logged). */
    private suspend fun lookup(routine: Boolean, recordFound: Boolean): Set<Node>? =
        if (routine) {
            routineLookupLock.withLock { doLookup(routine = true, recordFound = recordFound) }
        } else {
            doLookup(routine = false, recordFound = recordFound)
        }

    private suspend fun doLookup(routine: Boolean, recordFound: Boolean): Set<Node>? {
        val skip = synchronized(lookupStateLock) {
            routine && (retry.remaining() > 0L || backoff?.shouldTry() == false)
        }
        if (skip) return null
        val seq = synchronized(lookupStateLock) { ++nextLookupSeq }
        return try {
            if (playServicesStatusOverride != null || findOverride == null) {
                val api = GoogleApiAvailabilityLight.getInstance()
                val checkNeeded = synchronized(lookupStateLock) {
                    lastPeers == null || retry.reason != null || !routine || playServicesStatusOverride != null
                }
                val code = if (checkNeeded) {
                    playServicesStatusOverride?.invoke() ?: api.isGooglePlayServicesAvailable(appContext)
                } else {
                    0
                }
                if (code != 0) {
                    val reason = api.getErrorString(code)
                    val shouldLog = synchronized(lookupStateLock) {
                        if (seq < committedLookupSeq) return emptySet()
                        committedLookupSeq = seq
                        observedFailure = true
                        lastFailure = "$reason ($code)"
                        retry.failed(reason)
                    }
                    if (shouldLog) HLog.w(TAG, "Google Play services unavailable: $reason ($code)")
                    recovering.trySend(Unit)
                    return emptySet()
                }
            }
            val found = withTimeoutOrNull(SERVICE_TIMEOUT_MS) {
                findOverride?.invoke() ?: capabilities.getCapability(peerCapability, CapabilityClient.FILTER_REACHABLE).await().nodes
            } ?: throw TimeoutException()
            val text = "reachable=${found.size}"
            val commit = synchronized(lookupStateLock) {
                if (seq < committedLookupSeq) {
                    null
                } else {
                    committedLookupSeq = seq
                    val restoredNow = found.isNotEmpty() && observedFailure
                    if (restoredNow) observedFailure = false
                    retry.recovered()
                    if (found.isEmpty()) {
                        backoff?.onLookup(false)
                    } else if (recordFound) {
                        backoff?.onLookup(true)
                    }
                    peerName = found.firstOrNull()?.displayName
                    val peerChanged = text != lastPeers
                    lastPeers = text
                    restoredNow to peerChanged
                }
            }
            if (commit != null) {
                val (wasRestored, changed) = commit
                if (wasRestored) {
                    restored.tryEmit(Unit)
                    HLog.i(TAG, "Watch service reachable again")
                }
                if (changed) HLog.i(TAG, text)
            }
            found
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            unavailable(error, seq)
            emptySet()
        }
    }

    @Volatile private var lastPeers: String? = null

    /** Every device connected over Bluetooth/Wi-Fi, Heartline or not. */
    suspend fun connectedNodes(): List<Node> = try {
        withTimeoutOrNull(SERVICE_TIMEOUT_MS) {
            connectedNodesOverride?.invoke() ?: nodes.connectedNodes.await()
        } ?: throw TimeoutException()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        unavailable(error)
        emptyList()
    }

    /** Checks reachability and returns the first reachable peer node id in a single capability lookup. */
    suspend fun probePeer(): Pair<PeerProbe, String?> {
        val found = peers()
        if (found.isNotEmpty()) return PeerProbe.REACHABLE to found.first().id
        val paired = retry.reason == null && connectedNodes().isNotEmpty()
        val recent = lastInputElapsed > 0L && (elapsedClockMs() - lastInputElapsed) in 0L..RECENT_INPUT_MS
        val state = when {
            retry.reason != null -> retry.problem(recent)
            recent -> PeerProbe.LIMITED
            paired -> PeerProbe.APP_MISSING
            else -> PeerProbe.NO_DEVICE
        }
        return state to null
    }

    override suspend fun probe(): PeerProbe = probePeer().first

    /** First peer running Heartline, for remote activity launches. */
    suspend fun peerNodeId(): String? = peers().firstOrNull()?.id

    override suspend fun send(path: String, data: ByteArray): Boolean {
        val ok = sendMessage(path, data, routine = path != Protocol.HELP, single = false)
        if (path == Protocol.RECORD_ACK) {
            val key = UUID.nameUUIDFromBytes(data).toString()
            if (ok) {
                pending.edit().remove(key).apply()
            } else {
                pending.edit().putString(key, data.decodeToString()).apply()
                recovering.trySend(Unit)
            }
        }
        return ok
    }

    override suspend fun sendToOne(path: String, data: ByteArray): Boolean = sendMessage(path, data, routine = false, single = true)

    suspend fun sendHelp(data: ByteArray, selectedPeer: (String) -> Unit): Boolean =
        sendMessage(Protocol.HELP, data, routine = false, single = true, onSelected = selectedPeer)

    /** Sends a small payload directly to a known peer without blocking on capability lookup. */
    fun sendToPeerAsync(nodeId: String, path: String, data: ByteArray, onFailure: (() -> Unit)? = null) {
        val override = sendAsyncOverride
        if (override != null) {
            override(nodeId, path, data, onFailure)
            return
        }
        runCatching {
            messages.sendMessage(nodeId, path, data)
                .addOnSuccessListener {
                    sent.incrementAndGet()
                    lastOutput = System.currentTimeMillis()
                    HLog.i(TAG, "sent $path (${data.size} B)")
                }
                .addOnFailureListener { error ->
                    failed.incrementAndGet()
                    HLog.w(TAG, "Async send failed: $path (${error.javaClass.simpleName})")
                    onFailure?.invoke()
                }
        }.onFailure { error ->
            failed.incrementAndGet()
            HLog.w(TAG, "Async send failed: $path (${error.javaClass.simpleName})")
            onFailure?.invoke()
        }
    }

    override suspend fun sendImmediate(path: String, data: ByteArray): Boolean = sendMessage(path, data, routine = false, single = false)

    private suspend fun sendMessage(
        path: String,
        data: ByteArray,
        routine: Boolean,
        single: Boolean,
        onSelected: ((String) -> Unit)? = null,
    ): Boolean {
        val targets = lookup(routine = routine, recordFound = false) ?: return false
        if (targets.isEmpty()) {
            failed.incrementAndGet()
            HLog.w(TAG, "send $path: no peer${nextLookup()}")
            return false
        }
        val selected = if (single) {
            listOf(targets.sortedBy { it.id }.firstOrNull { it.isNearby } ?: targets.minBy { it.id })
        } else {
            targets
        }
        if (single) onSelected?.invoke(selected.single().id)
        val ok = selected.map { node ->
            runCatching {
                withTimeoutOrNull(SERVICE_TIMEOUT_MS) {
                    sendOverride?.invoke(node.id, path, data) ?: messages.sendMessage(node.id, path, data).await()
                } ?: throw TimeoutException()
            }
                .onSuccess {
                    sent.incrementAndGet()
                    lastOutput = System.currentTimeMillis()
                    HLog.i(TAG, "sent $path (${data.size} B)")
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    failed.incrementAndGet()
                    if (it is ApiException && it.statusCode == API_UNAVAILABLE_CODE) {
                        unavailable(it)
                    } else {
                        HLog.w(TAG, "Send failed: $path (${it.javaClass.simpleName})")
                    }
                }
                .isSuccess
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
            }.onFailure { HLog.w(TAG, "Channel close failed", it) }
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
                    val rawOut = AtomicReference<OutputStream?>(null)
                    val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                        if (it != null) runCatching { rawOut.get()?.close() }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val openedOut = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getOutputStream(channel).await() }
                            rawOut.set(openedOut)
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
                val rawOut = AtomicReference<OutputStream?>(null)
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                    if (it != null) runCatching { rawOut.get()?.close() }
                }
                try {
                    withContext(Dispatchers.IO) {
                        val openedOut = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getOutputStream(channel).await() }
                        rawOut.set(openedOut)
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
        if (retry.reason == null) backoff?.reset()
        val raw = AtomicReference<InputStream?>(null)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
            if (it != null) runCatching { raw.get()?.close() }
        }
        try {
            withContext(Dispatchers.IO) {
                val opened = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getInputStream(channel).await() }
                raw.set(opened)
                if (coroutineContext[Job]?.isCancelled == true) {
                    runCatching { opened.close() }
                    coroutineContext.ensureActive()
                }
                HLog.i(TAG, "receiving stream ${channel.path}")
                BoundedInputStream(IdleTimeoutInputStream(opened, idleMs), maxBytes).use { read(it) }
                noteInbound()
            }
        } finally {
            cancelHandle?.dispose()
            closeChannel(channel)
        }
    }

    /** Reads a whole inbound channel (called from WearableListenerService.onChannelOpened). */
    suspend fun readChannel(channel: ChannelClient.Channel): ByteArray {
        if (retry.reason == null) backoff?.reset()
        val raw = AtomicReference<InputStream?>(null)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
            if (it != null) runCatching { raw.get()?.close() }
        }
        try {
            return withContext(Dispatchers.IO) {
                val opened = withTimeout(CHANNEL_OP_TIMEOUT_MS) { channels.getInputStream(channel).await() }
                raw.set(opened)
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
                    noteInbound()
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

        @Volatile private var failed = false

        @Volatile var timedOut = false
            private set

        private val activeCheck = AtomicReference<ScheduledFuture<*>?>(null)

        init {
            activeCheck.set(WRITE_WATCHDOG.scheduleWithFixedDelay(::checkIdle, CHECK_MS, CHECK_MS, TimeUnit.MILLISECONDS))
        }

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
                failed = true
                throw if (timedOut) IOException("write stalled for $idleMs ms", e) else e
            } catch (t: Throwable) {
                failed = true
                throw t
            } finally {
                writing = false
            }
        }

        override fun write(b: Int) = guarded { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = guarded { out.write(b, off, len) }

        override fun flush() = guarded { out.flush() }

        override fun close() {
            var thrown: Throwable? = null
            try {
                if (!timedOut && !failed) {
                    try {
                        guarded { out.flush() }
                    } catch (t: Throwable) {
                        thrown = t
                    }
                }
            } finally {
                activeCheck.getAndSet(null)?.cancel(false)
                try {
                    out.close()
                } catch (t: Throwable) {
                    if (thrown == null) thrown = t else thrown.addSuppressed(t)
                }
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
        private const val SERVICE_TIMEOUT_MS = 8_000L
        private const val RECENT_INPUT_MS = 300_000L
        private const val API_UNAVAILABLE_CODE = 17
        private const val CHANNEL_IDLE_MS = 60_000L
        private const val CHANNEL_OP_TIMEOUT_MS = 30_000L
        private const val CHANNEL_CLOSE_TIMEOUT_MS = 5_000L
        private const val MAX_CHANNEL_BYTES = 32 * 1024 * 1024
        private const val MAX_STREAM_BYTES = 64L * 1024 * 1024
    }
}
