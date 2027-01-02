// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.help

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import com.google.android.gms.wearable.Wearable
import kotlin.math.ceil

/**
 * Coordinates one optional foreground watch GPS request for an active SOS session.
 *
 * Uses only the watch's own GPS provider (never the companion-backed fused provider), holds no
 * Activity reference, and serializes all state transitions under [lock] to prevent listener leaks.
 */
class WatchPosition(
    context: Context,
    private val sendFix: (peer: String, payload: ByteArray) -> Unit = { peer, payload ->
        runCatching { Wearable.getMessageClient(context.applicationContext).sendMessage(peer, GPS_PATH, payload) }
    },
    private val clockElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val clockWallMs: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var activeToken: Any? = null
    private var ticket: Pair<String, String>? = null
    private var warm: Location? = null
    private var warming: (() -> Unit)? = null
    private var remove: (() -> Unit)? = null

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun gpsManager(): LocationManager? {
        if (!hasFineLocation()) return null
        val manager = appContext.getSystemService(LocationManager::class.java) ?: return null
        val enabled = runCatching { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        return if (enabled) manager else null
    }

    fun attach(token: Any) {
        synchronized(lock) {
            activeToken = token
        }
    }

    fun detach(token: Any, requestId: String) {
        val cleanups = mutableListOf<() -> Unit>()
        synchronized(lock) {
            if (activeToken !== token) return
            activeToken = null
            warming?.let(cleanups::add)
            warming = null
            warm = null
            if (requestId.isBlank() || ticket?.first == requestId) {
                ticket = null
                remove?.let(cleanups::add)
                remove = null
            }
        }
        cleanups.forEach { it() }
    }

    @SuppressLint("MissingPermission")
    fun prepare() {
        main.post {
            val manager = gpsManager() ?: return@post
            val oldWarming: (() -> Unit)?
            synchronized(lock) {
                if (activeToken == null) return@post
                oldWarming = warming
                warming = null
                warm = null
            }
            oldWarming?.invoke()
            val listener = object : LocationListenerCompat {
                override fun onLocationChanged(location: Location) {
                    if (location.provider != LocationManager.GPS_PROVIDER) return
                    synchronized(lock) {
                        if (activeToken != null) warm = location
                    }
                }
            }
            val registered = runCatching {
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, WARM_INTERVAL_MS, 0f, listener, Looper.getMainLooper())
            }.isSuccess
            if (!registered) return@post
            val cleanup: () -> Unit = { runCatching { manager.removeUpdates(listener) } }
            val keep = synchronized(lock) {
                if (activeToken != null && warming == null) {
                    warming = cleanup
                    true
                } else {
                    false
                }
            }
            if (!keep) {
                cleanup()
                return@post
            }
            main.postDelayed({
                val stopWarming = synchronized(lock) {
                    if (warming === cleanup) {
                        warming = null
                        warm = null
                        cleanup
                    } else {
                        null
                    }
                }
                stopWarming?.invoke()
            }, WARM_TIMEOUT_MS)
        }
    }

    fun arm(id: String, peer: String) {
        val current: Pair<String, String>
        val oldRemove: (() -> Unit)?
        synchronized(lock) {
            if (activeToken == null) return
            oldRemove = remove
            remove = null
            current = id to peer
            ticket = current
        }
        oldRemove?.invoke()
        main.postDelayed({
            val stillCurrent = synchronized(lock) { ticket === current }
            if (stillCurrent) stop(id)
        }, ARM_TIMEOUT_MS)
    }

    fun stop(id: String) {
        val cleanups = mutableListOf<() -> Unit>()
        synchronized(lock) {
            warming?.let(cleanups::add)
            warming = null
            warm = null
            if (id.isNotEmpty() && ticket?.first != id) return@synchronized
            ticket = null
            remove?.let(cleanups::add)
            remove = null
        }
        cleanups.forEach { it() }
    }

    fun stopAll() = stop("")

    @SuppressLint("MissingPermission")
    fun request(peer: String, message: String) {
        val id = message.substringBefore('|')
        val duration = message.substringAfter('|').toLongOrNull()?.takeIf { it in 1L..MAX_DURATION_MS } ?: return
        if (id.isBlank()) return
        main.post {
            val expected = id to peer
            val shouldStart = synchronized(lock) {
                activeToken != null && ticket == expected && remove == null
            }
            if (!shouldStart) return@post
            val manager = gpsManager() ?: run {
                stop(id)
                return@post
            }
            val currentTicket: Pair<String, String>
            val oldWarming: (() -> Unit)?
            val warmFix: Location?
            synchronized(lock) {
                val active = ticket
                if (activeToken == null || active != expected || remove != null) return@post
                currentTicket = active
                oldWarming = warming
                warming = null
                warmFix = warm
                warm = null
            }
            oldWarming?.invoke()
            val listener = object : LocationListenerCompat {
                override fun onLocationChanged(location: Location) {
                    val stillActive = synchronized(lock) { activeToken != null && ticket == expected }
                    if (!stillActive) return
                    val age = clockElapsedMs() - location.elapsedRealtimeNanos / 1_000_000L
                    if (
                        age !in 0L..MAX_FIX_AGE_MS ||
                        location.provider != LocationManager.GPS_PROVIDER ||
                        !location.hasAccuracy() ||
                        !(location.accuracy > 0f && location.accuracy <= MAX_ACCURACY_METERS) ||
                        !location.latitude.isFinite() ||
                        !location.longitude.isFinite()
                    ) {
                        return
                    }
                    val payload = listOf(
                        id,
                        clockWallMs() - age,
                        location.latitude,
                        location.longitude,
                        ceil(location.accuracy).toInt(),
                    ).joinToString("|")
                    runCatching { sendFix(peer, payload.encodeToByteArray()) }
                }
            }
            val registered = runCatching {
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, FIX_INTERVAL_MS, 0f, listener, Looper.getMainLooper())
            }.isSuccess
            if (!registered) {
                stop(id)
                return@post
            }
            val cleanup: () -> Unit = { runCatching { manager.removeUpdates(listener) } }
            val keep = synchronized(lock) {
                if (activeToken != null && ticket === currentTicket && remove == null) {
                    remove = cleanup
                    true
                } else {
                    false
                }
            }
            if (!keep) {
                cleanup()
                return@post
            }
            warmFix?.let(listener::onLocationChanged)
            main.postDelayed({
                val stillCurrent = synchronized(lock) { ticket === currentTicket }
                if (stillCurrent) stop(id)
            }, duration)
        }
    }

    companion object {
        const val GPS_REQUEST_PATH = "/hl/v1/help/gps-request"
        const val GPS_PATH = "/hl/v1/help/gps"
        private const val WARM_INTERVAL_MS = 1_000L
        private const val FIX_INTERVAL_MS = 1_500L
        private const val WARM_TIMEOUT_MS = 30_000L
        private const val ARM_TIMEOUT_MS = 70_000L
        private const val MAX_DURATION_MS = 65_000L
        private const val MAX_FIX_AGE_MS = 15_000L
        private const val MAX_ACCURACY_METERS = 500f
    }
}
