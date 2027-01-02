// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EmergencyLocationEngineTest {
    @Before
    fun setUp() {
        LocationSessionService.resetForTest()
    }

    @After
    fun tearDown() {
        LocationSessionService.resetForTest()
    }

    @Test
    fun trackDoesNotAcquireForegroundServiceWhenLocationServicesAreOff() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(false)

        EmergencyLocationEngine(app).track(ms = 200L, foreground = true) {}

        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun locationSessionServiceRefCountsAndHandlesRapidReleaseBeforeStart() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)

        // Overlapping acquires only start the service once; release stops only after final caller releases.
        assertTrue(LocationSessionService.acquire(app))
        assertNotNull(shadowOf(app).nextStartedService)
        assertTrue(LocationSessionService.acquire(app))
        assertNull(shadowOf(app).nextStartedService)

        val controller = Robolectric.buildService(LocationSessionService::class.java).create()
        controller.startCommand(0, 1)
        val service = controller.get()
        assertFalse(shadowOf(service).isStoppedBySelf)

        LocationSessionService.release(app)
        assertNull(shadowOf(app).nextStoppedService)

        LocationSessionService.release(app)
        assertNotNull(shadowOf(app).nextStoppedService)

        // Rapid release before onStartCommand defers stop until after startForeground runs.
        LocationSessionService.resetForTest()
        assertTrue(LocationSessionService.acquire(app))
        assertNotNull(shadowOf(app).nextStartedService)
        LocationSessionService.release(app)
        assertNull(shadowOf(app).nextStoppedService)

        val rapidController = Robolectric.buildService(LocationSessionService::class.java).create()
        rapidController.startCommand(0, 2)
        val rapidService = rapidController.get()
        assertNotNull(shadowOf(rapidService).lastForegroundNotification)
        assertTrue(shadowOf(rapidService).isStoppedBySelf)
    }

    @Test
    fun jumpFilterUsesAbsDtAndAllowsGpsToOverrideNonGpsPrior() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        val shadowManager = shadowOf(manager)
        shadowManager.setLocationEnabled(true)
        shadowManager.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)

        val received = mutableListOf<Point>()
        val engine = EmergencyLocationEngine(app)
        // Advance clock after track() starts so fixes fall between started and tick.
        val baseElapsedNanos = android.os.SystemClock.elapsedRealtimeNanos()
        fun loc(provider: String, lat: Double, lon: Double, accuracy: Float, offsetMs: Long) = Location(provider).apply {
            latitude = lat
            longitude = lon
            this.accuracy = accuracy
            elapsedRealtimeNanos = baseElapsedNanos + offsetMs * 1_000_000L
        }

        val job = launch(Dispatchers.Main.immediate) {
            engine.track(ms = 3_000L, foreground = false) { received += it }
        }
        shadowOf(Looper.getMainLooper()).idle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))

        // Seed accurate network fix at (0, 0) after session start.
        shadowManager.simulateLocation(loc(LocationManager.NETWORK_PROVIDER, 0.0, 0.0, 20f, 50L))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("initial network fix should be accepted: $received", received.any { it.coordinates == "0.0,0.0" })

        // An out-of-order network jump (negative dt) far away must be rejected by abs(dt).
        shadowManager.simulateLocation(loc(LocationManager.NETWORK_PROVIDER, 1.0, 1.0, 20f, 10L))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("out-of-order network jump should be rejected: $received", received.none { it.coordinates == "1.0,1.0" })

        // A real GPS fix far away must NOT be blocked by the non-GPS prior fix.
        shadowManager.simulateLocation(loc(LocationManager.GPS_PROVIDER, 1.0, 1.0, 8f, 60L))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "GPS fix should not be rejected by non-GPS prior: $received",
            received.any { it.coordinates == "1.0,1.0" && it.source == LocationManager.GPS_PROVIDER },
        )

        job.cancel()
        assertEquals(LocationManager.GPS_PROVIDER, received.last().source)
    }

    @Test
    fun serializedLifecyclePreventsReleaseTeardownRaceAndFailedStartFalseSuccess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)

        // (a) Failed startForegroundService() must never let a concurrent acquire() falsely return true.
        val firstStartEntered = java.util.concurrent.CountDownLatch(1)
        val allowFirstStartFail = java.util.concurrent.CountDownLatch(1)
        val startCount = java.util.concurrent.atomic.AtomicInteger(0)
        val failFirstContext = object : android.content.ContextWrapper(app) {
            override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? {
                val n = startCount.incrementAndGet()
                return if (n == 1) {
                    firstStartEntered.countDown()
                    allowFirstStartFail.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    null
                } else {
                    android.content.ComponentName(app, LocationSessionService::class.java)
                }
            }
        }
        val firstResult = java.util.concurrent.atomic.AtomicBoolean(true)
        val secondResult = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstThread = Thread { firstResult.set(LocationSessionService.acquire(failFirstContext)) }
        val secondThread = Thread { secondResult.set(LocationSessionService.acquire(failFirstContext)) }
        firstThread.start()
        assertTrue(firstStartEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        secondThread.start()
        Thread.sleep(50L)
        allowFirstStartFail.countDown()
        firstThread.join(5_000)
        secondThread.join(5_000)
        assertFalse(firstResult.get())
        assertTrue(secondResult.get())
        assertEquals(2, startCount.get())

        // (b) release() at 1->0 finishes stopService() before a new acquire() calls startForegroundService().
        LocationSessionService.resetForTest()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stopEntered = java.util.concurrent.CountDownLatch(1)
        val allowStopFinish = java.util.concurrent.CountDownLatch(1)
        val raceContext = object : android.content.ContextWrapper(app) {
            override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? {
                events += "start"
                return android.content.ComponentName(app, LocationSessionService::class.java)
            }

            override fun stopService(name: android.content.Intent?): Boolean {
                events += "stop-enter"
                stopEntered.countDown()
                allowStopFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                events += "stop-exit"
                return true
            }
        }
        assertTrue(LocationSessionService.acquire(raceContext))
        val controller = Robolectric.buildService(LocationSessionService::class.java).create()
        controller.startCommand(0, 1)
        events.clear()

        val releaseThread = Thread { LocationSessionService.release(raceContext) }
        val reacquireThread = Thread { assertTrue(LocationSessionService.acquire(raceContext)) }
        releaseThread.start()
        assertTrue(stopEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        reacquireThread.start()
        Thread.sleep(50L)
        assertEquals(listOf("stop-enter"), events.toList())
        allowStopFinish.countDown()
        releaseThread.join(5_000)
        reacquireThread.join(5_000)
        assertEquals(listOf("stop-enter", "stop-exit", "start"), events.toList())
    }
}
