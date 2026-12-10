// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared

import com.heartline.shared.diag.LogFiles
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.diag.WatchLogArchive
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.HeartDataSink
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.LogSegment
import com.heartline.shared.sync.PeerBackoff
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.RecordSink
import com.heartline.shared.sync.WaveCodec
import com.heartline.shared.update.AppVersion
import com.heartline.shared.update.GitHubReleaseClient
import com.heartline.shared.update.Releases
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave4bSyncUpdaterHardeningTest {
    private fun tempDir() = Files.createTempDirectory("wave4b-shared").toFile().apply { deleteOnExit() }

    private fun repeatingStream(totalBytes: Long): InputStream = object : InputStream() {
        var remaining = totalBytes

        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining--
            return 'a'.code
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val n = minOf(len.toLong(), remaining).toInt()
            b.fill('a'.code.toByte(), off, off + n)
            remaining -= n
            return n
        }
    }

    @Test
    fun watchLogArchiveCapsSingleFileAtMinOfBudgetAnd64Mb() {
        val smallDir = tempDir()
        val smallArchive = WatchLogArchive(smallDir, budgetBytes = 10L, freeBytes = { Long.MAX_VALUE })
        val overBudget = runCatching {
            smallArchive.receive(LogFiles.LOG, "seg-00000001.log.gz", repeatingStream(11L))
        }.exceptionOrNull()
        assertTrue(overBudget is IOException)
        assertTrue(smallArchive.logSegments().isEmpty())
        assertTrue(File(smallDir, LogFiles.LOG).list().orEmpty().isEmpty())

        val largeDir = tempDir()
        val largeArchive = WatchLogArchive(largeDir, budgetBytes = 300L * 1024 * 1024, freeBytes = { Long.MAX_VALUE })
        val overSingleCap = runCatching {
            largeArchive.receive(
                LogFiles.LOG,
                "seg-00000002.log.gz",
                repeatingStream(WatchLogArchive.MAX_SINGLE_FILE_BYTES + 1L)
            )
        }.exceptionOrNull()
        assertTrue(overSingleCap is IOException)
        assertTrue(largeArchive.logSegments().isEmpty())
        assertTrue(File(largeDir, LogFiles.LOG).list().orEmpty().isEmpty())
    }

    @Test
    fun remoteLogsRejectsOversizedSegmentManifestAndTruncatesOverrunStream() = runTest {
        var sentRequests = 0
        val remote = RemoteLogs(
            send = {
                sentRequests++
                true
            },
            idleMs = 2_000L,
            io = kotlin.coroutines.EmptyCoroutineContext
        )
        val dir = tempDir()
        val oversizedTarget = File(dir, "huge.log.gz")
        assertFalse(remote.download(LogSegment("seg-00000001.log.gz", RemoteLogs.MAX_SEGMENT_BYTES + 1L), oversizedTarget))
        assertEquals(0, sentRequests)
        assertFalse(oversizedTarget.exists())

        val requestedIds = mutableListOf<String>()
        val target = File(dir, "seg-00000003.log.gz")
        val streamingRemote = RemoteLogs(
            send = { req ->
                requestedIds += req.requestId
                true
            },
            idleMs = 2_000L,
            attempts = 1,
            io = kotlin.coroutines.EmptyCoroutineContext
        )
        val dl = async(start = CoroutineStart.UNDISPATCHED) {
            streamingRemote.download(LogSegment("seg-00000003.log.gz", 10L), target)
        }
        val reqId = requestedIds.single()
        val overrun = repeatingStream(1_024L)
        streamingRemote.onSegment(reqId, overrun)
        assertFalse(dl.await())
        assertFalse(target.exists())
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }

    @Test
    fun peerBackoffDoesNotDoubleEscalateWhileActive() {
        var now = 1_000L
        val backoff = PeerBackoff(clockMs = { now }, firstMs = 30_000L, maxMs = 300_000L)
        backoff.onLookup(found = false)
        assertEquals(30_000L, backoff.waitLeftMs())

        now += 1_000L
        // Second miss before backoff expires does not double waitMs to 60s.
        backoff.onLookup(found = false)
        assertEquals(29_000L, backoff.waitLeftMs())

        now += 29_000L
        assertTrue(backoff.shouldTry())
        backoff.onLookup(found = false)
        assertEquals(60_000L, backoff.waitLeftMs())
    }

    @Test
    fun phoneSyncEngineDeduplicatesBatchesBoundsWaveBytesAndChecksSampleCount() = runTest {
        val (watchSide, phoneSide) = InMemoryTransport.pair()
        val savedBatches = mutableListOf<String>()
        var failNextBatch = true
        val heart = object : HeartDataSink {
            override suspend fun saveBatch(batch: HrBatch) {
                if (failNextBatch) {
                    failNextBatch = false
                    throw IllegalStateException("transient db failure")
                }
                savedBatches += batch.id
            }

            override suspend fun saveAlert(alert: HealthAlert) = Unit
        }
        val savedRecords = mutableListOf<String>()
        val sink = object : RecordSink {
            override suspend fun contains(id: String) = id in savedRecords
            override suspend fun save(meta: RecordMeta, wave: FloatArray?) {
                savedRecords += meta.id
            }
            override suspend fun delete(id: String) = Unit
        }
        val errors = mutableListOf<Pair<String, Throwable>>()
        // Cap at 40 bytes (10 floats) so adding two 8-float waves (32 bytes each) evicts the first.
        val engine = PhoneSyncEngine(
            phoneSide,
            sink,
            heart = heart,
            onError = { p, e -> errors += p to e },
            maxPendingWaveBytes = 40L
        )

        val acks = mutableListOf<String>()
        val ackJob = launch(start = CoroutineStart.UNDISPATCHED) {
            watchSide.incoming.collect { acks += it.data.decodeToString() }
        }

        val batch = HrBatch("batch-1", listOf(HrMinute(0L, 70, 68, 72, activity = HrContext.REST)))
        val batchBytes = Protocol.json.encodeToString(batch).encodeToByteArray()
        // First fails before persisting -> error recorded, NOT acked, retry allowed.
        engine.handle(Envelope(Protocol.HR_BATCH, batchBytes))
        testScheduler.runCurrent()
        assertEquals(1, errors.size)
        assertTrue(acks.isEmpty())

        // Retry succeeds -> persisted once, acked once.
        engine.handle(Envelope(Protocol.HR_BATCH, batchBytes))
        // Resent duplicate -> skipped without re-saving, still acked again.
        engine.handle(Envelope(Protocol.HR_BATCH, batchBytes))
        testScheduler.runCurrent()
        assertEquals(listOf("batch-1"), savedBatches)
        assertEquals(2, acks.size)

        // Pending wave byte cap evicts w1 when w2 arrives (32 + 32 > 40).
        val wave8 = FloatArray(8) { it.toFloat() }
        engine.handle(Envelope(Protocol.wavePath("w1"), WaveCodec.encode(0, 500, wave8)))
        engine.handle(Envelope(Protocol.wavePath("w2"), WaveCodec.encode(0, 500, wave8)))

        val meta1 = RecordMeta("w1", RecordKind.ECG, 1_000L, 16L, 500, wave8.size, RecordSummary.Ecg(70, EcgResult.SINUS_RHYTHM, 0f))
        val meta2 = meta1.copy(id = "w2")
        engine.handle(Envelope(Protocol.RECORD_META, Protocol.json.encodeToString(meta1).encodeToByteArray()))
        engine.handle(Envelope(Protocol.RECORD_META, Protocol.json.encodeToString(meta2).encodeToByteArray()))
        testScheduler.runCurrent()
        assertEquals(listOf("w2"), savedRecords)

        // Mismatched sampleCount rejects and calls onError without saving or acking.
        val badWave = FloatArray(4) { 1f }
        engine.handle(Envelope(Protocol.wavePath("bad"), WaveCodec.encode(0, 500, badWave)))
        val badMeta = meta1.copy(id = "bad", sampleCount = 8)
        val errorsBefore = errors.size
        val acksBefore = acks.size
        engine.handle(Envelope(Protocol.RECORD_META, Protocol.json.encodeToString(badMeta).encodeToByteArray()))
        testScheduler.runCurrent()
        assertEquals(errorsBefore + 1, errors.size)
        assertEquals(acksBefore, acks.size)
        assertFalse("bad" in savedRecords)

        ackJob.cancel()
    }

    @Test
    fun gitHubReleaseClientVerifies206RangeStartAndEnforcesMaxDownloadBytes() = runBlocking {
        assertEquals(100L, GitHubReleaseClient.rangeStartOf("bytes 100-199/200"))
        assertEquals(0L, GitHubReleaseClient.rangeStartOf("Bytes 0-0/1"))
        assertNull(GitHubReleaseClient.rangeStartOf("bytes */200"))
        assertNull(GitHubReleaseClient.rangeStartOf(null))

        val payload = ByteArray(1_024) { (it % 251).toByte() }
        var serveWrongRange = true
        var serveOversized = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/apk") { ex ->
            if (serveWrongRange) {
                ex.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else if (serveOversized) {
                ex.sendResponseHeaders(200, 0L)
                ex.responseBody.use { it.write(ByteArray(2_048) { 1 }) }
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/apk"
            val client = GitHubReleaseClient(userAgent = "test", allowLocalhostForTesting = true, maxDownloadBytes = 1_024L)
            val target = File(tempDir(), "app.apk.part").apply { writeBytes(payload.copyOf(100)) }

            val rangeError = runCatching { client.download(url, target) }.exceptionOrNull()
            assertTrue(rangeError is IOException)
            assertEquals(100L, target.length())

            serveWrongRange = false
            serveOversized = true
            target.delete()
            val sizeError = runCatching { client.download(url, target) }.exceptionOrNull()
            assertTrue(sizeError is IOException)
            assertFalse(target.exists())

            serveOversized = false
            val sha = client.download(url, target)
            val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
            assertEquals(expectedSha, sha)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun gitHubReleaseClientUsesEtagCacheAndFallsBackToAtomOnRateLimit() = runBlocking {
        val phoneBytes = "fake-phone-apk".encodeToByteArray()
        val watchBytes = "fake-watch-apk".encodeToByteArray()
        val phoneSha = MessageDigest.getInstance("SHA-256").digest(phoneBytes).joinToString("") { "%02x".format(it) }
        val watchSha = MessageDigest.getInstance("SHA-256").digest(watchBytes).joinToString("") { "%02x".format(it) }

        var apiMode = "etag"
        val ifNoneMatchHeaders = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = { "http://127.0.0.1:${server.address.port}" }

        server.createContext("/api/releases") { ex ->
            val inm = ex.requestHeaders.getFirst("If-None-Match")
            ifNoneMatchHeaders += inm
            when (apiMode) {
                "etag" -> {
                    if (inm == "\"abc\"") {
                        ex.sendResponseHeaders(304, -1)
                        ex.close()
                    } else {
                        val body = """
                            [
                              {
                                "tag_name": "v0.0.2.301-dev.1",
                                "published_at": "2026-12-09T04:44:56Z",
                                "html_url": "https://github.com/richiesamlie/Heartline/releases/tag/v0.0.2.301-dev.1",
                                "assets": [{"name": "Heartline-phone-0.0.2.301-dev.1.apk", "size": 100, "browser_download_url": "${base()}/dl/old.apk"}]
                              }
                            ]
                        """.trimIndent().encodeToByteArray()
                        ex.responseHeaders.add("ETag", "\"abc\"")
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                }
                "403" -> {
                    ex.responseHeaders.add("X-RateLimit-Remaining", "0")
                    val err = """{"message":"API rate limit exceeded"}""".encodeToByteArray()
                    ex.sendResponseHeaders(403, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                else -> {
                    val err = """{"message":"rate limit"}""".encodeToByteArray()
                    ex.sendResponseHeaders(429, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
            }
        }
        server.createContext("/releases.atom") { ex ->
            val entriesXml = if (apiMode == "403") {
                """
                  <entry>
                    <id>tag:github.com,2008:Repository/1/v0.0.2.302-dev.1</id>
                    <updated>2026-12-10T00:35:16Z</updated>
                    <link rel="alternate" type="text/html" href="https://github.com/richiesamlie/Heartline/releases/tag/v0.0.2.302-dev.1"/>
                    <content type="html">&lt;p&gt;Battery fixes&lt;/p&gt;</content>
                  </entry>
                  <entry>
                    <id>tag:github.com,2008:Repository/1/v0.0.2.301-dev.1</id>
                    <updated>2026-12-09T04:44:56Z</updated>
                    <link rel="alternate" type="text/html" href="https://github.com/richiesamlie/Heartline/releases/tag/v0.0.2.301-dev.1"/>
                    <content type="html">&lt;p&gt;Previous build&lt;/p&gt;</content>
                  </entry>
                """.trimIndent()
            } else {
                """
                  <entry>
                    <id>tag:github.com,2008:Repository/1/v0.0.2.303-dev.1</id>
                    <updated>2026-12-10T02:00:00Z</updated>
                    <link rel="alternate" type="text/html" href="https://github.com/richiesamlie/Heartline/releases/tag/v0.0.2.303-dev.1"/>
                    <content type="html">&lt;p&gt;Broken sums&lt;/p&gt;</content>
                  </entry>
                  <entry>
                    <id>tag:github.com,2008:Repository/1/v0.0.2.302-dev.1</id>
                    <updated>2026-12-10T00:35:16Z</updated>
                    <link rel="alternate" type="text/html" href="https://github.com/richiesamlie/Heartline/releases/tag/v0.0.2.302-dev.1"/>
                    <content type="html">&lt;p&gt;Good fallback&lt;/p&gt;</content>
                  </entry>
                """.trimIndent()
            }
            val xml = (
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                    "<feed xmlns=\"http://www.w3.org/2005/Atom\">$entriesXml</feed>"
                ).encodeToByteArray()
            ex.sendResponseHeaders(200, xml.size.toLong())
            ex.responseBody.use { it.write(xml) }
        }
        server.createContext("/download/v0.0.2.303-dev.1/SHA256SUMS") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/download/v0.0.2.302-dev.1/SHA256SUMS") { ex ->
            val sums = (
                "$phoneSha  Heartline-phone-0.0.2.302-dev.1.apk\n" +
                    "$watchSha  Heartline-watch-0.0.2.302-dev.1.apk\n"
                ).encodeToByteArray()
            ex.sendResponseHeaders(200, sums.size.toLong())
            ex.responseBody.use { it.write(sums) }
        }
        server.createContext("/download/v0.0.2.302-dev.1/Heartline-phone-0.0.2.302-dev.1.apk") { ex ->
            ex.sendResponseHeaders(200, phoneBytes.size.toLong())
            ex.responseBody.use { it.write(phoneBytes) }
        }
        server.createContext("/download/v0.0.2.302-dev.1/Heartline-watch-0.0.2.302-dev.1.apk") { ex ->
            ex.sendResponseHeaders(200, watchBytes.size.toLong())
            ex.responseBody.use { it.write(watchBytes) }
        }
        server.start()
        try {
            val client = GitHubReleaseClient(
                userAgent = "test",
                allowLocalhostForTesting = true,
                releasesApiUrl = "${base()}/api/releases",
                releasesAtomUrl = "${base()}/releases.atom",
                releaseDownloadBaseUrl = "${base()}/download"
            )

            // 1. ETag caching: first 200 caches ETag, second sends If-None-Match and reuses cached list on 304.
            val first = client.releases()
            val second = client.releases()
            assertEquals(listOf(null, "\"abc\""), ifNoneMatchHeaders)
            assertEquals(first, second)
            assertEquals("0.0.2.301-dev.1", second.single().version.toString())

            // 2. HTTP 403 rate-limit falls back to Atom + SHA256SUMS, preserves timestamps, and downloads verified assets.
            apiMode = "403"
            val fallback403 = client.releases()
            assertEquals(2, fallback403.size)
            val update403 = Releases.update(fallback403, "0.0.2.301-dev.1", AppVersion.Channel.DEV)!!
            assertEquals("0.0.2.302-dev.1", update403.version.toString())
            assertEquals("Battery fixes", update403.notes)
            val downloadedPhone = File(tempDir(), "phone.apk")
            assertEquals(phoneSha, client.download(update403.phoneApk!!.url, downloadedPhone))
            val downloadedWatch = File(tempDir(), "watch.apk")
            assertEquals(watchSha, client.download(update403.watchApk!!.url, downloadedWatch))

            // 3. HTTP 429 rate-limit skips newest tag with missing 404 SHA256SUMS and resolves second tag in channel.
            apiMode = "429"
            val fallback429 = client.releases()
            assertEquals(2, fallback429.size)
            assertEquals("0.0.2.303-dev.1", fallback429.first().version.toString())
            assertNull(fallback429.first().phoneApk)
            val update429 = Releases.update(fallback429, "0.0.2.301-dev.1", AppVersion.Channel.DEV)!!
            assertEquals("0.0.2.302-dev.1", update429.version.toString())
            assertEquals("Good fallback", update429.notes)
        } finally {
            server.stop(0)
        }
    }
}
