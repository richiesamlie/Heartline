// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.heart

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.WaveStore
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.ui.components.dayFlow
import com.heartline.phone.ui.heart.HeartRateViewModel
import com.heartline.phone.ui.metric.MetricDetailViewModel
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.model.Metric
import com.heartline.shared.model.Symptom
import com.heartline.shared.stress.StressSample
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Wave2cPhoneHeartRegressionTest {
    private lateinit var db: HeartlineDatabase
    private lateinit var repo: HeartRepository
    private val day = 86_400_000L
    private val start = 20 * day

    @Before
    fun setUp() {
        db = HeartlineDatabase.inMemory(ApplicationProvider.getApplicationContext<Context>())
        repo = HeartRepository(db.heart())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun shortnessOfBreathCountsInPosturalFeltSymptoms() {
        assertTrue(Symptom.SHORTNESS_OF_BREATH in HeartRepository.FELT)
    }

    @Test
    fun incomingBatchFoldsDuplicateMinutesWeightedBySampleCount() = runBlocking {
        repo.storeBatch(
            HrBatch(
                "dup",
                listOf(
                    HrMinute(120_000L, 60, 58, 62, rmssdMs = null, activity = HrContext.REST, sampleCount = 10),
                    HrMinute(120_000L, 90, 85, 95, rmssdMs = 44.0, activity = HrContext.SLEEP, sampleCount = 2),
                ),
            ),
        )
        val m = repo.minutes(0, Long.MAX_VALUE).first().single()
        // Weighted average (60 * 10 + 90 * 2) / 12 = 65 (Room entity preserves schema, so persisted sampleCount defaults to 1 on readback).
        assertEquals(65, m.avgBpm)
        assertEquals(58, m.minBpm)
        assertEquals(95, m.maxBpm)
        assertEquals(44.0, m.rmssdMs!!, 1e-9)
        assertEquals(HrContext.SLEEP, m.activity)
    }

    private fun riseMinutes(upMs: Long): List<HrMinute> {
        val m0 = upMs / 60_000L * 60_000L
        return (5 downTo 1).map { HrMinute(m0 - it * 180_000L, 68, 66, 70, activity = HrContext.REST) } +
            listOf(
                HrMinute(m0 + 60_000L, 104, 100, 108, activity = HrContext.ACTIVE, steps = 30),
                HrMinute(m0 + 240_000L, 104, 100, 108, activity = HrContext.ACTIVE, steps = 25),
                HrMinute(m0 + 15 * 60_000L, 70, 68, 72, activity = HrContext.REST),
            )
    }

    @Test
    fun posturalAlertEvaluatorRespectsQuietHoursWithExplicitZone() = runBlocking {
        val minutes = (0..2).flatMap { d -> riseMinutes(start + d * day + 23 * 3_600_000L) }
        repo.storeBatch(HrBatch("rises", minutes))

        val quietNow = start + 2 * day + 23 * 3_600_000L + 20 * 60_000L // 23:20 UTC
        val quietEvaluator = PosturalAlertEvaluator(
            heart = repo,
            settings = { MonitorSettings(quietStartMinute = 22 * 60, quietEndMinute = 7 * 60) },
            age = { 30 },
            symptomTimes = { emptyList() },
            zone = ZoneOffset.UTC,
        )
        assertNull(quietEvaluator.evaluateIfDue(quietNow))

        val awakeNow = start + 3 * day + 8 * 3_600_000L // 08:00 UTC
        assertNotNull(quietEvaluator.evaluateIfDue(awakeNow))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dayFlowRollsOverAtMidnight() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val day1 = LocalDate.of(2026, 9, 24)
        val baseMs = day1.atTime(23, 59, 50).toInstant(ZoneOffset.UTC).toEpochMilli()
        val emittedDays = mutableListOf<LocalDate>()
        val flowJob = launch(dispatcher) {
            dayFlow(pinned = null, now = { baseMs + testScheduler.currentTime }, zone = { ZoneOffset.UTC }).collect {
                emittedDays += it
            }
        }
        runCurrent()
        assertEquals(listOf(day1), emittedDays)
        advanceTimeBy(11_000L)
        runCurrent()
        assertEquals(listOf(day1, day1.plusDays(1)), emittedDays)
        flowJob.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun viewModelsUpdateWindowsWhenDayRollsOverAtMidnight() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val waveDir = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "midnight-waves").apply { mkdirs() }
        val store = ViewModelStore()
        try {
            val day1 = LocalDate.of(2026, 9, 24)
            val day2 = day1.plusDays(1)
            val clockMs = AtomicLong(day1.atTime(23, 59, 59).toInstant(ZoneOffset.UTC).toEpochMilli())

            repo.storeBatch(
                HrBatch(
                    "roll",
                    minutes = listOf(
                        HrMinute(day1.atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), 66, 62, 70),
                        HrMinute(day2.atTime(0, 1).toInstant(ZoneOffset.UTC).toEpochMilli(), 78, 74, 82),
                    ),
                    stress = listOf(
                        StressSample(day1.atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), 40.0, 66, 40, HrContext.REST),
                        StressSample(day2.atTime(8, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), 20.0, 82, 85, HrContext.REST),
                    ),
                ),
            )
            val formatter = RecordFormatter("Today", "Yesterday", zone = ZoneOffset.UTC) {
                java.time.Instant.ofEpochMilli(clockMs.get()).atZone(ZoneOffset.UTC).toLocalDate()
            }
            val recRepo = RecordRepository(db.records(), WaveStore(waveDir))
            val vmStoreFactory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
                    HeartRateViewModel::class.java -> HeartRateViewModel(
                        repository = repo,
                        formatter = formatter,
                        zone = ZoneOffset.UTC,
                        today = null,
                        now = { clockMs.get() },
                    ) as T
                    MetricDetailViewModel::class.java -> MetricDetailViewModel(
                        metric = Metric.STRESS,
                        repository = recRepo,
                        formatter = formatter,
                        heart = repo,
                        today = null,
                        zone = { ZoneOffset.UTC },
                        now = { clockMs.get() },
                    ) as T
                    else -> error("Unexpected $modelClass")
                }
            }
            val hrVm = ViewModelProvider(store, vmStoreFactory)[HeartRateViewModel::class.java]
            val stressVm = ViewModelProvider(store, vmStoreFactory)[MetricDetailViewModel::class.java]

            withTimeout(5_000L) {
                hrVm.state.first { it.latestBpm == 66 }
                stressVm.state.first { it.stress?.todayAverage == 40 }
            }

            clockMs.set(day2.atTime(8, 2).toInstant(ZoneOffset.UTC).toEpochMilli())

            withTimeout(5_000L) {
                hrVm.state.first { it.latestBpm == 78 }
                stressVm.state.first { it.stress?.todayAverage == 85 }
            }
            Unit
        } finally {
            store.clear()
            waveDir.deleteRecursively()
            Dispatchers.resetMain()
        }
    }
}
