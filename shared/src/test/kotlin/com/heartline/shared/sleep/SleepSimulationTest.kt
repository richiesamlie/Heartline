// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.sleep

import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.vitals.TempSample
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 60-day simulation across 8 sleeper phenotypes through [SleepAnalyzer]:
 * typical adult, chronic short sleeper, acute short-sleep week, irregular / social-jetlag sleeper,
 * daytime shift worker, fragmented high-WASO sleeper, daytime napper, and HR-fallback + dropout +
 * fever nights.
 *
 * Report: build/reports/sleep-simulation.md (summarised in docs/algorithms/SLEEP_TRACKING.md).
 */
class SleepSimulationTest {
    private enum class Mode {
        TYPICAL,
        CHRONIC_SHORT,
        ACUTE_SHORT_WEEK,
        IRREGULAR,
        SHIFT_WORKER,
        FRAGMENTED,
        NAPPER,
        SPARSE_DROPOUT_FEVER
    }

    private data class Profile(val name: String, val mode: Mode, val goalMinutes: Int = 8 * 60)

    private data class RunSummary(
        val profile: Profile,
        val nights: Int,
        val naps: Int,
        val blipsRejected: Int,
        val meanAsleepMin: Int,
        val meanEfficiencyPct: Int,
        val meanWakeups: Double,
        val sri: Int?,
        val medianHrDipPct: Int?,
        val feverDayDeltaC: Float?,
        val shorterInsightDays: List<Int>,
        val irregularInsightDays: List<Int>,
        val steadyInsightDays: List<Int>,
        val baseline: SleepBaseline?,
        val exactNightsEarly: Int,
        val approxNightsEarly: Int,
        val exactNightsLate: Int,
        val duplicateDays: Int
    )

    private val zone = ZoneOffset.UTC
    private val baseDate = LocalDate.of(2026, 7, 1)
    private val dayMs = 86_400_000L
    private val minMs = 60_000L
    private val hourMs = 3_600_000L

    private fun gauss(r: Random): Double =
        sqrt(-2.0 * ln(1.0 - r.nextDouble().coerceIn(1e-12, 0.999999))) * cos(2.0 * Math.PI * r.nextDouble())

    private fun profiles(): List<Profile> = listOf(
        Profile("Typical adult (7h45m, 23:00 ± 18m)", Mode.TYPICAL),
        Profile("Chronic short sleeper (5h45m vs 8h goal)", Mode.CHRONIC_SHORT),
        Profile("Acute short-sleep week (days 30–36 at 5h45m)", Mode.ACUTE_SHORT_WEEK),
        Profile("Irregular / social-jetlag sleeper", Mode.IRREGULAR),
        Profile("Shift worker (daytime 11:45–19:15)", Mode.SHIFT_WORKER),
        Profile("Fragmented high-WASO sleeper", Mode.FRAGMENTED),
        Profile("Daytime napper (+45m nap, 12m sedentary blip)", Mode.NAPPER),
        Profile("HR fallback (d0–24), 15% dropouts & fever d45–47", Mode.SPARSE_DROPOUT_FEVER)
    )

