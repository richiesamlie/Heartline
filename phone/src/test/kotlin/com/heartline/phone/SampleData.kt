// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.ui.heart.AlertUi
import com.heartline.phone.ui.body.BodyDetailUi
import com.heartline.phone.ui.body.BodyEntryUi
import com.heartline.shared.body.BodyComposition
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.HrMinute
import com.heartline.shared.profile.Sex
import com.heartline.phone.summary.BackgroundStressSummary
import com.heartline.phone.summary.BackgroundVitalsSummary
import com.heartline.phone.summary.CurvePoint
import com.heartline.phone.summary.MetricReading
import com.heartline.phone.summary.PosturalBanner
import com.heartline.phone.summary.PosturalReportSummary
import com.heartline.phone.summary.RiseSummary
import com.heartline.phone.summary.Spo2NightBarUi
import com.heartline.phone.summary.Spo2PointUi
import com.heartline.phone.summary.Spo2TodaySummary
import com.heartline.phone.summary.StressSlotUi
import com.heartline.phone.summary.StressWeekBarUi
import com.heartline.phone.summary.TempNightBarUi
import com.heartline.phone.summary.TempPointUi
import com.heartline.phone.summary.TileValue
import com.heartline.phone.ui.bp.BpCategoryShare
import com.heartline.phone.ui.bp.BpHomeUi
import com.heartline.phone.ui.bp.BpReadingUi
import com.heartline.phone.ui.ecg.EcgListState
import com.heartline.phone.ui.ecg.EcgRecordUi
import com.heartline.phone.ui.heart.HeartRateUi
import com.heartline.phone.ui.home.HomeBodyMeta
import com.heartline.phone.ui.home.HomeBpMeta
import com.heartline.phone.ui.home.HomeHrMeta
import com.heartline.phone.ui.home.HomeSleepMeta
import com.heartline.phone.ui.home.HomeSpo2Meta
import com.heartline.phone.ui.home.HomeState
import com.heartline.phone.ui.home.HomeStressMeta
import com.heartline.phone.ui.home.HomeTempMeta
import com.heartline.phone.ui.metric.MetricDetailUi
import com.heartline.phone.ui.sleep.SleepChartBar
import com.heartline.phone.ui.sleep.SleepFormat
import com.heartline.phone.ui.sleep.SleepNapUi
import com.heartline.phone.ui.sleep.SleepNightUi
import com.heartline.phone.ui.sleep.SleepUi
import com.heartline.shared.bp.BpCategory
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.Metric
import com.heartline.shared.model.Symptom
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.sample.SyntheticEcg
import com.heartline.shared.sleep.SleepInsight
import com.heartline.shared.sleep.SleepInsightKind
import com.heartline.shared.sleep.SleepNightVitals
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import kotlin.math.roundToInt

/** Deterministic UI state for screenshots (fixed strings, fixed seeds, no clock). */
object SampleData {
    private fun ecg(bpm: Double, irregular: Double = 0.02, seed: Int = 1) =
        SyntheticEcg.generate(durationSec = 30.0, heartRateBpm = bpm, irregularity = irregular, seed = seed)

    private fun record(
        id: String,
        month: String,
        date: String,
        time: String,
        result: EcgResult,
        bpm: Int,
        symptoms: List<Symptom> = emptyList(),
        samples: FloatArray? = null,
    ) = EcgRecordUi(
        id,
        month,
        date,
        time,
        result,
        bpm,
        symptoms,
        30,
        SyntheticEcg.SAMPLE_RATE_HZ,
        samples,
        samples?.let { metrics(it) },
        startedAtMs = when (id) {
            "e1" -> java.time.Instant.parse("2026-09-24T09:41:05Z").toEpochMilli()
            "e2" -> java.time.Instant.parse("2026-09-21T22:15:05Z").toEpochMilli()
            else -> null
        },
    )

    /** Real analysis of the sample waveform, with a fixed recording time (24 Sep 2026, 09:41:05 UTC). */
    private fun metrics(samples: FloatArray) = com.heartline.shared.ecg.EcgAnalyzer.analyze(
        samples,
        SyntheticEcg.SAMPLE_RATE_HZ,
        com.heartline.shared.ecg.EcgSession(startedAtMs = 1_790_242_865_000, endedAtMs = 1_790_242_897_000, leadOffSec = 1.5f, measuredRateHz = 499.6f),
    ).metrics

