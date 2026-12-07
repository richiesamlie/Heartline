// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ml

import ai.onnxruntime.OrtSession
import android.content.Context
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shared lock serializing native ONNX Runtime session execution and teardown. */
internal object OnnxRuntimeLock

/** Single-concurrency I/O dispatcher so model extraction and inference never starve [Dispatchers.Default]. */
internal val OnnxInferenceDispatcher = Dispatchers.IO.limitedParallelism(1)

private val extractLock = Any()

internal fun createOrtSessionOptions(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
    setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
    setInterOpNumThreads(1)
}

/**
 * Extracts [assetPath] into `noBackupFilesDir` atomically when missing, size-mismatched, or from
 * another app version ([versionStamp]).
 */
internal fun extractModelAsset(
    context: Context,
    assetPath: String,
    versionStamp: String = "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}",
): File = synchronized(extractLock) {
    val dir = context.noBackupFilesDir.apply { mkdirs() }
    val file = File(dir, assetPath.substringAfterLast('/'))
    val stampFile = File(dir, "${file.name}.stamp")
    val fdSize = runCatching { context.assets.openFd(assetPath).use { it.length } }.getOrElse { -1L }
    val expectedSize = if (fdSize >= 0L) fdSize else file.takeIf { it.exists() }?.length() ?: -1L
    val expectedStamp = "$versionStamp:$expectedSize"
    val currentStamp = runCatching { stampFile.readText() }.getOrNull()
    val needsExtract = !file.exists() || (fdSize >= 0L && file.length() != fdSize) || currentStamp != expectedStamp
    if (needsExtract) {
        val tmp = File(dir, "${file.name}.${UUID.randomUUID()}.tmp")
        val stampTmp = File(dir, "${stampFile.name}.${UUID.randomUUID()}.tmp")
        try {
            context.assets.open(assetPath).use { input ->
                tmp.outputStream().buffered().use { input.copyTo(it) }
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val writtenStamp = "$versionStamp:${if (fdSize >= 0L) fdSize else file.length()}"
            stampTmp.writeText(writtenStamp)
            Files.move(stampTmp.toPath(), stampFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
            stampTmp.delete()
        }
    }
    file
}

/** Tracks active ML model holders so background/trim events can unload native sessions cleanly. */
internal object MlModelRegistry {
    const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60_000L
    private const val TAG = "Heartline/ML"
    private val holders = CopyOnWriteArrayList<WeakReference<RetryableHolder<*>>>()

    fun register(holder: RetryableHolder<*>) {
        holders.removeIf { it.get() == null }
        if (holders.none { it.get() === holder }) {
            holders.add(WeakReference(holder))
        }
    }

    fun evictAll(reason: String): Int {
        var evicted = 0
        val stale = mutableListOf<WeakReference<RetryableHolder<*>>>()
        for (ref in holders) {
            val h = ref.get()
            if (h == null) {
                stale += ref
            } else if (h.evict()) {
                evicted++
            }
        }
        if (stale.isNotEmpty()) holders.removeAll(stale)
        if (evicted > 0) HLog.i(TAG, "evicted $evicted ML model(s): $reason")
        return evicted
    }
}

/**
 * Lazily loads a native or heavyweight resource, retrying transient load failures after
 * [minRetryIntervalMs] instead of pinning null for the process lifetime, optionally evicting after
 * [idleTimeoutMs] of inactivity, and closing outside the holder monitor to avoid deadlocks.
 */
internal class RetryableHolder<T : Any>(
    private val minRetryIntervalMs: Long = 60_000L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val idleTimeoutMs: Long = 0L,
    private val idleScope: CoroutineScope? = null,
    register: Boolean = false,
    private val idleDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val load: () -> T?,
) : AutoCloseable {
    private var value: T? = null
    private var lastFailureMs: Long = Long.MIN_VALUE
    private var accessGen: Long = 0L
    private var idleJob: Job? = null

    init {
        if (register) MlModelRegistry.register(this)
    }

    fun get(): T? {
        val cached = synchronized(this) {
            val existing = value
            if (existing != null) {
                existing to ++accessGen
            } else if (lastFailureMs != Long.MIN_VALUE && clockMs() - lastFailureMs < minRetryIntervalMs) {
                return null
            } else {
                null
            }
        }
        if (cached != null) {
            scheduleIdle(cached.second)
            return cached.first
        }
        val loaded = load()
        var duplicate: T? = null
        var gen = 0L
        val resolved = synchronized(this) {
            if (loaded != null) {
                val already = value
                if (already != null) {
                    duplicate = loaded
                    gen = ++accessGen
                    already
                } else {
                    value = loaded
                    lastFailureMs = Long.MIN_VALUE
                    gen = ++accessGen
                    loaded
                }
            } else {
                lastFailureMs = clockMs()
                null
            }
        }
        if (duplicate != null && duplicate !== resolved) closeDetached(duplicate)
        if (resolved != null) scheduleIdle(gen)
        return resolved
    }

    fun evict(): Boolean {
        val detached: T?
        synchronized(this) {
            idleJob?.cancel()
            idleJob = null
            detached = value
            value = null
        }
        closeDetached(detached)
        return detached != null
    }

    private fun evictIfIdle(expectedGen: Long): Boolean {
        val detached: T?
        synchronized(this) {
            if (accessGen != expectedGen) return false
            idleJob = null
            detached = value
            value = null
        }
        closeDetached(detached)
        return detached != null
    }

    override fun close() {
        val detached: T?
        synchronized(this) {
            idleJob?.cancel()
            idleJob = null
            detached = value
            value = null
            lastFailureMs = Long.MIN_VALUE
        }
        closeDetached(detached)
    }

    private fun scheduleIdle(gen: Long) {
        if (idleTimeoutMs <= 0L || idleScope == null) return
        synchronized(this) {
            if (value == null || accessGen != gen) return
            idleJob?.cancel()
            idleJob = idleScope.launch(idleDispatcher) {
                delay(idleTimeoutMs)
                evictIfIdle(gen)
            }
        }
    }

    private fun closeDetached(target: T?) {
        if (target is AutoCloseable) runCatching { target.close() }
    }
}
