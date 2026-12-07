// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.sensor.TrackerKind
import com.heartline.wear.sensor.sdk.HrTrackerHandle
import com.heartline.wear.sensor.sdk.SdkHrSource
import com.heartline.wear.sensor.sdk.SdkSensorGateway
import com.heartline.wear.sensor.sdk.SdkServiceHandle
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.TrackerUserProfile
import com.samsung.android.service.health.tracking.data.Value
import com.samsung.android.service.health.tracking.data.ValueKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SdkHrSourceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun synchronousFlushBurstOfOneThousandSamplesIsDeliveredWithoutDropping() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var attachedListener: HealthTracker.TrackerEventListener? = null
        val handle = object : HrTrackerHandle {
            override fun setEventListener(listener: HealthTracker.TrackerEventListener) {
                attachedListener = listener
            }

            override fun unsetEventListener() {
                attachedListener = null
            }

            override fun flush(): Boolean {
                attachedListener?.onFlushCompleted()
                return true
            }
        }
        try {
            val gateway = SdkSensorGateway(
                context = context,
                heartRateInUse = { false },
                measurementsBusy = { false },
                backgroundBusy = { false },
                isForeground = { true },
                connectTimeoutMs = 500L,
                idleDisconnectDelayMs = -1L,
                scope = scope,
            ) { listener, _ ->
                object : SdkServiceHandle {
                    override fun connectService() = listener.onConnectionSuccess()
                    override fun disconnectService() = Unit
                    override fun supportedTrackers(): Pair<Set<TrackerKind>, String?> = setOf(TrackerKind.HEART_RATE_CONTINUOUS) to "1.4.1"
                    override fun getTracker(type: HealthTrackerType): HealthTracker? = null
                    override fun getPpgTracker(types: Set<PpgType>): HealthTracker? = null
                    override fun getTrackerWithProfile(type: HealthTrackerType, profile: TrackerUserProfile): HealthTracker? = null
                }
            }
            val source = SdkHrSource(gateway) { handle }
            val collected = mutableListOf<Int>()
            val collector = launch {
                source.stream().take(1_000).toList().mapTo(collected) { it.bpm }
            }
            withTimeout(5_000) {
                while (!source.isActive || attachedListener == null) delay(10)
            }
            val burst = (0 until 1_000).map { i ->
                DataPoint(
                    mapOf(
                        ValueKey.HeartRateSet.HEART_RATE to Value(60 + (i % 40)),
                        ValueKey.HeartRateSet.HEART_RATE_STATUS to Value(1),
                        ValueKey.HeartRateSet.IBI_LIST to Value(listOf(800)),
                        ValueKey.HeartRateSet.IBI_STATUS_LIST to Value(listOf(0)),
                    ),
                )
            }
            attachedListener!!.onDataReceived(burst)
            withTimeout(5_000) { collector.join() }
            assertEquals(1_000, collected.size)
            assertEquals(60, collected.first())
            assertEquals(60 + (999 % 40), collected.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun overlappingCollectorRecoversAfterTransientTrackerError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val attachedListener = java.util.concurrent.atomic.AtomicReference<HealthTracker.TrackerEventListener?>(null)
        val unsetCount = java.util.concurrent.atomic.AtomicInteger(0)
        val handle = object : HrTrackerHandle {
            override fun setEventListener(listener: HealthTracker.TrackerEventListener) {
                attachedListener.set(listener)
            }

            override fun unsetEventListener() {
                unsetCount.incrementAndGet()
                attachedListener.set(null)
            }

            override fun flush() = false
        }
        try {
            val gateway = SdkSensorGateway(
                context = context,
                heartRateInUse = { false },
                measurementsBusy = { false },
                backgroundBusy = { false },
                isForeground = { true },
                connectTimeoutMs = 500L,
                idleDisconnectDelayMs = -1L,
                scope = scope,
            ) { listener, _ ->
                object : SdkServiceHandle {
                    override fun connectService() = listener.onConnectionSuccess()
                    override fun disconnectService() = Unit
                    override fun supportedTrackers(): Pair<Set<TrackerKind>, String?> = setOf(TrackerKind.HEART_RATE_CONTINUOUS) to "1.4.1"
                    override fun getTracker(type: HealthTrackerType): HealthTracker? = null
                    override fun getPpgTracker(types: Set<PpgType>): HealthTracker? = null
                    override fun getTrackerWithProfile(type: HealthTrackerType, profile: TrackerUserProfile): HealthTracker? = null
                }
            }
            val source = SdkHrSource(gateway) { handle }
            val colAReady = kotlinx.coroutines.CompletableDeferred<Unit>()
            val colBReady = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseColB = kotlinx.coroutines.CompletableDeferred<Unit>()
            var errA: Throwable? = null
            var errB: Throwable? = null
            val colA = launch {
                runCatching {
                    source.stream().collect { colAReady.complete(Unit) }
                }.onFailure { errA = it }
            }
            val colB = launch {
                runCatching {
                    source.stream().collect {
                        colBReady.complete(Unit)
                        releaseColB.await()
                    }
                }.onFailure { errB = it }
            }
            withTimeout(5_000) {
                while (attachedListener.get() == null) delay(10)
            }
            val firstListener = attachedListener.get()!!
            // Wait until both overlapping collectors are actively collecting before triggering onError.
            withTimeout(5_000) {
                while (!colAReady.isCompleted || !colBReady.isCompleted) {
                    firstListener.onDataReceived(
                        listOf(
                            DataPoint(
                                mapOf(
                                    ValueKey.HeartRateSet.HEART_RATE to Value(65),
                                    ValueKey.HeartRateSet.HEART_RATE_STATUS to Value(1),
                                ),
                            ),
                        ),
                    )
                    delay(10)
                }
            }

            firstListener.onError(HealthTracker.TrackerError.PERMISSION_ERROR)
            withTimeout(5_000) { colA.join() }
            assertTrue(errA is SensorException)

            // Even while Collector B is still winding down on session 1, Collector C opens a fresh session.
            val colC = launch {
                val sample = source.stream().first()
                assertEquals(74, sample.bpm)
            }
            withTimeout(5_000) {
                while (attachedListener.get() == null || attachedListener.get() === firstListener) delay(10)
            }
            val secondListener = attachedListener.get()!!
            secondListener.onDataReceived(
                listOf(
                    DataPoint(
                        mapOf(
                            ValueKey.HeartRateSet.HEART_RATE to Value(74),
                            ValueKey.HeartRateSet.HEART_RATE_STATUS to Value(1),
                        ),
                    ),
                ),
            )
            withTimeout(5_000) { colC.join() }

            releaseColB.complete(Unit)
            withTimeout(5_000) { colB.join() }
            assertTrue(errB is SensorException)
            withTimeout(5_000) {
                while (unsetCount.get() < 2) delay(10)
            }
            assertEquals(2, unsetCount.get())
        } finally {
            scope.cancel()
        }
    }
}
