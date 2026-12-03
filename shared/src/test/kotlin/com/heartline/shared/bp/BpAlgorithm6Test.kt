// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.bp

import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpChannel
import com.heartline.shared.bp.BpOutcome
import com.heartline.shared.bp.BpPipeline
import com.heartline.shared.bp.BpSessionHeader
import com.heartline.shared.bp.BpSessionLog
import com.heartline.shared.bp.BpSessionRecorder
import com.heartline.shared.bp.BpSessionReplay
import com.heartline.shared.bp.BpSessionStreams
import com.heartline.shared.bp.BpTuning
import com.heartline.shared.bp.BpWindowSelector
import com.heartline.shared.bp.CalibrationPoint
import com.heartline.shared.bp.HemodynamicState
import com.heartline.shared.bp.HydrostaticCalibration
import com.heartline.shared.bp.PpgFeatures
import com.heartline.shared.bp.TransitTimes
import com.heartline.shared.bp.WristBcg
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.sample.SyntheticPpg
import com.heartline.shared.sample.SyntheticSession
import com.heartline.shared.sample.SyntheticSession.Spec
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.Outbox
import com.heartline.shared.sync.OutboxItem
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.RecordSink
import com.heartline.shared.sync.SyncTransport
import com.heartline.shared.sync.WatchSyncEngine
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Algorithm 6: every sensor, one estimate per channel, one fused number. Synthetic sessions
 * carry a known pressure, and every channel is generated from the same beats.
 */
class BpAlgorithm6Test {
    /** The user from the report: 104/70 at a resting pulse of about 70. */
    private val base = Spec(systolic = 104.0, diastolic = 70.0, refSystolic = 104.0, stiffness = 0.3, irStiffness = 0.3)

    private fun rounds(precise: Boolean) = (1..3).map { i ->
        val s = SyntheticSession.generate(base.copy(heartRateStart = 68.0 + i, precise = precise, seed = i))
        CalibrationPoint.of(BpPipeline.capture(s.input)!!, 104 + i - 2, 70, 70)
    }

    /**
     * Quick rounds always (the calibration every quick measurement uses); for precise mode also
     * precise rounds, since its ECG-channel PPG must only be compared with rounds of the same source.
     */
    private fun calibration(precise: Boolean = false): BpCalibration =
        BpCalibration("c", 0, rounds(precise = false) + if (precise) rounds(precise = true) else emptyList())

    private fun run(spec: Spec, cal: BpCalibration = calibration(spec.precise)) =
        BpPipeline.run(cal, SyntheticSession.generate(spec).input, 1_000)

    private fun ok(out: BpOutcome) = (out as? BpOutcome.Ok)?.estimate ?: error("no number: $out")

    /** The bathroom episode: pressure 92/60 while the pulse races and the wrist vessels constrict. */
    private val episode = base.copy(
        systolic = 92.0,
        diastolic = 60.0,
        heartRateStart = 125.0,
        heartRateEnd = 110.0,
        stiffness = 0.55,
        irStiffness = 0.35,
        perfusionIndex = 0.45,
        irPerfusionIndex = 0.5,
        pepMs = 70.0,
        seed = 50
    )

    @Test
    fun wristBallistocardiogramRecoversTheTransitTimeChange() {
        fun ptt(sys: Double) = run(base.copy(systolic = sys, seed = 7)).bcgPttMs ?: error("no BCG at $sys")
        val low = ptt(104.0)
        val high = ptt(124.0)
        // 20 mmHg at 0.8 mmHg/ms: 25 ms shorter.
        assertEquals(-25.0, high - low, 5.0)
    }

