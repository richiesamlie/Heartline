// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.heartline.datalayer.DeepLinks
import com.heartline.wear.link.WatchCommandBus
import com.heartline.wear.nav.WatchRoutes
import com.heartline.wear.sensor.GatewayState
import com.heartline.wear.sensor.SensorGateway
import com.heartline.wear.sensor.SensorProblem
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * The phone's "start a measurement" link reaching an activity the system had stopped and now
 * recreates: the route must reach the app, and the old launch intent must not open again.
 */
@RunWith(RobolectricTestRunner::class)
class MainActivityRouteTest {
    private val bus = WatchCommandBus()
    private val route = "remote/HEART_RATE?session=s1"

    @Before
    fun setUp() {
        WatchOpenAuthorizer.clear()
        startKoin { modules(module { single { bus } }) }
    }

    @After
    fun tearDown() {
        WatchOpenAuthorizer.clear()
        stopKoin()
    }

    private fun link(route: String) = Intent(Intent.ACTION_VIEW, Uri.parse(DeepLinks.watch(route)))

    @Test fun aRecreatedActivityStillOpensThePhonesRequest() {
        WatchOpenAuthorizer.authorize(route)
        Robolectric.buildActivity(MainActivity::class.java, link(route)).create(Bundle())
        assertEquals(route, bus.pending.value)
    }

    @Test fun theRequestThatLaunchedItIsNotOpenedAgainOnRecreation() {
        WatchOpenAuthorizer.authorize(route)
        val saved = Bundle().apply { putString("handled_route", route) }
        Robolectric.buildActivity(MainActivity::class.java, link(route)).create(saved)
        assertNull(bus.pending.value)
    }

    @Test fun aNewRequestReachesARunningActivity() {
        WatchOpenAuthorizer.authorize(route)
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create()
        assertNull(bus.pending.value)
        controller.newIntent(link(route))
        assertEquals(route, bus.pending.value)
    }

    @Test fun unauthorizedSensorDeepLinksAreRejected() {
        Robolectric.buildActivity(MainActivity::class.java, link("remote/HEART_RATE?session=evil")).create()
        assertNull(bus.pending.value)
        Robolectric.buildActivity(MainActivity::class.java, link(WatchRoutes.BLOOD_PRESSURE)).create()
        assertNull(bus.pending.value)
    }

    @Test fun externalExtraRouteIsIgnored() {
        val forged = Intent(Intent.ACTION_MAIN).putExtra(MainActivity.EXTRA_ROUTE, WatchRoutes.ECG)
        Robolectric.buildActivity(MainActivity::class.java, forged).create()
        assertNull(bus.pending.value)
    }

    @Test fun passiveExternalDeepLinksAreAccepted() {
        Robolectric.buildActivity(MainActivity::class.java, link(WatchRoutes.HISTORY)).create()
        assertEquals(WatchRoutes.HISTORY, bus.pending.value)
        Robolectric.buildActivity(MainActivity::class.java, link(WatchRoutes.SLEEP)).create()
        assertEquals(WatchRoutes.SLEEP, bus.pending.value)
    }

    @Test fun internalEntryForwardsRouteViaSingleUseNonce() {
        val entryIntent = Intent().putExtra(WatchRoutes.EXTRA_ROUTE, WatchRoutes.ECG)
        val entryController = Robolectric.buildActivity(WatchInternalEntryActivity::class.java, entryIntent).create()
        val forwarded = org.robolectric.Shadows.shadowOf(entryController.get()).nextStartedActivity
        val nonce = forwarded.getStringExtra(WatchRoutes.EXTRA_INTERNAL_NONCE)
        Robolectric.buildActivity(MainActivity::class.java, forwarded).create()
        assertEquals(WatchRoutes.ECG, bus.pending.value)
        assertNull(WatchInternalLaunchBridge.consume(nonce))
    }

    @Test fun externalRoutesAllowBreathingScreen() {
        assertTrue(WatchRoutes.isExternal(WatchRoutes.BREATHE))
        assertTrue(WatchRoutes.isExternal(WatchRoutes.alert("abc-123_4:5.6")))
        assertFalse(WatchRoutes.isExternal("alerts/bad/path"))
    }

    @Test fun externalQuickRoutesRejectUnsupportedMetrics() {
        assertFalse(WatchRoutes.isExternal("quick/ECG"))
        assertFalse(WatchRoutes.isExternal("quick/BLOOD_PRESSURE"))
        assertFalse(WatchRoutes.isExternal("quick/HEART_RATE"))
        assertTrue(WatchRoutes.isExternal("quick/SPO2"))
        assertTrue(WatchRoutes.isExternal("quick/SKIN_TEMPERATURE"))
        assertTrue(WatchRoutes.isExternal("quick/BODY_COMPOSITION"))
        assertTrue(WatchRoutes.isExternal("quick/STRESS"))
    }

    @Test fun recentsLaunchFlagIgnoresStaleRoute() {
        WatchOpenAuthorizer.authorize(route)
        val recents = link(route).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val controller = Robolectric.buildActivity(MainActivity::class.java, recents).create()
        assertNull(bus.pending.value)
        controller.newIntent(recents)
        assertNull(bus.pending.value)
    }

    @Test fun resumeAndPauseNotifySensorGatewayForegroundState() {
        val transitions = mutableListOf<Boolean>()
        stopKoin()
        startKoin {
            modules(
                module {
                    single { bus }
                    single<SensorGateway> {
                        object : SensorGateway {
                            override val state = MutableStateFlow<GatewayState>(GatewayState.Disconnected)
                            override fun connect() = Unit
                            override fun disconnect() = Unit
                            override fun resolve(activity: android.app.Activity) = Unit
                            override suspend fun probeHealth(): SensorProblem? = null
                            override fun onForegroundChanged(foreground: Boolean) {
                                transitions += foreground
                            }
                        }
                    }
                },
            )
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create().resume()
        assertEquals(listOf(true), transitions)
        controller.pause()
        assertEquals(listOf(true, false), transitions)
    }
}