    val ecgRecords: List<EcgRecordUi> by lazy {
        listOf(
            record("e1", "September 2026", "Today", "9:41 AM", EcgResult.SINUS_RHYTHM, 72, samples = ecg(72.0)),
            record("e2", "September 2026", "Sep 21", "10:15 PM", EcgResult.AFIB_SIGNS, 94, listOf(Symptom.PALPITATIONS, Symptom.FATIGUE), ecg(94.0, 0.3, 2)),
            record("e3", "September 2026", "Sep 18", "7:02 AM", EcgResult.LOW_HEART_RATE, 47),
            record("e4", "September 2026", "Sep 12", "6:30 PM", EcgResult.SINUS_RHYTHM, 68),
            record("e5", "August 2026", "Aug 30", "8:12 PM", EcgResult.INCONCLUSIVE, 88, listOf(Symptom.DIZZINESS)),
            record("e6", "August 2026", "Aug 22", "1:47 PM", EcgResult.HIGH_HEART_RATE, 126),
            record("e7", "August 2026", "Aug 3", "9:05 AM", EcgResult.SINUS_RHYTHM, 70),
        )
    }

    val fastEcg: EcgRecordUi by lazy {
        val wave = ecg(104.0)
        val analysis = metrics(wave).copy(
            algorithm = 3,
            averageBpm = 104,
            minBpm = 101,
            maxBpm = 107,
            qualityScore = 99,
            beats = 52,
            meanRrMs = 574,
            prMs = 128,
            sdnnMs = 14,
            rmssdMs = 23,
            note = com.heartline.shared.model.EcgNote.SINUS_FAST,
            poorReason = com.heartline.shared.model.EcgPoorReason.NONE,
            secondOpinion = EcgResult.INCONCLUSIVE,
        )
        ecgRecords.first().copy(result = EcgResult.INCONCLUSIVE, averageBpm = 104, samples = wave, metrics = analysis)
    }

    val ecgList get() = EcgListState(ecgRecords, loading = false)

    val heartLimits = com.heartline.shared.hr.HeartLimits(
        restNormal = 58,
        sleepNormal = 51,
        restLow = 53,
        restHigh = 66,
        high = 90,
        low = 40,
        sleepLow = 36,
        exerciseMax = 185,
        restConfidence = 0.98,
        sleepConfidence = 0.95,
    )

    val heartRate: HeartRateUi by lazy {
        val random = kotlin.random.Random(4)
        val minutes = (0 until 9 * 60 + 41).map { m ->
            val hour = m / 60.0
            val base = if (hour < 6) 54.0 else 66.0 + 12 * kotlin.math.sin((hour - 6) / 16.0 * Math.PI)
            val avg = (base + random.nextDouble(-3.0, 3.0)).toInt()
            com.heartline.shared.hr.HrBuckets.Slot(m, avg - random.nextInt(1, 4), avg + random.nextInt(1, 6), avg)
        }
        val day = com.heartline.shared.hr.HrBuckets.of(minutes, 30)
        val week = (0 until 7).map { i -> com.heartline.shared.hr.RangeBucket(i, 48 + i % 3, 118 + (i * 7) % 20, 66) }
        HeartRateUi(
            today = java.time.LocalDate.of(2026, 9, 21),
            latestBpm = 64,
            latestTime = "Today 9:41 AM",
            restingBpm = 56,
            minBpm = day.minOf { it.min },
            maxBpm = day.maxOf { it.max },
            day = day,
            week = week,
            weekDates = listOf("Thu 18 Sep", "Fri 19 Sep", "Sat 20 Sep", "Sun 21 Sep", "Mon 22 Sep", "Tue 23 Sep", "Wed 24 Sep"),
            hrvTodayMs = 34,
            hrvWeek = listOf(31f, 36f, 29f, null, 40f, 33f, 34f),
            weekLabels = listOf("T", "F", "S", "S", "M", "T", "W"),
            unreadAlerts = 1,
            sleepAvgBpm = 53,
            sleepMinBpm = 47,
            exerciseMinutes = 42,
            exercisePeakBpm = 164,
            maxHr = 185,
            zoneBounds = com.heartline.shared.hr.HeartBaseline.zones(185, 56),
            zoneMinutes = listOf(18, 9, 14, 12, 3),
            limits = heartLimits,
            nights = (0 until 28).map { i -> if (i == 9) null else (49 + (i * 7) % 5 + if (i >= 25) 6 else 0).toFloat() },
            restingWeek = listOf(57f, 56f, 58f, null, 55f, 56f, 56f),
            dayByActivity = mapOf(
                com.heartline.shared.hr.HrContext.REST to day,
                com.heartline.shared.hr.HrContext.SLEEP to day.filter { it.index < 12 },
            ),
        )
    }

