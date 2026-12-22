// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.logging

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import android.util.Log
import com.heartline.shared.diag.LogLine
import com.heartline.shared.diag.Redactor
import com.heartline.shared.diag.SegmentedLog
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The apps' logger. Every call goes to logcat as before, and, while diagnostic logs are on
 * ([configure]), also to a compressed, segmented log on the device ([SegmentedLog], raw sensor
 * values included) that the user can export from Settings. Writing happens on one background
 * thread in batches, so it costs next to nothing on the watch.
 */
object HLog {
    /**
     * Log budget on the watch and on the phone (compressed, about ten times as much text). The
     * watch's raw sensor sessions have 30 MB more, and both move to the phone as they're done.
     */
    const val WATCH_BUDGET_BYTES = 20L * 1024 * 1024
    const val PHONE_BUDGET_BYTES = 150L * 1024 * 1024

    private const val FLUSH_MS = 2_000L
    private const val MAX_BUFFER = 32 * 1024
    private const val MAX_LOGCAT_CHARS = 512 * 1024

    @Volatile private var writerThread: Thread? = null

    private val writer = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "HLog").apply { isDaemon = true }.also { t -> writerThread = t }
    }
    private val buffer = StringBuilder()
    private var pendingFlush: ScheduledFuture<*>? = null

    @Volatile private var file: SegmentedLog? = null

    @Volatile private var persistent = false

    @Volatile private var redactor: Redactor = Redactor.NONE

    @Volatile private var logcatVerbose = false

    private fun onWriterThread() = Thread.currentThread() === writerThread

    /**
     * Called once from Application.onCreate. Logging to logcat works before and without it.
     * [onSegment] gets each closed segment (on the logging thread; it must only hand it on).
     */
    @Synchronized
    fun init(context: Context, budgetBytes: Long, onSegment: (File) -> Unit = {}) {
        if (file != null) return
        logcatVerbose = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        file = SegmentedLog(File(context.filesDir, "logs"), budgetBytes, onSealed = onSegment).also { log -> writer.execute { log.migrate() } }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching { logCrashAndFlush(thread, error) }
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    private fun logcatMessage(message: String, error: Throwable?): String =
        if (error == null) redactor.redact(message) else redactor.redact("$message\n${error.stackTraceToString()}")

    private fun logCrashAndFlush(thread: Thread, error: Throwable) {
        val tag = "Heartline/Crash"
        val message = "FATAL EXCEPTION in thread ${thread.name}"
        if (onWriterThread()) {
            Log.e(tag, logcatMessage(message, error))
            if (persistent && file != null) {
                val line = LogLine.format(System.currentTimeMillis(), 'E', tag, message, error)
                buffer.append(redactor.redact(line))
            }
            flushNow()
        } else {
            e(tag, message, error)
            flush()
        }
    }

    /** From the synced settings: keep a log on the device at all. */
    @Synchronized
    fun configure(diagnosticLogs: Boolean) {
        val wasKeeping = persistent
        persistent = diagnosticLogs
        if (!diagnosticLogs && (wasKeeping || sizeBytes() > 0)) clear() // turning it off frees the space right away
    }

    /** The user's names and birth date are replaced before anything is written or exported. */
    fun setRedactor(value: Redactor) {
        redactor = value
    }

    /** [text] with the user's names and birth date replaced, for anything written outside the log (raw session notes, exports). */
    fun redact(text: String): String = redactor.redact(text)

    val isRedacting: Boolean get() = !redactor.isEmpty

    val isKeeping: Boolean get() = persistent

    fun d(tag: String, message: String, error: Throwable? = null): Int =
        (if (logcatVerbose) Log.d(tag, logcatMessage(message, error)) else 0).also { record('D', tag, message, error) }

    fun v(tag: String, message: String, error: Throwable? = null): Int =
        (if (logcatVerbose) Log.v(tag, logcatMessage(message, error)) else 0).also { record('V', tag, message, error) }

    fun i(tag: String, message: String, error: Throwable? = null): Int =
        (if (logcatVerbose) Log.i(tag, logcatMessage(message, error)) else 0).also { record('I', tag, message, error) }

    fun w(tag: String, message: String, error: Throwable? = null): Int =
        Log.w(tag, logcatMessage(message, error)).also { record('W', tag, message, error) }

    fun e(tag: String, message: String, error: Throwable? = null): Int =
        Log.e(tag, logcatMessage(message, error)).also { record('E', tag, message, error) }

    private fun record(level: Char, tag: String, message: String, error: Throwable?) {
        if (!persistent || file == null) return
        val line = LogLine.format(System.currentTimeMillis(), level, tag, message, error)
        writer.execute {
            if (!persistent || file == null) return@execute
            buffer.append(redactor.redact(line))
            if (level == 'W' || level == 'E' || buffer.length > MAX_BUFFER) {
                flushNow()
            } else if (pendingFlush == null) {
                pendingFlush = writer.schedule(::flushOnTimer, FLUSH_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun flushOnTimer() {
        pendingFlush = null
        flushNow()
    }

    private fun flushNow() {
        pendingFlush?.cancel(false)
        pendingFlush = null
        if (buffer.isEmpty()) return
        val text = buffer.toString()
        buffer.setLength(0)
        runCatching { file?.append(text) }.onFailure { Log.w("Heartline/Log", "log write failed", it) }
    }

    /** Waits (briefly) until everything logged so far is on disk. */
    fun flush() {
        if (onWriterThread()) {
            flushNow()
            return
        }
        runCatching { writer.submit(::flushNow).get(2, TimeUnit.SECONDS) }
    }

    /**
     * Writes out everything logged so far and closes the current segment: the segments then hold
     * the whole log, oldest first, ready to export one by one.
     */
    fun sealedSegments(): List<File> = sealResult().getOrDefault(emptyList())

    fun sealResult(): Result<List<File>> {
        if (onWriterThread()) {
            return runCatching {
                flushNow()
                file?.seal()
                file?.segments().orEmpty()
            }
        }
        return runCatching {
            writer.submit<List<File>> {
                flushNow()
                file?.seal()
                file?.segments().orEmpty()
            }.get(30, TimeUnit.SECONDS)
        }
    }

    /** The closed segments now on disk, oldest first (the current one stays open). */
    fun segmentFiles(): List<File> = file?.segments().orEmpty()

    /** The last [maxBytes] of the log as text, for a phone app from before segmented export. */
    fun readRecent(maxBytes: Int): String {
        if (onWriterThread()) {
            flushNow()
            return file?.readRecent(maxBytes).orEmpty()
        }
        return runCatching {
            writer.submit<String> {
                flushNow()
                file?.readRecent(maxBytes).orEmpty()
            }.get(30, TimeUnit.SECONDS)
        }.getOrDefault("")
    }

    fun sizeBytes(): Long = file?.sizeBytes() ?: 0

    private fun clearNow() {
        pendingFlush?.cancel(false)
        pendingFlush = null
        buffer.setLength(0)
        file?.clear()
    }

    fun clear() {
        if (onWriterThread()) {
            clearNow()
        } else {
            writer.execute(::clearNow)
        }
    }

    /** This process's logcat buffer (apps may only read their own), redacted. */
    fun processLogcat(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=${Process.myPid()}").redirectErrorStream(true).start()
        val watchdog = writer.schedule({ process.destroyForcibly() }, 5, TimeUnit.SECONDS)
        try {
            // With the log kept, Heartline's own lines are already above: only the system's are added.
            val keeping = persistent
            val lines = ArrayDeque<String>()
            var totalChars = 0
            process.inputStream.bufferedReader().use { r ->
                r.lineSequence().filterNot { isUiNoise(it) || (keeping && isOwnLine(it)) }.forEach { line ->
                    val bounded = if (line.length > MAX_LOGCAT_CHARS) line.takeLast(MAX_LOGCAT_CHARS) else line
                    lines.addLast(bounded)
                    totalChars += bounded.length + 1
                    while (totalChars > MAX_LOGCAT_CHARS && lines.isNotEmpty()) {
                        totalChars -= lines.removeFirst().length + 1
                    }
                }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            val text = if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n")
            redactor.redact(text)
        } finally {
            watchdog.cancel(false)
            process.destroy()
        }
    }.getOrElse { "(logcat unavailable: ${it.message})" }

    /** Drawing and input chatter from the UI toolkit, hundreds of lines per screen, never useful here. */
    private val uiNoise = Regex("""^\S+ \S+\s+\d+\s+\d+ [VDI] (View|VRI\[[^\]]*]@\w+|ViewRootImpl|InsetsController|InsetsSourceConsumer|BLASTBufferQueue\w*|InputTransport|InputMethodManager\w*|ImeTracker|ImeFocusController|WindowOnBackDispatcher|HWUI|AdrenoVK-\d+|SurfaceComposerClient|BufferQueueProducer|DecorView|qdgralloc|vulkan|NativeCustomFrequencyManager|HardwareRenderer|IDS_TAG|SnapAlloc|BBA2)\s*:""")

    internal fun isUiNoise(line: String) = uiNoise.containsMatchIn(line)

    /** A logcat line this app logged through [HLog] (crashes too, which [e] keeps). */
    private val ownLine = Regex("""^\S+ \S+\s+\d+\s+\d+ [VDIWEF] Heartline/""")

    internal fun isOwnLine(line: String) = ownLine.containsMatchIn(line)
}
