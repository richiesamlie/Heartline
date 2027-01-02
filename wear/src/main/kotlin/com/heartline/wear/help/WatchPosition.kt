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
import com.heartline.shared.sync.Protocol
import com.heartline.wear.BuildConfig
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
    private val enabled: Boolean = BuildConfig.WATCH_GPS,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var activeToken: Any? = null
    private var ticket: Pair<String, String>? = null
    private var warm: Location? = null
    private var warming: (() -> Unit)? = null
    private var warmingId: String? = null
    private var remove: (() -> Unit)? = null

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun gpsManager(): LocationManager? {
        if (!enabled || !hasFineLocation()) return null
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
            warmingId = null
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
    fun prepare(id: String? = null) {
        if (!enabled) return
        main.post {
            val manager = gpsManager() ?: return@post
            val oldWarming: (() -> Unit)?
            synchronized(lock) {
                if (activeToken == null) return@post
                oldWarming = warming
                warming = null
                warmingId = null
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
                    warmingId = id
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
                        warmingId = null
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
        if (!enabled) return
        val current: Pair<String, String>
        val oldRemove: (() -> Unit)?
        synchronized(lock) {
            if (activeToken == null) return
            oldRemove = remove
            remove = null
            warmingId = null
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
            if (id.isNotEmpty() && (ticket?.first ?: warmingId) != id) return@synchronized
            warming?.let(cleanups::add)
            warming = null
            warmingId = null
            warm = null
            ticket = null
            remove?.let(cleanups::add)
            remove = null
        }
        cleanups.forEach { it() }
    }

    fun stopAll() = stop("")

    @SuppressLint("MissingPermission")
    fun request(peer: String, message: String) {
        if (!enabled) return
        val parts = message.split('|')
        if (parts.size != 2) return
        val id = parts[0]
        if (!Protocol.isSafeId(id)) return
        val duration = parts[1].toLongOrNull()?.takeIf { it in 1L..MAX_DURATION_MS } ?: return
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
        const val GPS_REQUEST_PATH = Protocol.HELP_GPS_REQUEST
        const val GPS_PATH = Protocol.HELP_GPS
        private const val WARM_INTERVAL_MS = 1_000L
        private const val FIX_INTERVAL_MS = 1_500L
        private const val WARM_TIMEOUT_MS = 30_000L
        private const val ARM_TIMEOUT_MS = 70_000L
        private const val MAX_DURATION_MS = 65_000L
        private const val MAX_FIX_AGE_MS = 15_000L
        private const val MAX_ACCURACY_METERS = 500f
    }
}