    @Test
    fun preEjectionPeriodIsMeasuredFromEcgAndBallistocardiogram() {
        for (pep in listOf(100.0, 65.0)) {
            val s = SyntheticSession.generate(base.copy(precise = true, pepMs = pep, seed = 8))
            val p = s.input.precise!!
            val t = TransitTimes.compute(p.ecg, p.ppg, p.fs, p.startNs, s.input.imu.accel, HemodynamicState.STEADY)!!
            assertTrue("pep $pep → $t", t.pepMeasured)
            assertEquals(pep, t.pepMs, 8.0)
        }
    }

    @Test
    fun aStressShortenedPreEjectionFoolsPatButNotTheTrueTransitTime() {
        // Same pressure as calibration, but a stressed heart: PEP 100 → 55 ms.
        val r = run(base.copy(precise = true, pepMs = 55.0, seed = 9))
        val channels = ok(r.outcome).channels.associateBy { it.channel }
        val pat = channels.getValue(BpChannel.PAT)
        val ptt = channels.getValue(BpChannel.ECG_PTT)
        assertTrue("PAT reads high: $pat", pat.systolic > 104 + 15)
        assertEquals(104.0, ptt.systolic, 7.0)
        // And the fusion leans on the true transit time.
        assertTrue("${ok(r.outcome)}", abs(ok(r.outcome).systolic - 104) < abs(pat.systolic - 104))
    }

    @Test
    fun armRaiseMeasuresTheSlopeNowAndMeanPressureWhenItIsLow() {
        // Arm raised slowly from heart level to overhead (13 → 19 s), held, lowered slowly (21 → 27 s).
        val maneuver = { t: Double ->
            when {
                t < 13 -> 0.0
                t < 19 -> 85.0 * (t - 13) / 6
                t < 21 -> 85.0
                t < 27 -> 85.0 * (27 - t) / 6
                else -> 0.0
            }
        }
        // Normal pressure: the slope is measured, the amplitude peak is out of reach (only a lower bound).
        val normal = run(base.copy(precise = true, pitchDeg = maneuver, seconds = 34.0, seed = 10))
        val h = normal.hydro ?: error("no maneuver result")
        assertEquals(1.0, h.sign, 0.0)
        val slope = h.patSlope ?: error("no slope")
        assertEquals(-0.8, slope.mmHgPerMs, 0.8 * 0.2)
        assertNull(h.map)
        assertNotNull(h.mapLowerBound)
        // Very low pressure (mean ≈ 35): the peak is reached and gives the mean pressure without a cuff.
        val low = run(base.copy(precise = true, systolic = 55.0, diastolic = 25.0, pitchDeg = maneuver, seconds = 34.0, seed = 11))
        val map = low.hydro?.map ?: error("no mean pressure: ${low.hydro}")
        assertEquals(35.0, map, 8.0)
    }

    @Test
    fun maneuverFindsTheSignWhenTheWatchIsWornTheOtherWay() {
        // Worn so that a raised hand tilts the accelerometer negative.
        val flipped = { t: Double -> if (t in 13.0..22.0) -80.0 else 0.0 }
        val s = SyntheticSession.generate(base.copy(precise = true, pitchDeg = flipped, seconds = 32.0, seed = 12))
        val p = s.input.precise!!
        val raised = s.spec.startNs + 13_000_000_000L..s.spec.startNs + 22_000_000_000L
        val times = LongArray(p.ppg.size) { p.startNs + (it * 1e9 / p.fs).toLong() }
        val h = HydrostaticCalibration.analyse(p.ppg, times, p.fs, s.input.imu.accel!!, 170.0, raised)!!
        assertEquals(-1.0, h.sign, 0.0)
    }

    @Test
    fun bathroomEpisodeWithAllQuickSensorsIsCloseToTheTruePressure() {
        val r = run(episode)
        val e = ok(r.outcome)
        assertEquals(HemodynamicState.COMPENSATORY, e.state.state)
        assertTrue("$e", abs(e.systolic - 92) <= 8)
        assertTrue("channels ${e.channels}", e.channels.any { it.channel == BpChannel.BCG_PTT })
        // Green PPG alone reads higher than the fusion.
        val green = e.channels.first { it.channel == BpChannel.PWA_GREEN }
        assertTrue("$green vs $e", green.systolic > e.systolic)
    }

