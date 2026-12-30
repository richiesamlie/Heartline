// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.heartline.datalayer.DeepLinks
import com.heartline.shared.diag.LogOffload
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.WatchSyncEngine
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.di.APP_SCOPE
import com.heartline.wear.link.WatchCommandBus
import com.heartline.wear.nav.WatchRoutes
import com.heartline.wear.sensor.GatewayState
import com.heartline.wear.sensor.SensorGateway
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.sync.SyncWorker
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf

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

    @Test fun resumeFlushesPendingOutboxAndCancelsDeferredSync() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val db = WatchDatabase.inMemory(context)
        val root = File(context.cacheDir, "main-activity-sync-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val store = WatchRecordStore(db.records(), root, db.messages())
        val (watchSide, _) = InMemoryTransport.pair()
        val engine = WatchSyncEngine(watchSide, store)
        val offload = LogOffload(pending = { emptyList() }, send = { _, _ -> true })
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val wm = WorkManager.getInstance(context)
        SyncWorker.ackWaitMs = 100L
        try {
            stopKoin()
            startKoin {
                modules(
                    module {
                        single { bus }
                        single { store }
                        single { engine }
                        single { offload }
                        single(APP_SCOPE) { appScope }
                    },
                )
            }

            // Empty outbox does not enqueue SyncWorker on resume.
            Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create().resume()
            Thread.sleep(150)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(wm.getWorkInfosForUniqueWork(SyncWorker.NAME).get().isEmpty())

            // Pending outbox cancels deferred sync and enqueues immediate SyncWorker on resume.
            runBlocking { store.enqueueMessage("m-1", "/hl/v1/hr/batch", byteArrayOf(1, 2, 3)) }
            SyncWorker.enqueueDeferred(context, delayMs = 600_000L)
            assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfosForUniqueWork(SyncWorker.DEFERRED_NAME).get().single().state)

            Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create().resume()
            val deadline = System.currentTimeMillis() + 2_000L
            while (wm.getWorkInfosForUniqueWork(SyncWorker.NAME).get().isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            shadowOf(Looper.getMainLooper()).idle()
            val deferred = wm.getWorkInfosForUniqueWork(SyncWorker.DEFERRED_NAME).get()
            assertTrue(deferred.isEmpty() || deferred.single().state == WorkInfo.State.CANCELLED)
            val immediate = wm.getWorkInfosForUniqueWork(SyncWorker.NAME).get()
            assertEquals(1, immediate.size)
            assertTrue(
                "Unexpected SyncWorker state: ${immediate.single().state}",
                immediate.single().state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.SUCCEEDED),
            )
            // Drain any in-flight SyncWorker before closing test WorkDatabase.
            val finishDeadline = System.currentTimeMillis() + 5_000L
            while (wm.getWorkInfosForUniqueWork(SyncWorker.NAME).get().any { !it.state.isFinished } && System.currentTimeMillis() < finishDeadline) {
                Thread.sleep(20)
            }
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            SyncWorker.ackWaitMs = 2_000L
            appScope.cancel()
            db.close()
            root.deleteRecursively()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}
