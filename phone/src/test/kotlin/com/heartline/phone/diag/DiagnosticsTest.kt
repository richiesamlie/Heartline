// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.diag

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.logging.HLog
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.diag.PhoneLogExporter
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.update.UpdateRepository
import com.heartline.shared.bp.BpSessionLog
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.bp.BpSessionRecorder
import com.heartline.shared.diag.RawSessions
import com.heartline.shared.diag.Redactor
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.diag.SegmentedLog
import com.heartline.shared.hr.MonitorSettings
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagnosticsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun PhoneLogExporter.LogParts.text() = ByteArrayOutputStream().also { writeTo(it) }.toString(Charsets.UTF_8.name())

    @Test
    fun keptLogIsRedactedWithRawValuesAndExportsWhole() = runTest {
        HLog.init(context, HLog.PHONE_BUDGET_BYTES)
        HLog.setRedactor(Redactor(listOf("Sara")))
        HLog.configure(diagnosticLogs = true)
        HLog.i("Heartline/Test", "hello from Sara")
        HLog.i("Heartline/EcgRaw", "raw batch 1")

        val work = File(context.cacheDir, "test-export").apply { mkdirs() }
        val exporter = PhoneLogExporter(context, SettingsRepository(context), UpdateRepository(context, "1.0.0"), RemoteLogs(send = { false }))
        val phone = exporter.phoneParts(work).text()
        assertTrue(phone.contains("Heartline phone"))
        assertTrue(phone.contains("hello from <name>"))
        assertFalse(phone.contains("Sara"))
        // Raw sensor values are always kept now.
        assertTrue(phone.contains("raw batch 1"))
        assertTrue(phone.indexOf("hello from") < phone.indexOf("=== logcat"))

        // The watch doesn't answer: its file says so.
        val watch = exporter.watchParts(work)
        assertFalse(watch.log.reached)
        assertTrue(watch.log.text().contains("The watch did not answer"))

        HLog.configure(diagnosticLogs = false)
        HLog.flush()
        assertEquals(0L, HLog.sizeBytes())
    }

    @Test
    fun aLongLogIsStreamedWholeAndInOrder() {
        // 20 MB of text in 1 MB segments, written out without holding it in memory.
        val dir = File(context.cacheDir, "long-log").apply { deleteRecursively() }
        val log = SegmentedLog(dir, budgetBytes = Long.MAX_VALUE, freeBytes = { Long.MAX_VALUE })
        val line = "x".repeat(90)
        for (i in 0 until 200_000) log.append("%06d $line\n".format(i)) // 98 bytes per line
        log.seal()
        val logcat = File(dir, "logcat.log.gz").apply { java.util.zip.GZIPOutputStream(outputStream()).use { it.write("logcat line\n".toByteArray()) } }
        val parts = PhoneLogExporter.LogParts("head\n", log.segments(), logcat)
        var size = 0L
        var first = ""
        var last = ""
        val sink = object : java.io.OutputStream() {
            private val current = StringBuilder()

            override fun write(b: Int) {
                size++
                if (b == '\n'.code) {
                    val text = current.toString()
                    if (text.startsWith("000000")) first = text
                    if (text.isNotEmpty() && text[0].isDigit()) last = text
                    current.setLength(0)
                } else if (current.length < 200) {
                    current.append(b.toChar())
                }
            }
        }
        parts.writeTo(sink)
        assertTrue(size > 19_600_000)
        assertTrue(first.startsWith("000000 "))
        assertTrue(last.startsWith("199999 "))
        assertEquals(0, parts.missing)
        dir.deleteRecursively()
    }

    private fun session(kind: String, id: String, startedAtMs: Long): BpSessionLog {
        val r = BpSessionRecorder(id, kind, startedAtMs) { startedAtMs }
        r.stream("PPG_ON_DEMAND", "PPG_GREEN", "PPG_IR").apply {
            append(startedAtMs * 1_000_000, 1200f, 800f)
            append(startedAtMs * 1_000_000 + 10_000_000, 1210f, Float.NaN)
        }
        return r.build()
    }

    @Test
    fun theZipHasEverySessionAsCsvOnce() = runTest {
        val root = File(context.cacheDir, "zip-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val t = 1_790_000_000_000
        // On the watch side (moved to the phone): an ECG and the copy of blood-pressure session A.
        val watchSessions = listOf(session("ecg", "ecg00001-x", t), session("bp", "aaaaaaaa-1111", t + 60_000)).map { log ->
            File(root, RawSessions.fileName(log.header.startedAtMs, log.header.kind, log.header.id)).apply { writeBytes(log.encode()) }
        }
        // The phone's own BP sessions: A again (same id) and B, which only the phone has.
        val bp = File(root, "bp").apply { mkdirs() }
        File(bp, "aaaaaaaa-1111.hlbp").writeBytes(session("measure", "aaaaaaaa-1111", t + 60_000).encode())
        File(bp, "bbbbbbbb-2222.hlbp").writeBytes(session("measure", "bbbbbbbb-2222", t + 120_000).encode())

        val exporter = PhoneLogExporter(context, SettingsRepository(context), UpdateRepository(context, "1.0.0"), RemoteLogs(send = { false }), bpSessions = bp)
        val bytes = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            exporter.writeAll(
                zip,
                PhoneLogExporter.LogParts("phone head\n", emptyList(), null),
                PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch head\n", emptyList(), null), watchSessions),
            )
        }
        val entries = linkedMapOf<String, String>()
        java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
        }
        assertTrue(entries.getValue("phone.log").startsWith("phone head"))
        assertTrue(entries.getValue("watch.log").startsWith("watch head"))
        val folders = entries.keys.filter { it.startsWith("sessions/") && it.endsWith("/header.json") }.map { it.split('/')[1] }.distinct()
        // ECG, BP session A once, and B from the phone.
        assertEquals(3, folders.size)
        assertEquals(1, folders.count { it.endsWith("-aaaaaaaa") })
        assertTrue(folders.any { it.endsWith("-bbbbbbbb") && it.contains("-bp-") })
        val csv = entries.getValue("sessions/${folders.first { it.contains("-ecg-") }}/PPG_ON_DEMAND.csv").trim().lines()
        assertEquals("timestampNs,time,PPG_GREEN,PPG_IR", csv[0])
        assertEquals(3, csv.size)
        assertTrue(csv[2].endsWith(",1210,"))
        assertTrue(entries.getValue("sessions/${folders.first()}/header.json").contains("\"startedAtMs\""))
        assertTrue(entries.containsKey("export-status.txt"))
        val status = entries.getValue("export-status.txt")
        assertTrue(status.contains("Phone: 0 readable, 0 damaged, 1 unavailable"))
        assertTrue(status.contains("Watch: 0 readable, 0 damaged, 1 unavailable"))
        assertTrue(status.contains("Total missing or damaged parts: 2"))

        val phoneOnlyBytes = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(phoneOnlyBytes).use { zip ->
            exporter.writeAll(
                zip,
                PhoneLogExporter.LogParts("phone head\n", emptyList(), null),
                PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("", emptyList(), null, reached = false), emptyList()),
                phoneOnly = true,
            )
        }
        val phoneOnlyEntries = linkedMapOf<String, String>()
        java.util.zip.ZipInputStream(phoneOnlyBytes.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { phoneOnlyEntries[it.name] = zip.readBytes().decodeToString() }
        }
        assertTrue(phoneOnlyEntries.containsKey("phone.log"))
        assertFalse(phoneOnlyEntries.containsKey("watch.log"))
        assertTrue(phoneOnlyEntries.getValue("export-status.txt").contains("Watch logs skipped by request"))
    }

    @Test
    fun truncatedGzipPreservesOtherSegmentsAndOutputFailuresStillPropagate() {
        fun segment(name: String): File {
            val file = File(context.cacheDir, name)
            java.util.zip.GZIPOutputStream(file.outputStream()).use { it.write(name.toByteArray()) }
            return file
        }
        val truncated = segment("partial")
        truncated.writeBytes(truncated.readBytes().dropLast(5).toByteArray())
        val brokenHeader = File(context.cacheDir, "broken").apply { writeBytes(byteArrayOf(31)) }
        val log = PhoneLogExporter.LogParts("head\n", listOf(segment("before"), truncated, segment("after")), brokenHeader)
        val out = log.text()
        assertTrue(out.contains("before"))
        assertTrue(out.contains("after"))
        assertTrue(out.contains("incomplete or unreadable"))
        assertEquals(2, log.missing)
        val failure = runCatching {
            log.writeTo(
                object : java.io.OutputStream() {
                    var bytes = 0

                    override fun write(b: Int) {
                        if (++bytes > 5) throw java.io.IOException("No storage")
                    }
                },
            )
        }.exceptionOrNull()
        assertEquals("No storage", failure?.message)
    }

    @Test
    fun exportedSessionHeadersHaveNoNameOrBirthDate() = runTest {
        // A session saved by an older watch app, whose notes held the whole profile.
        val root = File(context.cacheDir, "zip-redact").apply {
            deleteRecursively()
            mkdirs()
        }
        val t = 1_790_000_000_000
        val r = BpSessionRecorder("spo20001-x", "spo2", t) { t }
        r.note("result", "Done(summary=Spo2(percent=97), profile=UserProfile(firstName=Sara, lastName=Karimi, birthDate=1990-04-12, heightCm=170.0))")
        val log = r.build()
        val file = File(root, RawSessions.fileName(t, "spo2", log.header.id)).apply { writeBytes(log.encode()) }
        HLog.setRedactor(Redactor(listOf("Sara", "Karimi", "Sara Karimi"), "1990-04-12"))
        val exporter = PhoneLogExporter(context, SettingsRepository(context), UpdateRepository(context, "1.0.0"), RemoteLogs(send = { false }))
        val bytes = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            exporter.writeAll(
                zip,
                PhoneLogExporter.LogParts("phone head\n", emptyList(), null),
                PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch head\n", emptyList(), null), listOf(file)),
            )
        }
        val header = java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name.endsWith("header.json") }.let { zip.readBytes().decodeToString() }
        }
        HLog.setRedactor(Redactor.NONE)
        assertTrue(header.contains("percent=97"))
        assertFalse(header.contains("Sara"))
        assertFalse(header.contains("Karimi"))
        assertFalse(header.contains("1990-04-12"))
        root.deleteRecursively()
    }

    @Test
    fun betaOnByDefaultStableAskedAndSettingsFollow() = runBlocking {
        val dir = File(context.cacheDir, "diag-follow-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settingsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val updateStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "updates.preferences_pb") }
            val diagnosticsStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "diagnostics.preferences_pb") }

            val settings = SettingsRepository(settingsStore)
            val sent = java.util.concurrent.CopyOnWriteArrayList<MonitorSettings>()
            val sentEnabled = CompletableDeferred<MonitorSettings>()
            val stable = DiagnosticsRepository(
                store = diagnosticsStore,
                settings = settings,
                updates = UpdateRepository(updateStore, "1.0.0"),
                installedVersion = "1.0.0",
                remote = RemoteLogs(send = { true }),
                sendSettings = {
                    sent += it
                    if (it.diagnosticLogs) sentEnabled.complete(it)
                },
            )
            stable.current().let {
                assertFalse(it.enabled)
                assertTrue(it.shouldAsk)
            }
            stable.start(collectorScope)
            assertFalse(settings.current().diagnosticLogs)

            stable.setChoice(true)
            withTimeout(10_000) {
                settings.monitor.first { it.diagnosticLogs }
                val pushed = sentEnabled.await()
                assertTrue(pushed.diagnosticLogs)
            }
            assertTrue(sent.last().diagnosticLogs)
            assertFalse(stable.current().shouldAsk)
            collectorScope.coroutineContext[Job]?.cancelAndJoin()

            // A beta build keeps logs without asking, unless the user said no.
            val beta = DiagnosticsRepository(
                store = diagnosticsStore,
                settings = settings,
                updates = UpdateRepository(updateStore, "1.1.0-beta.1"),
                installedVersion = "1.1.0-beta.1",
                remote = RemoteLogs(send = { true }),
                sendSettings = {},
            )
            beta.setChoice(false)
            assertFalse(beta.current().enabled)
        } finally {
            collectorScope.coroutineContext[Job]?.cancelAndJoin()
            dsScope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test
    fun exportReRedactsUnredactedSegmentsAndSkipsUnreadableSessions() = runTest {
        val root = File(context.cacheDir, "zip-reredact").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val segDir = File(root, "segs").apply { mkdirs() }
            val log = SegmentedLog(segDir, budgetBytes = Long.MAX_VALUE, segmentBytes = 8, freeBytes = { Long.MAX_VALUE })
            log.append("startup status displayName=Sara-Karimi\n")
            log.seal()
            val badSession = File(root, RawSessions.fileName(1_790_000_000_000, "ecg", "bad00001")).apply {
                writeText("unreadable raw bytes with Sara")
            }
            HLog.setRedactor(
                Redactor.of(com.heartline.shared.profile.UserProfile(firstName = "Sara", lastName = "Karimi", birthDate = "1990-04-12")),
            )
            val exporter = PhoneLogExporter(context, SettingsRepository(context), UpdateRepository(context, "1.0.0"), RemoteLogs(send = { false }))
            val bytes = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                exporter.writeAll(
                    zip,
                    PhoneLogExporter.LogParts("head Sara\n", log.segments(), null),
                    PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch head\n", emptyList(), null), listOf(badSession)),
                )
            }
            val entries = linkedMapOf<String, String>()
            java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
            }
            val phoneLog = entries.getValue("phone.log")
            assertFalse(phoneLog.contains("Sara"))
            assertFalse(phoneLog.contains("Karimi"))
            assertTrue(phoneLog.contains("<name>"))
            assertTrue(entries.getValue("sessions/unreadable-1.txt").contains("unreadable"))
            assertFalse(entries.values.any { it.contains("Sara") || it.contains("Karimi") })
        } finally {
            HLog.setRedactor(Redactor.NONE)
            root.deleteRecursively()
        }
    }

    @Test
    fun watchPartsRecoversArchiveOffloadedDuringManifestAndSkipsCorruptGzipWithoutTruncatingZip() = runTest {
        val root = File(context.cacheDir, "zip-recover").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val archiveDir = File(root, "archive").apply { mkdirs() }
            val archive = com.heartline.shared.diag.WatchLogArchive(archiveDir, budgetBytes = 10_000_000L, freeBytes = { Long.MAX_VALUE })
            val segBytes = ByteArray(0).let {
                val segDir = File(root, "seg-src").apply { mkdirs() }
                val log = SegmentedLog(segDir, budgetBytes = Long.MAX_VALUE, segmentBytes = 8, freeBytes = { Long.MAX_VALUE })
                log.append("watch line recovered from archive\n")
                log.seal()
                log.segments().single().readBytes()
            }
            val manifest = com.heartline.shared.sync.LogManifest(
                "watch head\n",
                listOf(com.heartline.shared.sync.LogSegment("seg-00000001.log.gz", 0L)),
            )
            lateinit var remote: RemoteLogs
            remote = RemoteLogs(
                send = { req ->
                    if (req.manifest) {
                        // Simulate watch LogOffload delivering seg-00000001.log.gz while manifest() runs.
                        archive.receive(
                            com.heartline.shared.diag.LogFiles.LOG,
                            "seg-00000001.log.gz",
                            segBytes.inputStream(),
                        )
                        remote.onLogs(req.requestId, com.heartline.shared.sync.Protocol.json.encodeToString(com.heartline.shared.sync.LogManifest.serializer(), manifest).encodeToByteArray())
                        true
                    } else {
                        false
                    }
                },
                idleMs = 1_000L,
                attempts = 1,
                io = Dispatchers.IO,
            )
            val exporter = PhoneLogExporter(context, SettingsRepository(context), UpdateRepository(context, "1.0.0"), remote, archive = archive)
            val watchParts = exporter.watchParts(File(root, "work").apply { mkdirs() })
            assertTrue(watchParts.log.reached)
            assertTrue(watchParts.log.text().contains("watch line recovered from archive"))

            // Corrupt gzip segment in LogParts must not abort writeAll before writing subsequent entries.
            val badSeg = File(root, "seg-00000002.log.gz").apply { writeBytes(byteArrayOf()) }
            val validSession = session("ecg", "ecg99999-z", 1_790_000_000_000L)
            val sessionFile = File(root, RawSessions.fileName(validSession.header.startedAtMs, validSession.header.kind, validSession.header.id)).apply {
                writeBytes(validSession.encode())
            }
            val zipBytes = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(zipBytes).use { zip ->
                exporter.writeAll(
                    zip,
                    PhoneLogExporter.LogParts("phone head\n", emptyList(), null),
                    PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch head\n", listOf(badSeg), null), listOf(sessionFile)),
                )
            }
            val entries = linkedMapOf<String, String>()
            java.util.zip.ZipInputStream(zipBytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
            }
            assertTrue(entries.getValue("watch.log").contains("incomplete or unreadable"))
            assertTrue(entries.keys.any { it.startsWith("sessions/") && it.endsWith("header.json") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportWritesSleepEpochsAndStagesCsvWhenPresent() = runBlocking {
        val db = HeartlineDatabase.inMemory(context)
        try {
            val heart = HeartRepository(db.heart())
            val t0 = 1_800_000_000_000L
            val staleEpoch = t0 - 20L * 86_400_000L
            heart.storeBatch(
                HrBatch(
                    id = "s-diag-stale",
                    minutes = emptyList(),
                    sleepEpochs = listOf(SleepEpoch(staleEpoch, nMot = 600, enmoMean = 0.02f, nHr = 30, hrMean = 62f)),
                ),
            )
            heart.storeBatch(
                HrBatch(
                    id = "s-diag",
                    minutes = emptyList(),
                    sleepEpochs = listOf(SleepEpoch(t0, nMot = 600, enmoMean = 0.01f, nHr = 30, hrMean = 58f)),
                ),
            )
            heart.replaceSleepStagesForDay(
                20_833L,
                listOf(SleepStageEpoch(t0, SleepStage.DEEP, 0.05f, 0.1f, 0.8f, 0.05f)),
            )
            val exporter = PhoneLogExporter(
                context,
                SettingsRepository(context),
                UpdateRepository(context, "1.0.0"),
                RemoteLogs(send = { false }),
                heart = heart,
                now = { t0 + 60_000L },
            )
            val bytes = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                exporter.writeAll(
                    zip,
                    PhoneLogExporter.LogParts("phone head\n", emptyList(), null),
                    PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch head\n", emptyList(), null), emptyList()),
                )
            }
            val entries = linkedMapOf<String, String>()
            java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
            }
            val epCsv = entries.getValue("sleep/sleep_epochs.csv")
            assertTrue(epCsv.contains("epoch_start_ms,time_local,n_mot"))
            assertTrue(epCsv.contains("$t0,"))
            assertFalse(epCsv.contains("$staleEpoch,"))
            val stCsv = entries.getValue("sleep/sleep_stages.csv")
            assertTrue(stCsv.contains("sleep_day,epoch_start_ms,time_local,stage"))
            assertTrue(stCsv.contains("20833,$t0,") && stCsv.contains(",DEEP,"))
        } finally {
            db.close()
        }
    }

    @Test
    fun exportStripsBpProfileRedactsHistoricalHealthContextAndNeutralizesCsvFormulas() = runBlocking {
        val root = File(context.cacheDir, "zip-privacy").apply {
            deleteRecursively()
            mkdirs()
        }
        val db = HeartlineDatabase.inMemory(context)
        try {
            val segDir = File(root, "segs").apply { mkdirs() }
            val log = SegmentedLog(segDir, budgetBytes = Long.MAX_VALUE, segmentBytes = 8, freeBytes = { Long.MAX_VALUE })
            log.append("hello HealthContext(rateLoweringMedicine=YES, pregnant=true) displayName=Al\n")
            log.seal()

            val records = com.heartline.phone.data.RecordRepository(db.records(), com.heartline.phone.data.WaveStore(root))
            val bpRepo = com.heartline.phone.data.BpRepository(
                dao = db.bp(),
                records = records,
                sender = com.heartline.shared.sync.PhoneSyncSender(com.heartline.shared.sync.InMemoryTransport.pair().first, records),
            )
            val point = com.heartline.shared.bp.CalibrationPoint(
                features = com.heartline.shared.bp.PpgFeatureVector(
                    heartRateBpm = 70.0,
                    riseFraction = 0.25,
                    widthFraction = 0.45,
                    areaRatio = 1.1,
                    beats = 15,
                    quality = 0.9,
                ),
                cuffSystolic = 120,
                cuffDiastolic = 80,
                cuffPulse = 68,
                atMs = 1_790_000_000_000L,
            )
            bpRepo.saveCalibration(
                com.heartline.shared.bp.BpCalibration(
                    id = "cal-privacy",
                    createdAtMs = 1_790_000_000_000L,
                    points = listOf(point, point, point),
                    profile = com.heartline.shared.bp.BpProfile(betaBlocker = true, diabetesOrKidney = true),
                ),
            )
            records.save(
                com.heartline.shared.model.RecordMeta(
                    id = "rec-csv-formula",
                    kind = com.heartline.shared.model.RecordKind.ECG,
                    startedAtMs = 1_790_000_000_000L,
                    durationMs = 30_000L,
                    sampleRateHz = 500,
                    sampleCount = 0,
                    summary = com.heartline.shared.model.RecordSummary.Ecg(72, com.heartline.shared.model.EcgResult.SINUS_RHYTHM, 0f),
                ),
                wave = null,
            )
            records.updateEcgSymptoms("rec-csv-formula", emptyList(), "=CMD('calc')")

            HLog.setRedactor(Redactor.NONE)
            val exporter = PhoneLogExporter(
                context,
                SettingsRepository(context),
                UpdateRepository(context, "1.0.0"),
                RemoteLogs(send = { false }),
                records = records,
                bpExporter = com.heartline.phone.bp.BpDatasetExporter(bpRepo, records)
            )
            val bytes = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                exporter.writeAll(
                    zip,
                    PhoneLogExporter.LogParts("head\n", log.segments(), null),
                    PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch\n", emptyList(), null), emptyList()),
                )
            }
            val entries = linkedMapOf<String, String>()
            java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
            }
            val phoneLog = entries.getValue("phone.log")
            assertFalse(phoneLog.contains("rateLoweringMedicine"))
            assertFalse(phoneLog.contains("displayName=Al"))
            assertTrue(phoneLog.contains("HealthContext(<redacted>)"))
            assertTrue(phoneLog.contains("displayName=<name>"))

            val calibrationsJson = entries.getValue("bp/calibrations.json")
            assertTrue(calibrationsJson.contains("cal-privacy"))
            assertFalse(calibrationsJson.contains("\"profile\""))
            assertFalse(calibrationsJson.contains("betaBlocker"))
            assertFalse(calibrationsJson.contains("diabetesOrKidney"))

            val recordsCsv = entries.getValue("records/records.csv")
            assertTrue(recordsCsv.contains("'=CMD('calc')"))
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsRepositoryDistinctKeysSuppressUnrelatedLimitReemissions() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("settings-distinct-test").toFile()
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val repo = SettingsRepository(store)
            val monitorEmissions = java.util.concurrent.atomic.AtomicInteger(0)
            val sharingEmissions = java.util.concurrent.atomic.AtomicInteger(0)
            val monitorReady = CompletableDeferred<Unit>()
            val sharingReady = CompletableDeferred<Unit>()
            val monitorJob = collectScope.launch {
                repo.monitor.collect {
                    monitorEmissions.incrementAndGet()
                    monitorReady.complete(Unit)
                }
            }
            val sharingJob = collectScope.launch {
                repo.sharing.collect {
                    sharingEmissions.incrementAndGet()
                    sharingReady.complete(Unit)
                }
            }
            withTimeout(5_000) {
                monitorReady.await()
                sharingReady.await()
            }
            val baseMonitor = monitorEmissions.get()
            val baseSharing = sharingEmissions.get()
            assertTrue(baseMonitor >= 1)
            assertTrue(baseSharing >= 1)

            val limits = com.heartline.shared.hr.HeartLimits(60, 52, high = 100, low = 45, sleepLow = 38, exerciseMax = 180)
            repo.saveHeartLimits(limits)
            repo.saveHeartLimits(limits)
            assertEquals(limits, repo.heartLimits.first())
            assertEquals(baseMonitor, monitorEmissions.get())
            assertEquals(baseSharing, sharingEmissions.get())

            monitorJob.cancel()
            sharingJob.cancel()
        } finally {
            collectScope.coroutineContext[Job]?.cancelAndJoin()
            dsScope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test
    fun exportJsonRedactionPreservesValidJsonForBooleanLikeNames() = runTest {
        val root = File(context.cacheDir, "zip-true-null").apply {
            deleteRecursively()
            mkdirs()
        }
        val db = HeartlineDatabase.inMemory(context)
        try {
            val t = 1_790_000_000_000L
            val recorder = BpSessionRecorder("bp000001-x", "bp", t) { t }
            recorder.note("result", "ok for True Null")
            val log = recorder.build()
            val file = File(root, RawSessions.fileName(t, "bp", log.header.id)).apply { writeBytes(log.encode()) }

            val records = com.heartline.phone.data.RecordRepository(db.records(), com.heartline.phone.data.WaveStore(root))
            records.save(
                com.heartline.shared.model.RecordMeta(
                    id = "r1",
                    kind = com.heartline.shared.model.RecordKind.BLOOD_PRESSURE,
                    startedAtMs = t,
                    durationMs = 20_000L,
                    sampleRateHz = 100,
                    sampleCount = 0,
                    summary = com.heartline.shared.model.RecordSummary.BloodPressure(120, 80, pulse = 70, uncertainty = 5, confirmed = true),
                ),
                wave = null,
            )

            HLog.setRedactor(Redactor(listOf("True", "Null", "True Null")))
            val exporter = PhoneLogExporter(
                context,
                SettingsRepository(context),
                UpdateRepository(context, "1.0.0"),
                RemoteLogs(send = { false }),
                records = records,
            )
            val bytes = ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                exporter.writeAll(
                    zip,
                    PhoneLogExporter.LogParts("phone\n", emptyList(), null),
                    PhoneLogExporter.WatchParts(PhoneLogExporter.LogParts("watch\n", emptyList(), null), listOf(file)),
                )
            }
            val entries = linkedMapOf<String, String>()
            java.util.zip.ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
            }
            val headerJson = entries.entries.first { it.key.endsWith("header.json") }.value
            val parsedHeader = com.heartline.shared.sync.Protocol.json.decodeFromString<com.heartline.shared.bp.BpSessionHeader>(headerJson)
            assertFalse(headerJson.contains("True Null"))
            assertTrue(parsedHeader.notes["result"].orEmpty().contains("<name>"))

            val csvRow = entries.getValue("records/records.csv").trim().lines()[1]
            val summaryJson = csvRow.substringAfter("{\"").let { "{\"$it" }.removeSuffix("\"").replace("\"\"", "\"")
            val parsedSummary = com.heartline.shared.sync.Protocol.json.decodeFromString<com.heartline.shared.model.RecordSummary>(summaryJson)
            assertTrue(parsedSummary is com.heartline.shared.model.RecordSummary.BloodPressure && parsedSummary.confirmed)
        } finally {
            HLog.setRedactor(Redactor.NONE)
            db.close()
            root.deleteRecursively()
        }
    }
}