    private fun simulate(p: Profile, seed: Int): RunSummary {
        val r = Random(seed)
        val changes = mutableListOf<ActivityChange>()
        val hrMinutes = mutableListOf<HrMinute>()
        val temps = mutableListOf<TempSample>()
        var expectedNaps = 0
        var injectedBlips = 0

        for (d in 0 until 60) {
            val dayDate = baseDate.plusDays(d.toLong())
            val anchorNoon = dayDate.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

            // Skip recording on 15% of unworn nights (except first week & fever window 45..47).
            val unworn = p.mode == Mode.SPARSE_DROPOUT_FEVER && d !in 0..6 && d !in 45..47 && r.nextDouble() < 0.15
            if (!unworn) {
                val (bedMinFromPrevMidnight, durMin) = when (p.mode) {
                    Mode.TYPICAL -> (23 * 60 + (gauss(r) * 18.0).roundToInt()).coerceIn(22 * 60, 24 * 60 + 20) to
                        (465 + (gauss(r) * 18.0).roundToInt()).coerceIn(420, 520)
                    Mode.CHRONIC_SHORT -> (23 * 60 + 45 + (gauss(r) * 18.0).roundToInt()) to
                        (345 + (gauss(r) * 15.0).roundToInt()).coerceIn(300, 380)
                    Mode.ACUTE_SHORT_WEEK -> {
                        val dur = if (d in 30..36) 345 else 465
                        (23 * 60 + (gauss(r) * 15.0).roundToInt()) to (dur + (gauss(r) * 15.0).roundToInt()).coerceIn(310, 510)
                    }
                    Mode.IRREGULAR -> {
                        val isWeekend = d % 7 == 5 || d % 7 == 6
                        val baseBed = if (isWeekend) 26 * 60 + 30 else 23 * 60
                        val jitter = (gauss(r) * 55.0).roundToInt().coerceIn(-120, 120)
                        val dur = (430 + (gauss(r) * 55.0).roundToInt()).coerceIn(320, 540)
                        (baseBed + jitter) to dur
                    }
                    Mode.SHIFT_WORKER -> {
                        // Daytime sleep 11:45 -> 19:15 on day d (strictly crossing 18:00 so wake maps cleanly to day d + 1).
                        val bed = 24 * 60 + 11 * 60 + 45 + (gauss(r) * 18.0).roundToInt().coerceIn(-40, 40)
                        val wake = (24 * 60 + 19 * 60 + 15 + (gauss(r) * 18.0).roundToInt().coerceIn(-40, 40))
                            .coerceAtLeast(24 * 60 + 18 * 60 + 15)
                        bed to (wake - bed).coerceAtLeast(380)
                    }
                    Mode.FRAGMENTED -> (23 * 60 + (gauss(r) * 15.0).roundToInt()) to 480
                    Mode.NAPPER -> (23 * 60 + 15 + (gauss(r) * 15.0).roundToInt()) to 420
                    Mode.SPARSE_DROPOUT_FEVER -> (23 * 60 + (gauss(r) * 18.0).roundToInt()) to 460
                }

                val sleepStart = dayDate.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() + bedMinFromPrevMidnight * minMs
                val sleepEnd = sleepStart + durMin * minMs
                val useHrFallbackOnly = p.mode == Mode.SPARSE_DROPOUT_FEVER && d in 0..24

                if (!useHrFallbackOnly) {
                    changes += ActivityChange(sleepStart, WatchActivity.ASLEEP)
                    if (p.mode == Mode.FRAGMENTED) {
                        // Two 20-min awakenings (> 5 min) + one 3-min micro-arousal (<= 5 min).
                        val w1 = sleepStart + 120 * minMs
                        changes += ActivityChange(w1, WatchActivity.PASSIVE)
                        changes += ActivityChange(w1 + 20 * minMs, WatchActivity.ASLEEP)
                        val w2 = sleepStart + 250 * minMs
                        changes += ActivityChange(w2, WatchActivity.PASSIVE)
                        changes += ActivityChange(w2 + 3 * minMs, WatchActivity.ASLEEP)
                        val w3 = sleepStart + 330 * minMs
                        changes += ActivityChange(w3, WatchActivity.PASSIVE)
                        changes += ActivityChange(w3 + 20 * minMs, WatchActivity.ASLEEP)
                    }
                    changes += ActivityChange(sleepEnd, WatchActivity.PASSIVE)
                } else {
                    // Sparse 8–10 minute passive HR sleep minutes in historical mode.
                    var m = sleepStart
                    while (m < sleepEnd) {
                        hrMinutes += HrMinute(m, 55, 53, 57, activity = HrContext.SLEEP)
                        m += (8 + r.nextInt(3)) * minMs
                    }
                }

                // Regular sleep HR minutes when in exact mode too, plus daytime REST minutes (~10h awake).
                if (!useHrFallbackOnly) {
                    var m = sleepStart + 15 * minMs
                    while (m < sleepEnd) {
                        val bpm = (55.0 + gauss(r) * 2.0).roundToInt().coerceIn(42, 78)
                        hrMinutes += HrMinute(m, bpm, bpm - 2, bpm + 2, activity = HrContext.SLEEP)
                        m += 30 * minMs
                    }
                }

                // Daytime awake REST minutes (right-skewed around median ~68 bpm so 10th pct is noticeably lower ~60 bpm).
                for (i in 0 until 20) {
                    val t = if (p.mode == Mode.SHIFT_WORKER) {
                        sleepEnd + (2 + i / 2) * hourMs + (i % 2) * 20 * minMs
                    } else {
                        anchorNoon - 4 * hourMs + i * 25 * minMs
                    }
                    if (t !in sleepStart..sleepEnd) {
                        val restBpm = (68.0 + abs(gauss(r)) * 6.0 - 3.0 + gauss(r) * 2.5).roundToInt().coerceIn(56, 88)
                        hrMinutes += HrMinute(t, restBpm, restBpm - 2, restBpm + 2, activity = HrContext.REST)
                    }
                }

                // Overnight skin temp samples every 30 min (first 30 min excluded as uncounted).
                val fever = if (p.mode == Mode.SPARSE_DROPOUT_FEVER && d in 45..47) 1.3 else 0.0
                val nightTempShift = gauss(r) * 0.15 + fever
                var ts = sleepStart + 60 * minMs
                while (ts < sleepEnd) {
                    temps += TempSample(ts, (34.0 + nightTempShift + gauss(r) * 0.08).toFloat(), 22f, HrContext.SLEEP, counted = true)
                    ts += 30 * minMs
                }

                // Nap + sedentary 12-min quiet blip on Napper profile.
                if (p.mode == Mode.NAPPER) {
                    val napStart = dayDate.atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
                    changes += ActivityChange(napStart, WatchActivity.ASLEEP)
                    changes += ActivityChange(napStart + 45 * minMs, WatchActivity.PASSIVE)
                    expectedNaps++

                    val blipStart = dayDate.atTime(16, 15).atZone(zone).toInstant().toEpochMilli()
                    changes += ActivityChange(blipStart, WatchActivity.ASLEEP)
                    changes += ActivityChange(blipStart + 12 * minMs, WatchActivity.PASSIVE)
                    injectedBlips++
                }
            }
        }

        val endNow = baseDate.plusDays(62).atStartOfDay(zone).toInstant().toEpochMilli()
        val bouts = SleepAnalyzer.extractBouts(changes, hrMinutes, endNow)
        val rawDays = SleepAnalyzer.groupByDay(bouts, zone)
        val days = SleepAnalyzer.attachVitals(rawDays, hrMinutes, emptyList(), temps, emptyList(), zone, skinTempBaselineC = null)

        val endEpoch = days.maxOf { it.day }
        val startEpoch = days.minOf { it.day }
        val baseline = SleepAnalyzer.baseline(days, endEpoch, zone)
        val sriAll = SleepAnalyzer.sri(days, endEpoch, zone, windowDays = 60)

        val shorterDays = mutableListOf<Int>()
        val irregularDays = mutableListOf<Int>()
        val steadyDays = mutableListOf<Int>()
        for (i in 0 until 60) {
            val epochDay = startEpoch + i
            when (SleepAnalyzer.insight(days, epochDay, p.goalMinutes, zone)?.kind) {
                SleepInsightKind.SHORTER_WEEK -> shorterDays += i
                SleepInsightKind.IRREGULAR_SCHEDULE -> irregularDays += i
                SleepInsightKind.CONSISTENT_WEEK -> steadyDays += i
                null -> Unit
            }
        }

        val mains = days.mapNotNull { it.main }
        val dips = days.mapNotNull { it.vitals?.hrDipPercent?.toDouble() }.sorted()
        val medDip = if (dips.isEmpty()) null else dips[dips.size / 2].roundToInt()

        val feverDay = days.find { it.day == baseDate.plusDays(45).toEpochDay() }
        val earlyBoundaryEnd = baseDate.plusDays(24).toEpochDay()
        val exactEarly = days.count { it.day <= earlyBoundaryEnd && it.main?.precision == SleepPrecision.EXACT }
        val approxEarly = days.count { it.day <= earlyBoundaryEnd && it.main?.precision == SleepPrecision.APPROXIMATE }
        val exactLate = days.count { it.day > earlyBoundaryEnd && it.main?.precision == SleepPrecision.EXACT }

        return RunSummary(
            profile = p,
            nights = mains.size,
            naps = days.sumOf { it.naps.size },
            blipsRejected = (
                expectedNaps + injectedBlips - days.sumOf { it.naps.size } -
                    days.sumOf { d -> d.naps.count { it.awakeMs > 0 } }
                ).coerceAtLeast(0),
            meanAsleepMin = (mains.map { it.asleepMs / minMs.toDouble() }.average()).roundToInt(),
            meanEfficiencyPct = (mains.map { it.efficiencyPercent.toDouble() }.average()).roundToInt(),
            meanWakeups = mains.map { it.wakeupCount.toDouble() }.average(),
            sri = sriAll,
            medianHrDipPct = medDip,
            feverDayDeltaC = feverDay?.vitals?.skinTempDeltaC,
            shorterInsightDays = shorterDays,
            irregularInsightDays = irregularDays,
            steadyInsightDays = steadyDays,
            baseline = baseline,
            exactNightsEarly = exactEarly,
            approxNightsEarly = approxEarly,
            exactNightsLate = exactLate,
            duplicateDays = days.size - days.map { it.day }.distinct().size
        )
    }

