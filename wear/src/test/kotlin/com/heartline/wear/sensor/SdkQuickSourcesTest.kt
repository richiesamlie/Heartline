// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.Gender
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sensor.TrackerKind
import com.heartline.wear.sensor.sdk.SdkBiaSource
import com.heartline.wear.sensor.sdk.SdkBpAuxSensors
import com.heartline.wear.sensor.sdk.SdkSensorGateway
import com.heartline.wear.sensor.sdk.SdkServiceHandle
import com.heartline.wear.sensor.sdk.SdkSkinTempSource
import com.heartline.wear.sensor.sdk.SdkSpo2Source
import com.heartline.wear.sensor.sdk.SdkTrackerHandle
import com.heartline.wear.sensor.sdk.readSkinConductanceWithHandle
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.TrackerUserProfile
import com.samsung.android.service.health.tracking.data.Value
import com.samsung.android.service.health.tracking.data.ValueKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SdkQuickSourcesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Suppress("UNCHECKED_CAST")
    private class TimedPoint(
        values: Map<ValueKey<*>, Value<*>>,
        private val ts: Long,
    ) : DataPoint(values as Map<ValueKey<Any>, Value<Any>>) {
        override fun getTimestamp(): Long = ts
    }

    private class FakeTracker : SdkTrackerHandle {
        @Volatile var listener: HealthTracker.TrackerEventListener? = null
        var unsetCount = 0

        override fun setEventListener(listener: HealthTracker.TrackerEventListener) {
            this.listener = listener
        }

        override fun unsetEventListener() {
            unsetCount++
            listener = null
        }

        override fun flush(): Boolean = true
    }

    private fun gateway(
        scope: CoroutineScope,
        trackers: Set<TrackerKind>,
        autoConnect: Boolean = true,
        onDisconnect: () -> Unit = {},
    ): Pair<SdkSensorGateway, () -> Unit> {
        var triggerConnect: (() -> Unit)? = null
        var triggerDrop: (() -> Unit)? = null
        val gw = SdkSensorGateway(
            context = context,
            heartRateInUse = { false },
            measurementsBusy = { false },
            backgroundBusy = { false },
            isForeground = { true },
            connectTimeoutMs = 500L,
            idleDisconnectDelayMs = -1L,
            scope = scope,
        ) { listener, _ ->
            triggerConnect = { listener.onConnectionSuccess() }
            triggerDrop = { listener.onConnectionEnded() }
            object : SdkServiceHandle {
                override fun connectService() {
                    if (autoConnect) listener.onConnectionSuccess()
                }
                override fun disconnectService() = onDisconnect()
                override fun supportedTrackers(): Pair<Set<TrackerKind>, String?> = trackers to "1.4.1"
                override fun getTracker(type: HealthTrackerType): HealthTracker? = null
                override fun getPpgTracker(types: Set<PpgType>): HealthTracker? = null
                override fun getTrackerWithProfile(type: HealthTrackerType, profile: TrackerUserProfile): HealthTracker? = null
            }
        }
        return gw to { triggerDrop?.invoke() }
    }

    @Test
    fun spo2ScansAllPointsInsteadOfOnlyLast() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (gw, _) = gateway(scope, setOf(TrackerKind.SPO2_ON_DEMAND))
            val tracker = FakeTracker()
            val source = SdkSpo2Source(gw).apply {
                trackerOverride = { tracker }
                tickIntervalMs = 5_000L
            }
            val events = mutableListOf<QuickEvent>()
            val collector = launch { source.measure(null).toList(events) }
            withTimeout(5_000) { while (tracker.listener == null) delay(10) }

            tracker.listener!!.onDataReceived(
                listOf(
                    TimedPoint(
                        mapOf(
                            ValueKey.SpO2Set.STATUS to Value(0),
                            ValueKey.SpO2Set.HEART_RATE to Value(68),
                        ),
                        ts = 1_000L,
                    ),
                    TimedPoint(
                        mapOf(
                            ValueKey.SpO2Set.STATUS to Value(2),
                            ValueKey.SpO2Set.SPO2 to Value(98),
                            ValueKey.SpO2Set.HEART_RATE to Value(70),
                        ),
                        ts = 2_000L,
                    ),
                    TimedPoint(
                        mapOf(ValueKey.SpO2Set.STATUS to Value(-4)),
                        ts = 3_000L,
                    ),
                ),
            )
            withTimeout(5_000) { collector.join() }
            val res = events.filterIsInstance<QuickEvent.Result>().single().summary as RecordSummary.Spo2
            assertEquals(98, res.percent)
            assertFalse(res.lowConfidence)

            // Prior -4 in the same batch before status 2 marks lowSignal = true.
            val tracker2 = FakeTracker()
            val source2 = SdkSpo2Source(gw).apply {
                trackerOverride = { tracker2 }
                tickIntervalMs = 5_000L
            }
            val events2 = mutableListOf<QuickEvent>()
            val collector2 = launch { source2.measure(null).toList(events2) }
            withTimeout(5_000) { while (tracker2.listener == null) delay(10) }
            tracker2.listener!!.onDataReceived(
                listOf(
                    TimedPoint(mapOf(ValueKey.SpO2Set.STATUS to Value(-4)), ts = 1_000L),
                    TimedPoint(
                        mapOf(
                            ValueKey.SpO2Set.STATUS to Value(2),
                            ValueKey.SpO2Set.SPO2 to Value(97),
                        ),
                        ts = 2_000L,
                    ),
                ),
            )
            withTimeout(5_000) { collector2.join() }
            val res2 = events2.filterIsInstance<QuickEvent.Result>().single().summary as RecordSummary.Spo2
            assertEquals(97, res2.percent)
            assertTrue(res2.lowConfidence)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skinTempAndBiaScanAllPoints() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (gw, _) = gateway(scope, setOf(TrackerKind.SKIN_TEMPERATURE_ON_DEMAND, TrackerKind.BIA_ON_DEMAND))

            val tempTracker = FakeTracker()
            val tempSource = SdkSkinTempSource(gw).apply {
                trackerOverride = { tempTracker }
                tickIntervalMs = 5_000L
            }
            val tempEvents = mutableListOf<QuickEvent>()
            val tempJob = launch { tempSource.measure(null).toList(tempEvents) }
            withTimeout(5_000) { while (tempTracker.listener == null) delay(10) }
            tempTracker.listener!!.onDataReceived(
                listOf(
                    TimedPoint(
                        mapOf(
                            ValueKey.SkinTemperatureSet.STATUS to Value(0),
                            ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE to Value(36.5f),
                            ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE to Value(22.0f),
                        ),
                        ts = 1_000L,
                    ),
                    TimedPoint(mapOf(ValueKey.SkinTemperatureSet.STATUS to Value(-1)), ts = 2_000L),
                ),
            )
            withTimeout(5_000) { tempJob.join() }
            val temp = tempEvents.filterIsInstance<QuickEvent.Result>().single().summary as RecordSummary.SkinTemperature
            assertEquals(36.5f, temp.skinCelsius, 0.01f)

            val biaTracker = FakeTracker()
            val biaSource = SdkBiaSource(gw).apply {
                trackerOverride = { biaTracker }
                tickIntervalMs = 5_000L
            }
            val profile = UserProfile("Sam", "Lee", birthDate = "1990-01-01", gender = Gender.MAN, heightCm = 175f, weightKg = 70f)
            val biaEvents = mutableListOf<QuickEvent>()
            val biaJob = launch { biaSource.measure(profile).toList(biaEvents) }
            withTimeout(5_000) { while (biaTracker.listener == null) delay(10) }
            biaTracker.listener!!.onDataReceived(
                listOf(
                    TimedPoint(
                        mapOf(
                            ValueKey.BiaSet.STATUS to Value(0),
                            ValueKey.BiaSet.PROGRESS to Value(1.0f),
                            ValueKey.BiaSet.BODY_FAT_RATIO to Value(21.5f),
                            ValueKey.BiaSet.BODY_FAT_MASS to Value(15.0f),
                        ),
                        ts = 1_000L,
                    ),
                    TimedPoint(mapOf(ValueKey.BiaSet.STATUS to Value(9)), ts = 2_000L),
                ),
            )
            withTimeout(5_000) { biaJob.join() }
            val bia = biaEvents.filterIsInstance<QuickEvent.Result>().single().summary as RecordSummary.BodyComposition
            assertEquals(21.5f, bia.bodyFatPercent, 0.01f)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun terminalResultIsDeliveredEvenWhenBufferWasFullOfProgress() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (gw, _) = gateway(scope, setOf(TrackerKind.SPO2_ON_DEMAND))
            val tracker = FakeTracker()
            val source = SdkSpo2Source(gw).apply {
                trackerOverride = { tracker }
                tickIntervalMs = 1L
            }
            val collectorReady = CompletableDeferred<Unit>()
            val events = mutableListOf<QuickEvent>()
            val job = launch {
                source.measure(null).collect { ev ->
                    if (events.isEmpty()) collectorReady.await()
                    events += ev
                }
            }
            withTimeout(5_000) { while (tracker.listener == null) delay(10) }
            // Allow >70 ticks to fill callbackFlow's 64-element buffer while collector waits.
            delay(180)
            tracker.listener!!.onDataReceived(
                listOf(
                    TimedPoint(
                        mapOf(
                            ValueKey.SpO2Set.STATUS to Value(2),
                            ValueKey.SpO2Set.SPO2 to Value(99),
                        ),
                        ts = 2_000L,
                    ),
                ),
            )
            collectorReady.complete(Unit)
            withTimeout(5_000) { job.join() }
            val result = events.filterIsInstance<QuickEvent.Result>().firstOrNull()?.summary as? RecordSummary.Spo2
            assertNotNull(result)
            assertEquals(99, result!!.percent)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun readSkinConductanceConnectsHoldsLeaseAndExitsOnDisconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (gw, dropGateway) = gateway(scope, setOf(TrackerKind.EDA_CONTINUOUS))
            assertEquals(GatewayState.Disconnected, gw.state.value)

            val edaTracker = FakeTracker()
            val job = launch {
                withTimeout(5_000) { while (edaTracker.listener == null) delay(5) }
                val listener = edaTracker.listener!!
                listener.onDataReceived(
                    listOf(
                        TimedPoint(
                            mapOf(
                                ValueKey.EdaSet.STATUS to Value(0),
                                ValueKey.EdaSet.SKIN_CONDUCTANCE to Value(3.0f),
                            ),
                            ts = 100L,
                        ),
                        TimedPoint(
                            mapOf(
                                ValueKey.EdaSet.STATUS to Value(0),
                                ValueKey.EdaSet.SKIN_CONDUCTANCE to Value(5.0f),
                            ),
                            ts = 200L,
                        ),
                    ),
                )
            }
            val avg = gw.readSkinConductanceWithHandle(
                seconds = 1,
                openTracker = { edaTracker },
                flushWaitMs = 50L,
                sampleDurationMs = 250L,
            )
            job.join()
            assertNotNull(avg)
            assertEquals(4.0f, avg!!, 0.01f)
            assertEquals(1, edaTracker.unsetCount)

            // Gateway disconnect terminates readSkinConductance promptly.
            val edaTracker2 = FakeTracker()
            val dropper = launch {
                withTimeout(5_000) { while (edaTracker2.listener == null) delay(5) }
                dropGateway()
            }
            val droppedResult = gw.readSkinConductanceWithHandle(
                seconds = 10,
                openTracker = { edaTracker2 },
                flushWaitMs = 50L,
                sampleDurationMs = 10_000L,
            )
            dropper.join()
            assertEquals(null, droppedResult)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bpSkinTempReturnsNullWhenTrackerUnsupported() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Lazy connect path: gateway starts Disconnected and reports only SPO2_ON_DEMAND (no SKIN_TEMPERATURE_ON_DEMAND).
            val (gw, _) = gateway(scope, setOf(TrackerKind.SPO2_ON_DEMAND))
            val aux = SdkBpAuxSensors(gw)
            assertEquals(null, aux.skinTemp())

            // Already-connected path: returns null immediately without launching SdkSkinTempSource.
            assertTrue(gw.awaitConnected(1_000L) is GatewayState.Connected)
            assertEquals(null, aux.skinTemp())
        } finally {
            scope.cancel()
        }
    }
}
