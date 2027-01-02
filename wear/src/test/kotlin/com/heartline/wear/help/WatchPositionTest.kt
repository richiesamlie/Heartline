// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.help

import android.Manifest
import android.app.Activity
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WatchPositionTest {
    @Suppress("DEPRECATION")
    @Test
    fun watchPositionValidatesFixesAndReleasesListenerOnDetachOrStop() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        val shadowManager = shadowOf(manager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)

        var elapsedMs = 100_000L
        val wallMs = 1_700_000_000_000L
        val sent = mutableListOf<Pair<String, String>>()
        val position = WatchPosition(
            context = app,
            sendFix = { peer, payload -> sent += peer to payload.decodeToString() },
            clockElapsedMs = { elapsedMs },
            clockWallMs = { wallMs },
        )

        val token = Any()
        position.attach(token)
        position.arm("req-1", "phone-1")

        // Mismatched peer does not register a listener.
        position.request("phone-other", "req-1|30000")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowManager.locationUpdateListeners.isEmpty())

        // Matching peer registers a single GPS listener.
        position.request("phone-1", "req-1|30000")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, shadowManager.locationUpdateListeners.size)

        fun loc(
            provider: String = LocationManager.GPS_PROVIDER,
            lat: Double = -6.2088,
            lon: Double = 106.8456,
            accuracy: Float = 11.2f,
            ageMs: Long = 1_000L,
        ) = Location(provider).apply {
            latitude = lat
            longitude = lon
            this.accuracy = accuracy
            elapsedRealtimeNanos = (elapsedMs - ageMs) * 1_000_000L
        }

        fun emit(location: Location) {
            shadowManager.simulateLocation(location)
            shadowOf(Looper.getMainLooper()).idle()
            elapsedMs += 5_000L
        }

        // Reject non-GPS, stale, inaccurate, zero-accuracy, non-finite, and future-timestamped fixes.
        emit(loc(provider = LocationManager.NETWORK_PROVIDER))
        emit(loc(ageMs = 15_001L))
        elapsedMs += 20_000L
        emit(loc(accuracy = 501f))
        emit(loc(accuracy = 0f))
        emit(loc(lat = Double.NaN))
        emit(loc(lon = Double.POSITIVE_INFINITY))
        emit(loc(ageMs = -1L))
        assertTrue(sent.isEmpty())

        // Valid GPS fix is encoded with rounded-up integer accuracy.
        val expectedWallAt = wallMs - 1_000L
        emit(loc(ageMs = 1_000L))
        assertEquals(1, sent.size)
        assertEquals("phone-1", sent.first().first)
        assertEquals("req-1|$expectedWallAt|-6.2088|106.8456|12", sent.first().second)

        // Detach with a mismatched token is ignored; matching token removes the listener.
        position.detach(Any(), "req-1")
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.detach(token, "req-1")
        assertTrue(shadowManager.locationUpdateListeners.isEmpty())

        // Re-arming and calling stop(id) also clears the listener cleanly.
        position.attach(token)
        position.arm("req-2", "phone-1")
        position.request("phone-1", "req-2|30000")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("req-other")
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("req-2")
        // stop("other") must preserve active warming listener for a different session.
        position.arm("req-3", "phone-1")
        position.prepare()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("other")
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("req-3")
        assertTrue(shadowManager.locationUpdateListeners.isEmpty())

        // request() rejects delimiterless payloads, extra segments, and unsafe IDs.
        position.arm("req-4", "phone-1")
        position.request("phone-1", "req-4")
        position.request("phone-1", "req-4|30000|extra")
        position.request("phone-1", "../bad|30000")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowManager.locationUpdateListeners.isEmpty())
        position.stopAll()

        // Unarmed prepare(id) ignores stop("other") and cleans up on stop(id).
        position.prepare("req-a")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("other")
        assertEquals(1, shadowManager.locationUpdateListeners.size)
        position.stop("req-a")
        assertTrue(shadowManager.locationUpdateListeners.isEmpty())
    }

    @Test
    fun watchHelpStoreStopsGpsOnTerminalCodesAndClear() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val stopped = mutableListOf<String>()
        val store = WatchHelpStore(app, Activity::class.java, onStopGps = { stopped += it })
        store.clear()
        assertEquals(listOf(""), stopped)
        stopped.clear()

        store.receive("end|id-1|Submitting|1")
        store.receive("end|id-1|Sent|3")
        assertTrue(stopped.isEmpty())

        val expectedStopCodes = listOf(
            "Cancelled",
            "Expired",
            "Failed",
            "Unavailable",
            "Replaced by SOS",
            "Confirm on phone",
            "Too late",
            "Practice complete",
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Already requested",
            "Off",
        )
        expectedStopCodes.forEachIndexed { i, code ->
            store.receive("end|stop-$i|$code|5")
        }
        assertEquals(expectedStopCodes.indices.map { "stop-$it" }, stopped)

        stopped.clear()
        store.clearHistory()
        assertEquals(listOf(""), stopped)
    }
}
