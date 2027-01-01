// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.bp

import com.heartline.shared.sample.SyntheticPpg
import com.heartline.shared.sample.SyntheticSession
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave4aBpHardeningTest {
    private fun round(seed: Int, sys: Int, dia: Int, perfusionIndex: Double = 1.0): CalibrationPoint {
        val raw = SyntheticPpg.generate(25.0, 72.0, 0.6, seed = seed)
        val f = PpgFeatures.extract(raw, 100)!!.copy(perfusionIndex = perfusionIndex)
        return CalibrationPoint(f, sys, dia, 72, raw.toList())
    }

    @Test
    fun hybridModelRejectsMismatchedAndNonFiniteEmbeddingsSafely() {
        val f = PpgFeatures.extract(SyntheticPpg.generate(25.0, 72.0, 0.6, seed = 1), 100)!!
        val samples = (1..14).map { i ->
            val g = PpgFeatures.extract(SyntheticPpg.generate(25.0, 66.0 + i, 0.6, seed = i), 100)!!
            HybridBpModel.Sample(g, null, 140, 85, 143, 82)
        }
        var mode = "normal"
        val trained = HybridBpModel(
            PpgEmbedder { _, _, fv ->
                when (mode) {
                    "mismatch" -> doubleArrayOf(1.0, 2.0)
                    "nan" -> doubleArrayOf(Double.NaN)
                    "inf" -> doubleArrayOf(Double.POSITIVE_INFINITY)
                    else -> doubleArrayOf(fv.heartRateBpm / 60.0)
                }
            }
        ).train(samples)!!
        val estimate = BpEstimate(140, 85, 72)

        mode = "mismatch"
        assertNull(trained.correct(estimate, f, null))

        mode = "nan"
        assertNull(trained.correct(estimate, f, null))

        mode = "inf"
        assertNull(trained.correct(estimate, f, null))
    }

    @Test
    fun bpEstimatorRejectsNonFiniteShapeFeaturesAndReadsAlignedCalibrationPerfusionIndex() {
        val valid = round(1, 120, 80).features
        assertFalse(BpEstimator.isPlausible(valid.copy(areaRatio = Double.NaN)))
        assertFalse(BpEstimator.isPlausible(valid.copy(apgBa = Double.POSITIVE_INFINITY)))
        assertFalse(BpEstimator.isPlausible(valid.copy(apgDa = Double.NEGATIVE_INFINITY)))
        assertFalse(BpEstimator.isPlausible(valid.copy(reflectionDelayMs = Double.NaN)))
        assertFalse(BpEstimator.isPlausible(valid.copy(perfusionIndex = Double.NaN)))

        val r1 = round(1, 120, 80, perfusionIndex = 0.5)
        val r2 = round(2, 122, 82, perfusionIndex = 1.0)
        // Minority point has wrong polarity and bogus perfusionIndex = 0.1 (sorted unaligned median = 0.5; aligned drops 0.0 -> median = 1.0).
        val flippedThird = round(3, 121, 80).let { p ->
            p.copy(features = p.features.copy(inverted = !p.features.inverted, perfusionIndex = 0.1))
        }
        val cal = BpCalibration("c", 0L, listOf(r1, r2, flippedThird))
        val alignedRefPi = cal.aligned().referencePerfusionIndex()
        val unalignedRefPi = cal.referencePerfusionIndex()
        assertEquals(0.5, unalignedRefPi, 1e-6)
        assertEquals(1.0, alignedRefPi, 1e-6)

        val outcome = BpEstimator.estimate(cal, valid.copy(perfusionIndex = 1.0), 1_000L)
        assertTrue(outcome is BpOutcome.Ok)
        assertEquals(0.0, (outcome as BpOutcome.Ok).estimate.channels.single().parts["doubt"]!!, 1e-9)
        assertTrue(BpEstimator.estimate(cal, valid.copy(apgBa = Double.NaN), 1_000L) is BpOutcome.OutOfRange)
    }

    @Test
    fun bpPipelineAnchorsRefDiaToGreenModelAndGuardsNonPositiveFs() {
        val spec = SyntheticSession.Spec(systolic = 139.0, diastolic = 79.0, refSystolic = 139.0, heartRateStart = 80.0)
        val day = BpCalibration.DAY_MS
        val cal = BpCalibration(
            "c",
            0,
            (1..3).map { i ->
                CalibrationPoint.of(BpPipeline.capture(SyntheticSession.generate(spec.copy(seed = i)).input)!!, 130, 74, 80)
            },
            extraPoints = listOf(
                CalibrationPoint.of(
                    BpPipeline.capture(SyntheticSession.generate(spec.copy(seed = 4)).input)!!,
                    152,
                    92,
                    80,
                    atMs = 20 * day
                )
            )
        )
        val now = 20 * day + 60_000L
        val res = BpPipeline.run(cal, SyntheticSession.generate(spec.copy(seed = 30)).input, now)
        val est = (res.outcome as BpOutcome.Ok).estimate
        val fitted = BpEstimator.fit(cal, now, select = BpEstimator.shapeSelector(cal, BpChannel.PWA_GREEN, 100))
        val plainMeanDia = cal.timedPoints().map { it.first.cuffDiastolic }.average()
        assertTrue("refDia=${fitted.refDia} vs plain=$plainMeanDia", abs(fitted.refDia - plainMeanDia) > 3.0)
        // deltaDiastolic from the green channel is referenced against fitted.refDia (~92), not plainMeanDia (~78.5).
        assertEquals(est.channels.first().diastolic - fitted.refDia, est.deltaDiastolic, 10.0)

        // Non-positive sample rate returns PoorSignal / null cleanly instead of crashing.
        val badFs = SyntheticSession.generate(spec.copy(seed = 5)).input.copy(fs = 0)
        assertEquals(BpOutcome.PoorSignal, BpPipeline.run(cal, badFs, now).outcome)
        assertNull(BpPipeline.capture(badFs))
    }

    @Test
    fun bpSessionLogDropsInfinityAndReplayHandlesSingleColumnAndTruncatedStreams() {
        val recorder = BpSessionRecorder("s1", "quick", 1_000L)
        recorder.value("finite", 12.5)
        recorder.value("posInf", Double.POSITIVE_INFINITY)
        recorder.value("negInf", Double.NEGATIVE_INFINITY)
        recorder.value("nan", Double.NaN)
        val headerValues = recorder.build().header.values
        assertEquals(12.5, headerValues["finite"]!!, 1e-9)
        assertFalse(headerValues.containsKey("posInf"))
        assertFalse(headerValues.containsKey("negInf"))
        assertFalse(headerValues.containsKey("nan"))

        // 1-column PPG stream must not throw ArrayIndexOutOfBoundsException during replay.
        val oneCol = SensorStream(
            BpSessionStreams.PPG,
            listOf("green"),
            longArrayOf(0L, 10_000_000L, 20_000_000L),
            floatArrayOf(100f, 102f, 101f)
        )
        val replay = BpSessionReplay.input(BpSessionLog(BpSessionHeader("id", 0L, "quick"), listOf(oneCol)))
        assertEquals(3, replay.green.size)
        assertNull(replay.ir)

        // Truncated values array must be ignored safely rather than crashing.
        val truncated = SensorStream(
            BpSessionStreams.PPG,
            listOf("green", "ir"),
            longArrayOf(0L, 10_000_000L),
            floatArrayOf(100f)
        )
        val emptyReplay = BpSessionReplay.input(BpSessionLog(BpSessionHeader("id2", 0L, "quick"), listOf(truncated)))
        assertEquals(0, emptyReplay.green.size)
        assertNull(emptyReplay.ir)
    }

    @Test
    fun wristBcgAndPpgFeatureHelpersGuardInvalidSpansAndShortSignals() {
        val accelJump = SensorStream(
            "accel",
            listOf("x", "y", "z"),
            LongArray(60) { i -> if (i < 59) i * 10_000_000L else 1_000_000_000_000_000L },
            FloatArray(60 * 3) { 0.1f }
        )
        val triggers = LongArray(15) { i -> (i + 1) * 800_000_000L }
        assertNull(WristBcg.beforePpgFeet(accelJump, triggers))

        val nonIncreasing = SensorStream(
            "accel",
            listOf("x", "y", "z"),
            LongArray(60) { 1_000_000_000L },
            FloatArray(60 * 3) { 0.1f }
        )
        assertNull(WristBcg.beforePpgFeet(nonIncreasing, triggers))

        assertFalse(PpgFeatures.isInverted(floatArrayOf(1f)))
        assertFalse(PpgFeatures.shouldInvert(floatArrayOf(), floatArrayOf(1f), null))
        assertNull(PulseRate.bpm(FloatArray(500) { 1f }, 0))
    }

    @Test
    fun watch4IrFallbackIgnoresBogusGreenPiAndFixesUncertaintyEdgeCases() {
        val raw = SyntheticPpg.generate(20.0, 68.0, 0.5, seed = 7)
        // AC/DC = 0.12 (12% PI) would pass old MAX_AC_DC=0.2, but exceeds MAX_AC_DC=0.05 -> 0.0.
        val bogusPiWave = FloatArray(raw.size) { i -> 100.0f - 12.0f * raw[i] }
        assertEquals(0.0, PpgFeatures.extract(bogusPiWave, 100)!!.perfusionIndex, 0.0)

        // Watch4 calibration: 1 bogus/high green PI (0.28 + 12.63 in legacy saved points) + two 0.0 green
        // rounds alongside valid IR PI (0.61, 0.63, 1.25). Green ref must be 0.0 and IR ref must be 0.63.
        fun pt(seed: Int, sys: Int, dia: Int, greenPi: Double, irPi: Double): CalibrationPoint {
            val f = PpgFeatures.extract(SyntheticPpg.generate(25.0, 72.0, 0.55, seed = seed), 100)!!
            return CalibrationPoint(
                features = f.copy(perfusionIndex = greenPi),
                cuffSystolic = sys,
                cuffDiastolic = dia,
                cuffPulse = 72,
                irFeatures = f.copy(perfusionIndex = irPi)
            )
        }
        val cal = BpCalibration(
            id = "watch4-ir",
            createdAtMs = 0L,
            points = listOf(
                pt(1, 135, 90, greenPi = 12.63, irPi = 0.61),
                pt(2, 129, 89, greenPi = 0.0, irPi = 0.63),
                pt(3, 138, 91, greenPi = 0.0, irPi = 1.25)
            )
        )
        assertEquals(0.0, cal.referencePerfusionIndex(BpChannel.PWA_GREEN), 0.0)
        assertEquals(0.63, cal.referencePerfusionIndex(BpChannel.PWA_IR), 1e-6)

        val measBase = PpgFeatures.extract(SyntheticPpg.generate(25.0, 102.0, 0.55, seed = 8), 100)!!
        val measGreenZero = measBase.copy(perfusionIndex = 0.0)
        val measIrWeak = measBase.copy(perfusionIndex = 0.25) // ratio = 0.25 / 0.63 = 0.397 < 0.6
        assertEquals(0.25 / 0.63, cal.perfusionRatio(measGreenZero, measIrWeak)!!, 1e-6)

        val assessed = HemodynamicStateClassifier.assess(measGreenZero, cal, MeasurementContext.NONE, measIrWeak)
        assertEquals(HemodynamicState.COMPENSATORY, assessed.state)

        val irEst = BpEstimator.estimate(
            calibration = cal,
            features = measGreenZero,
            nowMs = 1_000L,
            channel = BpChannel.PWA_GREEN,
            peerFeatures = measIrWeak
        ) as BpOutcome.Ok
        assertTrue(irEst.estimate.channels.single().parts["doubt"]!! > 0.0)

        // Uncertainty edge cases: sysCov at HR stays finite without w_HR==0 discontinuity,
        // commonSys adds systolic residual misfit above COMMON_SD, and diaRatioVar widens sdDia.
        val ch1 = ChannelEstimate(BpChannel.PWA_GREEN, 130.0, 82.0, 6.0, 5.0, parts = mapOf("residual" to 6.0, "residualDia" to 5.0))
        val ch2 = ChannelEstimate(BpChannel.PWA_IR, 130.0, 82.0, 6.0, 5.0, parts = mapOf("residual" to 6.0, "residualDia" to 5.0))
        assertTrue(BpFusion.commonSys(listOf(ch1, ch2)) > BpFusion.COMMON_SD + 2.0)

        val farDelta = measBase.copy(perfusionIndex = 0.0, upstrokeMs = measBase.upstrokeMs - 30.0)
        val farEst = BpEstimator.estimate(cal, farDelta, 1_000L, peerFeatures = measBase.copy(perfusionIndex = 0.63)) as BpOutcome.Ok
        assertTrue(farEst.estimate.channels.single().parts["extrapolation"]!!.isFinite())
    }

    @Test
    fun watchBpBeyondCalibrationFlagsDiastolicClampAndCalibrationSpanDrift() {
        val baseWave = SyntheticPpg.generate(25.0, 72.0, 0.55, seed = 21)
        val baseFv = PpgFeatures.extract(baseWave, 100)!!

        // 1. DIASTOLIC_LIMITS lower clamp (rawDia=32 clamped to 35).
        val lowDiaCal = BpCalibration(
            "low-dia",
            0L,
            (1..3).map { CalibrationPoint(baseFv, 95, 42, 72) }
        )
        val clampedEst = (BpEstimator.estimate(lowDiaCal, baseFv, 1_000L, hydrostaticMmHg = 10.0) as BpOutcome.Ok).estimate
        assertEquals(35, clampedEst.diastolic)
        assertTrue("rawDia=32 clamped to 35 must flag beyondCalibration", clampedEst.beyondCalibration)

        // 2. Calibration span breach on diastolic alone: with BEYOND_DELTA_SYS=20 and BEYOND_DELTA_DIA=14,
        // hydro=16 shifts rawSys to 104 (within 100..140) and rawDia to 64 (strictly below 80 - 14 = 66).
        val spanCal = BpCalibration(
            "dia-span",
            0L,
            listOf(
                CalibrationPoint(baseFv, 120, 80, 72),
                CalibrationPoint(baseFv, 121, 80, 72),
                CalibrationPoint(baseFv, 119, 80, 72)
            )
        )
        val spanEst = (BpEstimator.estimate(spanCal, baseFv, 1_000L, hydrostaticMmHg = 16.0) as BpOutcome.Ok).estimate
        assertTrue("rawDia=64 outside [66, 94] must flag beyondCalibration", spanEst.beyondCalibration)

        // Verify fitted model carries minDia and maxDia.
        val fitted = BpEstimator.fit(spanCal, 1_000L)
        assertEquals(80.0, fitted.minDia, 1e-6)
        assertEquals(80.0, fitted.maxDia, 1e-6)

        // 3. Pulse-pressure clamp (diastolic clamped to systolic - 15).
        val narrowPpCal = BpCalibration(
            "narrow-pp",
            0L,
            (1..3).map { CalibrationPoint(baseFv, 100, 90, 72) }
        )
        val ppEst = (BpEstimator.estimate(narrowPpCal, baseFv, 1_000L) as BpOutcome.Ok).estimate
        assertEquals(85, ppEst.diastolic)
        assertTrue("diastolic clamped to systolic - 15 must flag beyondCalibration", ppEst.beyondCalibration)
    }
}
