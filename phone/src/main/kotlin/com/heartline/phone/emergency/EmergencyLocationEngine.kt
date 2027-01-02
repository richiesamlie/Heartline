// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.annotation.VisibleForTesting
import kotlin.math.abs
import kotlin.math.ceil

internal fun Point.current(context: Context): Boolean = runCatching {
    usable(System.currentTimeMillis(), SystemClock.elapsedRealtime()) &&
        context.allowed(ACCESS_COARSE_LOCATION) &&
        (!precise || context.allowed(ACCESS_FINE_LOCATION)) &&
        LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java))
}.getOrDefault(false)

internal class EmergencyLocationEngine(private val app: Context) {
    @SuppressLint("MissingPermission")
    private fun samples(duration: Long): Flow<Point> = callbackFlow {
        val manager = app.getSystemService(LocationManager::class.java)
        if (manager == null || !app.allowed(ACCESS_COARSE_LOCATION) || !LocationManagerCompat.isLocationEnabled(manager)) {
            close()
            return@callbackFlow
        }
        val fine = app.allowed(ACCESS_FINE_LOCATION)
        val started = SystemClock.elapsedRealtime()
        val window = mutableListOf<Point>()
        var last: Location? = null
        var first = true
        fun accept(loc: Location) {
            val tick = SystemClock.elapsedRealtime()
            val time = loc.elapsedRealtimeNanos / 1_000_000L
            if (!isActive) return
            if (
                loc.latitude !in -90.0..90.0 ||
                loc.longitude !in -180.0..180.0 ||
                !loc.hasAccuracy() ||
                !(loc.accuracy > 0f && loc.accuracy <= 500f) ||
                time !in 1L..tick
            ) {
                return
            }
            val speed = if (loc.hasSpeed() && loc.hasSpeedAccuracy() && loc.speedAccuracyMetersPerSecond <= 5f) {
                loc.speed.toDouble()
            } else {
                0.0
            }
            val now = System.currentTimeMillis()
            val candidate = Point(
                coordinates = "${loc.latitude},${loc.longitude}",
                at = now - (tick - time),
                accuracy = ceil(loc.accuracy).toInt(),
                source = loc.provider ?: Point.SOURCE_PHONE,
                elapsed = time,
                speed = speed,
                precise = fine,
            )
            if (!candidate.usable(now, tick)) return
            // Don't trust a single implausible jump away from a recent accurate sample.
            val prior = last
            if (
                prior != null &&
                prior.accuracy <= 50f &&
                prior.elapsedRealtimeNanos / 1_000_000L >= started &&
                (prior.provider == LocationManager.GPS_PROVIDER || loc.provider != LocationManager.GPS_PROVIDER)
            ) {
                val dt = abs((loc.elapsedRealtimeNanos - prior.elapsedRealtimeNanos) / 1e9)
                if (dt <= 10.0 && prior.distanceTo(loc) > prior.accuracy + loc.accuracy + 100.0 * dt) return
            }
            if (prior == null || loc.elapsedRealtimeNanos > prior.elapsedRealtimeNanos) last = loc
            window.removeAll { !it.usable(now, tick) || (speed > 5.0 && time - (it.elapsed ?: time) > 5_000L) }
            window.add(candidate)
            if (window.size > 64) window.removeAt(0)
            val best = window.bestFix(now, tick) ?: return
            if (first) {
                HLog.i("Heartline/Emergency", "First fix after ${tick - started} ms, ${locationQuality(best.accuracy).logName}")
                first = false
            }
            trySend(best)
        }
        val main = Looper.getMainLooper()
        val listener = object : LocationListenerCompat {
            override fun onLocationChanged(location: Location) = accept(location)
        }
        val providers = runCatching { manager.getProviders(true) }
            .getOrDefault(emptyList())
            .filter { it in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused") }
        HLog.i("Heartline/Emergency", "Location session: precise=$fine, providers=${providers.joinToString()}")
        val req = LocationRequestCompat.Builder(1_000L)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setDurationMillis(duration)
            .build()
        for (provider in providers) {
            runCatching {
                LocationManagerCompat.requestLocationUpdates(manager, provider, req, listener, main)
                manager.getLastKnownLocation(provider)?.let(::accept)
            }
        }
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) = result.locations.forEach(::accept)
        }
        val fused = runCatching {
            val client = LocationServices.getFusedLocationProviderClient(app)
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
                .setMaxUpdateAgeMillis(0L)
                .setDurationMillis(duration)
                .setWaitForAccurateLocation(true)
                .build()
            client.requestLocationUpdates(request, callback, main).addOnFailureListener {
                HLog.i("Heartline/Emergency", "Google location unavailable, using Android providers")
            }
            client
        }.getOrNull()
        awaitClose {
            runCatching { manager.removeUpdates(listener) }
            runCatching { fused?.removeLocationUpdates(callback) }
        }
    }.flowOn(Dispatchers.Main.immediate)

    suspend fun track(ms: Long, foreground: Boolean = false, onPoint: (Point) -> Unit) {
        val manager = app.getSystemService(LocationManager::class.java)
        if (ms <= 0L || manager == null || !app.allowed(ACCESS_COARSE_LOCATION) || !LocationManagerCompat.isLocationEnabled(manager)) return
        val useForeground = foreground && BuildConfig.DIRECT_SMS
        val started = useForeground && LocationSessionService.acquire(app)
        if (useForeground && !started) HLog.i("Heartline/Emergency", "Foreground location restricted by Android")
        try {
            withTimeoutOrNull(ms) {
                samples(ms).collect {
                    if (it.current(app)) onPoint(it)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HLog.w("Heartline/Emergency", "Location unavailable, keeping SMS active")
        } finally {
            if (started) LocationSessionService.release(app)
        }
    }

    suspend fun acquire(seed: Point? = null, wait: Long = 4_500L): Point? {
        var best = seed?.takeIf { it.current(app) }
        if (wait > 0L) {
            coroutineScope {
                launch {
                    track(wait) {
                        val now = System.currentTimeMillis()
                        val tick = SystemClock.elapsedRealtime()
                        best = listOfNotNull(best, it).bestFix(now, tick)
                        val candidate = best
                        if (candidate != null && candidate.accuracy <= 15 && candidate.age(now, tick) in 0L..15_000L) {
                            cancel()
                        }
                    }
                }
            }
        }
        return best?.takeIf { it.current(app) }
    }
}

/** Short-lived location foreground service used strictly during opted-in emergency countdown/refinement on direct-SMS builds. */
class LocationSessionService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BuildConfig.DIRECT_SMS || (!allowed(ACCESS_COARSE_LOCATION) && !allowed(ACCESS_FINE_LOCATION))) {
            synchronized(stateLock) {
                inForeground = false
                pendingStop = false
                startRequested = false
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val startedFg = runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    EMERGENCY_CHANNEL,
                    getString(R.string.emergency_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            val notification = NotificationCompat.Builder(this, EMERGENCY_CHANNEL)
                .setSmallIcon(R.drawable.ic_heart)
                .setContentTitle(getString(R.string.emergency_location_service_title))
                .setSilent(true)
                .setLocalOnly(true)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .build()
            val fgsType = if (Build.VERSION.SDK_INT >= 29) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(this, LOCATION_SERVICE_NOTIFICATION_ID, notification, fgsType)
        }.onFailure {
            HLog.w("Heartline/Emergency", "Location foreground service unavailable: ${it.javaClass.simpleName}")
        }.isSuccess
        val shouldStop = synchronized(stateLock) {
            if (startedFg) {
                inForeground = true
                val stop = activeSessions == 0 || pendingStop
                if (stop) {
                    pendingStop = false
                    inForeground = false
                    startRequested = false
                }
                stop
            } else {
                inForeground = false
                pendingStop = false
                startRequested = false
                true
            }
        }
        if (shouldStop) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            inForeground = false
            pendingStop = false
            startRequested = false
        }
        super.onDestroy()
    }

    companion object {
        private const val LOCATION_SERVICE_NOTIFICATION_ID = 7209
        private val lifecycleLock = Any()
        private val stateLock = Any()
        private var activeSessions = 0
        private var inForeground = false
        private var pendingStop = false
        private var startRequested = false

        internal fun acquire(app: Context): Boolean = synchronized(lifecycleLock) {
            val alreadyStarted = synchronized(stateLock) {
                if (startRequested) {
                    pendingStop = false
                    activeSessions++
                    true
                } else {
                    false
                }
            }
            if (alreadyStarted) return@synchronized true
            val started = runCatching {
                app.startForegroundService(Intent(app, LocationSessionService::class.java)) != null
            }.getOrDefault(false)
            if (started) {
                synchronized(stateLock) {
                    startRequested = true
                    pendingStop = false
                    activeSessions++
                }
            }
            started
        }

        internal fun release(app: Context) = synchronized(lifecycleLock) {
            val shouldStopService = synchronized(stateLock) {
                activeSessions = (activeSessions - 1).coerceAtLeast(0)
                if (activeSessions > 0) {
                    false
                } else if (inForeground) {
                    pendingStop = false
                    startRequested = false
                    inForeground = false
                    true
                } else if (startRequested) {
                    pendingStop = true
                    false
                } else {
                    pendingStop = false
                    false
                }
            }
            if (shouldStopService) {
                runCatching { app.stopService(Intent(app, LocationSessionService::class.java)) }
            }
        }

        @VisibleForTesting
        internal fun resetForTest() {
            synchronized(lifecycleLock) {
                synchronized(stateLock) {
                    activeSessions = 0
                    inForeground = false
                    pendingStop = false
                    startRequested = false
                }
            }
        }
    }
}
