// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.data

import androidx.room.withTransaction
import com.heartline.logging.HLog
import com.heartline.shared.bp.BpSessionLog
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.sync.Outbox
import com.heartline.shared.sync.OutboxItem
import com.heartline.shared.sync.PendingMessage
import com.heartline.shared.sync.PendingRecord
import com.heartline.shared.sync.PendingSession
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.WaveCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Watch-side history entry exposed by [WatchRecordStore] without exposing Room entities. */
data class WatchRecordEntry(val meta: RecordMeta, val delivered: Boolean)

/** Stores finished measurements and serves them to the sync engine as the outbox. */
class WatchRecordStore internal constructor(
    private val dao: WatchRecordDao,
    private val root: File,
    private val messages: MessageDao? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val db: WatchDatabase? = null,
    private val maxPendingRecords: Int = MAX_PENDING_RECORDS,
    private val maxPendingMessages: Int = MAX_PENDING_MESSAGES,
) : Outbox {
    private val delivered = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits whenever an item is acknowledged and removed from the outbox. */
    val deliveries: Flow<Unit> = delivered.asSharedFlow()

    val recent: Flow<List<RecordMeta>> = dao.recent().map { list -> list.mapNotNull { decodeMeta(it.id, it.metaJson) } }

    /** Recent watch history entries with delivery status, for launcher history UI. */
    val historyEntries: Flow<List<WatchRecordEntry>> = dao.recent().map { list ->
        list.mapNotNull { entity -> decodeMeta(entity.id, entity.metaJson)?.let { WatchRecordEntry(it, entity.delivered) } }
    }

    /** A longer history (newest first) for streaks and the user's usual ranges. */
    val history: Flow<List<RecordMeta>> = dao.recent(HISTORY).map { list -> list.mapNotNull { decodeMeta(it.id, it.metaJson) } }

    /** One-shot read of the latest [limit] summaries without registering a Room Flow observer. */
    suspend fun latestOnce(limit: Int = 50): List<RecordMeta> =
        dao.latestOnce(limit).mapNotNull { decodeMeta(it.id, it.metaJson) }

    /** One-shot read of history summaries up to [HISTORY]. */
    suspend fun historyOnce(): List<RecordMeta> = latestOnce(HISTORY)

    private fun decodeMeta(id: String, json: String): RecordMeta? = runCatching {
        Protocol.json.decodeFromString<RecordMeta>(json)
    }.onFailure {
        HLog.w(TAG, "skipping corrupt watch record $id", it)
    }.getOrNull()

    private fun resolveUnder(subDir: String, relativeOrChild: File): File? {
        val base = File(root, subDir).canonicalFile.toPath()
        val target = relativeOrChild.canonicalFile
        return target.takeIf { it.toPath().startsWith(base) && it.toPath() != base }
    }

    suspend fun add(meta: RecordMeta, wave: FloatArray?) {
        val safeId = Protocol.requireSafeId(meta.id)
        var writtenFile: File? = null
        val path = wave?.let {
            withContext(Dispatchers.IO) {
                val relative = "outbox/$safeId.bin"
                val target = resolveUnder("outbox", File(root, relative))
                    ?: throw IllegalArgumentException("Invalid wave path: $relative")
                val tmp = resolveUnder("outbox", File(root, "outbox/$safeId.tmp"))
                    ?: throw IllegalArgumentException("Invalid wave path: $relative")
                target.parentFile?.mkdirs()
                try {
                    tmp.writeBytes(WaveCodec.encode(meta.kind.ordinal, meta.sampleRateHz, it))
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                }
                writtenFile = target
                relative
            }
        }
        try {
            dao.insert(WatchRecordEntity(safeId, Protocol.json.encodeToString(meta), meta.startedAtMs, path))
        } catch (t: Throwable) {
            writtenFile?.let { file -> withContext(Dispatchers.IO) { file.delete() } }
            throw t
        }
        val pending = dao.pendingCount()
        if (pending > maxPendingRecords) {
            val excess = dao.oldestPending(pending - maxPendingRecords)
            excess.forEach { old ->
                dao.delete(old.id)
                old.wavePath?.let { wp ->
                    withContext(Dispatchers.IO) { resolveUnder("outbox", File(root, wp))?.delete() }
                }
            }
            if (excess.isNotEmpty()) {
                HLog.w(TAG, "outbox: dropped ${excess.size} oldest pending records over cap ($maxPendingRecords)")
            }
        }
    }

    override suspend fun hasPending(): Boolean =
        dao.hasPending() || (messages?.hasPending() == true) || hasPendingSessions()

    private suspend fun hasPendingSessions(): Boolean = withContext(Dispatchers.IO) {
        File(root, SESSIONS).listFiles { f -> f.extension == "hlbp" }?.isNotEmpty() == true
    }

    override suspend fun pending(): List<OutboxItem> = dao.pending().mapNotNull { entity ->
        val meta = decodeMeta(entity.id, entity.metaJson) ?: return@mapNotNull null
        val wave = entity.wavePath?.let { path ->
            withContext(Dispatchers.IO) {
                resolveUnder("outbox", File(root, path))?.takeIf { it.exists() }?.let { file ->
                    runCatching { WaveCodec.decode(file.readBytes()).samples }
                        .onFailure { HLog.w(TAG, "skipping corrupt wave for ${entity.id}", it) }
                        .getOrNull()
                }
            }
        }
        OutboxItem(meta, wave)
    }

    override suspend fun pendingRecords(): List<PendingRecord> = dao.pending().mapNotNull { entity ->
        val meta = decodeMeta(entity.id, entity.metaJson) ?: return@mapNotNull null
        val openWave: (suspend () -> InputStream?)? = entity.wavePath?.let { path ->
            suspend {
                withContext(Dispatchers.IO) {
                    resolveUnder("outbox", File(root, path))?.takeIf { it.exists() }?.inputStream()
                }
            }
        }
        PendingRecord(meta, openWave)
    }

    suspend fun enqueueMessage(id: String, path: String, payload: ByteArray) {
        messages?.insert(MessageEntity(id, path, payload, now()))
        // Heart-rate batches go after 7 days; an alert the phone never got is kept for 30.
        val dropped = messages?.deleteOlderThan(now() - 7 * DAY_MS, Protocol.ALERT, now() - 30 * DAY_MS) ?: 0
        if (dropped > 0) HLog.w(TAG, "outbox: $dropped old messages dropped (the phone was away)")
        val capped = messages?.capCount(maxPendingMessages, Protocol.ALERT) ?: 0
        if (capped > 0) HLog.w(TAG, "outbox: $capped excess pending messages dropped")
    }

    override suspend fun pendingMessages(): List<PendingMessage> =
        messages?.pending().orEmpty().map { PendingMessage(it.id, it.path, it.payload) }

    /**
     * Keeps a raw BP session log until the phone has it (see [BpSessionLog]). Oldest logs are
     * dropped beyond [MAX_SESSION_BYTES] so a watch that is never synced can't fill up.
     */
    suspend fun addSession(log: BpSessionLog) = withContext(Dispatchers.IO) {
        val safeId = Protocol.requireSafeId(log.header.id)
        val dir = File(root, SESSIONS).apply { mkdirs() }
        // Written aside, then renamed: the sync must never read a half-written log (a truncated
        // gzip fails to decode on the phone).
        val tmp = resolveUnder(SESSIONS, File(dir, "$safeId.tmp"))
            ?: throw IllegalArgumentException("Invalid session id: $safeId")
        val dst = resolveUnder(SESSIONS, File(dir, "$safeId.hlbp"))
            ?: throw IllegalArgumentException("Invalid session id: $safeId")
        try {
            tmp.writeBytes(log.encode())
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        val files = dir.listFiles().orEmpty().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_SESSION_BYTES) break
            total -= f.length()
            f.delete()
        }
    }

    override suspend fun pendingSessions(): List<Pair<String, ByteArray>> = withContext(Dispatchers.IO) {
        File(root, SESSIONS).listFiles().orEmpty().filter { it.extension == "hlbp" }.sortedBy { it.lastModified() }
            .map { it.nameWithoutExtension to it.readBytes() }
    }

    override suspend fun pendingSessionStreams(): List<PendingSession> = withContext(Dispatchers.IO) {
        File(root, SESSIONS).listFiles { f -> f.extension == "hlbp" }
            .orEmpty()
            .sortedBy { it.lastModified() }
            .map { file ->
                PendingSession(file.nameWithoutExtension) {
                    withContext(Dispatchers.IO) { file.takeIf { it.exists() }?.inputStream() }
                }
            }
    }

    override suspend fun markDelivered(id: String) {
        val wavePath: String? = if (db != null) {
            db.withTransaction {
                val path = dao.get(id)?.wavePath
                messages?.delete(id)
                dao.markDeliveredAndPrune(id)
                path
            }
        } else {
            val path = dao.get(id)?.wavePath
            messages?.delete(id)
            dao.markDeliveredAndPrune(id)
            path
        }
        withContext(Dispatchers.IO) {
            if (Protocol.isSafeId(id)) {
                resolveUnder(SESSIONS, File(File(root, SESSIONS), "$id.hlbp"))?.delete()
            }
            wavePath?.let { path -> resolveUnder("outbox", File(root, path))?.delete() }
        }
        delivered.tryEmit(Unit)
    }

    /** Removes stale `.tmp` files and unreferenced wave files left behind by interrupted writes/deletes. */
    suspend fun sweepOrphans() {
        val referencedPaths = dao.allWavePaths().mapNotNull { wp ->
            resolveUnder("outbox", File(root, wp))?.canonicalFile?.toPath()
        }.toSet()
        val nowMs = now()
        val removed = withContext(Dispatchers.IO) {
            var count = 0
            File(root, "outbox").takeIf { it.isDirectory }?.listFiles()?.forEach { file ->
                val ageMs = nowMs - file.lastModified()
                when {
                    file.extension == "tmp" && ageMs > ORPHAN_TMP_AGE_MS -> if (file.delete()) count++
                    file.extension == "bin" && ageMs > ORPHAN_BIN_AGE_MS && file.canonicalFile.toPath() !in referencedPaths ->
                        if (file.delete()) count++
                }
            }
            File(root, SESSIONS).takeIf { it.isDirectory }?.listFiles()?.forEach { file ->
                if (file.extension == "tmp" && nowMs - file.lastModified() > ORPHAN_TMP_AGE_MS && file.delete()) {
                    count++
                }
            }
            count
        }
        if (removed > 0) HLog.i(TAG, "outbox: swept $removed orphan files")
    }

    suspend fun deleteThrough(throughMs: Long) = withContext(Dispatchers.IO) {
        for (row in dao.pending()) {
            if (row.startedAtMs <= throughMs) {
                row.wavePath?.let { path -> resolveUnder("outbox", File(root, path))?.let(::deleteFile) }
            }
        }
        // Interrupted transfers may have left orphaned files in the outbox.
        File(root, "outbox").listFiles().orEmpty().filter { it.lastModified() <= throughMs }.forEach(::deleteFile)
        for (file in File(root, SESSIONS).listFiles().orEmpty()) {
            val atMs = runCatching { BpSessionLog.decode(file.readBytes()).header.startedAtMs }.getOrNull()
            if ((atMs ?: file.lastModified()) <= throughMs) deleteFile(file)
        }
        dao.deleteThrough(throughMs)
        messages?.deleteThrough(throughMs)
    }

    private fun deleteFile(file: File) {
        check(!file.exists() || file.delete())
    }

    suspend fun deleteSession(id: String) = withContext(Dispatchers.IO) {
        if (!Protocol.isSafeId(id)) return@withContext
        resolveUnder(SESSIONS, File(File(root, SESSIONS), "$id.hlbp"))?.let(::deleteFile)
    }

    suspend fun delete(id: String) {
        val wavePath = dao.get(id)?.wavePath
        dao.delete(id)
        wavePath?.let { path ->
            withContext(Dispatchers.IO) { resolveUnder("outbox", File(root, path))?.let(::deleteFile) }
        }
    }

    companion object {
        const val HISTORY = 400
        const val SESSIONS = "bp-sessions"
        const val MAX_SESSION_BYTES = 64L * 1024 * 1024
        const val MAX_PENDING_RECORDS = 500
        const val MAX_PENDING_MESSAGES = 1_000
        private const val TAG = "Heartline/Sync"
        private const val DAY_MS = 86_400_000L
        internal const val ORPHAN_TMP_AGE_MS = 3_600_000L
        internal const val ORPHAN_BIN_AGE_MS = 5 * 60_000L
    }
}