    @Test
    fun bathroomEpisodeInPreciseModeIsCloseToTheTruePressure() {
        val e = ok(run(episode.copy(precise = true)).outcome)
        assertTrue("$e", abs(e.systolic - 92) <= 8)
        assertTrue("$e", abs(e.diastolic - 60) <= 8)
    }

    @Test
    fun withoutTheMotionChannelThereIsStillANumberWithAWiderPlusMinus() {
        val full = ok(run(episode).outcome)
        val noImu = ok(run(episode.copy(withImu = false)).outcome)
        assertTrue("$noImu", noImu.uncertaintySys > full.uncertaintySys)
        assertTrue("$noImu", noImu.systolic <= 115)
    }

    @Test
    fun theSteadiestWindowIsChosen() {
        // 20 s of a pulse settling from 110 to 75, then 40 s steady.
        val settling = SyntheticPpg.scenario(SyntheticPpg.Scenario(seconds = 20.0, heartRateStart = 110.0, heartRateEnd = 75.0, seed = 13))
        val steady = SyntheticPpg.scenario(SyntheticPpg.Scenario(seconds = 40.0, heartRateStart = 75.0, seed = 14))
        val raw = settling + steady
        val w = BpWindowSelector.best(raw, 100)!!
        assertTrue("$w", w.steady)
        assertTrue("${w.range}", w.range.first >= 18 * 100)
        assertTrue(BpWindowSelector.shouldStop(raw, 100))
        assertTrue(!BpWindowSelector.shouldStop(settling, 100))
    }

    @Test
    fun theArmsHeightIsFlaggedAndCanStillBeCorrectedInTheTransitChannel() {
        val hanging = base.copy(pitchDeg = { -40.0 }, withIr = false, seed = 15)
        // Algorithm 6.4: the angle no longer moves the number; a posture this far from the
        // calibration's is flagged instead (real cuff checks: the correction made errors larger).
        val e = ok(run(hanging).outcome)
        assertTrue(e.postureDiffers && e.beyondCalibration)
        // The physics is still there when asked for: the transit channel, corrected back.
        val corrected =
            ok(BpPipeline.run(calibration(), SyntheticSession.generate(hanging).input, 1_000, tuning = BpTuning.ALGORITHM_6_3).outcome)
        val bcg = corrected.channels.first { it.channel == BpChannel.BCG_PTT }
        assertEquals(104.0, bcg.systolic, 7.0)
    }

    @Test
    fun rawSessionLogRoundTripsAndReplaysToTheSameReading() {
        val s = SyntheticSession.generate(episode)
        val rec = BpSessionRecorder("s1", "measure", 0L) { 0L }
        val ppg = rec.stream(BpSessionStreams.PPG, *BpSessionStreams.PPG_COLUMNS)
        val times = s.input.greenTimesNs!!
        for (i in s.input.green.indices) ppg.append(times[i], s.input.green[i], s.input.ir!![i], Float.NaN, 0f, 0f, -1f)
        rec.attach(s.input.imu.accel!!)
        rec.event("recording", "start")
        val cal = calibration()
        val direct = BpPipeline.run(cal, s.input, 1_000, log = rec)
        val log = rec.build { copy(mode = BpSessionHeader.MODE_QUICK, algorithm = 6) }
        val bytes = log.encode()
        // A sample for tools/ml/bp-ml/read_session.py (build output only).
        java.io.File("build/tmp/bp-session-sample.hlbp").apply { parentFile.mkdirs() }.writeBytes(bytes)
        val decoded = BpSessionLog.decode(bytes)
        assertEquals(log.header, decoded.header)
        assertEquals(log.streams, decoded.streams)
        assertTrue(decoded.header.values.containsKey("fusion.systolic"))
        assertTrue(decoded.header.values.containsKey("green.upstrokeMs"))
        val replayed = BpSessionReplay.replay(decoded, cal, 1_000)
        assertEquals(ok(direct.outcome).systolic, ok(replayed.outcome).systolic)
    }