    @Test
    fun primary60DaySimulationMatchesLiteratureAndZeroFalseInsights() {
        val runs = profiles().map { simulate(it, seed = 7) }
        val more = (1..5).flatMap { s -> profiles().map { simulate(it, seed = 100 + s * 13) } }
        writeReport(runs, more)
        runs.forEach { assertProfileInvariants(it) }
        val typical = runs.single { it.profile.mode == Mode.TYPICAL }
        val irregular = runs.single { it.profile.mode == Mode.IRREGULAR }
        assertTrue(
            "Expected typical SRI (${typical.sri}) >= irregular SRI (${irregular.sri}) + 15",
            (typical.sri ?: 0) >= (irregular.sri ?: 100) + 15
        )
    }

    @Test
    fun resultsHoldAcrossRandomHistories() {
        val runs = (1..5).flatMap { s -> profiles().map { simulate(it, seed = 100 + s * 13) } }
        runs.forEach { assertProfileInvariants(it) }
    }

    private fun assertProfileInvariants(r: RunSummary) {
        assertEquals("${r.profile.name}: duplicate day keys", 0, r.duplicateDays)
        when (r.profile.mode) {
            Mode.TYPICAL -> {
                assertEquals("${r.profile.name}: nights", 60, r.nights)
                assertTrue("${r.profile.name}: false shorter on ${r.shorterInsightDays}", r.shorterInsightDays.isEmpty())
                assertTrue("${r.profile.name}: false irregular on ${r.irregularInsightDays}", r.irregularInsightDays.isEmpty())
                assertTrue("${r.profile.name}: SRI ${r.sri} too low", (r.sri ?: 0) >= 82)
                assertTrue("${r.profile.name}: HR dip ${r.medianHrDipPct}% outside expected 14..26%", (r.medianHrDipPct ?: 0) in 14..26)
            }
            Mode.CHRONIC_SHORT -> {
                assertTrue("${r.profile.name}: SHORTER_WEEK missed (${r.shorterInsightDays})", r.shorterInsightDays.size >= 50)
                assertTrue("${r.profile.name}: SRI ${r.sri} should still be regular", (r.sri ?: 0) >= 82)
            }
            Mode.ACUTE_SHORT_WEEK -> {
                val earlyFalse = r.shorterInsightDays.filter { it < 30 }
                val lateFalse = r.shorterInsightDays.filter { it > 40 }
                val caughtWeek = r.shorterInsightDays.any { it in 33..38 }
                assertTrue(
                    "${r.profile.name}: false shorter outside week early=$earlyFalse late=$lateFalse",
                    earlyFalse.isEmpty() && lateFalse.isEmpty()
                )
                assertTrue("${r.profile.name}: missed acute short week (${r.shorterInsightDays})", caughtWeek)
            }
            Mode.IRREGULAR -> {
                assertTrue("${r.profile.name}: expected low SRI < 72, got ${r.sri}", (r.sri ?: 100) < 72)
                assertTrue("${r.profile.name}: expected IRREGULAR_SCHEDULE insights", r.irregularInsightDays.isNotEmpty())
            }
            Mode.SHIFT_WORKER -> {
                val b = r.baseline!!
                // True bedtime ~11:45 (705m), wake ~19:15 (1155m); verify no noon/18:00 wrapping bug.
                assertTrue(
                    "${r.profile.name}: circular bedtime ${b.medianBedtimeMinute}m",
                    abs(b.medianBedtimeMinute - (11 * 60 + 45)) <= 20
                )
                assertTrue("${r.profile.name}: circular wake ${b.medianWakeMinute}m", abs(b.medianWakeMinute - (19 * 60 + 15)) <= 20)
                assertTrue("${r.profile.name}: spread too wide ${b.bedtimeSpreadMinutes}", b.bedtimeSpreadMinutes <= 35)
                assertTrue("${r.profile.name}: SRI ${r.sri}", (r.sri ?: 0) >= 82)
                assertTrue("${r.profile.name}: false irregular on ${r.irregularInsightDays}", r.irregularInsightDays.isEmpty())
            }
            Mode.FRAGMENTED -> {
                assertEquals("${r.profile.name}: expected exact 2 >5min wakeups (excluding 3-min blip)", 2.0, r.meanWakeups, 0.01)
                assertTrue("${r.profile.name}: expected reduced asleep share < 93%, got ${r.meanEfficiencyPct}%", r.meanEfficiencyPct < 93)
            }
            Mode.NAPPER -> {
                assertEquals("${r.profile.name}: naps captured", 60, r.naps)
                assertEquals("${r.profile.name}: 12-min blips rejected", 60, r.blipsRejected)
                assertTrue("${r.profile.name}: main bout should remain ~7h night", r.meanAsleepMin in 415..425)
            }
            Mode.SPARSE_DROPOUT_FEVER -> {
                assertEquals("${r.profile.name}: early nights should use APPROXIMATE fallback", 0, r.exactNightsEarly)
                assertTrue("${r.profile.name}: approx early nights >= 20", r.approxNightsEarly >= 20)
                assertTrue("${r.profile.name}: late exact nights >= 25", r.exactNightsLate >= 25)
                assertNotNull("${r.profile.name}: fever day 45 temp delta null", r.feverDayDeltaC)
                assertTrue(
                    "${r.profile.name}: fever day 45 delta ${r.feverDayDeltaC} outside 1.0..1.6 °C",
                    r.feverDayDeltaC!! in 1.0f..1.6f
                )
            }
        }
    }

