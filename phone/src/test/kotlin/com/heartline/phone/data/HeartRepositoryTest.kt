// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import com.heartline.shared.vitals.Spo2Outcome
import com.heartline.shared.vitals.Spo2Attempt
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.data.AlertRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.heart.PosturalAlertEvaluator
import com.heartline.phone.summary.HeartSummaries
import com.heartline.phone.summary.PosturalSummaries
import com.heartline.phone.sync.HeartIngestionCoordinator
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartBaseline
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.model.EcgResult
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.stress.StressLimits
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import com.heartline.shared.vitals.VitalsLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HeartRepositoryTest {
    private lateinit var db: HeartlineDatabase
    private val notified = mutableListOf<HealthAlert>()
    private lateinit var repo: HeartRepository
    private lateinit var coordinator: HeartIngestionCoordinator

    @Before
    fun setUp() {
        db = HeartlineDatabase.inMemory(ApplicationProvider.getApplicationContext())
        repo = HeartRepository(db.heart())
        coordinator = HeartIngestionCoordinator(repo, onAlert = { notified += it })
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun duplicateAndOutOfOrderCarrierReceiptsCannotDowngradeDelivery() = runBlocking {
        val dao = db.emergency()
        val part = EmergencyReceiptEntity("event", "recipient", 0, "Submitted")
        dao.claim(listOf(part))
        assertEquals(-1L, dao.claim(listOf(part)).single())
        assertEquals(1, dao.result("event", "recipient", 0, "Sent"))
        assertEquals(0, dao.result("event", "recipient", 0, "Failed"))
        assertEquals(1, dao.result("event", "recipient", 0, "Delivered"))
        assertEquals(0, dao.result("event", "recipient", 0, "Sent"))
        assertEquals("Delivered", dao.parts("event").single().status)
        assertEquals(0, dao.undeliverable("event", "recipient", 0))
        dao.claim(listOf(part.copy(event = "other", status = "Sent")))
        assertEquals(1, dao.undeliverable("other", "recipient", 0))
        assertEquals("Failed", dao.parts("other").single().status)
    }

    @Test
    fun batchesAndAlertsAreStoredIdempotently() = runBlocking {
        val now = 1_800_000_000_000L
        val batch = TestDemoData.heartBatch(now)
        coordinator.saveBatch(batch)
        coordinator.saveBatch(batch)
        val stored = repo.minutes(0, Long.MAX_VALUE).first()
        assertEquals(batch.minutes.size, stored.size)

        val alert = TestDemoData.alert(now)
        coordinator.saveAlert(alert)
        coordinator.saveAlert(alert)
        assertEquals(1, repo.alerts.first().size)
        assertEquals(5, repo.alerts.first().single().windowCount)
        assertTrue(notified.isNotEmpty())

        repo.markAlertsRead()
        assertTrue(repo.alerts.first().all { it.read })
    }

    @Test
    fun restingAndHrvSummaries() {
        val minutes = (0 until 20).map { HrMinute(it * 60_000L, 60 + it, 55, 90, 20.0 + it, resting = it % 5 != 0) }
        assertEquals(62, HeartSummaries.resting(minutes))
        assertEquals(31, HeartSummaries.hrv(minutes))
        assertNull(HeartSummaries.resting(minutes.take(3)))
    }

    @Test
    fun sameMinuteFromTwoSourcesIsCombined() = runBlocking {
        // All-day stream first (no HRV), then a rhythm check of the same minute (with HRV).
        coordinator.saveBatch(HrBatch("p", listOf(HrMinute(0, 70, 66, 74, null, activity = HrContext.REST))))
        coordinator.saveBatch(HrBatch("i", listOf(HrMinute(0, 72, 64, 80, 35.0, activity = HrContext.REST))))
        val m = repo.minutes(0, Long.MAX_VALUE).first().single()
        assertEquals(35.0, m.rmssdMs!!, 1e-9)
        assertEquals(64, m.minBpm)
        assertEquals(80, m.maxBpm)
        // A later copy without HRV does not erase it.
        coordinator.saveBatch(HrBatch("p2", listOf(HrMinute(0, 71, 66, 74, null, activity = HrContext.REST))))
        assertEquals(35.0, repo.minutes(0, Long.MAX_VALUE).first().single().rmssdMs!!, 1e-9)
    }

    @Test
    fun restingLeavesOutSleepAndExercise() {
        val rest = (0 until 10).map { HrMinute(it * 60_000L, 64, 60, 68, null, resting = true, activity = HrContext.REST) }
        val sleep = (10 until 30).map { HrMinute(it * 60_000L, 48, 45, 50, 40.0, resting = false, activity = HrContext.SLEEP) }
        val workout = (30 until 60).map { HrMinute(it * 60_000L, 150, 140, 170, null, resting = false, activity = HrContext.EXERCISE) }
        val all = rest + sleep + workout
        assertEquals(64, HeartSummaries.resting(all))
        assertEquals(48 to 45, HeartSummaries.sleep(all))
        // Karvonen zones from a resting 64 to a maximum of 184: 124+, 136+, 148+, 160+, 172+.
        assertEquals(listOf(0, 0, 30, 0, 0), HeartSummaries.zones(all, HeartBaseline.zones(184, 64)))
    }

    @Test
    fun rhythmNotificationShowsItsEcgFollowUp() {
        val alert = AlertRecord("a", AlertKind.IRREGULAR_RHYTHM, 1_000_000L, 90, 5)
        assertNull(HeartSummaries.ecgFollowUp(alert, emptyList()))
        // A poor recording is skipped; the next usable one decides.
        val ecgs = listOf(1_600_000L to EcgResult.POOR_RECORDING, 1_900_000L to EcgResult.SINUS_RHYTHM)
        assertEquals(true, HeartSummaries.ecgFollowUp(alert, ecgs))
        assertEquals(false, HeartSummaries.ecgFollowUp(alert, listOf(1_200_000L to EcgResult.AFIB_SIGNS)))
        // Too late (over two hours after) or before the notification: not a follow-up.
        assertNull(HeartSummaries.ecgFollowUp(alert, listOf(1_000_000L + 3 * 3_600_000L to EcgResult.SINUS_RHYTHM)))
        assertNull(HeartSummaries.ecgFollowUp(alert, listOf(500_000L to EcgResult.SINUS_RHYTHM)))
    }

    @Test
    fun watchLimitsAreKept() = runBlocking {
        var kept: HeartLimits? = null
        val withLimits = HeartIngestionCoordinator(repo, onLimits = { kept = it })
        val limits = HeartLimits(60, 52, high = 92, low = 41, sleepLow = 36, exerciseMax = 186)
        withLimits.saveBatch(HrBatch("b", listOf(HrMinute(0, 60, 58, 62)), limits))
        assertEquals(limits, kept)
    }

    @Test
    fun watchVitalsAreStoredOnceAndDeleted() = runBlocking {
        var kept: VitalsLimits? = null
        val withVitals = HeartIngestionCoordinator(repo, onVitalsLimits = { kept = it })
        val limits = VitalsLimits(spo2Low = 90, spo2DayNormal = 97, spo2NightNormal = 95, spo2NightDrop = 3, tempRise = 1.0f)
        val batch = HrBatch(
            "v",
            emptyList(),
            spo2 = listOf(Spo2Sample(1_000L, 96, HrContext.SLEEP), Spo2Sample(121_000L, 89, HrContext.SLEEP, confirmation = true)),
            skinTemp = listOf(TempSample(2_000L, 34.1f, 22f, HrContext.SLEEP, counted = true)),
            vitals = limits,
        )
        withVitals.saveBatch(batch)
        withVitals.saveBatch(batch)
        assertEquals(listOf(96, 89), repo.spo2Since(0).first().map { it.percent })
        assertEquals(1, repo.tempsSince(0).first().size)
        assertEquals(limits, kept)
        repo.deleteAll()
        assertTrue(repo.spo2Since(0).first().isEmpty() && repo.tempsSince(0).first().isEmpty())
    }

    @Test
    fun aResentAlertNotifiesOnceAndKeepsTheWatchVersion() = runBlocking {
        val shown = mutableListOf<HealthAlert>()
        val coordinator = HeartIngestionCoordinator(repo, onAlert = { shown += it }, watchVersion = { "0.0.2.115-beta.1" })
        val alert = HealthAlert("r", AlertKind.IRREGULAR_RHYTHM, 5L, 90, windowStartsMs = listOf(1, 2, 3, 4, 5))
        // The watch resends until it has the acknowledgement (after a reconnect or an update).
        coordinator.saveAlert(alert)
        coordinator.saveAlert(alert)
        assertEquals(1, shown.size)
        assertEquals("0.0.2.115-beta.1", repo.alerts.first().single().watchVersion)
    }

    @Test
    fun stressReadingsAndVitalNoticesAreKept() = runBlocking {
        var kept: StressLimits? = null
        val coordinator = HeartIngestionCoordinator(repo, onStressLimits = { kept = it })
        val limits = StressLimits(usualRmssd = 40.0, usualBpm = 66, confidence = 1.0, windows = 300)
        coordinator.saveBatch(
            HrBatch(
                "s",
                emptyList(),
                stress = listOf(StressSample(1_000L, 42.0, 66, 30, HrContext.REST), StressSample(2_000L, 60.0, 55, null, HrContext.SLEEP)),
                stressLimits = limits,
            ),
        )
        assertEquals(listOf(30, null), repo.stressSince(0).first().map { it.score })
        assertEquals(30, repo.latestStress.first()!!.score)
        assertEquals(limits, kept)
        // A vital notice keeps its kind and value, so the alert list can tell it from a heart-rate one.
        coordinator.saveAlert(HealthAlert("v", AlertKind.HIGH_HEART_RATE, 5L, 70, vital = VitalAlert.STRESS, value = 81f))
        assertEquals(VitalAlert.STRESS, repo.alerts.first().single().vital)
        repo.deleteAll()
        assertTrue(repo.stressSince(0).first().isEmpty())
    }

    @Test
    fun phoneComputesTheSameBaselineFromItsMinutes() {
        val zone = java.time.ZoneOffset.UTC
        val minutes = (0 until 600).map { HrMinute(it * 120_000L, 62 + it % 5, 58, 70, null, resting = true, activity = HrContext.REST) }
        val history = HeartSummaries.history(minutes, zone)
        val limits = HeartBaseline.limits(history, history.days.last().day, com.heartline.shared.hr.AlertSensitivity.STANDARD, 40, null)
        assertEquals(64, limits.restNormal)
        assertTrue(limits.high in 97..100)
    }

    @Test
    fun bloodOxygenTriesAreKeptTwoWeeks() = runBlocking {
        val day = 86_400_000L
        val old = Spo2Attempt(day, Spo2Outcome.MOVING, retryAtMs = day + 600_000)
        coordinator.saveBatch(HrBatch("a", emptyList(), spo2Attempts = listOf(old)))
        val now = 20 * day
        coordinator.saveBatch(HrBatch("b", emptyList(), spo2Attempts = listOf(Spo2Attempt(now, Spo2Outcome.MEASURED, percent = 97))))
        val kept = repo.spo2AttemptsSince(0).first()
        // Older than 14 days before the newest: gone.
        assertEquals(listOf(now), kept.map { it.tsMs })
        assertEquals(97, kept.single().percent)
        repo.deleteAll()
        assertTrue(repo.spo2AttemptsSince(0).first().isEmpty())
    }

    /** Still readings every 3 minutes, then up: [peak] held for two readings, with [steps] a minute. */
    private fun getUp(upMs: Long, rest: Int = 68, peak: Int = 102, steps: Int? = 40) =
        (5 downTo 1).map { HrMinute(upMs - it * 180_000L, rest, rest - 2, rest + 2, activity = HrContext.REST) } +
            (0..2).map { HrMinute(upMs + it * 180_000L, peak, peak - 3, peak + 3, resting = false, activity = HrContext.ACTIVE, steps = steps) }

    private val day = 86_400_000L
    private val start = 1_800_000_000_000L

    private fun posturalCoordinator(
        on: Boolean = true,
        health: com.heartline.shared.hr.HealthContext = com.heartline.shared.hr.HealthContext(),
    ) = HeartIngestionCoordinator(
        repo,
        evaluator = PosturalAlertEvaluator(
            repo,
            settings = { com.heartline.shared.hr.MonitorSettings(health = health).let { if (on) it else it.withMonitoring(false) } },
            zone = java.time.ZoneOffset.UTC,
        ),
        onAlert = { notified += it },
    )

    @Test
    fun stepsAreStoredAndMerged() = runBlocking {
        coordinator.saveBatch(HrBatch("a", listOf(HrMinute(0, 90, 85, 95, resting = false, activity = HrContext.ACTIVE, steps = 30))))
        coordinator.saveBatch(HrBatch("b", listOf(HrMinute(0, 92, 85, 97, resting = false, activity = HrContext.ACTIVE, steps = 45))))
        coordinator.saveBatch(HrBatch("c", listOf(HrMinute(0, 92, 85, 97, resting = false, activity = HrContext.ACTIVE))))
        assertEquals(45, repo.minutes(0, Long.MAX_VALUE).first().single().steps)
    }

    @Test
    fun risesOnThreeDaysNotifyOnce() = runBlocking {
        val sink = posturalCoordinator()
        // Two days: not yet a pattern.
        sink.saveBatch(HrBatch("d1", getUp(start + 8 * 3_600_000L)))
        sink.saveBatch(HrBatch("d2", getUp(start + day + 8 * 3_600_000L)))
        assertTrue(notified.isEmpty())
        // The third day's rise counts once its 10 minutes have passed (a later reading).
        sink.saveBatch(HrBatch("d3", getUp(start + 2 * day + 8 * 3_600_000L) + HrMinute(start + 2 * day + 8 * 3_600_000L + 15 * 60_000L, 75, 72, 78)))
        val alert = notified.single()
        assertEquals(com.heartline.shared.hr.HeartTrend.POSTURAL_RISE, alert.trend)
        assertEquals(68, alert.normal)
        assertEquals(102, alert.bpm)
        assertEquals(34f, alert.value)
        val stored = repo.alerts.first().single()
        assertEquals(com.heartline.shared.hr.HeartTrend.POSTURAL_RISE, stored.trend)
        assertNull(stored.watchVersion)
        // A fourth day within the cooldown: no second notice.
        sink.saveBatch(HrBatch("d4", getUp(start + 3 * day + 8 * 3_600_000L) + HrMinute(start + 3 * day + 9 * 3_600_000L, 70, 68, 72)))
        assertEquals(1, notified.size)
    }

    @Test
    fun risesAreNotJudgedWhenOffOrWithAPacemaker() = runBlocking {
        val off = posturalCoordinator(on = false)
        val paced = posturalCoordinator(health = com.heartline.shared.hr.HealthContext(heartDevice = com.heartline.shared.hr.Answer.YES))
        for (r in listOf(off, paced)) {
            db.heart().deleteMinutes()
            (0..3).forEach { d -> r.saveBatch(HrBatch("p$d", getUp(start + d * day + 8 * 3_600_000L) + HrMinute(start + d * day + 9 * 3_600_000L, 70, 68, 72))) }
        }
        assertTrue(notified.isEmpty())
    }

    @Test
    fun briskWalkingIsNotGettingUp() = runBlocking {
        val sink = posturalCoordinator()
        (0..3).forEach { d -> sink.saveBatch(HrBatch("w$d", getUp(start + d * day + 8 * 3_600_000L, steps = 118) + HrMinute(start + d * day + 9 * 3_600_000L, 70, 68, 72))) }
        assertTrue(notified.isEmpty())
    }

    /** Still readings before [upMs] only; the watch's probe sees what follows. */
    private fun still(upMs: Long, rest: Int = 68) = (5 downTo 1).map { HrMinute(upMs / 60_000L * 60_000L - it * 180_000L, rest, rest - 2, rest + 2, activity = HrContext.REST) }

    private fun probe(upMs: Long, held: Int = 103) = com.heartline.shared.pots.StandProbe(
        upMs,
        listOf(20_000L, 150_000L, 360_000L).flatMap { at -> (0 until 8).map { k -> com.heartline.shared.pots.StandReading(upMs + at + k * 5_000L, held + k % 3 - 1) } },
        40,
    )

    @Test
    fun theWatchesProbesFindRisesTheSparseReadingsMiss() = runBlocking {
        val sink = posturalCoordinator()
        (0..2).forEach { d ->
            val up = start + d * day + 8 * 3_600_000L + 20_000L
            // Include one passive minute beyond the 10-min stand window so the detector knows [t, t + 10m) has synced.
            val post = HrMinute(up / 60_000L * 60_000L + 15 * 60_000L, 70, 68, 72, activity = HrContext.REST)
            sink.saveBatch(HrBatch("m$d", still(up) + post))
            sink.saveBatch(HrBatch("p$d", emptyList(), stands = listOf(probe(up))))
        }
        val alert = notified.single()
        assertEquals(com.heartline.shared.hr.HeartTrend.POSTURAL_RISE, alert.trend)
        assertEquals(68, alert.normal)
        assertEquals(103, alert.bpm)
    }

    @Test
    fun aProbeCountsOnceItsStillMinutesArrive() = runBlocking {
        val sink = posturalCoordinator()
        // The probe can reach the phone before the passive readings of the minutes before it.
        (0..2).forEach { d -> sink.saveBatch(HrBatch("p$d", emptyList(), stands = listOf(probe(start + d * day + 8 * 3_600_000L)))) }
        assertTrue(notified.isEmpty())
        (0..2).forEach { d ->
            val up = start + d * day + 8 * 3_600_000L
            val post = HrMinute(up / 60_000L * 60_000L + 15 * 60_000L, 70, 68, 72, activity = HrContext.REST)
            sink.saveBatch(HrBatch("m$d", still(up) + post))
        }
        assertEquals(1, notified.size)
    }

    @Test
    fun aProbeBeforePostWindowMinutesArriveDoesNotAlertWhenExerciseFollows() = runBlocking {
        val sink = posturalCoordinator()
        (0..1).forEach { d ->
            val up = start + d * day + 8 * 3_600_000L
            val post = HrMinute(up / 60_000L * 60_000L + 15 * 60_000L, 70, 68, 72, activity = HrContext.REST)
            sink.saveBatch(HrBatch("m$d", still(up) + post))
            sink.saveBatch(HrBatch("p$d", emptyList(), stands = listOf(probe(up))))
        }
        val day2Up = start + 2 * day + 8 * 3_600_000L
        sink.saveBatch(HrBatch("m2-pre", still(day2Up)))
        sink.saveBatch(HrBatch("p2", emptyList(), stands = listOf(probe(day2Up))))
        assertTrue("Probe must wait for [t, t+10m) passive coverage before counting day 2", notified.isEmpty())

        val exercise = (1..12).map { HrMinute(day2Up / 60_000L * 60_000L + it * 60_000L, 115, 110, 120, activity = HrContext.EXERCISE) }
        sink.saveBatch(HrBatch("m2-ex", exercise))
        assertTrue("Exercise minutes inside [t, t+10m) must suppress the pending probe", notified.isEmpty())
    }

    @Test
    fun howTheWearerFeltIsKeptPerRise() = runBlocking {
        repo.setRiseSymptoms(42L, listOf(com.heartline.shared.model.Symptom.DIZZINESS, com.heartline.shared.model.Symptom.FATIGUE))
        assertEquals(listOf(com.heartline.shared.model.Symptom.DIZZINESS, com.heartline.shared.model.Symptom.FATIGUE), repo.riseSymptoms.first()[42L])
        repo.setRiseSymptoms(42L, emptyList())
        assertTrue(repo.riseSymptoms.first().isEmpty())
        coordinator.saveBatch(HrBatch("p", emptyList(), stands = listOf(probe(start))))
        repo.setRiseSymptoms(start, listOf(com.heartline.shared.model.Symptom.PALPITATIONS))
        repo.deleteAll()
        assertTrue(repo.posturalSince(0).first().second.isEmpty())
        assertTrue(repo.riseSymptoms.first().isEmpty())
    }

    @Test
    fun theReportExistsOnlyOnceThereIsAPattern() {
        val zone = java.time.ZoneOffset.UTC
        val minutes = (0..2).flatMap { d -> getUp(start + d * day + 8 * 3_600_000L) }
        val now = start + 2 * day + 9 * 3_600_000L
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val events = PosturalSummaries.events(minutes, emptyList(), now, 30)
        val felt = mapOf(events.first().startMs to listOf(com.heartline.shared.model.Symptom.DIZZINESS))
        val report = PosturalSummaries.report(events, felt, null, now, 30, today, zone, java.util.Locale.UK) { "d$it" to "t" }
        assertEquals(com.heartline.shared.pots.PosturalStatus.PATTERN, report.status)
        assertEquals(3, report.days)
        assertEquals(3, report.riseCount)
        assertEquals(34, report.medianRiseBpm)
        assertEquals(3, report.chart.size)
        assertEquals(29, report.chart.last().index)
        // Newest first, with how the wearer felt and the curve.
        assertEquals(start + 2 * day + 8 * 3_600_000L, report.rises.first().startMs)
        assertEquals(listOf(com.heartline.shared.model.Symptom.DIZZINESS), report.rises.last().symptoms)
        assertTrue(report.curves.getValue(report.rises.first().startMs).any { it.seconds < 0 })
        // Two days in: single rises are no report, so the heart screen shows nothing.
        val earlier = start + day + 9 * 3_600_000L
        assertNull(PosturalSummaries.banner(events.filter { it.startMs < earlier }, null, earlier, zone))
        assertEquals(com.heartline.shared.pots.PosturalStatus.PATTERN, PosturalSummaries.banner(events, null, now, zone)?.status)
        // After a notice, with the rises gone, the report stays as "seen less often".
        val later = now + 20 * day
        assertEquals(com.heartline.shared.pots.PosturalStatus.EASING, PosturalSummaries.banner(events, now, later, zone)?.status)
    }

    @Test
    fun storeBatchPersistsAllTablesAtomically() = runBlocking {
        val batch = HrBatch(
            id = "tx-1",
            minutes = listOf(HrMinute(120_000L, 70, 65, 75, 40.0, activity = HrContext.REST)),
            spo2 = listOf(Spo2Sample(120_000L, 97, HrContext.REST)),
            skinTemp = listOf(TempSample(120_000L, 33.8f, 22.0f, HrContext.REST, counted = false)),
            stress = listOf(StressSample(120_000L, 40.0, 70, 28, HrContext.REST)),
            spo2Attempts = listOf(Spo2Attempt(120_000L, Spo2Outcome.MEASURED, percent = 97)),
            stands = listOf(probe(180_000L)),
        )
        val newest = repo.storeBatch(batch)
        assertEquals(180_000L, newest)
        assertEquals(1, repo.minutes(0, Long.MAX_VALUE).first().size)
        assertEquals(1, repo.spo2Since(0).first().size)
        assertEquals(1, repo.tempsSince(0).first().size)
        assertEquals(1, repo.stressSince(0).first().size)
        assertEquals(1, repo.spo2AttemptsSince(0).first().size)
        assertEquals(1, repo.posturalSince(0).first().second.size)
    }

    @Test
    fun heartIngestionCoordinatorRunsPosturalScanOnPosturalScopeWithoutBlockingSaveBatch() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val asyncCoord = HeartIngestionCoordinator(
                repo,
                evaluator = PosturalAlertEvaluator(
                    repo,
                    settings = { com.heartline.shared.hr.MonitorSettings() },
                    age = {
                        gate.await()
                        null
                    },
                    zone = java.time.ZoneOffset.UTC,
                ),
                posturalScope = scope,
                onAlert = { notified += it },
            )
            asyncCoord.saveBatch(HrBatch("d1", getUp(start + 8 * 3_600_000L)))
            asyncCoord.saveBatch(HrBatch("d2", getUp(start + day + 8 * 3_600_000L)))
            asyncCoord.saveBatch(HrBatch("d3", getUp(start + 2 * day + 8 * 3_600_000L) + HrMinute(start + 2 * day + 8 * 3_600_000L + 15 * 60_000L, 75, 72, 78)))
            // saveBatch returned without blocking on age()'s gate; now release evaluation.
            assertTrue(notified.isEmpty())
            gate.complete(Unit)
            withTimeout(5_000) {
                while (notified.isEmpty()) delay(10)
            }
            assertEquals(1, notified.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun activitiesAreStoredIdempotentlyAndIncludedInBackgroundExport() = runBlocking {
        val t0 = 1_800_000_000_000L
        val batch = HrBatch(
            id = "sleep-1",
            minutes = emptyList(),
            activities = listOf(
                com.heartline.shared.hr.ActivityChange(t0, com.heartline.shared.hr.WatchActivity.ASLEEP),
                com.heartline.shared.hr.ActivityChange(t0 + 7 * 3_600_000L, com.heartline.shared.hr.WatchActivity.PASSIVE),
            ),
        )
        coordinator.saveBatch(batch)
        coordinator.saveBatch(batch)
        assertEquals(2, repo.activitiesSince(0).first().size)
        val exported = repo.backgroundAll(t0 + 8 * 3_600_000L, java.time.ZoneOffset.UTC)
        assertEquals(1, exported.sleep.size)
        assertEquals(7 * 3_600_000L, exported.sleep.single().main!!.asleepMs)
        repo.deleteAll()
        assertTrue(repo.activitiesSince(0).first().isEmpty())
    }

    @Test
    fun sleepEpochsMergePruneAndStagesPersistIdempotently() = runBlocking {
        val dayMs = 86_400_000L
        val oldEpoch = SleepEpoch(epochStartMs = dayMs, nMot = 100, enmoMean = 0.01f)
        coordinator.saveBatch(HrBatch("ep-old", emptyList(), sleepEpochs = listOf(oldEpoch)))

        val t0 = 50 * dayMs
        val motPart = SleepEpoch(epochStartMs = t0, nMot = 600, enmoMean = 0.012f, anglezMean = -12f)
        val hrPart = SleepEpoch(epochStartMs = t0, nHr = 30, hrMean = 57f, hrMin = 55f, hrMax = 60f)
        coordinator.saveBatch(HrBatch("ep-mot", emptyList(), sleepEpochs = listOf(motPart)))
        coordinator.saveBatch(HrBatch("ep-hr", emptyList(), sleepEpochs = listOf(hrPart)))

        // Old epoch > 35d before newest is pruned; t0 has both motion and HR merged.
        assertTrue(repo.sleepEpochsBetween(0, 2 * dayMs).isEmpty())
        val merged = repo.sleepEpochsBetween(t0, t0 + 30_000L).single()
        assertEquals(600, merged.nMot)
        assertEquals(0.012f, merged.enmoMean)
        assertEquals(30, merged.nHr)
        assertEquals(57f, merged.hrMean)

        val stages = listOf(
            SleepStageEpoch(t0, SleepStage.LIGHT, 0.1f, 0.7f, 0.1f, 0.1f),
            SleepStageEpoch(t0 + 30_000L, SleepStage.DEEP, 0.05f, 0.15f, 0.75f, 0.05f),
        )
        repo.replaceSleepStagesForDay(20_000L, stages)
        assertEquals(stages, repo.sleepStagesForDay(20_000L))
        assertEquals(stages, repo.sleepStagesSinceDay(20_000L).first()[20_000L])

        repo.deleteAll()
        assertTrue(repo.allSleepEpochs().isEmpty())
        assertTrue(repo.allSleepStages().isEmpty())
    }

    @Test
    fun heartIngestionCoordinatorRejectsDemoPrefixedBatchesAndAlerts() = runBlocking {
        val t0 = 1_800_000_000_000L
        val demoBatch = HrBatch(
            id = "DEMO-batch-1",
            minutes = listOf(HrMinute(t0, 62, 60, 64, null, activity = HrContext.REST)),
        )
        val demoAlert = HealthAlert(
            id = "demo-alert-1",
            kind = AlertKind.HIGH_HEART_RATE,
            atMs = t0,
            bpm = 140,
            threshold = 120,
        )
        coordinator.saveBatch(demoBatch)
        coordinator.saveAlert(demoAlert)
        assertTrue(repo.minutes(0L, Long.MAX_VALUE).first().isEmpty())
        assertTrue(repo.alerts.first().isEmpty())
    }

    @Test
    fun replaceSleepStagesForDayPrunesOlderThanRetentionWindow() = runBlocking {
        val oldDay = 20_000L
        val oldEpochMs = oldDay * 86_400_000L
        repo.replaceSleepStagesForDay(
            oldDay,
            listOf(SleepStageEpoch(oldEpochMs, SleepStage.LIGHT, 0.1f, 0.7f, 0.1f, 0.1f)),
        )
        assertEquals(1, repo.sleepStagesForDay(oldDay).size)

        val recentDay = oldDay + HeartRepository.SLEEP_STAGES_KEPT_DAYS + 5L
        val recentEpochMs = recentDay * 86_400_000L
        repo.replaceSleepStagesForDay(
            recentDay,
            listOf(SleepStageEpoch(recentEpochMs, SleepStage.DEEP, 0.1f, 0.1f, 0.7f, 0.1f)),
        )
        assertTrue(repo.sleepStagesForDay(oldDay).isEmpty())
        assertEquals(1, repo.sleepStagesForDay(recentDay).size)
    }

    @Test
    fun storeBatchMergesLargeMultiMinuteBatchAccurately() = runBlocking {
        val minutes1 = (0 until 120).map { i ->
            HrMinute(i * 60_000L, 65 + (i % 10), 60, 75, null, activity = HrContext.REST)
        }
        val minutes2 = (0 until 120 step 2).map { i ->
            HrMinute(i * 60_000L, 68 + (i % 10), 58, 82, 32.0, activity = HrContext.REST)
        }
        coordinator.saveBatch(HrBatch("bulk-1", minutes1))
        coordinator.saveBatch(HrBatch("bulk-2", minutes2))

        val stored = repo.minutes(0L, Long.MAX_VALUE).first()
        assertEquals(120, stored.size)
        val merged0 = stored.first { it.minuteStartMs == 0L }
        assertEquals(58, merged0.minBpm)
        assertEquals(82, merged0.maxBpm)
        assertEquals(32.0, merged0.rmssdMs!!, 1e-9)
        assertNull(stored.first { it.minuteStartMs == 60_000L }.rmssdMs)
    }

    @Test
    fun duplicateBatchIdDoesNotReMergeStoredMinuteOrReEmitLimits() = runBlocking {
        var limitsCalls = 0
        val coord = HeartIngestionCoordinator(repo, onLimits = { limitsCalls++ })
        val limits = HeartLimits(60, 52, high = 95, low = 45, sleepLow = 38, exerciseMax = 185)
        coord.saveBatch(
            HrBatch(
                id = "seed-1",
                minutes = listOf(HrMinute(120_000L, 60, 58, 62, activity = HrContext.REST, sampleCount = 1)),
            ),
        )
        val batch = HrBatch(
            id = "dup-1",
            minutes = listOf(HrMinute(120_000L, 90, 80, 95, activity = HrContext.REST, sampleCount = 1)),
            limits = limits,
        )
        coord.saveBatch(batch)
        coord.saveBatch(batch)

        // Merged once with seed-1: (60 + 90) / 2 = 75; duplicate dup-1 does not re-merge towards 90.
        assertEquals(75, repo.minutes(0L, Long.MAX_VALUE).first().single().avgBpm)
        assertEquals(1, limitsCalls)

        coord.saveBatch(batch.copy(id = "next-1", minutes = listOf(HrMinute(120_000L, 91, 80, 95, activity = HrContext.REST, sampleCount = 1)), limits = null))
        assertEquals(83, repo.minutes(0L, Long.MAX_VALUE).first().single().avgBpm)
    }

    @Test
    fun unreadAlertCountTracksReadTransitionsOnlyWhenUnreadRowsExist() = runBlocking {
        assertEquals(0, repo.unreadAlertCount.first())

        val alert1 = HealthAlert("a1", AlertKind.HIGH_HEART_RATE, 1_000_000L, 140, threshold = 130, context = HrContext.REST)
        val alert2 = HealthAlert("a2", AlertKind.LOW_HEART_RATE, 2_000_000L, 38, threshold = 40, context = HrContext.REST)
        assertTrue(repo.storeAlert(alert1))
        assertEquals(1, repo.unreadAlertCount.first())
        assertTrue(repo.storeAlert(alert2))
        assertEquals(2, repo.unreadAlertCount.first())

        repo.markAlertsRead()
        assertEquals(0, repo.unreadAlertCount.first())
        assertTrue(repo.alerts.first().all { it.read })

        // Repeated markAlertsRead when all alerts are already read leaves count at 0 without reopening unread state.
        repo.markAlertsRead()
        assertEquals(0, repo.unreadAlertCount.first())
    }

    @Test
    fun sleepTablesAreErasedByDeleteAllAndIncludedInPreviousReading() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val records = com.heartline.phone.data.RecordRepository(
            db.records(),
            com.heartline.phone.data.WaveStore(java.io.File(ctx.cacheDir, "waves-test-${System.nanoTime()}")),
        )
        val activityAt = 5_000_000L
        val epochAt = 6_000_000L
        repo.storeBatch(
            HrBatch(
                id = "sleep-erase-test",
                minutes = emptyList(),
                activities = listOf(com.heartline.shared.hr.ActivityChange(activityAt, com.heartline.shared.hr.WatchActivity.ASLEEP)),
                sleepEpochs = listOf(SleepEpoch(epochAt, nMot = 10, nHr = 5)),
            ),
        )
        repo.replaceSleepStagesForDay(
            20_000L,
            listOf(SleepStageEpoch(epochAt, SleepStage.DEEP, 0.05f, 0.15f, 0.75f, 0.05f)),
        )
        assertEquals(epochAt, records.previousReading(7_000_000L).first())
        assertEquals(activityAt, records.previousReading(5_500_000L).first())

        repo.deleteAll()
        assertTrue(repo.activitiesSinceOnce(0L).isEmpty())
        assertTrue(repo.allSleepEpochs().isEmpty())
        assertTrue(repo.allSleepStages().isEmpty())
        assertEquals(null, records.previousReading(7_000_000L).first())
    }

    @Test
    fun watchPostedEventsAreEvaluatedOnceWithoutDuplicatingThePhoneNotification() = runBlocking {
        val stored = mutableListOf<HealthAlert>()
        val heartRepo = HeartRepository(db.heart(), onStored = { stored += it })
        val coord = HeartIngestionCoordinator(heartRepo, onAlert = { notified += it })
        val event = HealthAlert("wear", AlertKind.LOW_HEART_RATE, 123L, 38, threshold = 45, watchPosted = true)
        repeat(2) { coord.saveAlert(event) }
        assertEquals(listOf(event), stored)
        assertEquals(0, notified.size)
    }

    @Test
    fun onlyOneClaimPerSmsPartAndNoDeliveryDowngrade() = runBlocking {
        val emergencyRepo = EmergencyRepository(db)
        val rows = List(3) { com.heartline.phone.emergency.EmergencyReceipt("event", "person", it, com.heartline.phone.emergency.DeliveryState.UNKNOWN) }
        assertEquals(3, emergencyRepo.claim(rows).count { it != -1L })
        assertEquals(3, emergencyRepo.claim(rows).count { it == -1L })
        emergencyRepo.recordResult("event", "person", 0, com.heartline.phone.emergency.DeliveryState.DELIVERED)
        emergencyRepo.recordResult("event", "person", 0, com.heartline.phone.emergency.DeliveryState.SENT)
        assertEquals(
            com.heartline.phone.emergency.DeliveryState.DELIVERED,
            emergencyRepo.receipts().first().first { it.part == 0 }.status,
        )
    }

    @Test
    fun largeAndRepeatedBatchesPreserveEveryMinute() = runBlocking {
        for (size in listOf(0, 1, 499, 500, 501, 999, 1000, 1501)) {
            val rows = List(size) { HrMinute(it * 60_000L, 70, 66, 74, null, activity = HrContext.REST) }
            coordinator.saveBatch(HrBatch("p-$size", rows + rows.take(1)))
            assertEquals(rows.map { it.minuteStartMs }.toSet(), repo.minutes(0, Long.MAX_VALUE).first().map { it.minuteStartMs }.toSet())
        }
        val epochs = List(1050) { SleepEpoch(epochStartMs = 1_800_000_000_000L + it * 30_000L, nMot = 10, nHr = 5) }
        coordinator.saveBatch(HrBatch("sleep-bulk", emptyList(), sleepEpochs = epochs + epochs.take(1)))
        assertEquals(epochs.map { it.epochStartMs }.toSet(), repo.allSleepEpochs().map { it.epochStartMs }.toSet())
    }
}