    @Test
    fun calibrationRoundsCarryEveryChannel() {
        val cal = calibration(precise = true)
        val p = cal.points.last()
        assertEquals(CalibrationPoint.PRECISE_FS, p.featureFs)
        assertNotNull(p.bcgPttMs ?: p.pttMs)
        assertNotNull(p.patMs)
        assertNotNull(p.pepMs)
        val quick = calibration().points.first()
        assertNotNull(quick.irFeatures)
        assertNotNull(quick.bcgPttMs)
        assertNotNull(quick.gravity)
        assertTrue(PpgFeatures.extract(quick.ppg!!.toFloatArray(), 100) != null)
        // The quick channels still work without a WristBcg average (no motion sensor).
        assertNull(WristBcg.transitMs(null))
    }

    @Test
    fun sessionLogsTravelToThePhoneAndAreAckedAway() = runBlocking {
        val bytes = BpSessionRecorder("sess-1", "measure", 0L) { 0L }.build().encode()
        val pending = mutableMapOf("sess-1" to bytes)
        val outbox = object : Outbox {
            override suspend fun pending(): List<OutboxItem> = emptyList()

            override suspend fun pendingSessions() = pending.toList()

            override suspend fun markDelivered(id: String) {
                pending.remove(id)
            }
        }
        val received = mutableMapOf<String, ByteArray>()
        lateinit var watch: WatchSyncEngine
        lateinit var phone: PhoneSyncEngine
        // Direct wiring: each side hands the other's envelopes straight to its engine.
        val toPhone = object : SyncTransport {
            override val incoming: Flow<Envelope> = emptyFlow()

            override suspend fun send(path: String, data: ByteArray): Boolean {
                phone.handle(Envelope(path, data))
                return true
            }
        }
        val toWatch = object : SyncTransport {
            override val incoming: Flow<Envelope> = emptyFlow()

            override suspend fun send(path: String, data: ByteArray): Boolean {
                watch.handle(Envelope(path, data))
                return true
            }
        }
        val sink = object : RecordSink {
            override suspend fun contains(id: String) = false

            override suspend fun save(meta: RecordMeta, wave: FloatArray?) = Unit

            override suspend fun delete(id: String) = Unit
        }
        watch = WatchSyncEngine(toPhone, outbox)
        phone = PhoneSyncEngine(toWatch, sink, onSessionLog = { id, data -> received[id] = data })
        assertEquals(1, watch.flush())
        assertTrue(received.getValue("sess-1").contentEquals(bytes))
        assertTrue("acked and removed", pending.isEmpty())
        assertEquals("/hl/v1/bp/session/sess-1", Protocol.sessionPath("sess-1"))
    }

    @Test
    fun nanAndSparsePreciseWavesDoNotCrashAndExtractRepairedLevelSlice() {
        val base = SyntheticSession.generate(SyntheticSession.Spec(precise = true, seed = 42)).input
        val precise = base.precise!!
        // Inject Watch8 1-in-5 valid PPG (-1 placeholders) + a NaN sample in both PPG and IMU accel.
        val sparsePpg = FloatArray(precise.ppg.size) { i ->
            when {
                i == 100 -> Float.NaN
                i % 5 == 0 -> precise.ppg[i]
                else -> -1f
            }
        }
        val origAccel = base.imu.accel!!
        val dirtyValues = origAccel.values.copyOf().also { it[0] = Float.NaN }
        val dirtyAccel = com.heartline.shared.bp.SensorStream(origAccel.name, origAccel.columns, origAccel.timestampsNs, dirtyValues)
        val dirtyImu = base.imu.copy(accel = dirtyAccel)
        val noisy = base.copy(green = sparsePpg, imu = dirtyImu, precise = precise.copy(ppg = sparsePpg))

        val cal = calibration(precise = true)
        val out = BpPipeline.run(cal, noisy, 1_000)
        assertTrue("${out.outcome}", out.outcome is BpOutcome.Ok)
        val wave = BpPipeline.extractWave(noisy, out.window)
        assertTrue(wave.isNotEmpty())
        assertTrue("repaired wave must not retain -1 placeholders", wave.none { it == -1f || !it.isFinite() })
    }

