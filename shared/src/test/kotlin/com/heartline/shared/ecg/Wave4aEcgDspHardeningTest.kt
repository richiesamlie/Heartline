// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.ecg

import com.heartline.shared.body.BodyComposition
import com.heartline.shared.body.BodyCompositionCheck
import com.heartline.shared.dsp.Biquad
import com.heartline.shared.dsp.decimate
import com.heartline.shared.dsp.filtFilt
import com.heartline.shared.model.EcgPoorReason
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.Sex
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave4aEcgDspHardeningTest {
    @Test
    fun biquadRejectsInvalidParametersAndHandlesInteriorNanSamples() {
        assertThrows(IllegalArgumentException::class.java) { Biquad.lowPass(10.0, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Biquad.highPass(60.0, 100.0) }
        assertThrows(IllegalArgumentException::class.java) { Biquad.notch(0.0, 100.0) }
        assertThrows(IllegalArgumentException::class.java) { Biquad.iirNotch(10.0, 100.0, 0.0) }

        val stage = Biquad.highPass(0.5, 100.0)
        val raw = FloatArray(400) { i -> if (i == 200) Float.NaN else sin(2 * PI * 2.0 * i / 100.0).toFloat() }
        assertTrue(raw.filtFilt(stage).all { it.isFinite() })
        assertTrue(stage.apply(raw).all { it.isFinite() })

        val stream = stage.stream()
        stream.settle(Double.NaN)
        assertTrue(stream.process(1.0).isFinite())
        assertTrue(stream.process(Double.NaN).isFinite())
    }

    @Test
    fun decimateHandlesEdgeTargetsAndAllNanBuckets() {
        val sample = FloatArray(20) { i -> if (i == 7) -3.5f else i.toFloat() }
        assertEquals(0, decimate(sample, 0).size)
        assertEquals(0, decimate(sample, -4).size)
        assertEquals(0, decimate(FloatArray(0), 10).size)

        val single = decimate(sample, 1)
        assertEquals(1, single.size)
        assertEquals(19f, single[0], 1e-6f)

        val allNan = FloatArray(20) { Float.NaN }
        val decNan = decimate(allNan, 4)
        assertEquals(4, decNan.size)
        assertTrue(decNan.all { it == 0f })
    }

    @Test
    fun ecgPipelineAndMorphologyGuardNonPositiveFsOnsetZeroAndZeroAmplitudePeaks() {
        val emptyAnalysis = EcgAnalyzer.analyze(FloatArray(500), 0, EcgSession())
        assertEquals(EcgResult.POOR_RECORDING, emptyAnalysis.result)
        assertEquals(EcgPoorReason.TOO_SHORT, emptyAnalysis.metrics.poorReason)
        assertNull(EcgAnalyzer.hrRange(listOf(Double.NaN, Double.POSITIVE_INFINITY, 800.0)).first)

        assertEquals(0, RPeakDetector.detect(FloatArray(500), 0).size)
        assertEquals(0, GradientQrsDetector.detect(FloatArray(500), 0).size)
        assertTrue(RPeakDetector.rrIntervalsMs(intArrayOf(10, 20), 0).isEmpty())
        assertNull(RPeakDetector.heartRateBpm(intArrayOf(10, 20), 0))
        assertEquals(1.0, QrsDetector.agreement(QrsDetection(intArrayOf(), intArrayOf(), intArrayOf()), 0, 10, 0), 1e-9)

        assertTrue(
            EcgQuality.assess(
                FloatArray(50),
                FloatArray(100),
                QrsDetection(intArrayOf(), intArrayOf(), intArrayOf()),
                listOf(0..99),
                0
            ).isEmpty()
        )
        assertTrue(
            EcgQuality.assess(
                FloatArray(100),
                FloatArray(200),
                QrsDetection(intArrayOf(), intArrayOf(), intArrayOf()),
                listOf(0..199),
                100
            ).isNotEmpty()
        )
        assertEquals(AtrialActivity.NONE, AtrialActivity.of(FloatArray(10), intArrayOf(1), booleanArrayOf(true), 0))
        assertNull(EcgMorphology.template(FloatArray(100), intArrayOf(10), 0))
        assertEquals(0.0, EcgMorphology.timing(DoubleArray(0), 0).qrsMs, 1e-9)
        assertEquals(0.0, EcgContactCheck.kurtosis(FloatArray(0)), 1e-9)

        // Sharp ramp down to onset==0 must not crash with IndexOutOfBoundsException.
        val flatRamp = DoubleArray(500) { i -> if (i in 198..202) 1.0 else 0.0 }
        val timing = EcgMorphology.timing(flatRamp, 10, medianRrS = 0.8)
        assertTrue(timing.qrsMs.isFinite())

        assertEquals("invalid sample rate", EcgContactCheck.diagnose(FloatArray(500), 0).rejected)
        // Too-short window for the 200 ms filter edge margin must fail cleanly instead of throwing.
        assertNotNull(EcgContactCheck.diagnose(FloatArray(500), 1000).rejected)
    }

    @Test
    fun rhythmModelGuardsNanAndOutOfBoundsAndReloadsAfterClearCache() {
        val tree = RhythmModel.Tree(
            feature = intArrayOf(0),
            threshold = doubleArrayOf(0.5),
            left = intArrayOf(1, -1, -1),
            right = intArrayOf(2, -1, -1),
            value = doubleArrayOf(0.0, -2.0, 2.0)
        )
        assertEquals(0.0, tree.predict(doubleArrayOf(Double.NaN)), 1e-9)
        assertEquals(0.0, tree.predict(doubleArrayOf()), 1e-9)

        val model = RhythmModel(
            features = listOf("f0"),
            classes = listOf("a", "b"),
            learningRate = 1.0,
            init = listOf(0.0, 0.0),
            trees = listOf(listOf(tree, tree))
        )
        val p = model.predict(doubleArrayOf(Double.NaN))
        assertEquals(2, p.size)
        assertTrue(p.all { it.isFinite() })

        assertNotNull(RhythmModel.bundled)
        assertNotNull(EctopicBeats.bundled)
        assertNotNull(EcgModels.sinusBeneath)
        assertNotNull(EcgModels.longPr)
        EcgModels.clearCache()
        assertNotNull(RhythmModel.bundled)
        assertNotNull(EctopicBeats.bundled)
        assertNotNull(EcgModels.sinusBeneath)
        assertNotNull(EcgModels.longPr)
    }

    @Test
    fun bodyCompositionGuardsNonFiniteAndNegativeInputs() {
        val raw = RecordSummary.BodyComposition(
            bodyFatPercent = Float.NaN,
            skeletalMuscleKg = Float.NaN,
            bodyWaterKg = Float.POSITIVE_INFINITY,
            bmrKcal = 1500,
            weightKg = 70f,
            heightCm = 175f,
            bodyFatMassKg = -3f,
            impedanceOhm = -10f,
            phaseAngleDeg = Float.NaN
        )
        val report = BodyComposition.report(raw, Sex.MALE, 35)
        assertNull(report.fatLevel)
        assertNull(report.fatMassKg)
        assertNull(report.skeletalMuscleKg)
        assertNull(report.bodyWaterKg)
        assertNull(report.impedanceOhm)
        assertNull(report.phaseAngleDeg)
        assertNull(report.shares)
        assertFalse(BodyCompositionCheck.atSensorFloor(Float.NaN))
        assertNull(BodyComposition.bmi(Float.NaN, 175f))
    }
}