    val bpHome: BpHomeUi by lazy {
        val anchor = 1_790_242_800_000L
        val values = listOf(118 to 76, 121 to 79, 116 to 74, 124 to 81, 119 to 77, 131 to 84, 117 to 75, 122 to 78, 120 to 77, 126 to 80)
        val readings = values.mapIndexed { i, (s, d) ->
            BpReadingUi(
                id = "bp$i",
                date = if (i == 0) "Today" else "Sep ${24 - i}",
                time = "8:0$i AM",
                systolic = s,
                diastolic = d,
                pulse = 64 + i % 4,
                uncertainty = 6 + i % 3,
                atMs = anchor - i * 86_400_000L,
            )
        }
        BpHomeUi(
            calibrated = true,
            daysLeft = 21,
            latest = readings.first(),
            readings = readings,
            average7 = 121 to 78,
            average30 = 120 to 77,
            accuracy = com.heartline.shared.bp.BpAccuracy(5, 2.4, 6.1, 1.2, 4.3, 80),
            canValidateLatest = true,
            morningAverage = 119 to 77,
            eveningAverage = 123 to 79,
            categoryShare30 = BpCategoryShare(normal = 5, elevated = 4, stage1 = 1),
        )
    }

    fun metricDetail(metric: Metric): MetricDetailUi {
        val rows = (0 until 8).map { i ->
            val date = if (i == 0) "Today" else "Sep ${24 - i}"
            when (metric) {
                Metric.SPO2 -> MetricReading("s$i", date, "7:1$i AM", "${97 - i % 3}", "%", (97 - i % 3).toFloat(), listOf(R.string.detail_heart_rate to "6${i}  bpm"))
                Metric.SKIN_TEMPERATURE -> MetricReading(
                    "t$i",
                    date,
                    "7:1$i AM",
                    listOf("+0.3", "-0.1", "+0.1", "0.0", "+0.2", "-0.2", "+0.1", "0.0")[i],
                    "°C",
                    33f + i % 3 * 0.2f,
                    listOf(R.string.detail_skin to "33.${4 + i % 3} °C", R.string.detail_ambient to "23.5 °C"),
                )
                Metric.BODY_COMPOSITION -> MetricReading(
                    "b$i",
                    date,
                    "7:1$i AM",
                    "2${1 + i % 2}.${4 - i % 3}",
                    "%",
                    21f + i % 2,
                    listOf(R.string.detail_muscle to "29.8 kg", R.string.detail_water to "38.6 kg", R.string.detail_bmr to "1540 kcal"),
                )
                else -> MetricReading("x$i", date, "7:1$i AM", "${32 + i * 4}", null, 32f + i * 4, listOf(R.string.detail_level to "Low", R.string.detail_hrv to "38 ms"))
            }
        }
        val anchor = 1_790_220_000_000L
        val hourMs = 3_600_000L
        val background = when (metric) {
            Metric.SPO2 -> BackgroundVitalsSummary(
                usualDay = 97f,
                usualNight = 96f,
                lastNight = 95f,
                lastNightLow = 92f,
                learning = false,
                nights = (0 until 28).map { if (it == 9) null else (95 + it * 7 % 3).toFloat() },
                recent = listOf("2:05 PM" to "97 %", "1:04 PM" to "98 %", "12:05 PM" to "96 %"),
                spo2Timeline = listOf(96, 95, 92, 95, 96, 96, 97, 98, 97, 96, 98, 97).mapIndexed { i, pct ->
                    Spo2PointUi(
                        tsMs = anchor + i * hourMs,
                        time = "%02d:05".format((1 + i * 2) % 24),
                        percent = pct,
                        asleep = i < 6,
                        confirmation = i == 2,
                    )
                },
                spo2NightBars = (0 until 28).mapNotNull { i ->
                    if (i == 9) {
                        null
                    } else {
                        val med = 95 + i * 7 % 3
                        Spo2NightBarUi(
                            dayLabel = if (i == 27) "Last night" else "Night ${i + 1}",
                            median = med,
                            min = med - 3 + i % 2,
                            max = minOf(100, med + 2),
                            count = 6,
                            dayIndex = i,
                        )
                    }
                },
                spo2Below95Count = 1,
                spo2Below90Count = 0,
                spo2LowLimit = 90,
            )
            Metric.SKIN_TEMPERATURE -> BackgroundVitalsSummary(
                usualNight = 34.1f,
                lastNight = 0.3f,
                learning = false,
                nights = (0 until 28).map { 34.1f + listOf(-0.2f, 0f, 0.1f, 0.2f, -0.1f, 0.3f, 0f)[it % 7] },
                recent = listOf("6:30 AM" to "34.4 °C", "6:00 AM" to "34.3 °C", "5:30 AM" to "34.4 °C"),
                tempNightBars = (0 until 28).map { i ->
                    val dev = listOf(-0.2f, 0.0f, 0.1f, 0.2f, -0.1f, 0.3f, 0.0f)[i % 7]
                    TempNightBarUi(
                        dayLabel = if (i == 27) "Last night" else "Night ${i + 1}",
                        deviation = dev,
                        absolute = 34.1f + dev,
                        dayIndex = i,
                    )
                },
                tempTypicalBand = 0.2f,
                tempRiseLimit = 1.0f,
                tempTimeline = (0 until 10).map { i ->
                    val skin = 33.4f + listOf(0.2f, 0.5f, 0.8f, 1.0f, 0.9f, 1.0f, 0.7f, 0.3f, 0.1f, 0.0f)[i]
                    TempPointUi(
                        tsMs = anchor + i * hourMs,
                        time = "%02d:30".format(i),
                        skin = skin,
                        ambient = 23.5f + (i % 3) * 0.2f,
                    )
                },
            )
            else -> null
        }
        // The watch's own days come first in the history (one row a day).
        val watchDays = when (metric) {
            Metric.SPO2 -> listOf("Today" to "96", "Yesterday" to "95").map { (d, v) ->
                MetricReading("w$d", d, "1:19–6:07 AM", v, "%", v.toFloat(), listOf(R.string.detail_lowest to "93 %", R.string.detail_readings to "6"), fromWatch = true)
            }
            Metric.SKIN_TEMPERATURE -> listOf("Today" to "33.8", "Yesterday" to "33.6").map { (d, v) ->
                MetricReading("w$d", d, "11:42 PM–6:43 AM", v, "°C", v.toFloat(), listOf(R.string.detail_readings to "42"), fromWatch = true)
            }
            else -> emptyList()
        }
        val spo2Today = if (metric == Metric.SPO2) {
            Spo2TodaySummary(4, 6, "2:05 PM", com.heartline.shared.vitals.Spo2Outcome.MOVING, null, "2:15 PM")
        } else {
            null
        }
        val stress = if (metric == Metric.STRESS) {
            val todayScores = (0 until 64).map { i ->
                when {
                    i >= 34 -> null
                    i % 4 == 2 -> null
                    i in 26..30 -> 70 + i % 3 * 6
                    else -> 22 + (i * 7) % 25
                }
            }
            val slotDetails = todayScores.mapIndexedNotNull { idx, score ->
                score?.let {
                    idx to StressSlotUi(
                        slot = idx,
                        time = "%02d:%02d".format(7 + idx / 4, (idx % 4) * 15),
                        score = it,
                        rmssdMs = (65 - it / 2).coerceAtLeast(14),
                        bpm = 60 + it / 3,
                    )
                }
            }.toMap()
            val days = listOf("Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Mon")
            val weekVals = listOf(31, 28, 35, 42, 30, 33, 38)
            BackgroundStressSummary(
                weekDays = days,
                today = todayScores,
                todayAverage = 38,
                highMinutes = 45,
                latest = "3:30 PM" to 74,
                usualNightRmssd = 52,
                lastNightRmssd = 47,
                week = weekVals,
                learning = false,
                todaySlots = slotDetails,
                lowMinutes = 195,
                mediumMinutes = 105,
                weekBars = weekVals.mapIndexed { idx, avg ->
                    StressWeekBarUi(
                        dayLabel = days[idx],
                        fullDate = days[idx],
                        avgScore = avg,
                        peakScore = avg + 32,
                        highMinutes = if (avg >= 38) 45 else 15,
                        dayIndex = idx,
                    )
                },
                sleepHrvTrend = (0 until 28).map { i ->
                    if (i == 9) "Night ${i + 1}" to null else "Night ${i + 1}" to (46 + (i * 5) % 11)
                },
            )
        } else {
            null
        }
        return MetricDetailUi(metric, watchDays + rows, background, stress, spo2Today)
    }