    @Test
    fun replayRestoresQuickIrWithNanGreenAndRecentEcg() {
        val ir = SyntheticPpg.generate(30.0, 72.0, 0.5, seed = 9)
        val rec = BpSessionRecorder("s-ir", "measure", 0L) { 0L }
        val ppg = rec.stream(BpSessionStreams.PPG, *BpSessionStreams.PPG_COLUMNS)
        for (i in ir.indices) ppg.append(i * 10_000_000L, Float.NaN, 780_000f - ir[i] * 8_000f, Float.NaN, -1f, 0f, -1f)
        rec.note("rhythm.lastEcg", com.heartline.shared.bp.RecentRhythm.AF.name)

        val log = BpSessionLog.decode(rec.build().encode())
        val input = BpSessionReplay.input(log)
        assertEquals(com.heartline.shared.bp.PpgWave.IR, input.wave)
        assertEquals(com.heartline.shared.bp.RecentRhythm.AF, input.recentEcg)
        assertTrue(input.green.all { it.isFinite() })
    }

    @Test
    fun replayTrimsEcgToAfterLastLeadOff() {
        val rec = BpSessionRecorder("s-ecg", "measure", 0L) { 0L }
        val ppg = rec.stream(BpSessionStreams.PPG, *BpSessionStreams.PPG_COLUMNS)
        for (i in 0 until 20) ppg.append(i * 10_000_000L, 100_000f, -1f, -1f, 0f, -1f, -1f)
        val ecg = rec.stream(BpSessionStreams.ECG, *BpSessionStreams.ECG_COLUMNS)
        for (i in 0 until 20) ecg.append(i * 2_000_000L, 0.1f, -1f, 1f)
        for (i in 20 until 50) ecg.append(i * 2_000_000L, 0.5f, 240_000f, 0f)

        val log = BpSessionLog.decode(rec.build().encode())
        val input = BpSessionReplay.input(log)
        assertEquals(30, input.precise?.ecg?.size)
        assertEquals(40_000_000L, input.precise?.startNs)
    }

    @Test
    fun replayPreservesTransientInternalLeadOffWhenStartNotePresent() {
        val rec = BpSessionRecorder("s-ecg-note", "measure", 0L) { 0L }
        val ppg = rec.stream(BpSessionStreams.PPG, *BpSessionStreams.PPG_COLUMNS)
        for (i in 0 until 20) ppg.append(i * 10_000_000L, 100_000f, -1f, -1f, 0f, -1f, -1f)
        val ecg = rec.stream(BpSessionStreams.ECG, *BpSessionStreams.ECG_COLUMNS)
        for (i in 0 until 20) ecg.append(i * 2_000_000L, 0.1f, -1f, 1f)
        for (i in 20 until 30) ecg.append(i * 2_000_000L, 0.5f, 240_000f, 0f)
        for (i in 30 until 35) ecg.append(i * 2_000_000L, 0.9f, 250_000f, 1f)
        for (i in 35 until 100) ecg.append(i * 2_000_000L, 0.5f, 240_000f, 0f)
        rec.note(BpSessionStreams.NOTE_PRECISE_START_NS, (20 * 2_000_000L).toString())

        val log = BpSessionLog.decode(rec.build().encode())
        val precise = BpSessionReplay.input(log).precise!!
        assertEquals(80, precise.ecg.size)
        assertEquals(40_000_000L, precise.startNs)
        for (i in 10 until 15) {
            assertEquals(0.5f, precise.ecg[i], 1e-6f)
            assertEquals(-1f, precise.ppg[i], 1e-6f)
        }
    }

