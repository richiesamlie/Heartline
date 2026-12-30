// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sleep

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.sync.HeartIngestionCoordinator
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepWakeClassifier
import com.heartline.shared.sleep.StagedSleepSummary
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SleepMlEvaluatorTest {
    private lateinit var db: HeartlineDatabase
    private lateinit var repo: HeartRepository

    @Before
    fun setUp() {
        db = HeartlineDatabase.inMemory(ApplicationProvider.getApplicationContext())
        repo = HeartRepository(db.heart())
    }

    @After
    fun tearDown() = db.close()

    private fun makeEpochs(startMs: Long, count: Int, withMot: Boolean = true, withHr: Boolean = true): List<SleepEpoch> =
        List(count) { i ->
            SleepEpoch(
                epochStartMs = startMs + i * 30_000L,
                nMot = if (withMot) 600 else 0,
                enmoMean = if (withMot) 0.008f else null,
                enmoStd = if (withMot) 0.003f else null,
                enmoP90 = if (withMot) 0.012f else null,
                enmoMax = if (withMot) 0.016f else null,
                vmStd = if (withMot) 0.004f else null,
                madVm = if (withMot) 0.002f else null,
                axisStdSum = if (withMot) 0.015f else null,
                anglezMean = if (withMot) -18f + (i % 5) else null,
                anglezStd = if (withMot) 1.5f else null,
                nHr = if (withHr) 30 else 0,
                hrMean = if (withHr) 56f + (i % 4) else null,
                hrStd = if (withHr) 1.2f else null,
                hrMin = if (withHr) 54f else null,
                hrMax = if (withHr) 59f else null,
                hrRmssdProxy = if (withHr) 1.5f else null,
            )
        }

    @Test
    fun stagesCompletedNightIdempotentlyAndSkipsLowCoverageOrOngoing() = runBlocking {
        // UTC midnight = 2026-06-02T23:00:00Z .. 2026-06-02T23:30:00Z (60 epochs = 30 min)
        val sleepStart = 1_780_441_200_000L
        val sleepEnd = sleepStart + 60 * 30_000L
        val sleepDay = SleepAnalyzer.dayOf(sleepEnd, ZoneOffset.UTC)

        repo.storeBatch(
            HrBatch(
                id = "b1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(sleepStart, WatchActivity.ASLEEP),
                    ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeEpochs(sleepStart, 60),
            ),
        )

        var calls = 0
        val fakeStager = SleepStager { features ->
            calls++
            assertEquals(60, features.size)
            assertEquals(OnnxSleepStager.EXPECTED_FEATURES, features[0].size)
            Array(features.size) { i ->
                when (i % 4) {
                    0 -> floatArrayOf(0.8f, 0.1f, 0.05f, 0.05f)
                    1 -> floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f)
                    2 -> floatArrayOf(0.05f, 0.1f, 0.8f, 0.05f)
                    else -> floatArrayOf(0.05f, 0.1f, 0.05f, 0.8f)
                }
            }
        }
        val eval = SleepMlEvaluator(repo, stager = { fakeStager }, zone = { ZoneOffset.UTC })

        // Within 10-min grace window: ongoing -> skipped.
        assertEquals(0, eval.evaluateRecentIfNeeded(sleepEnd + 2 * 60_000L))
        assertEquals(0, calls)

        // After 10-min grace window: staged once.
        val afterGrace = sleepEnd + 15 * 60_000L
        assertEquals(1, eval.evaluateRecentIfNeeded(afterGrace))
        assertEquals(1, calls)

        val stored = repo.sleepStagesSinceDay(0).first()[sleepDay].orEmpty()
        assertEquals(60, stored.size)
        assertEquals(SleepStage.WAKE, stored[0].stage)
        assertEquals(SleepStage.LIGHT, stored[1].stage)
        assertEquals(SleepStage.DEEP, stored[2].stage)
        assertEquals(SleepStage.REM, stored[3].stage)

        // Second pass skips cached night without calling stager again.
        assertEquals(0, eval.evaluateRecentIfNeeded(afterGrace + 60_000L))
        assertEquals(1, calls)

        // Fresh evaluator instance with empty in-memory cache also skips via DB row count check.
        val eval2 = SleepMlEvaluator(repo, stager = { fakeStager }, zone = { ZoneOffset.UTC })
        assertEquals(0, eval2.evaluateRecentIfNeeded(afterGrace + 120_000L))
        assertEquals(1, calls)

        // Low-coverage night on next day is skipped.
        val day2Start = sleepStart + 86_400_000L
        val day2End = day2Start + 60 * 30_000L
        repo.storeBatch(
            HrBatch(
                id = "b2",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(day2Start, WatchActivity.ASLEEP),
                    ActivityChange(day2End, WatchActivity.PASSIVE),
                ),
                // Only 20 epochs out of 60 (< 50%).
                sleepEpochs = makeEpochs(day2Start, 20),
            ),
        )
        assertEquals(0, eval.evaluateRecentIfNeeded(day2End + 15 * 60_000L))
        assertEquals(1, calls)
    }

    @Test
    fun bundledGbdtAssetsLoadAndScoreCleanlyAndCoordinatorTriggersStaging() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val sleepStart = 1_780_441_200_000L
        val epochs = makeEpochs(sleepStart, 60)

        val assetEval = SleepMlEvaluator.fromAssets(ctx, repo)
        try {
            val overnightProbs = assetEval.classifyOvernightShadow(epochs)
            assertNotNull("overnight_motion_hr_gbdt.json must parse from assets", overnightProbs)
            assertEquals(60, overnightProbs!!.size)
            assertTrue(overnightProbs.all { it in 0.0..1.0 })

            val freeLivingProbs = assetEval.classifyFreeLivingShadow(epochs)
            assertNotNull("freeliving_motion_gbdt.json must parse from assets", freeLivingProbs)
            assertEquals(60, freeLivingProbs!!.size)
            assertTrue(freeLivingProbs.all { it in 0.0..1.0 })
        } finally {
            assetEval.close()
        }

        val fakeStager = SleepStager { f -> Array(f.size) { floatArrayOf(0.1f, 0.7f, 0.1f, 0.1f) } }
        val eval = SleepMlEvaluator(repo, stager = { fakeStager }, zone = { ZoneOffset.UTC })
        val coord = HeartIngestionCoordinator(repo, sleepEvaluator = eval)

        val sleepEnd = sleepStart + 60 * 30_000L
        coord.saveBatch(
            HrBatch(
                id = "coord-1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(sleepStart, WatchActivity.ASLEEP),
                    ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                    ActivityChange(sleepEnd + 20 * 60_000L, WatchActivity.PASSIVE),
                ),
                sleepEpochs = epochs,
            ),
        )
        val day = SleepAnalyzer.dayOf(sleepEnd, ZoneOffset.UTC)
        assertEquals(60, repo.sleepStagesForDay(day).size)
    }

    @Test
    fun daytimeEpochBatchFastSkipsFullScanUntilGraceOrOverlap() = runBlocking {
        val sleepStart = 1_780_441_200_000L
        val sleepEnd = sleepStart + 60 * 30_000L
        repo.storeBatch(
            HrBatch(
                id = "night-1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(sleepStart, WatchActivity.ASLEEP),
                    ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeEpochs(sleepStart, 60),
            ),
        )

        var stagerCalls = 0
        val fakeStager = SleepStager { f ->
            stagerCalls++
            Array(f.size) { floatArrayOf(0.1f, 0.7f, 0.1f, 0.1f) }
        }
        val eval = SleepMlEvaluator(repo, stager = { fakeStager }, zone = { ZoneOffset.UTC })
        val coord = HeartIngestionCoordinator(repo, sleepEvaluator = eval)

        // Initial evaluation inside 10-min grace populates fast-path cache and sets nextGraceDueMs.
        assertEquals(0, eval.evaluateRecentIfNeeded(sleepEnd + 2 * 60_000L))
        assertEquals(1, eval.fullEvalCount)
        assertEquals(0, stagerCalls)

        // Daytime batch before grace expires and outside sleep bout -> fast-skipped in O(1).
        val preGraceStart = sleepEnd + 4 * 60_000L
        assertEquals(
            0,
            eval.evaluateRecentIfNeeded(
                referenceMs = sleepEnd + 5 * 60_000L,
                incomingEpochSpan = preGraceStart..(preGraceStart + 59_999L),
            ),
        )
        assertEquals(1, eval.fullEvalCount)

        // Daytime batch after grace expires -> bypasses fast-path and stages the completed night.
        val postGraceStart = sleepEnd + 14 * 60_000L
        assertEquals(
            1,
            eval.evaluateRecentIfNeeded(
                referenceMs = sleepEnd + 15 * 60_000L,
                incomingEpochSpan = postGraceStart..(postGraceStart + 59_999L),
            ),
        )
        assertEquals(2, eval.fullEvalCount)
        assertEquals(1, stagerCalls)

        // Subsequent awake daytime batch with unchanged activities attached (like WatchMonitorOutput) -> fast-skipped.
        val noonStart = sleepEnd + 4 * 3_600_000L
        val unchangedActivities = listOf(
            ActivityChange(sleepStart, WatchActivity.ASLEEP),
            ActivityChange(sleepEnd, WatchActivity.PASSIVE),
        )
        coord.saveBatch(
            HrBatch(
                id = "day-1",
                minutes = emptyList(),
                activities = unchangedActivities,
                sleepEpochs = makeEpochs(noonStart, 18),
            ),
        )
        assertEquals(2, eval.fullEvalCount)

        // Batch carrying a new activity change bypasses the fast-path so the evaluator updates.
        coord.saveBatch(
            HrBatch(
                id = "day-2",
                minutes = emptyList(),
                activities = unchangedActivities + ActivityChange(noonStart + 60 * 60_000L, WatchActivity.ASLEEP),
                sleepEpochs = makeEpochs(noonStart + 30 * 60_000L, 4),
            ),
        )
        assertEquals(3, eval.fullEvalCount)

        // Reset activity back to PASSIVE so delayed overlapping epoch tests the bout-span bypass next.
        val napEnd = noonStart + 65 * 60_000L
        coord.saveBatch(
            HrBatch(
                id = "day-3",
                minutes = emptyList(),
                activities = unchangedActivities + listOf(
                    ActivityChange(noonStart + 60 * 60_000L, WatchActivity.ASLEEP),
                    ActivityChange(napEnd, WatchActivity.PASSIVE),
                ),
            ),
        )
        assertEquals(4, eval.fullEvalCount)

        // Delayed epoch overlapping the sleep bout bypasses fast-path for full evaluation.
        assertEquals(
            0,
            eval.evaluateRecentIfNeeded(
                referenceMs = napEnd + 20 * 60_000L,
                incomingEpochSpan = sleepStart..(sleepStart + 29_999L),
            ),
        )
        assertEquals(5, eval.fullEvalCount)
    }

    @Test
    fun skipsApproximateAndClockOnlyNightsAndStagesOnlyExactBouts() = runBlocking {
        val zone = ZoneOffset.UTC
        val approxStart = java.time.LocalDateTime.of(2026, 12, 1, 23, 0).toInstant(zone).toEpochMilli()
        val exactStart = java.time.LocalDateTime.of(2026, 12, 2, 23, 0).toInstant(zone).toEpochMilli()
        val exactEnd = exactStart + 60 * 30_000L
        val evalNowMs = exactEnd + 20 * 60_000L

        val approxMinutes = (0 until 24).map { i ->
            HrMinute(approxStart + i * 5 * 60_000L, 54, 52, 56, activity = HrContext.SLEEP)
        }
        repo.storeBatch(
            HrBatch(
                id = "approx-only",
                minutes = approxMinutes,
                sleepEpochs = makeEpochs(approxStart, 70),
            ),
        )

        var stagerCalls = 0
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = {
                SleepStager { features ->
                    stagerCalls++
                    Array(features.size) { floatArrayOf(0.05f, 0.75f, 0.15f, 0.05f) }
                }
            },
            zone = { zone },
            now = { evalNowMs },
        )

        // Empty activity_changes (e.g. ACTIVITY_RECOGNITION denied) -> 0 nights staged, stager never called.
        assertEquals(0, eval.evaluateRecentIfNeeded(referenceMs = approxStart + 10 * 3_600_000L))
        assertEquals(0, stagerCalls)

        // With an EXACT night after the historical APPROXIMATE night, only the EXACT night is staged.
        repo.storeBatch(
            HrBatch(
                id = "exact-night",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(exactStart, WatchActivity.ASLEEP),
                    ActivityChange(exactEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeEpochs(exactStart, 60),
            ),
        )
        assertEquals(1, eval.evaluateRecentIfNeeded(referenceMs = evalNowMs))
        assertEquals(1, stagerCalls)
        val stages = repo.sleepStagesSinceDay(SleepAnalyzer.dayOf(approxStart, zone)).first()
        assertTrue(stages.containsKey(SleepAnalyzer.dayOf(exactEnd, zone)))
        assertEquals(null, stages[SleepAnalyzer.dayOf(approxStart + 8 * 3_600_000L, zone)])
    }

    @Test
    fun stagesSparseMotionWithFullHrAndSkipsVeryLowMotion() = runBlocking {
        val zone = ZoneOffset.UTC
        val day1Start = 1_780_441_200_000L
        val day1End = day1Start + 60 * 30_000L
        val day1MotEpochs = makeEpochs(day1Start, 60, withMot = true, withHr = false).filterIndexed { i, _ -> i < 26 }
        val day1HrEpochs = makeEpochs(day1Start, 60, withMot = false, withHr = true)

        repo.storeBatch(
            HrBatch(
                id = "sparse-mot-day1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(day1Start, WatchActivity.ASLEEP),
                    ActivityChange(day1End, WatchActivity.PASSIVE),
                ),
                sleepEpochs = day1HrEpochs + day1MotEpochs,
            ),
        )

        var calls = 0
        val fakeStager = SleepStager { f ->
            calls++
            Array(f.size) { floatArrayOf(0.05f, 0.70f, 0.15f, 0.10f) }
        }
        val eval = SleepMlEvaluator(repo, stager = { fakeStager }, zone = { zone })

        // Night 1: 26/60 = 43.3% motion + 100% HR (>= 25% motion & >= 50% HR) -> staged!
        assertEquals(1, eval.evaluateRecentIfNeeded(day1End + 15 * 60_000L))
        assertEquals(1, calls)
        assertEquals(60, repo.sleepStagesForDay(SleepAnalyzer.dayOf(day1End, zone)).size)

        // Night 2: only 9/60 = 15% motion (< 25% min motion coverage) -> skipped cleanly.
        val day2Start = day1Start + 86_400_000L
        val day2End = day2Start + 60 * 30_000L
        val day2MotEpochs = makeEpochs(day2Start, 60, withMot = true, withHr = false).take(9)
        val day2HrEpochs = makeEpochs(day2Start, 60, withMot = false, withHr = true)
        repo.storeBatch(
            HrBatch(
                id = "sparse-mot-day2",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(day2Start, WatchActivity.ASLEEP),
                    ActivityChange(day2End, WatchActivity.PASSIVE),
                ),
                sleepEpochs = day2HrEpochs + day2MotEpochs,
            ),
        )
        assertEquals(0, eval.evaluateRecentIfNeeded(day2End + 15 * 60_000L))
        assertEquals(1, calls)
        assertTrue(repo.sleepStagesForDay(SleepAnalyzer.dayOf(day2End, zone)).isEmpty())
    }

    @Test
    fun persistedSignatureStoreReStagesAfterRestartWhenMotionOrHrCountsChange() = runBlocking {
        val zone = ZoneOffset.UTC
        val sleepStart = 1_780_441_200_000L
        val sleepEnd = sleepStart + 60 * 30_000L
        val sleepDay = SleepAnalyzer.dayOf(sleepEnd, zone)
        val persisted = mutableMapOf<Long, String>()
        val sigStore = object : SleepSignatureStore {
            override fun get(sleepDay: Long): String? = persisted[sleepDay]

            override fun put(sleepDay: Long, signature: String, pruneBeforeDay: Long) {
                persisted[sleepDay] = signature
            }

            override fun clear() {
                persisted.clear()
            }
        }

        // Initial arrival: 60 HR + 30 motion epochs (valid coverage >= 25%).
        val fullHr = makeEpochs(sleepStart, 60, withMot = false, withHr = true)
        val initialMot = makeEpochs(sleepStart, 60, withMot = true, withHr = false).take(30)
        repo.storeBatch(
            HrBatch(
                id = "sig-1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(sleepStart, WatchActivity.ASLEEP),
                    ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = fullHr + initialMot,
            ),
        )

        var calls = 0
        val stager = SleepStager { f ->
            calls++
            Array(f.size) { floatArrayOf(0.1f, 0.7f, 0.1f, 0.1f) }
        }
        val afterGrace = sleepEnd + 15 * 60_000L

        assertEquals(1, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace))
        assertEquals(1, calls)
        assertTrue(persisted[sleepDay]?.startsWith("v${SleepMlEvaluator.MODEL_SIGNATURE_VERSION}:") == true)

        // Fresh process with identical motCount/hrCount skips re-staging.
        assertEquals(0, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 60_000L))
        assertEquals(1, calls)

        // Delayed motion epochs arrive later for the same night -> higher motCount triggers re-staging after restart.
        val lateMot = makeEpochs(sleepStart, 60, withMot = true, withHr = false).drop(30).take(15)
        repo.storeBatch(HrBatch(id = "sig-2", minutes = emptyList(), sleepEpochs = lateMot))
        assertEquals(1, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 120_000L))
        assertEquals(2, calls)

        // Subsequent restart skips again now that persisted signature reflects 45 motion epochs.
        assertEquals(0, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 180_000L))
        assertEquals(2, calls)

        // Upgrade from legacy unversioned signature forces re-staging and upgrades stored signature prefix.
        persisted[sleepDay] = "$sleepStart:60:45:60"
        assertEquals(1, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 240_000L))
        assertEquals(3, calls)
        assertTrue(persisted[sleepDay]?.startsWith("v${SleepMlEvaluator.MODEL_SIGNATURE_VERSION}:") == true)
    }

    private fun makeActiveEpochs(startMs: Long, count: Int): List<SleepEpoch> =
        List(count) { i ->
            SleepEpoch(
                epochStartMs = startMs + i * 30_000L,
                nMot = 600,
                enmoMean = 0.085f,
                enmoStd = 0.055f,
                enmoP90 = 0.16f,
                enmoMax = 0.25f,
                vmStd = 0.07f,
                madVm = 0.045f,
                axisStdSum = 0.28f,
                anglezMean = 18f + ((i % 4) - 1) * 14f,
                anglezStd = 14f,
                nHr = 30,
                hrMean = 78f + (i % 4),
                hrStd = 2.5f,
                hrMin = 74f,
                hrMax = 83f,
                hrRmssdProxy = 1.1f,
            )
        }

    @Test
    fun openAsleepMidNightDoesNotPrematurelyStageEarlierRestOrNap() = runBlocking {
        val zone = ZoneOffset.UTC
        val napStart = java.time.LocalDateTime.of(2026, 12, 7, 19, 0).toInstant(zone).toEpochMilli()
        val napEnd = napStart + 80 * 30_000L // 40m evening nap on same sleep day
        val bedStart = java.time.LocalDateTime.of(2026, 12, 7, 23, 14).toInstant(zone).toEpochMilli()
        val evalNow = java.time.LocalDateTime.of(2026, 12, 7, 23, 33).toInstant(zone).toEpochMilli()

        repo.storeBatch(
            HrBatch(
                id = "mid-sleep-open",
                minutes = listOf(
                    HrMinute(bedStart + 60_000L, 58, 56, 60, activity = HrContext.REST),
                    HrMinute(bedStart + 11 * 60_000L, 56, 54, 58, activity = HrContext.REST),
                ),
                activities = listOf(
                    ActivityChange(napStart, WatchActivity.ASLEEP),
                    ActivityChange(napEnd, WatchActivity.PASSIVE),
                    ActivityChange(bedStart, WatchActivity.ASLEEP),
                ),
                sleepEpochs = makeEpochs(napStart, 80) + makeEpochs(bedStart, 38),
            ),
        )

        var calls = 0
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = {
                SleepStager { f ->
                    calls++
                    Array(f.size) { floatArrayOf(0.8f, 0.1f, 0.05f, 0.05f) }
                }
            },
            zone = { zone },
        )
        assertEquals(0, eval.evaluateRecentIfNeeded(evalNow))
        assertEquals(0, calls)
        assertTrue(repo.sleepStagesForDay(SleepAnalyzer.dayOf(evalNow, zone)).isEmpty())
    }

    @Test
    fun earlyWakeUsesFreeLivingGbdtPushesSummaryAndReStagesOnPassive() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val freeLiving = ctx.assets.open(SleepMlEvaluator.FREELIVING_MODEL_ASSET).use { stream ->
            SleepWakeClassifier.parse(stream.readBytes().decodeToString(), includeHr = false)
        }
        assertNotNull(freeLiving)

        val zone = ZoneOffset.UTC
        val bed = java.time.LocalDateTime.of(2026, 12, 7, 23, 0).toInstant(zone).toEpochMilli()
        val wakeEpochStart = bed + 240 * 30_000L // 2h of sleep
        val activeCount = 16 // 8m sustained active wake
        val openEvalNow = wakeEpochStart + activeCount * 30_000L

        repo.storeBatch(
            HrBatch(
                id = "early-wake-open",
                minutes = emptyList(),
                activities = listOf(ActivityChange(bed, WatchActivity.ASLEEP)),
                sleepEpochs = makeEpochs(bed, 240) + makeActiveEpochs(wakeEpochStart, activeCount),
            ),
        )

        var calls = 0
        val pushed = mutableListOf<StagedSleepSummary>()
        val stager = SleepStager { f ->
            calls++
            Array(f.size) { i ->
                when (i % 3) {
                    0 -> floatArrayOf(0.05f, 0.80f, 0.10f, 0.05f)
                    1 -> floatArrayOf(0.05f, 0.10f, 0.80f, 0.05f)
                    else -> floatArrayOf(0.05f, 0.10f, 0.05f, 0.80f)
                }
            }
        }
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = { stager },
            freeLivingWake = { freeLiving },
            zone = { zone },
            onNightStaged = { pushed += it },
        )

        // Open ASLEEP with sustained waking motion triggers early-wake staging and summary push.
        assertEquals(1, eval.evaluateRecentIfNeeded(openEvalNow))
        assertEquals(1, calls)
        assertEquals(1, pushed.size)
        val earlySummary = pushed.single()
        assertTrue(earlySummary.endMs in (bed + SleepMlEvaluator.MIN_STAGING_EPOCHS * 30_000L)..wakeEpochStart)
        assertEquals(earlySummary, eval.latestStagedSummary(openEvalNow))

        // Unchanged epochs on next pass do not re-stage.
        assertEquals(0, eval.evaluateRecentIfNeeded(openEvalNow + 30_000L))
        assertEquals(1, calls)

        // Once Health Services later delivers PASSIVE and grace matures, finalized night re-stages and pushes.
        val passiveEnd = openEvalNow + 20 * 30_000L
        repo.storeBatch(
            HrBatch(
                id = "early-wake-closed",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(bed, WatchActivity.ASLEEP),
                    ActivityChange(passiveEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeActiveEpochs(openEvalNow, 20),
            ),
        )
        assertEquals(1, eval.evaluateRecentIfNeeded(passiveEnd + 15 * 60_000L))
        assertEquals(2, calls)
        assertEquals(2, pushed.size)
        assertEquals(passiveEnd, pushed.last().endMs)
        assertEquals(pushed.last(), eval.latestStagedSummary(passiveEnd + 15 * 60_000L))
    }

    @Test
    fun missingTrailingMotionDoesNotTriggerFalseEarlyWake() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val freeLiving = ctx.assets.open(SleepMlEvaluator.FREELIVING_MODEL_ASSET).use { stream ->
            SleepWakeClassifier.parse(stream.readBytes().decodeToString(), includeHr = false)
        }
        assertNotNull(freeLiving)

        val zone = ZoneOffset.UTC
        val bed = java.time.LocalDateTime.of(2026, 12, 7, 23, 0).toInstant(zone).toEpochMilli()
        // 2h sleep motion epochs followed by 20m where sensor/flush missed motion (nMot == 0).
        val evalNow = bed + 280 * 30_000L
        repo.storeBatch(
            HrBatch(
                id = "missing-mot-open",
                minutes = emptyList(),
                activities = listOf(ActivityChange(bed, WatchActivity.ASLEEP)),
                sleepEpochs = makeEpochs(bed, 240, withMot = true, withHr = true),
            ),
        )

        var calls = 0
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = {
                SleepStager { f ->
                    calls++
                    Array(f.size) { floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f) }
                }
            },
            freeLivingWake = { freeLiving },
            zone = { zone },
        )
        assertEquals(0, eval.evaluateRecentIfNeeded(evalNow))
        assertEquals(0, calls)
    }

    @Test
    fun sparseWatch4TrailingMotionTriggersEarlyWakeAndVerySparseDoesNot() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val freeLiving = ctx.assets.open(SleepMlEvaluator.FREELIVING_MODEL_ASSET).use { stream ->
            SleepWakeClassifier.parse(stream.readBytes().decodeToString(), includeHr = false)
        }
        assertNotNull(freeLiving)

        val zone = ZoneOffset.UTC
        val bed = java.time.LocalDateTime.of(2026, 12, 8, 21, 33).toInstant(zone).toEpochMilli()
        val wakeEpochStart = bed + 240 * 30_000L

        // Case A: ~45-50% valid trailing motion (alternating nMot == 0/1 spikes, matching Watch4 AP-suspend bursts) triggers early wake.
        val sparseSleepTail = makeEpochs(bed, 240).mapIndexed { i, ep ->
            if (i >= 200 && i % 2 == 1) ep.copy(nMot = 1, enmoMean = 0f, anglezMean = 0f, anglezStd = 0f) else ep
        }
        val sparseActiveTail = makeActiveEpochs(wakeEpochStart, 24).mapIndexed { i, ep ->
            if (i < 22 && i % 2 == 1) ep.copy(nMot = 0, enmoMean = null, anglezMean = null, anglezStd = null) else ep
        }
        repo.storeBatch(
            HrBatch(
                id = "watch4-sparse-early-wake",
                minutes = emptyList(),
                activities = listOf(ActivityChange(bed, WatchActivity.ASLEEP)),
                sleepEpochs = sparseSleepTail + sparseActiveTail,
            ),
        )
        val pushed = mutableListOf<StagedSleepSummary>()
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = {
                SleepStager { f -> Array(f.size) { floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f) } }
            },
            freeLivingWake = { freeLiving },
            zone = { zone },
            onNightStaged = { pushed += it },
        )
        assertEquals(1, eval.evaluateRecentIfNeeded(wakeEpochStart + 24 * 30_000L))
        assertEquals(1, pushed.size)

        // Case B: too-sparse trailing motion (< 30% trailing valid motion despite latestMotIdx at the end) stays blocked.
        val dbTooSparse = HeartlineDatabase.inMemory(ctx)
        try {
            val repoTooSparse = HeartRepository(dbTooSparse.heart())
            val denseSleep = makeEpochs(bed, 240)
            val mostlyEmptyTail = List(36) { i ->
                val t = wakeEpochStart + i * 30_000L
                val active = makeActiveEpochs(t, 1).single()
                if (i in listOf(0, 1, 2, 3, 4, 35)) {
                    active
                } else {
                    SleepEpoch(
                        epochStartMs = t,
                        nMot = 0,
                        nHr = 30,
                        hrMean = 78f,
                        hrStd = 2f,
                        hrMin = 75f,
                        hrMax = 81f,
                        hrRmssdProxy = 1f,
                    )
                }
            }
            repoTooSparse.storeBatch(
                HrBatch(
                    id = "too-sparse-tail",
                    minutes = emptyList(),
                    activities = listOf(ActivityChange(bed, WatchActivity.ASLEEP)),
                    sleepEpochs = denseSleep + mostlyEmptyTail,
                ),
            )
            val evalTooSparse = SleepMlEvaluator(
                heart = repoTooSparse,
                stager = { SleepStager { f -> Array(f.size) { floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f) } } },
                freeLivingWake = { freeLiving },
                zone = { zone },
            )
            assertEquals(0, evalTooSparse.evaluateRecentIfNeeded(wakeEpochStart + 36 * 30_000L))
        } finally {
            dbTooSparse.close()
        }
    }

    @Test
    fun ignoresOneSampleMotionFragmentsAndUsesWithinNightHrNorm() = runBlocking {
        val zone = ZoneOffset.UTC
        val day1Start = java.time.LocalDateTime.of(2026, 12, 6, 23, 0).toInstant(zone).toEpochMilli()
        val day1End = day1Start + 60 * 30_000L
        val day2Start = day1Start + 86_400_000L
        val day2End = day2Start + 60 * 30_000L

        // Day 1 has high HR (~90 bpm) and 60 epochs of single-sample motion fragments (nMot == 1).
        val oneSampleFragments = List(60) { i ->
            SleepEpoch(
                epochStartMs = day1Start + i * 30_000L,
                nMot = 1,
                enmoMean = 0f,
                enmoStd = 0f,
                enmoP90 = 0f,
                enmoMax = 0f,
                vmStd = 0f,
                madVm = 0f,
                axisStdSum = 0f,
                anglezMean = 0f,
                anglezStd = 0f,
                nHr = 30,
                hrMean = 90f,
                hrStd = 1f,
                hrMin = 88f,
                hrMax = 92f,
                hrRmssdProxy = 1f,
            )
        }
        // Day 2 has full motion + identical normalized night HR around 60 bpm.
        val day2Epochs = makeEpochs(day2Start, 60, withMot = true, withHr = true).map {
            it.copy(hrMean = 60f + ((it.epochStartMs / 30_000L) % 4))
        }
        repo.storeBatch(
            HrBatch(
                id = "sanitize-night",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(day1Start, WatchActivity.ASLEEP),
                    ActivityChange(day1End, WatchActivity.PASSIVE),
                    ActivityChange(day2Start, WatchActivity.ASLEEP),
                    ActivityChange(day2End, WatchActivity.PASSIVE),
                ),
                sleepEpochs = oneSampleFragments + day2Epochs,
            ),
        )

        val seenFeatures = mutableListOf<Array<FloatArray>>()
        val eval = SleepMlEvaluator(
            heart = repo,
            stager = {
                SleepStager { f ->
                    seenFeatures += f
                    Array(f.size) { floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f) }
                }
            },
            zone = { zone },
        )
        // Day 1 is skipped (nMot == 1 sanitized to 0 -> 0% motion coverage); Day 2 stages once using within-night HR.
        assertEquals(1, eval.evaluateRecentIfNeeded(day2End + 15 * 60_000L))
        assertTrue(repo.sleepStagesForDay(SleepAnalyzer.dayOf(day1End, zone)).isEmpty())
        assertEquals(60, repo.sleepStagesForDay(SleepAnalyzer.dayOf(day2End, zone)).size)

        // Compare against staging Day 2 alone with zero priorNights -> identical features confirm NIGHT normalization.
        val dbSolo = HeartlineDatabase.inMemory(ApplicationProvider.getApplicationContext())
        try {
            val repoSolo = HeartRepository(dbSolo.heart())
            repoSolo.storeBatch(
                HrBatch(
                    id = "solo",
                    minutes = emptyList(),
                    activities = listOf(
                        ActivityChange(day2Start, WatchActivity.ASLEEP),
                        ActivityChange(day2End, WatchActivity.PASSIVE),
                    ),
                    sleepEpochs = day2Epochs,
                ),
            )
            val soloFeatures = mutableListOf<Array<FloatArray>>()
            val evalSolo = SleepMlEvaluator(
                heart = repoSolo,
                stager = {
                    SleepStager { f ->
                        soloFeatures += f
                        Array(f.size) { floatArrayOf(0.05f, 0.8f, 0.1f, 0.05f) }
                    }
                },
                zone = { zone },
            )
            assertEquals(1, evalSolo.evaluateRecentIfNeeded(day2End + 15 * 60_000L))
            assertEquals(seenFeatures.single().size, soloFeatures.single().size)
            for (i in seenFeatures.single().indices) {
                org.junit.Assert.assertArrayEquals(soloFeatures.single()[i], seenFeatures.single()[i], 1e-6f)
            }
        } finally {
            dbSolo.close()
        }
    }

    @Test
    fun allWakeDayPersistsStagesWithoutZeroMinuteSummaryOrMaskingPriorNight() = runBlocking {
        val zone = ZoneOffset.UTC
        val night1Start = 1_780_441_200_000L
        val night1End = night1Start + 60 * 30_000L
        val night1Day = SleepAnalyzer.dayOf(night1End, zone)
        // Daytime false-positive bout on the following SleepDay (within 48h).
        val wakeStart = night1End + 24 * 3_600_000L
        val wakeEnd = wakeStart + 60 * 30_000L
        val wakeDay = SleepAnalyzer.dayOf(wakeEnd, zone)

        repo.storeBatch(
            HrBatch(
                id = "all-wake-test",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(night1Start, WatchActivity.ASLEEP),
                    ActivityChange(night1End, WatchActivity.PASSIVE),
                    ActivityChange(wakeStart, WatchActivity.ASLEEP),
                    ActivityChange(wakeEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeEpochs(night1Start, 60, withMot = true, withHr = true) +
                    makeEpochs(wakeStart, 60, withMot = true, withHr = true),
            ),
        )

        val pushed = mutableListOf<StagedSleepSummary>()
        val stagedDays = mutableListOf<Long>()
        // Stage night 1 first (real sleep), then stage the all-WAKE day afterwards.
        val evalFirst = SleepMlEvaluator(
            heart = repo,
            stager = { SleepStager { f -> Array(f.size) { floatArrayOf(0.05f, 0.85f, 0.05f, 0.05f) } } },
            zone = { zone },
            onNightStaged = { pushed += it },
            onDayStaged = { stagedDays += it },
        )
        assertEquals(1, evalFirst.evaluateRecentIfNeeded(night1End + 15 * 60_000L))
        assertEquals(1, pushed.size)
        assertEquals(night1Day, pushed.single().day)
        assertEquals(listOf(night1Day), stagedDays)

        val evalSecond = SleepMlEvaluator(
            heart = repo,
            stager = { SleepStager { f -> Array(f.size) { floatArrayOf(0.95f, 0.02f, 0.02f, 0.01f) } } },
            zone = { zone },
            onNightStaged = { pushed += it },
            onDayStaged = { stagedDays += it },
        )
        assertEquals(1, evalSecond.evaluateRecentIfNeeded(wakeEnd + 15 * 60_000L))
        // Room keeps all-WAKE stages so phone UI displays 0m rather than falling back to v1 asleepMs.
        assertEquals(60, repo.sleepStagesForDay(wakeDay).size)
        assertTrue(repo.sleepStagesForDay(wakeDay).all { it.stage == SleepStage.WAKE })
        // onDayStaged fires so Health Connect can clear any stale v1 bout, while onNightStaged does NOT push 0m.
        assertEquals(listOf(night1Day, wakeDay), stagedDays)
        assertEquals(1, pushed.size)
        // latestStagedSummary skips the newer all-WAKE day and returns night 1.
        assertEquals(night1Day, evalSecond.latestStagedSummary(wakeEnd + 15 * 60_000L)?.day)
    }

    @Test
    fun persistedSkipSignatureSuppressesRepeatedLogsUntilCoverageChanges() = runBlocking {
        val zone = ZoneOffset.UTC
        val sleepStart = 1_780_441_200_000L
        val sleepEnd = sleepStart + 60 * 30_000L
        val sleepDay = SleepAnalyzer.dayOf(sleepEnd, zone)
        val persisted = mutableMapOf<Long, String>()
        val persistedSkips = mutableMapOf<Long, String>()
        var putSkipCalls = 0
        var removeSkipCalls = 0
        val sigStore = object : SleepSignatureStore {
            override fun get(sleepDay: Long): String? = persisted[sleepDay]
            override fun put(sleepDay: Long, signature: String, pruneBeforeDay: Long) {
                persisted[sleepDay] = signature
            }
            override fun getSkip(sleepDay: Long): String? = persistedSkips[sleepDay]
            override fun putSkip(sleepDay: Long, signature: String, pruneBeforeDay: Long) {
                putSkipCalls++
                persistedSkips[sleepDay] = signature
            }
            override fun removeSkip(sleepDay: Long) {
                removeSkipCalls++
                persistedSkips.remove(sleepDay)
            }
            override fun clear() {
                persisted.clear()
                persistedSkips.clear()
            }
        }

        // Low motion coverage (5/60 = 8% < 25%) gets skipped once and persisted.
        repo.storeBatch(
            HrBatch(
                id = "skip-1",
                minutes = emptyList(),
                activities = listOf(
                    ActivityChange(sleepStart, WatchActivity.ASLEEP),
                    ActivityChange(sleepEnd, WatchActivity.PASSIVE),
                ),
                sleepEpochs = makeEpochs(sleepStart, 60, withMot = false, withHr = true) +
                    makeEpochs(sleepStart, 5, withMot = true, withHr = false),
            ),
        )
        val stager = SleepStager { f -> Array(f.size) { floatArrayOf(0.1f, 0.7f, 0.1f, 0.1f) } }
        val afterGrace = sleepEnd + 15 * 60_000L

        assertEquals(0, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace))
        assertEquals(1, putSkipCalls)
        assertTrue(persistedSkips.containsKey(sleepDay))

        // Fresh instance after restart sees persisted skip signature and does not emit/write it again.
        assertEquals(0, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 60_000L))
        assertEquals(1, putSkipCalls)

        // Additional motion epochs push coverage >= 25% -> stages and clears skip signature.
        repo.storeBatch(
            HrBatch(
                id = "skip-2",
                minutes = emptyList(),
                sleepEpochs = makeEpochs(sleepStart + 5 * 30_000L, 20, withMot = true, withHr = false),
            ),
        )
        assertEquals(1, SleepMlEvaluator(repo, { stager }, zone = { zone }, signatureStore = sigStore).evaluateRecentIfNeeded(afterGrace + 120_000L))
        assertEquals(1, removeSkipCalls)
        assertTrue(persistedSkips.isEmpty())
    }
}
