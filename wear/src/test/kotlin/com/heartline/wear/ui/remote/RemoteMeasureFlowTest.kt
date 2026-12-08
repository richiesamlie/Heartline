// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.remote

import android.app.Application
import android.os.Build
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.heartline.shared.hr.HrSample
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.shared.sync.MeasureResult
import com.heartline.shared.sync.MeasureStage
import com.heartline.shared.sync.MeasureState
import com.heartline.wear.bp.BpSessionRunner
import com.heartline.wear.bp.WatchBpStore
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.remote.RemoteMeasureCoordinator
import com.heartline.wear.sensor.HrSource
import com.heartline.wear.sensor.PpgChunk
import com.heartline.wear.sensor.PpgSource
import com.heartline.wear.sensor.QuickEvent
import com.heartline.wear.sensor.QuickSource
import com.heartline.wear.ui.bp.BpFlow
import com.heartline.wear.ui.bp.BpMeasureViewModel
import com.heartline.wear.ui.heart.HeartRateCheckViewModel
import com.heartline.wear.ui.quick.QuickFlow
import com.heartline.wear.ui.quick.QuickMeasureViewModel
import com.heartline.wear.ui.theme.HeartlineWearTheme
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w227dp-h227dp-round-xhdpi")
class RemoteMeasureFlowTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var db: WatchDatabase
    private lateinit var coordScope: TestScope
    private lateinit var coordinator: RemoteMeasureCoordinator
    private lateinit var settingsStore: WatchSettingsStore
    private lateinit var profileStore: WatchProfileStore
    private lateinit var recordStore: WatchRecordStore
    private lateinit var bpStore: WatchBpStore
    private val states: MutableList<MeasureState> = Collections.synchronizedList(mutableListOf())
    private val results: MutableList<MeasureResult> = Collections.synchronizedList(mutableListOf())
    private val bpSyncCount = AtomicInteger(0)

    private val silentHr = object : HrSource {
        override fun stream() = flow<HrSample> { awaitCancellation() }
    }

    private val silentSpo2 = object : QuickSource {
        override val metric = Metric.SPO2
        override val kind = RecordKind.SPO2
        override val seconds = 30

        override fun measure(profile: UserProfile?) = flow<QuickEvent> { awaitCancellation() }
    }

    private val silentPpg = object : PpgSource {
        override fun stream() = flow<PpgChunk> { awaitCancellation() }
    }

    @Before
    fun setUp() {
        stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val perms = (
            PermissionPolicy.permissionsFor(Metric.SPO2, Build.VERSION.SDK_INT) +
                PermissionPolicy.permissionsFor(Metric.BLOOD_PRESSURE, Build.VERSION.SDK_INT)
            ).distinct().toTypedArray()
        shadowOf(app).grantPermissions(*perms)

        states.clear()
        results.clear()
        bpSyncCount.set(0)
        coordScope = TestScope(UnconfinedTestDispatcher())
        coordinator = RemoteMeasureCoordinator(
            sendState = {
                states += it
                true
            },
            sendResult = { results += it },
            scope = coordScope,
        )
        db = WatchDatabase.inMemory(app)
        settingsStore = WatchSettingsStore(app)
        profileStore = WatchProfileStore(app)
        recordStore = WatchRecordStore(
            db.records(),
            File(app.cacheDir, "remote-flow-test").apply { deleteRecursively() },
            db.messages(),
        )
        bpStore = WatchBpStore(app)

        startKoin {
            modules(
                module {
                    viewModel { RemoteMeasureViewModel(coordinator, settingsStore) }
                    viewModel { HeartRateCheckViewModel(silentHr, recordStore, sync = {}, coordinator = coordinator) }
                    viewModel {
                        QuickMeasureViewModel(
                            silentSpo2,
                            profileStore,
                            recordStore,
                            sync = {},
                            settingsStore = settingsStore,
                            coordinator = coordinator,
                        )
                    }
                    viewModel {
                        BpMeasureViewModel(
                            runner = BpSessionRunner(
                                source = silentPpg,
                                bpStore = bpStore,
                                records = recordStore,
                                sync = { bpSyncCount.incrementAndGet() },
                            ),
                            settingsStore = settingsStore,
                            coordinator = coordinator,
                        )
                    }
                },
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        coordScope.cancel()
        db.close()
    }

    private fun advance(ms: Long = 100L) {
        compose.mainClock.advanceTimeBy(ms)
    }

    @Test
    fun heartRateRemoteFlowKeepsReporterAliveAcrossRecompositionAndCancelsOnlyOnExit() {
        compose.mainClock.autoAdvance = false
        var show by mutableStateOf(true)
        var ticks by mutableIntStateOf(0)
        var exited = false

        compose.setContent {
            HeartlineWearTheme {
                if (show) {
                    @Suppress("UNUSED_EXPRESSION")
                    ticks
                    RemoteMeasureFlow(RemoteMeasureLink(Metric.HEART_RATE, "hr-s1"), onExit = { exited = true })
                }
            }
        }
        advance()

        assertTrue("unexpected results: $results", results.isEmpty())
        assertTrue(states.any { it.sessionId == "hr-s1" && it.stage == MeasureStage.ACCEPTED })
        assertTrue(coordinator.isOpen("hr-s1"))
        assertTrue(coordinator.busy)
        assertFalse(coordinator.isBusyFor("hr-s1"))
        assertTrue(coordinator.isBusyFor("other"))

        ticks++
        advance()

        assertTrue("recomposition must not cancel session: $results", results.isEmpty())
        assertTrue(coordinator.isOpen("hr-s1"))
        assertTrue(coordinator.busy)

        show = false
        advance()

        assertFalse(exited)
        val ended = results.single()
        assertEquals("hr-s1", ended.sessionId)
        assertEquals(MeasureOutcome.CANCELLED, ended.outcome)
        assertEquals(MeasureProblem.WATCH_LEFT, ended.problem)
        assertFalse(coordinator.busy)
    }

    @Test
    fun quickRemoteFlowKeepsReporterAliveAndSendsAcceptedWithoutWatchLeft() {
        compose.mainClock.autoAdvance = false
        var show by mutableStateOf(true)

        compose.setContent {
            HeartlineWearTheme {
                if (show) {
                    RemoteMeasureFlow(RemoteMeasureLink(Metric.SPO2, "spo2-s1"), onExit = {})
                }
            }
        }
        advance()

        assertTrue("unexpected results: $results", results.isEmpty())
        assertTrue(states.any { it.sessionId == "spo2-s1" && it.stage == MeasureStage.ACCEPTED })
        assertTrue(coordinator.isOpen("spo2-s1"))
        assertTrue(coordinator.busy)
        assertFalse(coordinator.isBusyFor("spo2-s1"))

        show = false
        advance()

        val ended = results.single()
        assertEquals("spo2-s1", ended.sessionId)
        assertEquals(MeasureOutcome.CANCELLED, ended.outcome)
        assertEquals(MeasureProblem.WATCH_LEFT, ended.problem)
        assertFalse(coordinator.busy)
    }

    @Test
    fun bpRemoteFlowKeepsReporterAliveAndSendsAcceptedWithoutWatchLeft() {
        compose.mainClock.autoAdvance = false
        var show by mutableStateOf(true)

        compose.setContent {
            HeartlineWearTheme {
                if (show) {
                    RemoteMeasureFlow(
                        RemoteMeasureLink(Metric.BLOOD_PRESSURE, "bp-s1", round = 1, captureId = "cap-1"),
                        onExit = {},
                    )
                }
            }
        }
        advance()

        assertTrue("unexpected results: $results", results.isEmpty())
        assertTrue(states.any { it.sessionId == "bp-s1" && it.stage == MeasureStage.ACCEPTED })
        assertTrue(coordinator.isOpen("bp-s1"))
        assertTrue(coordinator.busy)
        assertFalse(coordinator.isBusyFor("bp-s1"))

        show = false
        advance()

        val ended = results.single()
        assertEquals("bp-s1", ended.sessionId)
        assertEquals(MeasureOutcome.CANCELLED, ended.outcome)
        assertEquals(MeasureProblem.WATCH_LEFT, ended.problem)
        assertFalse(coordinator.busy)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (bpSyncCount.get() == 0 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("BP cancellation cleanup did not finish", bpSyncCount.get() > 0)
    }

    @Test
    fun finishedRemoteReporterDoesNotStartOrphanedMeasurement() {
        compose.mainClock.autoAdvance = false
        val hrLink = RemoteMeasureLink(Metric.HEART_RATE, "finished-hr")
        val remoteVm = RemoteMeasureViewModel(coordinator, settingsStore)
        remoteVm.acquireReporter(hrLink).finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
        val spo2Reporter = coordinator.reporter(RemoteMeasureLink(Metric.SPO2, "finished-spo2")).apply {
            finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
        }
        val bpLink = RemoteMeasureLink(Metric.BLOOD_PRESSURE, "finished-bp", round = 1, captureId = "cap-2")
        val bpReporter = coordinator.reporter(bpLink).apply {
            finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
        }
        states.clear()
        var show by mutableStateOf(true)
        var hrExited = false
        var spo2Exited = false
        var bpExited = false

        compose.setContent {
            HeartlineWearTheme {
                if (show) {
                    RemoteMeasureFlow(hrLink, onExit = { hrExited = true }, remoteVm = remoteVm)
                    QuickFlow(Metric.SPO2, onExit = { spo2Exited = true }, remote = spo2Reporter)
                    BpFlow(onExit = { bpExited = true }, calibrationSession = true, remote = bpReporter)
                }
            }
        }
        advance()

        assertTrue(hrExited)
        assertTrue(spo2Exited)
        assertTrue(bpExited)
        assertFalse(coordinator.busy)
        assertTrue(states.none { it.stage == MeasureStage.ACCEPTED })

        show = false
        advance()
    }
}