    @Test
    fun pulseArrivalRejectsBeatsSpanningContiguousMissingPpgGapWhileKeepingWatch8Subsampling() {
        val base = SyntheticSession.generate(Spec(precise = true, seconds = 20.0, seed = 42)).input.precise!!
        val watch8 = FloatArray(base.ppg.size) { i -> if (i % 5 == 0) base.ppg[i] else -1f }
        val watch8Beats = PulseArrival.perBeat(base.ecg, watch8, base.fs)!!
        assertTrue(watch8Beats.size >= PulseArrival.MIN_BEATS)

        val targetR = watch8Beats[watch8Beats.size / 2].first
        val withGap = watch8.copyOf()
        for (i in targetR + 70 until targetR + 120) withGap[i] = -1f

        val filteredBeats = PulseArrival.perBeat(base.ecg, withGap, base.fs)!!
        assertTrue("Beat overlapping a contiguous -1 gap must be excluded", filteredBeats.none { it.first == targetR })
        assertTrue(filteredBeats.size < watch8Beats.size)
    }

    @Test
    fun bpPipelineRejectsPrecisePatWhenAllBeatsSpanContiguousMissingGap() {
        val base = SyntheticSession.generate(Spec(precise = true, seconds = 20.0, seed = 43)).input
        val calPoints = (1..3).map { i ->
            val cap = BpPipeline.capture(SyntheticSession.generate(Spec(precise = true, seconds = 20.0, seed = 50 + i)).input)!!
            CalibrationPoint.of(cap, 122 + i * 2, 80, 70)
        }
        val cal = BpCalibration("p", 0L, calPoints)
        val rawPrecise = base.precise!!
        val peaks = com.heartline.shared.ecg.RPeakDetector.detect(rawPrecise.ecg, rawPrecise.fs)
        val gappedPpg = rawPrecise.ppg.copyOf()
        for (r in peaks) {
            for (i in r + 70 until minOf(r + 120, gappedPpg.size)) gappedPpg[i] = -1f
        }
        // Keep >15% valid samples elsewhere so PpgRepair passes, while every beat's PAT window hits a >4-sample -1 gap.
        val gappedInput = base.copy(precise = rawPrecise.copy(ppg = gappedPpg))
        val result = BpPipeline.run(cal, gappedInput, 1_000L)
        val ok = result.outcome as? BpOutcome.Ok
        if (ok != null) {
            val usedTransit = ok.estimate.channels.any { it.channel == BpChannel.PAT || it.channel == BpChannel.ECG_PTT }
            assertTrue("Expected PAT/ECG_PTT to be rejected when every beat spans a -1 gap: ${ok.estimate.channels}", !usedTransit)
        }
    }

    @Test
    fun hydrostaticCalibrationReturnsNullWithoutValidHeight() {
        val maneuver = { t: Double -> if (t in 13.0..22.0) 80.0 else 0.0 }
        val s = SyntheticSession.generate(base.copy(precise = true, pitchDeg = maneuver, seconds = 32.0, seed = 21))
        val p = s.input.precise!!
        val raised = s.spec.startNs + 13_000_000_000L..s.spec.startNs + 22_000_000_000L
        val times = LongArray(p.ppg.size) { p.startNs + (it * 1e9 / p.fs).toLong() }
        val accel = s.input.imu.accel!!

        assertNull(HydrostaticCalibration.analyse(p.ppg, times, p.fs, accel, null, raised))
        assertNull(HydrostaticCalibration.analyse(p.ppg, times, p.fs, accel, 80.0, raised))
        assertNull(HydrostaticCalibration.analyse(p.ppg, times, p.fs, accel, 260.0, raised))
    }
}
