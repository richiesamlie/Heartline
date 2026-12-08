// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import com.heartline.shared.hr.HrBatch
import com.heartline.shared.sync.Protocol
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepMlParityTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class RawNight(val t0_ms: Long, val n_epochs: Int, val accel: List<List<Double>>, val hr: List<List<Double>>)

    @Serializable
    private data class ParityFixture(
        val rawNight1: RawNight,
        val epochsNight1: List<SleepEpoch>,
        val epochsNight2: List<SleepEpoch>,
        val sleepWakeMotionNames: List<String>,
        val sleepWakeHrNames: List<String>,
        val stagingBothNames: List<String>,
        val stagingCausalNames: List<String>,
        val sleepWakeNight1MotionOnly: List<List<Float>>,
        val sleepWakeNight1WithHr: List<List<Float>>,
        val sleepWakeNight2CausalPriorWithHr: List<List<Float>>,
        val stagingNight1Both: List<List<Float>>,
        val stagingNight2CausalPrior: List<List<Float>>,
        val syntheticGbdt: JsonElement,
        val syntheticGbdtProbsNight2Causal: List<Double>,
        val syntheticGbdtMaskNight2Causal: List<Boolean>,
        val boutProbsTest: List<Double>,
        val boutMaskExpected: List<Boolean>
    )

    private val fixture: ParityFixture by lazy {
        val raw = javaClass.getResourceAsStream("/sleep/sleep_ml_parity_fixture.json")!!.use {
            it.readBytes().decodeToString()
        }
        json.decodeFromString(raw)
    }

    private fun assertNullableFloatNear(label: String, expected: Float?, actual: Float?, tol: Float = 1e-4f) {
        if (expected == null || !expected.isFinite()) {
            assertTrue("$label expected null/non-finite but was $actual", actual == null || !actual.isFinite())
        } else {
            assertNotNull("$label expected $expected but was null", actual)
            assertTrue("$label expected $expected but was $actual", abs(expected - actual!!) <= tol)
        }
    }

    private fun assertMatrixNear(
        label: String,
        names: List<String>,
        expected: List<List<Float>>,
        actual: Array<FloatArray>,
        tol: Float = 1e-4f
    ) {
        assertEquals("$label row count", expected.size, actual.size)
        var worstDiff = 0f
        var worstWhere = ""
        for (i in expected.indices) {
            val expRow = expected[i]
            val actRow = actual[i]
            assertEquals("$label col count row $i", expRow.size, actRow.size)
            for (j in expRow.indices) {
                val diff = abs(expRow[j] - actRow[j])
                if (diff > worstDiff || !diff.isFinite()) {
                    worstDiff = diff
                    worstWhere = "row=$i col=${names[j]} exp=${expRow[j]} act=${actRow[j]}"
                }
            }
        }
        assertTrue("$label max diff $worstDiff > $tol ($worstWhere)", worstDiff <= tol)
    }

    @Test
    fun accumulatorMatchesPythonPreprocessingBins() {
        val raw = fixture.rawNight1
        val accG = SleepEpochAccumulator(epochSec = 30, originMs = raw.t0_ms)
        val accMs2 = SleepEpochAccumulator(epochSec = 30, originMs = raw.t0_ms)
        for (row in raw.accel) {
            val t = row[0].toLong()
            accG.addAccelG(t, row[1], row[2], row[3])
            accMs2.addAccelMs2(
                t,
                row[1] * SleepEpochAccumulator.STANDARD_GRAVITY,
                row[2] * SleepEpochAccumulator.STANDARD_GRAVITY,
                row[3] * SleepEpochAccumulator.STANDARD_GRAVITY
            )
        }
        for (row in raw.hr) {
            accG.addHr(row[0].toLong(), row[1])
            accMs2.addHr(row[0].toLong(), row[1])
        }
        // Out-of-range HR must be filtered identically to preprocess._fill_hr_bins (25..230 bpm).
        accG.addHr(raw.t0_ms + 500L, 19.0)
        accG.addHr(raw.t0_ms + 500L, 240.0)

        val endEpoch = raw.t0_ms + (raw.n_epochs - 1) * 30_000L
        val epochsG = accG.flush(fillGaps = true, startEpochMs = raw.t0_ms, endEpochMs = endEpoch)
        val epochsMs2 = accMs2.flush(fillGaps = true, startEpochMs = raw.t0_ms, endEpochMs = endEpoch)
        val expected = fixture.epochsNight1

        assertEquals(expected.size, epochsG.size)
        assertEquals(expected.size, epochsMs2.size)
        for (k in expected.indices) {
            val exp = expected[k]
            for (act in listOf(epochsG[k], epochsMs2[k])) {
                assertEquals(exp.epochStartMs, act.epochStartMs)
                assertEquals(exp.nMot, act.nMot)
                assertEquals(exp.nHr, act.nHr)
                assertNullableFloatNear("enmoMean[$k]", exp.enmoMean, act.enmoMean)
                assertNullableFloatNear("enmoStd[$k]", exp.enmoStd, act.enmoStd)
                assertNullableFloatNear("enmoP90[$k]", exp.enmoP90, act.enmoP90)
                assertNullableFloatNear("enmoMax[$k]", exp.enmoMax, act.enmoMax)
                assertNullableFloatNear("vmStd[$k]", exp.vmStd, act.vmStd)
                assertNullableFloatNear("madVm[$k]", exp.madVm, act.madVm)
                assertNullableFloatNear("axisStdSum[$k]", exp.axisStdSum, act.axisStdSum)
                assertNullableFloatNear("anglezMean[$k]", exp.anglezMean, act.anglezMean)
                assertNullableFloatNear("anglezStd[$k]", exp.anglezStd, act.anglezStd)
                assertNullableFloatNear("hrMean[$k]", exp.hrMean, act.hrMean)
                assertNullableFloatNear("hrStd[$k]", exp.hrStd, act.hrStd)
                assertNullableFloatNear("hrMin[$k]", exp.hrMin, act.hrMin)
                assertNullableFloatNear("hrMax[$k]", exp.hrMax, act.hrMax)
                assertNullableFloatNear("hrRmssdProxy[$k]", exp.hrRmssdProxy, act.hrRmssdProxy)
            }
        }
    }

    @Test
    fun sleepWakeAndStagingFeaturesMatchPythonWithinTolerance() {
        val n1 = fixture.epochsNight1
        val n2 = fixture.epochsNight2

        assertEquals(fixture.sleepWakeMotionNames, SleepMlFeatures.sleepWakeFeatureNames(includeHr = false))
        assertEquals(fixture.sleepWakeHrNames, SleepMlFeatures.sleepWakeFeatureNames(includeHr = true))
        assertEquals(fixture.stagingBothNames, SleepMlFeatures.stagingFeatureNames(SleepTimeMode.BOTH))
        assertEquals(fixture.stagingCausalNames, SleepMlFeatures.stagingFeatureNames(SleepTimeMode.CAUSAL_ONLY))

        val kSwMot = SleepMlFeatures.computeSleepWakeFeatures(n1, includeHr = false)
        assertMatrixNear("sw_mot", fixture.sleepWakeMotionNames, fixture.sleepWakeNight1MotionOnly, kSwMot)

        val kSwHr = SleepMlFeatures.computeSleepWakeFeatures(n1, hrNormMode = SleepHrNormMode.NIGHT, includeHr = true)
        assertMatrixNear("sw_hr", fixture.sleepWakeHrNames, fixture.sleepWakeNight1WithHr, kSwHr)

        val kSwCausal = SleepMlFeatures.computeSleepWakeFeatures(
            n2,
            priorNights = listOf(n1),
            hrNormMode = SleepHrNormMode.CAUSAL_PRIOR,
            includeHr = true
        )
        assertMatrixNear("sw_causal_n2", fixture.sleepWakeHrNames, fixture.sleepWakeNight2CausalPriorWithHr, kSwCausal)

        val kStNight = SleepMlFeatures.computeStagingFeatures(n1, hrNormMode = SleepHrNormMode.NIGHT, timeMode = SleepTimeMode.BOTH)
        assertMatrixNear("st_night", fixture.stagingBothNames, fixture.stagingNight1Both, kStNight)

        val kStCausal = SleepMlFeatures.computeStagingFeatures(
            n2,
            priorNights = listOf(n1),
            hrNormMode = SleepHrNormMode.CAUSAL_PRIOR,
            timeMode = SleepTimeMode.CAUSAL_ONLY
        )
        assertMatrixNear("st_causal_n2", fixture.stagingCausalNames, fixture.stagingNight2CausalPrior, kStCausal)

        // Static +0.002 g ENMO offset must cancel out identically in log_enmo_excess & log_axis_std.
        val shifted = n1.map {
            if (it.nMot <= 0) {
                it
            } else {
                it.copy(
                    enmoMean = it.enmoMean?.plus(0.002f),
                    enmoP90 = it.enmoP90?.plus(0.002f),
                    enmoMax = it.enmoMax?.plus(0.002f)
                )
            }
        }
        val kStShift = SleepMlFeatures.computeStagingFeatures(shifted, hrNormMode = SleepHrNormMode.NIGHT, timeMode = SleepTimeMode.BOTH)
        for (colName in listOf("log_enmo_excess", "log_axis_std")) {
            val c = fixture.stagingBothNames.indexOf(colName)
            for (i in n1.indices) {
                assertEquals("offset invariance $colName[$i]", kStNight[i][c], kStShift[i][c], 1e-5f)
            }
        }

        // Flipping Z-axis orientation (anglezMean -> -anglezMean) must leave all sleep/wake and staging features invariant.
        val flipped = n1.map { ep -> ep.copy(anglezMean = ep.anglezMean?.unaryMinus()) }
        val kSwFlip = SleepMlFeatures.computeSleepWakeFeatures(flipped, hrNormMode = SleepHrNormMode.NIGHT, includeHr = true)
        val kStFlip = SleepMlFeatures.computeStagingFeatures(flipped, hrNormMode = SleepHrNormMode.NIGHT, timeMode = SleepTimeMode.BOTH)
        for (i in n1.indices) {
            for (j in kSwHr[i].indices) {
                assertEquals("sw sign-flip invariance [$i,$j]", kSwHr[i][j], kSwFlip[i][j], 1e-5f)
            }
            for (j in kStNight[i].indices) {
                assertEquals("st sign-flip invariance [$i,$j]", kStNight[i][j], kStFlip[i][j], 1e-5f)
            }
        }
    }

    @Test
    fun postprocessBoutsAndGbdtClassifierMatchPythonExport() {
        val boutMask = SleepMlFeatures.postprocessSleepBouts(
            probs = fixture.boutProbsTest.toDoubleArray(),
            threshold = 0.5,
            smoothWin = 5,
            minBoutEpochs = 40,
            maxWakeGapEpochs = 120
        )
        assertArrayEquals(fixture.boutMaskExpected.toBooleanArray(), boutMask)

        val modelJson = json.encodeToString(JsonElement.serializer(), fixture.syntheticGbdt)
        val wrongClassifier = SleepWakeClassifier.parse(modelJson, includeHr = false)
        assertNull("motion+HR GBDT must fail cleanly when bound as motion-only", wrongClassifier)

        val classifier = SleepWakeClassifier.parse(modelJson, includeHr = true)
        assertNotNull(classifier)
        classifier!!

        val n1 = fixture.epochsNight1
        val n2 = fixture.epochsNight2
        val probs = classifier.predictProbabilities(n2, priorNights = listOf(n1), hrNormMode = SleepHrNormMode.CAUSAL_PRIOR)
        val expectedProbs = fixture.syntheticGbdtProbsNight2Causal
        assertEquals(expectedProbs.size, probs.size)
        for (i in probs.indices) {
            assertTrue("prob[$i] diff too large", abs(expectedProbs[i] - probs[i]) <= 1e-6)
        }

        val mask = classifier.predictSleepMask(n2, priorNights = listOf(n1), hrNormMode = SleepHrNormMode.CAUSAL_PRIOR)
        assertArrayEquals(fixture.syntheticGbdtMaskNight2Causal.toBooleanArray(), mask)

        // Verify toSleepBouts merges short wake gaps into SleepBout cleanly.
        val synthEpochs = List(90) { i -> SleepEpoch(epochStartMs = 1_000_000_000L + i * 30_000L) }
        val synthMask = BooleanArray(90) { idx -> idx in 10..34 || idx in 48..79 }
        val bouts = classifier.toSleepBouts(synthEpochs, synthMask)
        assertEquals(1, bouts.size)
        assertEquals(57 * 30_000L, bouts[0].asleepMs)
        assertEquals(13 * 30_000L, bouts[0].awakeMs)
        assertEquals(1, bouts[0].wakeupCount)
        assertEquals(SleepPrecision.EXACT, bouts[0].precision)

        val stageSample = SleepStageEpoch(synthEpochs[0].epochStartMs, SleepStage.DEEP, 0.05f, 0.15f, 0.75f, 0.05f)
        assertEquals(SleepStage.DEEP, stageSample.stage)
    }

    @Test
    fun hrBatchWithSleepEpochsRoundTripsThroughProtocolJson() {
        val epochs = listOf(
            SleepEpoch(
                epochStartMs = 1_800_000_000_000L,
                nMot = 600,
                enmoMean = 0.012f,
                enmoStd = 0.004f,
                enmoP90 = 0.018f,
                enmoMax = 0.025f,
                vmStd = 0.005f,
                madVm = 0.003f,
                axisStdSum = 0.02f,
                anglezMean = -15f,
                anglezStd = 2.1f
            ),
            SleepEpoch(
                epochStartMs = 1_800_000_030_000L,
                nHr = 30,
                hrMean = 58.5f,
                hrStd = 1.2f,
                hrMin = 56f,
                hrMax = 61f,
                hrRmssdProxy = 1.4f
            ),
            SleepEpoch(epochStartMs = 1_800_000_060_000L)
        )
        val batch = HrBatch(id = "sleep-batch-1", minutes = emptyList(), sleepEpochs = epochs)
        val encoded = Protocol.json.encodeToString(batch)
        val decoded = Protocol.json.decodeFromString<HrBatch>(encoded)
        assertEquals(batch, decoded)
    }

    @Test
    fun accumulatorDrainCompletedAndEpochMerge() {
        val acc = SleepEpochAccumulator(epochSec = 30)
        // Three epochs: 0s, 30s, 60s; plus overflow cap check when draining.
        acc.addAccelG(1_000L, 0.0, 0.0, 1.0)
        acc.addAccelG(35_000L, 0.0, 0.0, 1.0)
        acc.addHr(36_000L, 60.0)
        acc.addHr(38_000L, 62.0)
        acc.addAccelG(65_000L, 0.0, 0.0, 1.02)

        // Cutoff at 60_000L drains epochs starting at 0L and 30_000L, leaving 60_000L intact.
        val firstDrain = acc.drainCompleted(cutoffMs = 60_000L, maxRetainedBuckets = 2)
        assertEquals(1, firstDrain.size) // oldest bucket (0L) dropped by maxRetainedBuckets = 2
        assertEquals(30_000L, firstDrain[0].epochStartMs)
        assertEquals(1, firstDrain[0].nMot)
        assertEquals(2, firstDrain[0].nHr)

        // Remaining open bucket 60_000L drains once cutoff advances past 90_000L.
        val secondDrain = acc.drainCompleted(cutoffMs = 90_000L)
        assertEquals(1, secondDrain.size)
        assertEquals(60_000L, secondDrain[0].epochStartMs)
        assertEquals(1, secondDrain[0].nMot)

        // Subsequent drain returns empty.
        assertTrue(acc.drainCompleted(cutoffMs = 120_000L).isEmpty())

        // Merge motion-only + HR-only summaries of the same epoch.
        val motOnly = SleepEpoch(epochStartMs = 90_000L, nMot = 600, enmoMean = 0.01f, anglezMean = -10f)
        val hrOnly = SleepEpoch(epochStartMs = 90_000L, nHr = 25, hrMean = 57f, hrMin = 55f, hrMax = 59f)
        val merged = SleepEpoch.merge(motOnly, hrOnly)
        assertEquals(600, merged.nMot)
        assertEquals(0.01f, merged.enmoMean)
        assertEquals(25, merged.nHr)
        assertEquals(57f, merged.hrMean)
    }

    @Test
    fun accumulatorCapsRetainedBucketsDuringIngestAndCapsPerBucketSamples() {
        val acc = SleepEpochAccumulator(epochSec = 30, maxRetainedBuckets = 4)
        for (i in 0 until 7) {
            acc.addAccelG(i * 30_000L + 1_000L, 0.0, 0.0, 1.0)
            acc.addHr(i * 30_000L + 2_000L, 60.0 + i)
        }
        val drained = acc.drainCompleted(cutoffMs = 10 * 30_000L)
        assertEquals(4, drained.size)
        assertEquals(listOf(90_000L, 120_000L, 150_000L, 180_000L), drained.map { it.epochStartMs })

        val sampleAcc = SleepEpochAccumulator(epochSec = 30)
        repeat(SleepEpochAccumulator.MAX_MOT_SAMPLES_PER_BUCKET + 50) { idx ->
            sampleAcc.addAccelG(1_000L + idx, 0.0, 0.0, 1.0)
        }
        val single = sampleAcc.drainCompleted(cutoffMs = 60_000L).single()
        assertEquals(SleepEpochAccumulator.MAX_MOT_SAMPLES_PER_BUCKET, single.nMot)
    }

    @Test
    fun sleepWakeClassifierReturnsEmptyOnUnmeasuredEpochs() {
        val classifier = SleepWakeClassifier.parse(json.encodeToString(JsonElement.serializer(), fixture.syntheticGbdt), includeHr = true)!!
        val emptyMotionOnly = listOf(SleepEpoch(epochStartMs = 1_000_000_000L, nMot = 0, nHr = 0))
        assertEquals(0, classifier.predictProbabilities(emptyMotionOnly).size)
        assertTrue(classifier.predictSleepMask(emptyMotionOnly).all { !it })

        val noHr = listOf(SleepEpoch(epochStartMs = 1_000_000_000L, nMot = 600, enmoMean = 0.01f, nHr = 0))
        assertEquals(0, classifier.predictProbabilities(noHr).size)
        assertTrue(classifier.predictSleepMask(noHr).all { !it })
    }

    @Test
    fun flushBoundsSkewedSpanAndMaxValueOverflowAndDrainDropsFarFutureBuckets() {
        val acc = SleepEpochAccumulator(epochSec = 30)
        // Bogus 0L sample plus real 2026 sample must not attempt to allocate billions of epochs.
        acc.addAccelG(0L, 0.0, 0.0, 1.0)
        val realTs = 1_780_000_020_000L // multiple of 30_000 ms
        acc.addAccelG(realTs, 0.0, 0.0, 1.0)
        val flushed = acc.flush(fillGaps = true)
        assertTrue(flushed.isNotEmpty() && flushed.size <= SleepEpochAccumulator.MAX_FLUSH_EPOCHS)
        assertEquals(realTs, flushed.last().epochStartMs)

        // Long.MAX_VALUE endEpochMs must terminate without signed overflow.
        val maxEnd = acc.flush(
            fillGaps = true,
            startEpochMs = Long.MAX_VALUE - 60_000L,
            endEpochMs = Long.MAX_VALUE
        )
        assertEquals(3, maxEnd.size)

        // drainCompleted evicts far-future corrupt keys so they cannot pin retention capacity.
        val drainAcc = SleepEpochAccumulator(epochSec = 30)
        drainAcc.addAccelG(realTs + 10 * 24 * 3_600_000L, 0.0, 0.0, 1.0)
        drainAcc.addAccelG(realTs - 60_000L, 0.0, 0.0, 1.0)
        val drained = drainAcc.drainCompleted(cutoffMs = realTs, maxRetainedBuckets = 2)
        assertEquals(1, drained.size)
        assertEquals(realTs - 60_000L, drained.single().epochStartMs)
    }
}
