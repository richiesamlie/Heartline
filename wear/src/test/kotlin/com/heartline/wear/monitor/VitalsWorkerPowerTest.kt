// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrSample
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.Sex
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sensor.PermissionPolicy
import com.heartline.shared.sync.Protocol
import com.heartline.shared.vitals.Spo2Outcome
import com.heartline.wear.data.WatchDatabase
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.quick.QuickSources
import com.heartline.wear.quick.WatchProfileStore
import com.heartline.wear.remote.RemoteMeasureCoordinator
import com.heartline.wear.sensor.HrSource
import com.heartline.wear.sensor.QuickEvent
import com.heartline.wear.sensor.QuickHint
import com.heartline.wear.sensor.QuickSource
import com.heartline.wear.sensor.SyncScheduler
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class VitalsWorkerPowerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WatchDatabase
    private lateinit var store: WatchSettingsStore
    private lateinit var recordStore: WatchRecordStore
    private var fakeNowMs = 1_800_000_000_000L
    private var quickStreams = 0
    private val spo2Script = ArrayDeque<QuickEvent>()
    private val tempScript = ArrayDeque<QuickEvent>()

    private fun scriptedQuickSource(metric: Metric): QuickSource = object : QuickSource {
        override val metric = metric
        override val kind = if (metric == Metric.SPO2) RecordKind.SPO2 else RecordKind.SKIN_TEMPERATURE
        override val seconds = 5

        override fun measure(profile: UserProfile?): Flow<QuickEvent> = flow {
            quickStreams += 1
            onQuickStreamStart?.invoke(metric)
            measureGate?.await()
            val script = if (metric == Metric.SPO2) spo2Script else tempScript
            val next = if (script.isEmpty()) QuickEvent.Failed(null, QuickHint.LOW_SIGNAL) else script.removeFirst()
            emit(next)
        }
    }

    private var onQuickStreamStart: ((Metric) -> Unit)? = null
    private var measureGate: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        fakeNowMs = 1_800_000_000_000L
        VitalsWorker.clock = { fakeNowMs }
        quickStreams = 0
        spo2Script.clear()
        tempScript.clear()
        onQuickStreamStart = null
        measureGate = null

        val perms = (
            PermissionPolicy.permissionsFor(Metric.HEART_RATE, Build.VERSION.SDK_INT) +
                PermissionPolicy.permissionsFor(Metric.SKIN_TEMPERATURE, Build.VERSION.SDK_INT) +
                PermissionPolicy.permissionsFor(Metric.SPO2, Build.VERSION.SDK_INT) +
                BackgroundMonitoring.backgroundPermission
            ).distinct().toTypedArray()
        shadowOf(context as Application).grantPermissions(*perms)

        context.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("profile", Context.MODE_PRIVATE).edit().clear().commit()
        db = WatchDatabase.inMemory(context)
        recordStore = WatchRecordStore(
            db.records(),
            File(context.cacheDir, "vitals-power-test").apply { deleteRecursively() },
            db.messages(),
        )
        store = WatchSettingsStore(context, now = { fakeNowMs })
        val notifier = WatchNotifier(context)
        val output = WatchMonitorOutput(
            recordStore,
            store,
            notifier,
            SyncScheduler { },
            backgroundSync = { },
        )
        val bgHeart = BackgroundHeart(output, store::activityAt, { 35 }, { Sex.MALE }, steps = store::stepsAt) { store.settings.value }
        val profiles = WatchProfileStore(context)
        val coordinator = RemoteMeasureCoordinator({ true }, {}, CoroutineScope(Dispatchers.Unconfined))

        startKoin {
            modules(
                module {
                    single<HrSource> {
                        object : HrSource {
                            override fun stream(): Flow<HrSample> = flow {}
                        }
                    }
                    single { store }
                    single { output }
                    single { notifier }
                    single { bgHeart }
                    single { QuickSources(listOf(scriptedQuickSource(Metric.SKIN_TEMPERATURE), scriptedQuickSource(Metric.SPO2))) }
                    single { profiles }
                    single { coordinator }
                },
            )
        }
    }

    @After
    fun tearDown() {
        VitalsWorker.clock = System::currentTimeMillis
        shadowOf(context.getSystemService(PowerManager::class.java)!!).setIsPowerSaveMode(false)
        setBatteryPlugged(0)
        stopKoin()
        db.close()
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Suppress("DEPRECATION")
    private fun setBatteryPlugged(plugged: Int) {
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
                putExtra(BatteryManager.EXTRA_LEVEL, 80)
                putExtra(BatteryManager.EXTRA_SCALE, 100)
            },
        )
    }

    private fun runWorker(): ListenableWorker.Result =
        runBlocking { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }

    private fun enableSleepSpo2() {
        store.update(
            MonitorSettings(
                heartMonitoring = true,
                spo2Monitoring = true,
                spo2InSleep = true,
                skinTempMonitoring = false,
                updatedAtMs = 1L,
            ),
        )
        store.recordActivity(ActivityChange(fakeNowMs - 30 * 60_000L, WatchActivity.ASLEEP))
        store.lastSpo2Ms = fakeNowMs - 2 * 3_600_000L
    }

    private fun pendingBatches(): List<HrBatch> = runBlocking {
        recordStore.pendingMessages()
            .filter { it.path == Protocol.HR_BATCH }
            .map { Protocol.json.decodeFromString(it.payload.decodeToString()) }
    }

    private fun pendingAlerts(): List<HealthAlert> = runBlocking {
        recordStore.pendingMessages()
            .filter { it.path == Protocol.ALERT }
            .map { Protocol.json.decodeFromString(it.payload.decodeToString()) }
    }

    @Test
    fun deniedSpo2AndTempPermissionsDoNotOpenSensors() {
        val denied = (
            PermissionPolicy.permissionsFor(Metric.SPO2, Build.VERSION.SDK_INT) +
                PermissionPolicy.permissionsFor(Metric.SKIN_TEMPERATURE, Build.VERSION.SDK_INT)
            ).distinct().toTypedArray()
        shadowOf(context as Application).denyPermissions(*denied)

        store.update(
            MonitorSettings(
                heartMonitoring = true,
                spo2Monitoring = true,
                spo2InSleep = true,
                skinTempMonitoring = true,
                updatedAtMs = 1L,
            ),
        )
        store.recordActivity(ActivityChange(fakeNowMs - 30 * 60_000L, WatchActivity.ASLEEP))

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(0, quickStreams)
        assertEquals(0L, store.lastSpo2Ms)
        assertEquals(0L, store.lastTempMs)
        assertTrue(pendingBatches().isEmpty())
    }

    @Test
    fun lowSpo2PersistsRecheckStateAndNormalRecheckOverridesArtefact() {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(96, 66, false))

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertNotNull(store.pendingSpo2Recheck)
        assertTrue(pendingBatches().isEmpty())
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java)!!)
        assertNotNull(alarms.peekNextScheduledAlarm())

        // Too-early run (+30s) must preserve PendingSpo2Recheck without re-measuring.
        fakeNowMs += 30_000L
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertNotNull(store.pendingSpo2Recheck)

        // At +2m, normal 96% overrides the 87% artefact, clears state, and emits [96%].
        fakeNowMs += 90_000L
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(2, quickStreams)
        assertNull(store.pendingSpo2Recheck)
        assertNull(alarms.peekNextScheduledAlarm())
        val batch = pendingBatches().single()
        assertEquals(listOf(96), batch.spo2.map { it.percent })
        assertEquals(Spo2Outcome.MEASURED, batch.spo2Attempts.single().outcome)
        assertEquals(96, batch.spo2Attempts.single().percent)
        assertTrue(pendingAlerts().isEmpty())
    }

    @Test
    fun threeConsecutiveLowSpo2ReadingsAcrossExitsTriggerSpo2LowAlert() {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(88, 64, false))
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertTrue(pendingBatches().isEmpty())

        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(2, quickStreams)
        assertEquals(1, store.pendingSpo2Recheck?.rechecks?.size)
        assertTrue(pendingBatches().isEmpty())

        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(3, quickStreams)
        assertNull(store.pendingSpo2Recheck)
        assertEquals(listOf(87, 88, 87), pendingBatches().single().spo2.map { it.percent })
        val alert = pendingAlerts().single()
        assertEquals(VitalAlert.SPO2_LOW, alert.vital)
    }

    @Test
    fun missedRecheckRetriesOnceThenFinalizesFirstSampleAsIs() {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))
        spo2Script += QuickEvent.Failed(null, QuickHint.LOW_SIGNAL)
        spo2Script += QuickEvent.Failed(null, QuickHint.LOW_SIGNAL)

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNotNull(store.pendingSpo2Recheck)

        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, store.pendingSpo2Recheck?.missed)
        assertTrue(pendingBatches().isEmpty())

        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNull(store.pendingSpo2Recheck)
        assertEquals(listOf(87), pendingBatches().single().spo2.map { it.percent })
    }

    @Test
    fun expiredOrChargingTransitionFinalizesPendingRecheckWithoutOpeningSensors() {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertNotNull(store.pendingSpo2Recheck)

        // Charging early exit finalizes the pending reading cleanly without opening sensors.
        setBatteryPlugged(BatteryManager.BATTERY_PLUGGED_AC)
        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertNull(store.pendingSpo2Recheck)
        assertEquals(listOf(87), pendingBatches().single().spo2.map { it.percent })

        // Expired pending state also finalizes without opening sensors.
        setBatteryPlugged(0)
        assertFalse(Charging.isCharging(context))
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(88, 65, false))
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(2, quickStreams)
        assertNotNull(store.pendingSpo2Recheck)

        fakeNowMs += VitalsWorker.MAX_RECHECK_CHAIN_MS + 60_000L
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(2, quickStreams)
        assertNull(store.pendingSpo2Recheck)
        assertEquals(listOf(88), pendingBatches().last().spo2.map { it.percent })
    }

    @Test
    fun repeatedScheduleVitalsRetryReplacesInsteadOfChaining() = runBlocking {
        BackgroundMonitoring.scheduleVitalsRetry(context, 10)
        val firstId = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("heartline-vitals-retry")
            .get()
            .single()
            .id
        BackgroundMonitoring.scheduleVitalsRetry(context, 15)
        val infos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("heartline-vitals-retry")
            .get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
        assertTrue(infos.single().id != firstId)
    }

    @Test
    fun overlappingVitalsWorkersSkipInsideSensorLockAfterFirstSucceeds() = runBlocking {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(95, 64, false))
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(94, 65, false))

        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        onQuickStreamStart = { metric ->
            if (metric == Metric.SPO2 && !started.isCompleted) started.complete(Unit)
        }
        measureGate = gate

        coroutineScope {
            val first = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            withTimeout(5_000) { started.await() }
            val second = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            delay(150)
            measureGate = null
            gate.complete(Unit)
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { first.await() })
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { second.await() })
        }

        assertEquals(1, quickStreams)
        val batches = pendingBatches()
        assertEquals(1, batches.size)
        assertEquals(listOf(95), batches.single().spo2.map { it.percent })
    }

    @Test
    fun overlappingVitalsWorkersSkipInsideSensorLockAfterFirstFailsAndSchedulesRetry() = runBlocking {
        enableSleepSpo2()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        onQuickStreamStart = { metric ->
            if (metric == Metric.SPO2 && !started.isCompleted) started.complete(Unit)
        }
        measureGate = gate

        coroutineScope {
            val first = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            withTimeout(5_000) { started.await() }
            val second = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            delay(150)
            measureGate = null
            gate.complete(Unit)
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { first.await() })
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { second.await() })
        }

        assertEquals(1, quickStreams)
        assertEquals(1, store.spo2Retries)
        assertTrue(store.spo2NextRetryAtMs > fakeNowMs)
        assertEquals(1, pendingBatches().single().spo2Attempts.size)
    }

    @Test
    fun overlappingVitalsWorkersSkipInsideSensorLockForSameDuePendingRecheck() = runBlocking {
        enableSleepSpo2()
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(87, 65, false))
        spo2Script += QuickEvent.Result(RecordSummary.Spo2(96, 66, false))
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, quickStreams)
        assertNotNull(store.pendingSpo2Recheck)

        fakeNowMs += VitalsWorker.RECHECK_DELAY_MS
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        onQuickStreamStart = { metric ->
            if (metric == Metric.SPO2 && !started.isCompleted) started.complete(Unit)
        }
        measureGate = gate

        coroutineScope {
            val first = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            withTimeout(5_000) { started.await() }
            val second = async(Dispatchers.Default) { TestListenableWorkerBuilder<VitalsWorker>(context).build().doWork() }
            delay(150)
            measureGate = null
            gate.complete(Unit)
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { first.await() })
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000) { second.await() })
        }

        assertEquals(2, quickStreams)
        assertNull(store.pendingSpo2Recheck)
        val batches = pendingBatches()
        assertEquals(1, batches.size)
        assertEquals(listOf(96), batches.single().spo2.map { it.percent })
    }
}
