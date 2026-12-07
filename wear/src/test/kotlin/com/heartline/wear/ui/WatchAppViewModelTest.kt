// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui

import androidx.test.core.app.ApplicationProvider
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.Metric
import com.heartline.shared.nav.EntryLinks
import com.heartline.shared.nav.EntrySource
import com.heartline.shared.sync.LinkStage
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureResult
import com.heartline.shared.sync.MeasureStage
import com.heartline.shared.sync.MeasureState
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.link.WatchCommandBus
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.remote.RemoteMeasureCoordinator
import com.heartline.wear.ui.setup.GateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WatchAppViewModelTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val scope = TestScope(UnconfinedTestDispatcher())
    private var clock = 100_000L
    private lateinit var db: WatchDatabase
    private lateinit var bus: WatchCommandBus
    private val states = mutableListOf<MeasureState>()
    private val results = mutableListOf<MeasureResult>()
    private lateinit var coordinator: RemoteMeasureCoordinator
    private lateinit var vm: WatchAppViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        states.clear()
        results.clear()
        db = WatchDatabase.inMemory(context)
        bus = WatchCommandBus()
        coordinator = RemoteMeasureCoordinator({ states += it; true }, { results += it }, scope) { clock }
        vm = WatchAppViewModel(
            bus = bus,
            coordinator = coordinator,
            settingsStore = WatchSettingsStore(context),
            profiles = WatchProfileStore(context),
            records = WatchRecordStore(db.records(), context.filesDir, db.messages()),
            syncMonitoring = { _: MonitorSettings -> },
            now = { clock },
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun expiredNonExternalRouteIsDropped() {
        val expired = EntryLinks.stamp("remote/SPO2?session=s-old", clock - EntryLinks.MAX_LINK_AGE_MS - 1_000L)
        bus.post(expired)
        assertNull(vm.consumeReadyRoute(expired, GateState.Ready(offline = false)))
        assertNull(bus.pending.value)

        // Blocker check also drops expired routes without rejecting them.
        bus.post(expired)
        vm.handleGateBlocker(expired, GateState.PhoneProblem(LinkStage.NO_DEVICE))
        assertNull(bus.pending.value)
    }

    @Test
    fun notificationTaggedRouteNeverExpires() {
        val notifRoute = EntryLinks.tag(EntryLinks.stamp("remote/SPO2?session=s-notif", clock - 10 * 60_000L), EntrySource.NOTIFICATION)
        bus.post(notifRoute)
        assertEquals(PendingCommandAction.OpenRoute(notifRoute), vm.consumeReadyRoute(notifRoute, GateState.Ready(offline = false)))
        assertNull(bus.pending.value)
    }

    @Test
    fun finishedRemoteSessionIsDropped() {
        val link = RemoteMeasureLink(Metric.BLOOD_PRESSURE, "s-done")
        coordinator.reporter(link).finish(MeasureOutcome.OK)
        val route = link.route
        bus.post(route)
        assertNull(vm.consumeReadyRoute(route, GateState.Ready(offline = false)))
        assertNull(bus.pending.value)
    }

    @Test
    fun nonRemotePhoneRouteIsIgnoredWhileMeasuring() {
        coordinator.recording(true)
        bus.post("ecg")
        assertNull(vm.consumeReadyRoute("ecg", GateState.Ready(offline = false)))
        assertNull(bus.pending.value)
        coordinator.recording(false)
    }

    @Test
    fun freshRemoteSessionOpensWhenReady() {
        val fresh = EntryLinks.stamp("remote/HEART_RATE?session=s-fresh", clock - 5_000L)
        bus.post(fresh)
        assertEquals(PendingCommandAction.OpenRoute(fresh), vm.consumeReadyRoute(fresh, GateState.Ready(offline = false)))
        assertNull(bus.pending.value)
    }

    @Test
    fun activeLocalMeasurementRejectsRemoteWithBusyBeforeNavigation() {
        coordinator.recording(true)
        val link = RemoteMeasureLink(Metric.SPO2, "s-busy-local")
        val route = EntryLinks.stamp(link.route, clock)
        bus.post(route)
        assertNull(vm.consumeReadyRoute(route, GateState.Ready(offline = false)))
        assertNull(bus.pending.value)
        assertEquals(MeasureStage.REJECTED, states.single().stage)
        assertEquals(MeasureProblem.BUSY, states.single().reason)
        assertEquals(MeasureOutcome.FAILED, results.single().outcome)
        assertEquals(MeasureProblem.BUSY, results.single().problem)
        coordinator.recording(false)
    }

    @Test
    fun activeUncancelledRemoteSessionRejectsNewRemoteWithBusyBeforeNavigation() {
        val first = RemoteMeasureLink(Metric.SPO2, "s-active")
        coordinator.reporter(first)
        coordinator.recording(true, first.sessionId)
        val second = RemoteMeasureLink(Metric.HEART_RATE, "s-second")
        val route = EntryLinks.stamp(second.route, clock)
        bus.post(route)
        assertNull(vm.consumeReadyRoute(route, GateState.Ready(offline = false)))
        assertEquals(MeasureProblem.BUSY, results.single().problem)
        coordinator.recording(false, first.sessionId)
    }

    @Test
    fun cancelledRemoteSessionStillDisposingDoesNotBlockNewRemoteSession() {
        val first = RemoteMeasureLink(Metric.SPO2, "s-cancelling")
        coordinator.reporter(first)
        coordinator.recording(true, first.sessionId)
        coordinator.onCancel(first.sessionId)

        val second = RemoteMeasureLink(Metric.HEART_RATE, "s-next")
        val route = EntryLinks.stamp(second.route, clock)
        bus.post(route)
        assertEquals(PendingCommandAction.OpenRoute(route), vm.consumeReadyRoute(route, GateState.Ready(offline = false)))
        assertEquals(0, results.size)
        coordinator.recording(false, first.sessionId)
    }
}