    val vitalsLimits = com.heartline.shared.vitals.VitalsLimits(
        spo2Low = 90,
        spo2DayNormal = 97,
        spo2NightNormal = 96,
        spo2Confidence = 1.0,
        spo2DayConfidence = 1.0,
        spo2NightConfidence = 1.0,
        spo2NightDrop = 3,
        tempBaseline = 34.1f,
        tempSd = 0.2f,
        tempNights = 21,
        tempRise = 1.0f,
        lastNightDeviation = 0.3f,
    )

    /** Eight results over three months, newest first. */
    val body: BodyDetailUi = run {
        val day = 86_400_000L
        val now = 1_790_000_000_000L
        val entries = listOf(0, 9, 18, 30, 44, 58, 72, 88).mapIndexed { i, daysAgo ->
            val report = BodyComposition.report(com.heartline.phone.data.TestDemoData.demoBody(daysAgo), Sex.MALE, 34)
            BodyEntryUi("b$i", now - daysAgo * day, if (i == 0) "Today" else "Sep ${24 - i}", "7:1$i AM", report)
        }
        BodyDetailUi(entries, 76.4f)
    }

    /** Rises after getting up: the report with a pattern, the heart screen's links to it. */
    val posturalReport: PosturalReportSummary by lazy {
        val rises = listOf(
            RiseSummary(1_758_786_720_000L, "Today", "7:52 AM", 67, 104, measured = true, symptoms = listOf(com.heartline.shared.model.Symptom.DIZZINESS)),
            RiseSummary(1_758_615_000_000L, "Sep 23", "8:10 AM", 70, 103, measured = true),
            RiseSummary(1_758_481_080_000L, "Sep 21", "6:58 PM", 68, 101, measured = false, symptoms = listOf(com.heartline.shared.model.Symptom.FATIGUE, com.heartline.shared.model.Symptom.PALPITATIONS)),
            RiseSummary(1_758_180_660_000L, "Sep 18", "7:31 AM", 66, 97, measured = true),
        )
        val dates = (0 until 30).map { i -> java.time.LocalDate.of(2025, 8, 27).plusDays(i.toLong()) }
        PosturalReportSummary(
            status = com.heartline.shared.pots.PosturalStatus.PATTERN,
            days = 4,
            riseCount = 4,
            previousDays = 1,
            medianRestBpm = 68,
            medianPeakBpm = 103,
            medianRiseBpm = 35,
            chart = listOf(
                com.heartline.shared.hr.RangeBucket(9, 71, 99, 99),
                com.heartline.shared.hr.RangeBucket(23, 66, 97, 97),
                com.heartline.shared.hr.RangeBucket(26, 68, 101, 101),
                com.heartline.shared.hr.RangeBucket(28, 70, 103, 103),
                com.heartline.shared.hr.RangeBucket(29, 67, 104, 104),
            ),
            chartDates = dates.map { it.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.UK)) },
            chartLabels = dates.filterIndexed { i, _ -> i % 7 == 0 }.map { it.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.UK)) },
            rises = rises,
            chartStart = java.time.LocalDate.of(2025, 8, 27),
            curves = mapOf(1_758_786_720_000L to riseCurve(67, 104)),
        )
    }

    /** Still readings every 3 minutes before getting up, then the watch's three slices. */
    fun riseCurve(rest: Int, held: Int): List<CurvePoint> =
        listOf(-14, -11, -8, -5, -2).mapIndexed { i, m -> CurvePoint(m * 60 + 30, rest + listOf(1, -1, 2, 0, -2)[i]) } +
            listOf(20 to held - 9, 150 to held, 360 to held - 2).flatMap { (at, bpm) -> (0 until 8).map { k -> CurvePoint(at + k * 5, bpm + listOf(0, 2, -1, 1, 3, 0, -2, 1)[k]) } }

    val posturalBanner = PosturalBanner(com.heartline.shared.pots.PosturalStatus.PATTERN, days = 4, restBpm = 68, peakBpm = 103)
    val posturalBannerEasing = PosturalBanner(com.heartline.shared.pots.PosturalStatus.EASING)

    val posturalAlert = AlertUi(
        "a6", AlertKind.HIGH_HEART_RATE, "Today", "8:03 AM", 103, 0, read = false, threshold = 30,
        context = com.heartline.shared.hr.HrContext.ACTIVE, normal = 68, trend = com.heartline.shared.hr.HeartTrend.POSTURAL_RISE, value = 35f,
    )

    val alerts = listOf(
        AlertUi("a5", AlertKind.HIGH_HEART_RATE, "Today", "3:45 PM", 79, 0, read = false, vital = com.heartline.shared.hr.VitalAlert.STRESS, value = 78f),
        AlertUi("a4", AlertKind.HIGH_HEART_RATE, "Sep 25", "10:05 AM", null, 0, read = false, vital = com.heartline.shared.hr.VitalAlert.TEMPERATURE, value = 1.2f),
        AlertUi("a1", AlertKind.IRREGULAR_RHYTHM, "Sep 21", "3:12 AM", 94, 5, read = false, ecgRegular = true, otherWatchVersion = "0.0.2.115-beta.1"),
        AlertUi("a0", AlertKind.HIGH_HEART_RATE, "Sep 23", "10:00 AM", 62, 0, read = false, threshold = 57, context = com.heartline.shared.hr.HrContext.SLEEP, normal = 51, trend = com.heartline.shared.hr.HeartTrend.ELEVATED_RESTING),
        AlertUi("a2", AlertKind.HIGH_HEART_RATE, "Sep 14", "11:40 PM", 104, 0, read = true, threshold = 90, context = com.heartline.shared.hr.HrContext.REST, normal = 58),
        AlertUi("a3", AlertKind.LOW_HEART_RATE, "Aug 30", "4:05 AM", 33, 0, read = true, threshold = 35, context = com.heartline.shared.hr.HrContext.SLEEP),
    )

    val home get() = HomeState(
        name = "Sara",
        watchName = "Galaxy Watch8 Classic",
        latestEcg = ecgRecords.first(),
        tiles = mapOf(
            Metric.BLOOD_PRESSURE to TileValue("118/76", "mmHg", "Today 8:05 AM", "Calibration valid · 21 days left"),
            Metric.HEART_RATE to TileValue("64", "bpm", "Now", "Resting 58 bpm today"),
            Metric.SPO2 to TileValue("97", "%", "Yesterday", "Average while measuring"),
            Metric.SKIN_TEMPERATURE to TileValue("+0.3", "°C", "Last night", "vs. your 7-day baseline"),
            Metric.BODY_COMPOSITION to TileValue("21.4", "%", "Sep 20", "Body fat"),
            Metric.STRESS to TileValue("28", null, "Now"),
        ),
        sleepTile = TileValue("7h 24m", null, "Today", "11:10 PM–6:50 AM"),
        bpMeta = HomeBpMeta(BpCategory.NORMAL, pulse = 64, uncertainty = 6),
        hrMeta = HomeHrMeta(restingBpm = 58, minBpm = 48, maxBpm = 81, unreadAlerts = 1),
        spo2Meta = HomeSpo2Meta(lastNightLow = 92, asleep = true),
        tempMeta = HomeTempMeta(vsUsual = true),
        bodyMeta = HomeBodyMeta(weightKg = 76.4f, muscleKg = 33.8f),
        stressMeta = HomeStressMeta(StressLevel.LOW, rmssdMs = 54),
        sleepMeta = HomeSleepMeta(deepMinutes = 108, lightMinutes = 210, remMinutes = 126, wakeMinutes = 16),
    )

    val sleep: SleepUi by lazy {
        val base = 1_790_204_400_000L // fixed anchor
        val min = 60_000L
        val segments = listOf(
            SleepSegment(base, base + 190 * min, SleepSegmentKind.ASLEEP),
            SleepSegment(base + 190 * min, base + 206 * min, SleepSegmentKind.AWAKE),
            SleepSegment(base + 206 * min, base + 460 * min, SleepSegmentKind.ASLEEP),
        )
        val epochMs = 30_000L
        val stageBlocks = listOf(
            30 to SleepStage.LIGHT,
            120 to SleepStage.DEEP,
            40 to SleepStage.LIGHT,
            30 to SleepStage.REM,
            50 to SleepStage.LIGHT,
            70 to SleepStage.DEEP,
            40 to SleepStage.LIGHT,
            32 to SleepStage.WAKE,
            58 to SleepStage.LIGHT,
            60 to SleepStage.REM,
            90 to SleepStage.LIGHT,
            45 to SleepStage.DEEP,
            65 to SleepStage.LIGHT,
            70 to SleepStage.REM,
            50 to SleepStage.LIGHT,
            60 to SleepStage.REM,
            10 to SleepStage.LIGHT,
        )
        val stageEpochs = buildList(920) {
            var cursor = base
            for ((count, stage) in stageBlocks) {
                repeat(count) {
                    add(
                        SleepStageEpoch(
                            epochStartMs = cursor,
                            stage = stage,
                            wakeProb = if (stage == SleepStage.WAKE) 0.85f else 0.05f,
                            lightProb = if (stage == SleepStage.LIGHT) 0.85f else 0.05f,
                            deepProb = if (stage == SleepStage.DEEP) 0.85f else 0.05f,
                            remProb = if (stage == SleepStage.REM) 0.85f else 0.05f,
                        ),
                    )
                    cursor += epochMs
                }
            }
        }
        val sampleHrMinutes = stageEpochs.filterIndexed { i, _ -> i % 4 == 0 }.map { ep ->
            val baseBpm = when (ep.stage) {
                SleepStage.DEEP -> 49
                SleepStage.LIGHT -> 53
                SleepStage.REM -> 58
                SleepStage.WAKE -> 65
            }
            HrMinute(ep.epochStartMs, baseBpm, baseBpm - 2, baseBpm + 2, activity = HrContext.SLEEP)
        }
        val sleepFmt = RecordFormatter("Today", "Yesterday", zone = java.time.ZoneOffset.UTC, locale = java.util.Locale.US)
        val stageSummary = SleepFormat.buildStageSummary(stageEpochs, sampleHrMinutes, sleepFmt)
        val weekDays = listOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
        val weekMins = listOf(425, 450, 495, 470, 410, 460, 444)
        val weekBars = weekDays.mapIndexed { i, lbl ->
            val bed = 300 + (i % 3) * 20
            val m = weekMins[i]
            val deep = (m * 0.20).roundToInt()
            val rem = (m * 0.24).roundToInt()
            val wake = if (i == 6) stageSummary.wakeMinutes else 10
            val light = (m - deep - rem).coerceAtLeast(0)
            SleepChartBar(
                20_714L + i,
                lbl,
                lbl,
                m,
                bed,
                bed + m + wake,
                isSelected = i == 6,
                deepMinutes = deep,
                lightMinutes = light,
                remMinutes = rem,
                wakeMinutes = wake,
            )
        }
        val monthBars = (0 until 28).map { i ->
            val mins = 410 + (i * 19) % 85
            val bed = 295 + (i * 13) % 45
            val deep = (mins * 0.20).roundToInt()
            val rem = (mins * 0.24).roundToInt()
            val light = (mins - deep - rem).coerceAtLeast(0)
            SleepChartBar(
                20_693L + i,
                "Day $i",
                if (i % 7 == 0) "Sep ${i + 1}" else null,
                mins,
                bed,
                bed + mins,
                isSelected = i == 27,
                deepMinutes = deep,
                lightMinutes = light,
                remMinutes = rem,
                wakeMinutes = 12,
            )
        }
        SleepUi(
            hasData = true,
            subtitle = "Today · 11:10 PM–6:50 AM",
            selected = SleepNightUi(
                day = 20_720L,
                dateLabel = "Today",
                duration = "7h 24m",
                goalMinutes = 480,
                efficiencyPercent = 97,
                bedtime = "11:10 PM",
                wakeTime = "6:50 AM",
                awakeMinutes = 16,
                wakeups = 1,
                approximate = false,
                segments = segments,
                naps = listOf(SleepNapUi("2:15 PM–2:50 PM", "35m")),
                vitals = SleepNightVitals(
                    avgHrBpm = 53,
                    minHrBpm = 47,
                    hrDipPercent = 16,
                    medianRmssdMs = 46.0,
                    spo2Median = 96,
                    spo2Min = 93,
                    skinTempDeltaC = 0.2f,
                ),
                stages = stageSummary,
            ),
            goalMinutes = 480,
            weekBars = weekBars,
            monthBars = monthBars,
            usualDuration = "7h 32m",
            usualSchedule = "11:15 PM–6:55 AM",
            regularitySri = 84,
            insight = SleepInsight(SleepInsightKind.CONSISTENT_WEEK, -8, 22, sri = 84),
        )
    }

    val sleepEmpty = SleepUi(hasData = false)
}
