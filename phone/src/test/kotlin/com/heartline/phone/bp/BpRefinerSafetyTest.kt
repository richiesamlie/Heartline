// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.bp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.BpValidation
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.WaveStore
import com.heartline.phone.sync.RecordIngestionCoordinator
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.bp.CalibrationPoint
import com.heartline.shared.bp.HybridBpModel
import com.heartline.shared.bp.PpgEmbedder
import com.heartline.shared.bp.PpgFeatures
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sample.SyntheticPpg
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.PhoneSyncSender
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BpRefinerSafetyTest {
    private lateinit var db: HeartlineDatabase
    private lateinit var records: RecordRepository
    private lateinit var bp: BpRepository
    private val calCreatedAt = 10 * BpCalibration.DAY_MS

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = HeartlineDatabase.inMemory(context)
        val root = File(context.cacheDir, "bp-refiner-safety-${System.nanoTime()}").apply { mkdirs() }
        records = RecordRepository(db.records(), WaveStore(File(root, "waves")))
        val sender = PhoneSyncSender(InMemoryTransport.pair().first, records)
        bp = BpRepository(db.bp(), records, sessionsDir = File(root, "sessions"), now = { calCreatedAt + 5 * BpCalibration.DAY_MS }, sender = sender)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seedBiasTraining(deltaSys: Int, deltaDia: Int) {
        val points = (1..3).map {
            CalibrationPoint(PpgFeatures.extract(SyntheticPpg.generate(20.0, 68.0, 0.45, seed = it), 100)!!, 120, 78, 68)
        }
        bp.saveCalibration(BpCalibration("cal", calCreatedAt, points))
        val count = HybridBpModel.MIN_SAMPLES + 2
        for (i in 1..count) {
            val wave = SyntheticPpg.generate(20.0, 68.0 + (i % 5), 0.5, seed = 100 + i)
            val id = "train-$i"
            val at = calCreatedAt + i * 60_000L
            val classicalSys = 120
            val classicalDia = 80
            val meta = RecordMeta(
                id = id,
                kind = RecordKind.BLOOD_PRESSURE,
                startedAtMs = at,
                durationMs = 20_000L,
                sampleRateHz = 100,
                sampleCount = wave.size,
                summary = RecordSummary.BloodPressure(classicalSys, classicalDia, 70, uncertainty = 4, algorithm = 7),
            )
            records.save(meta, wave)
            bp.addValidation(BpValidation("v-$i", id, at + 1_000L, classicalSys, classicalDia, classicalSys + deltaSys, classicalDia + deltaDia))
        }
    }

    private fun refiner(): BpRefiner = BpRefiner(
        bp = bp,
        records = records,
        embedders = { listOf(PpgEmbedder { _, _, fv -> doubleArrayOf(fv.heartRateBpm / 60.0) }) },
    )

    @Test
    fun crossingIntoVeryHighClearsConfirmedAndSuppressesOnBpSafety() = runBlocking {
        seedBiasTraining(deltaSys = 24, deltaDia = 14)
        val wave = SyntheticPpg.generate(20.0, 70.0, 0.5, seed = 500)
        val summary = RecordSummary.BloodPressure(
            systolic = 160,
            diastolic = 98,
            pulse = 70,
            uncertainty = 4,
            algorithm = 7,
            beyondCalibration = true,
            confirmed = true,
        )
        val meta = RecordMeta("r-high", RecordKind.BLOOD_PRESSURE, calCreatedAt + 2 * BpCalibration.DAY_MS, 20_000L, 100, wave.size, summary)
        records.save(meta, wave)

        val safetyAlerts = mutableListOf<RecordSummary.BloodPressure>()
        val coordinator = RecordIngestionCoordinator(
            records = records,
            bpRefiner = refiner(),
            onBpSafety = { _, _, reading -> safetyAlerts += reading },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        coordinator.onRecordSaved(meta, wave)

        val stored = records.get("r-high")!!.summary as RecordSummary.BloodPressure
        assertEquals(BpSafety.VERY_HIGH, stored.safety)
        assertFalse("refining NONE -> VERY_HIGH must clear confirmed", stored.confirmed)
        assertTrue("unconfirmed refined VERY_HIGH must not fire onBpSafety", safetyAlerts.isEmpty())
    }

    @Test
    fun crossingIntoLowClearsConfirmedAndSuppressesOnBpSafety() = runBlocking {
        seedBiasTraining(deltaSys = -18, deltaDia = -12)
        val wave = SyntheticPpg.generate(20.0, 70.0, 0.5, seed = 501)
        val summary = RecordSummary.BloodPressure(
            systolic = 104,
            diastolic = 68,
            pulse = 70,
            uncertainty = 4,
            algorithm = 7,
            confirmed = true,
        )
        val meta = RecordMeta("r-low", RecordKind.BLOOD_PRESSURE, calCreatedAt + 2 * BpCalibration.DAY_MS, 20_000L, 100, wave.size, summary)
        records.save(meta, wave)

        val safetyAlerts = mutableListOf<RecordSummary.BloodPressure>()
        val coordinator = RecordIngestionCoordinator(
            records = records,
            bpRefiner = refiner(),
            onBpSafety = { _, _, reading -> safetyAlerts += reading },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        coordinator.onRecordSaved(meta, wave)

        val stored = records.get("r-low")!!.summary as RecordSummary.BloodPressure
        assertEquals(BpSafety.LOW, stored.safety)
        assertFalse("refining NONE -> LOW must clear confirmed", stored.confirmed)
        assertTrue("unconfirmed refined LOW must not fire onBpSafety", safetyAlerts.isEmpty())
    }

    @Test
    fun stayingAtVeryHighPreservesConfirmedAndHrDominatedVeryHighIsTreatedAsNone() = runBlocking {
        seedBiasTraining(deltaSys = 6, deltaDia = 3)
        val ref = refiner()
        val wave = SyntheticPpg.generate(20.0, 70.0, 0.5, seed = 502)

        val alreadyHigh = RecordSummary.BloodPressure(182, 115, 70, uncertainty = 4, algorithm = 7, confirmed = true)
        val highMeta = RecordMeta("r-stay-high", RecordKind.BLOOD_PRESSURE, calCreatedAt + 2 * BpCalibration.DAY_MS, 20_000L, 100, wave.size, alreadyHigh)
        val refinedHigh = ref.refine(highMeta, wave, alreadyHigh)
        assertNotNull(refinedHigh)
        assertEquals(BpSafety.VERY_HIGH, refinedHigh!!.safety)
        assertFalse(refinedHigh.rangeOnly)
        assertTrue("VERY_HIGH -> VERY_HIGH must keep confirmed", refinedHigh.confirmed)

        val hrDom = RecordSummary.BloodPressure(176, 110, 70, uncertainty = 4, algorithm = 7, confirmed = true, heartRateDominated = true)
        val hrMeta = RecordMeta("r-hr-dom", RecordKind.BLOOD_PRESSURE, calCreatedAt + 2 * BpCalibration.DAY_MS, 20_000L, 100, wave.size, hrDom)
        records.save(hrMeta, wave)
        val safetyAlerts = mutableListOf<RecordSummary.BloodPressure>()
        val coordinator = RecordIngestionCoordinator(
            records = records,
            bpRefiner = ref,
            onBpSafety = { _, _, reading -> safetyAlerts += reading },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        coordinator.onRecordSaved(hrMeta, wave)
        val storedHr = records.get("r-hr-dom")!!.summary as RecordSummary.BloodPressure
        assertTrue(storedHr.systolic >= 180)
        assertEquals(BpSafety.NONE, storedHr.safety)
        assertTrue("heartRateDominated VERY_HIGH behaves as NONE and preserves confirmed", storedHr.confirmed)
        assertTrue(safetyAlerts.isEmpty())
    }
}