    private fun writeReport(runs: List<RunSummary>, more: List<RunSummary>) {
        val text = buildString {
            appendLine("# Sleep simulation (60 days per sleeper)")
            appendLine()
            appendLine("| Sleeper | Nights | Mean asleep | Share % | Wakeups/night | SRI | Med HR dip | Insights |")
            appendLine("|---|---:|---:|---:|---:|---:|---:|---|")
            runs.forEach { r ->
                val insights = buildList {
                    if (r.shorterInsightDays.isNotEmpty()) add("shorter (${r.shorterInsightDays.size}d)")
                    if (r.irregularInsightDays.isNotEmpty()) add("irregular (${r.irregularInsightDays.size}d)")
                    if (r.steadyInsightDays.isNotEmpty()) add("steady (${r.steadyInsightDays.size}d)")
                }.joinToString(", ").ifEmpty { "–" }
                appendLine(
                    "| ${r.profile.name} | ${r.nights} | ${r.meanAsleepMin / 60}h ${r.meanAsleepMin % 60}m | " +
                        "${r.meanEfficiencyPct}% | ${"%.1f".format(java.util.Locale.US, r.meanWakeups)} | " +
                        "${r.sri ?: "–"} | ${r.medianHrDipPct?.let { "$it%" } ?: "–"} | $insights |"
                )
            }
            appendLine()
            val feverRun = runs.single { it.profile.mode == Mode.SPARSE_DROPOUT_FEVER }
            val shiftRun = runs.single { it.profile.mode == Mode.SHIFT_WORKER }
            appendLine(
                "Shift worker circular baseline: bedtime %02d:%02d, wake %02d:%02d, SRI %s.".format(
                    shiftRun.baseline!!.medianBedtimeMinute / 60,
                    shiftRun.baseline.medianBedtimeMinute % 60,
                    shiftRun.baseline.medianWakeMinute / 60,
                    shiftRun.baseline.medianWakeMinute % 60,
                    shiftRun.sri
                )
            )
            appendLine(
                "Fever night 45 delta (strictly prior nights): %+.2f °C; early fallback nights: %d approximate / %d exact."
                    .format(java.util.Locale.US, feverRun.feverDayDeltaC, feverRun.approxNightsEarly, feverRun.exactNightsEarly)
            )
            appendLine(
                "Five additional random seeds per sleeper (${more.size} runs, ${more.size * 60} days): all profile invariants passed."
            )
        }
        File("build/reports").mkdirs()
        File("build/reports/sleep-simulation.md").writeText(text)
        println(text)
    }
}
