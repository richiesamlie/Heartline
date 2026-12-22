// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.summary

import com.heartline.phone.R
import com.heartline.phone.data.BackgroundLatest
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.Spo2AttemptRecord
import com.heartline.phone.format.RecordFormatter
import com.heartline.shared.hr.AlertSensitivity
import com.heartline.shared.hr.Histogram
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.StressIndex
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.profile.TemperatureBaseline
import com.heartline.shared.stress.StressLimits
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Outcome
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import com.heartline.shared.vitals.VitalsBaseline
import com.heartline.shared.vitals.VitalsDay
import com.heartline.shared.vitals.VitalsHistory
import com.heartline.shared.vitals.VitalsLimits
import com.heartline.shared.vitals.VitalsMonitor
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** Latest value of a non-ECG metric for its Home tile. */
data class TileValue(val value: String, val unit: String?, val caption: String, val detail: String? = null)

/** A formatted value for one reading of SpO2 / skin temperature / body composition / stress. */
data class MetricReading(
    val id: String,
    val date: String,
    val time: String,
    val value: String,
    val unit: String?,
    /** Plot value for the trend bars. */
    val plot: Float,
    val details: List<Pair<Int, String>> = emptyList(),
    val atMs: Long = 0,
    /** A day of readings the watch took by itself, summarised in one row. */
    val fromWatch: Boolean = false,
    val lowConfidence: Boolean = false,
    /** That day's readings, newest first (time to value). */
    val entries: List<Pair<String, String>> = emptyList(),
)

data class Spo2PointUi(
    val tsMs: Long,
    val time: String,
    val percent: Int,
    val asleep: Boolean,
    val confirmation: Boolean = false,
    val lowConfidence: Boolean = false,
)

data class Spo2NightBarUi(
    val dayLabel: String,
    val median: Int,
    val min: Int,
    val max: Int,
    val count: Int,
    val dayIndex: Int = 0,
)

data class TempPointUi(
    val tsMs: Long,
    val time: String,
    val skin: Float,
    val ambient: Float? = null,
)

data class TempNightBarUi(
    val dayLabel: String,
    val deviation: Float?,
    val absolute: Float,
    val dayIndex: Int = 0,
)

data class StressSlotUi(
    val slot: Int,
    val time: String,
    val score: Int,
    val rmssdMs: Int,
    val bpm: Int,
)

data class StressWeekBarUi(
    val dayLabel: String,
    val fullDate: String,
    val avgScore: Int,
    val peakScore: Int,
    val highMinutes: Int,
    val dayIndex: Int = 0,
)

/**
 * Readings the watch takes by itself (blood oxygen hourly, skin temperature in sleep and by day):
 * the usual values, last night, the last 28 nights (oldest first) and today's latest readings.
 */
data class BackgroundVitalsSummary(
    /** SpO2: usual awake and asleep (%); temperature: usual night (°C or °F, null until 2 nights). */
    val usualDay: Float? = null,
    val usualNight: Float? = null,
    /** SpO2: last night's median and lowest; temperature: last night's change from usual (°C or °F delta). */
    val lastNight: Float? = null,
    val lastNightLow: Float? = null,
    val learning: Boolean = true,
    val nights: List<Float?> = emptyList(),
    val recent: List<Pair<String, String>> = emptyList(),
    val fahrenheit: Boolean = false,
    val spo2Timeline: List<Spo2PointUi> = emptyList(),
    val spo2NightBars: List<Spo2NightBarUi> = emptyList(),
    val spo2Below95Count: Int = 0,
    val spo2Below90Count: Int = 0,
    val spo2LowLimit: Int = 90,
    val tempNightBars: List<TempNightBarUi> = emptyList(),
    val tempTypicalBand: Float? = null,
    val tempRiseLimit: Float? = null,
    val tempTimeline: List<TempPointUi> = emptyList(),
)

/**
 * Background stress from the watch's rhythm windows: today's windows (7:00–23:00 in 15-minute
 * slots, null when none), the day's average and time in high stress, sleep HRV against the usual,
 * the last 7 days' averages (oldest first) and the week's insight.
 */
data class BackgroundStressSummary(
    val today: List<Int?> = emptyList(),
    val todayAverage: Int? = null,
    val highMinutes: Int = 0,
    val latest: Pair<String, Int>? = null,
    val usualNightRmssd: Int? = null,
    val lastNightRmssd: Int? = null,
    val week: List<Int?> = emptyList(),
    /** The week's day names, oldest first ("Tue" … "Mon"). */
    val weekDays: List<String> = emptyList(),
    val weekAboveUsual: Int? = null,
    val learning: Boolean = true,
    val todaySlots: Map<Int, StressSlotUi> = emptyMap(),
    val lowMinutes: Int = 0,
    val mediumMinutes: Int = 0,
    val weekBars: List<StressWeekBarUi> = emptyList(),
    val sleepHrvTrend: List<Pair<String, Int?>> = emptyList(),
)

/**
 * Today's background blood oxygen: readings awake and asleep, the last try with how it ended
 * ([lastPercent] when measured) and when the next try is planned.
 */
data class Spo2TodaySummary(
    val awake: Int,
    val asleep: Int,
    val lastTime: String? = null,
    val lastOutcome: Spo2Outcome? = null,
    val lastPercent: Int? = null,
    val next: String? = null,
)

/** Stored stress readings to [BackgroundStressSummary] (pure, unit tested). */
object BackgroundStress {
    const val FIRST_SLOT_HOUR = 7
    const val SLOTS = 64

    fun ui(
        samples: List<StressSample>,
        limits: StressLimits?,
        today: LocalDate,
        formatter: RecordFormatter,
        zone: ZoneId = ZoneId.systemDefault(),
    ): BackgroundStressSummary? {
        val scored = samples.filter { it.score != null }
        if (scored.isEmpty() && limits == null) return null
        fun dateOf(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone)
        fun dedupeDay(list: List<StressSample>): List<StressSample> {
            val byBucket = linkedMapOf<Int, StressSample>()
            for (s in list) {
                val t = dateOf(s.tsMs)
                val bucket = t.hour * 4 + t.minute / 15
                val prev = byBucket[bucket]
                val sScore = s.score!!
                val pScore = prev?.score ?: -1
                if (prev == null || sScore > pScore || (sScore == pScore && s.tsMs > prev.tsMs)) {
                    byBucket[bucket] = s
                }
            }
            return byBucket.values.toList()
        }
        val scoredByDay = scored.groupBy { dateOf(it.tsMs).toLocalDate() }.mapValues { (_, list) -> dedupeDay(list) }
        val todays = scoredByDay[today].orEmpty()
        val slots = arrayOfNulls<Int>(SLOTS)
        val slotDetails = mutableMapOf<Int, StressSlotUi>()
        todays.forEach { s ->
            val t = dateOf(s.tsMs)
            val slot = (t.hour - FIRST_SLOT_HOUR) * 4 + t.minute / 15
            if (slot in 0 until SLOTS) {
                val score = s.score!!
                slots[slot] = score
                slotDetails[slot] = StressSlotUi(
                    slot = slot,
                    time = "%02d:%02d".format(FIRST_SLOT_HOUR + slot / 4, (slot % 4) * 15),
                    score = score,
                    rmssdMs = s.rmssdMs.roundToInt(),
                    bpm = s.bpm,
                )
            }
        }
        val week = (6 downTo 0).map { back ->
            scoredByDay[today.minusDays(back.toLong())]
                ?.takeIf { it.isNotEmpty() }?.map { it.score!! }?.average()?.roundToInt()
        }
        val weekBars = (6 downTo 0).mapNotNull { back ->
            val d = today.minusDays(back.toLong())
            val dayScored = scoredByDay[d].orEmpty()
            if (dayScored.isEmpty()) return@mapNotNull null
            val dayMs = d.atStartOfDay(zone).toInstant().toEpochMilli()
            StressWeekBarUi(
                dayLabel = formatter.weekday(d),
                fullDate = formatter.date(dayMs),
                avgScore = dayScored.map { it.score!! }.average().roundToInt(),
                peakScore = dayScored.maxOf { it.score!! },
                highMinutes = dayScored.count { StressIndex.level(it.score!!) == StressLevel.HIGH } * 15,
                dayIndex = 6 - back,
            )
        }
        val sleepByDay = samples.filter { it.context == HrContext.SLEEP && it.rmssdMs > 0.0 }
            .groupBy { VitalsBaseline.dayOf(it.tsMs, HrContext.SLEEP, zone) }
        val todayEpoch = today.toEpochDay()
        val sleepHrvTrend = (27 downTo 0).map { back ->
            val dayEpoch = todayEpoch - back
            val dayMs = LocalDate.ofEpochDay(dayEpoch).atStartOfDay(zone).toInstant().toEpochMilli()
            val rmssds = sleepByDay[dayEpoch].orEmpty().map { it.rmssdMs }.sorted()
            val median = if (rmssds.isEmpty()) null else rmssds[rmssds.size / 2].roundToInt()
            formatter.date(dayMs) to median
        }
        return BackgroundStressSummary(
            today = slots.toList(),
            todayAverage = todays.takeIf { it.isNotEmpty() }?.map { it.score!! }?.average()?.roundToInt(),
            highMinutes = todays.count { StressIndex.level(it.score!!) == StressLevel.HIGH } * 15,
            latest = scored.maxByOrNull { it.tsMs }?.let { formatter.time(it.tsMs) to it.score!! },
            usualNightRmssd = limits?.usualNightRmssd?.roundToInt(),
            lastNightRmssd = limits?.lastNightRmssd?.roundToInt(),
            week = week,
            weekDays = (6 downTo 0).map { formatter.weekday(today.minusDays(it.toLong())) },
            weekAboveUsual = limits?.weekAboveUsual,
            learning = (limits?.confidence ?: 0.0) < 0.8,
            todaySlots = slotDetails,
            lowMinutes = todays.count { StressIndex.level(it.score!!) == StressLevel.LOW } * 15,
            mediumMinutes = todays.count { StressIndex.level(it.score!!) == StressLevel.MEDIUM } * 15,
            weekBars = weekBars,
            sleepHrvTrend = sleepHrvTrend,
        )
    }
}

object Spo2Today {
    /** Null when the watch neither measured nor tried today (or is too old to send its tries). */
    fun ui(
        attempts: List<Spo2AttemptRecord>,
        samples: List<Spo2Sample>,
        dayStartMs: Long,
        everyMinutes: Int,
        formatter: RecordFormatter,
    ): Spo2TodaySummary? {
        val tries = attempts.filter { it.tsMs >= dayStartMs }
        val readings = samples.filter { it.tsMs >= dayStartMs }
        if (tries.isEmpty() && readings.isEmpty()) return null
        val last = tries.maxByOrNull { it.tsMs }
        // A put-off try says when it comes back; otherwise the next one is due an interval later.
        val next = last?.let { it.retryAtMs ?: (it.tsMs + everyMinutes * 60_000L) }
        return Spo2TodaySummary(
            awake = readings.count { it.context != HrContext.SLEEP },
            asleep = readings.count { it.context == HrContext.SLEEP },
            lastTime = last?.let { formatter.time(it.tsMs) },
            lastOutcome = last?.outcome,
            lastPercent = last?.percent,
            next = next?.let { formatter.time(it) },
        )
    }
}

/** Background readings to [BackgroundVitalsSummary] (pure, unit tested). */
object BackgroundVitals {
    private val zone get() = ZoneId.systemDefault()

    fun spo2(
        samples: List<Spo2Sample>,
        limits: VitalsLimits?,
        today: Long,
        formatter: RecordFormatter,
        zoneId: ZoneId = zone,
    ): BackgroundVitalsSummary? {
        if (samples.isEmpty()) return null
        val history = vitalsHistory(samples, emptyList(), zoneId)
        val lastNight = history.days.firstOrNull { it.day == today }?.let { Histogram(it.spo2Night) }?.takeIf { it.count > 0 }
        val computed = VitalsBaseline.limits(history, today, limits?.sensitivity ?: AlertSensitivity.STANDARD, null)
        val l = limits ?: computed
        val dayConfidence = maxOf(l.spo2DayConfidence, computed.spo2DayConfidence)
        val nightConfidence = maxOf(l.spo2NightConfidence, computed.spo2NightConfidence)
        val latestTs = samples.maxOf { it.tsMs }
        val timelineCutoff = latestTs - 24 * 3_600_000L
        val spo2Timeline = samples.filter { it.tsMs >= timelineCutoff }
            .sortedBy { it.tsMs }
            .map { s ->
                Spo2PointUi(
                    tsMs = s.tsMs,
                    time = formatter.time(s.tsMs),
                    percent = s.percent,
                    asleep = s.context == HrContext.SLEEP,
                    confirmation = s.confirmation,
                    lowConfidence = s.lowConfidence,
                )
            }
        val spo2NightBars = (0 until 28).mapNotNull { i ->
            val dayKey = today - 27 + i
            val hist = history.days.firstOrNull { it.day == dayKey }?.let { Histogram(it.spo2Night) }
                ?.takeIf { it.count >= VitalsBaseline.MIN_NIGHT_SPO2 } ?: return@mapNotNull null
            val dayMs = LocalDate.ofEpochDay(dayKey).atStartOfDay(zoneId).toInstant().toEpochMilli()
            Spo2NightBarUi(
                dayLabel = formatter.date(dayMs),
                median = hist.median()!!.roundToInt(),
                min = hist.percentile(0.0).roundToInt(),
                max = hist.percentile(1.0).roundToInt(),
                count = hist.count,
                dayIndex = i,
            )
        }
        return BackgroundVitalsSummary(
            usualDay = l.spo2DayNormal.toFloat().takeIf { dayConfidence >= 0.5 },
            usualNight = l.spo2NightNormal.toFloat().takeIf { nightConfidence >= 0.5 },
            lastNight = lastNight?.median()?.toFloat(),
            lastNightLow = lastNight?.percentile(0.0)?.toFloat(),
            learning = l.spo2Confidence < 0.8,
            nights = (0 until 28).map { i -> VitalsBaseline.nightSpo2(history, today - 27 + i)?.toFloat() },
            recent = samples.takeLast(6).reversed().map { formatter.time(it.tsMs) to "${it.percent} %" },
            spo2Timeline = spo2Timeline,
            spo2NightBars = spo2NightBars,
            spo2Below95Count = spo2Timeline.count { it.percent < 95 },
            spo2Below90Count = spo2Timeline.count { it.percent < 90 },
            spo2LowLimit = l.spo2Low,
        )
    }

    fun temperature(
        samples: List<TempSample>,
        limits: VitalsLimits?,
        today: Long,
        formatter: RecordFormatter,
        zoneId: ZoneId = zone,
        fahrenheit: Boolean = false,
    ): BackgroundVitalsSummary? {
        if (samples.isEmpty()) return null
        val history = vitalsHistory(emptyList(), samples, zoneId)
        val base = VitalsBaseline.tempBaseline(history, today)
        val freshLimits = limits?.takeIf { it.asOfDay == null || it.asOfDay == today }
        fun tempValue(c: Float) = if (fahrenheit) c * 9f / 5f + 32f else c
        fun tempDelta(c: Float) = if (fahrenheit) c * 9f / 5f else c
        val unit = if (fahrenheit) "°F" else "°C"
        val baselineC = freshLimits?.tempBaseline ?: base?.first?.toFloat()
        val nightDelta = freshLimits?.lastNightDeviation
            ?: VitalsBaseline.nightTemp(history, today)?.let { t -> base?.let { (t - it.first).toFloat() } }
        val learning = (freshLimits?.tempNights ?: base?.third ?: 0) < VitalsBaseline.TEMP_SHOW_NIGHTS
        val tempNightBars = (0 until 28).mapNotNull { i ->
            val dayKey = today - 27 + i
            val nightC = VitalsBaseline.nightTemp(history, dayKey)?.toFloat() ?: return@mapNotNull null
            val dayMs = LocalDate.ofEpochDay(dayKey).atStartOfDay(zoneId).toInstant().toEpochMilli()
            val dev = if (!learning && baselineC != null) tempDelta(nightC - baselineC) else null
            TempNightBarUi(
                dayLabel = formatter.date(dayMs),
                deviation = dev,
                absolute = tempValue(nightC),
                dayIndex = i,
            )
        }
        val latestTempTs = samples.maxOf { it.tsMs }
        val tempTimeline = samples.filter { it.tsMs >= latestTempTs - 24 * 3_600_000L }
            .sortedBy { it.tsMs }
            .map { s ->
                TempPointUi(
                    tsMs = s.tsMs,
                    time = formatter.time(s.tsMs),
                    skin = tempValue(s.skinC),
                    ambient = s.ambientC?.let(::tempValue),
                )
            }
        val sdC = freshLimits?.tempSd ?: base?.second?.toFloat()
        val riseC = freshLimits?.tempRise ?: limits?.tempRise ?: VitalsBaseline.rise(limits?.sensitivity ?: AlertSensitivity.STANDARD).celsius
        return BackgroundVitalsSummary(
            usualNight = baselineC?.let(::tempValue),
            lastNight = nightDelta?.let(::tempDelta),
            learning = learning,
            nights = (0 until 28).map { i -> VitalsBaseline.nightTemp(history, today - 27 + i)?.toFloat()?.let(::tempValue) },
            recent = samples.takeLast(6).reversed().map {
                formatter.time(it.tsMs) to String.format(Locale.US, "%.1f $unit", tempValue(it.skinC))
            },
            fahrenheit = fahrenheit,
            tempNightBars = tempNightBars,
            tempTypicalBand = if (!learning) sdC?.let(::tempDelta) else null,
            tempRiseLimit = if (!learning) riseC.let(::tempDelta) else null,
            tempTimeline = tempTimeline,
        )
    }

    private class MutableVitalsDay(val day: Long) {
        val spo2Day = mutableMapOf<Int, Int>()
        val spo2Night = mutableMapOf<Int, Int>()
        var nightLow = 0
        val temps = mutableListOf<Float>()

        fun freeze() = VitalsDay(
            day = day,
            spo2Day = spo2Day,
            spo2Night = spo2Night,
            nightLow = nightLow,
            temps = temps,
        )
    }

    /** The same daily history the watch keeps, rebuilt from the phone's samples in a single pass. */
    fun vitalsHistory(spo2: List<Spo2Sample>, temps: List<TempSample>, zoneId: ZoneId): VitalsHistory {
        val limit = VitalsBaseline.spo2Low(AlertSensitivity.STANDARD)
        val nightLowBelow = minOf(VitalsMonitor.NIGHT_LOW_PERCENT, limit)
        val days = HashMap<Long, MutableVitalsDay>()
        var minDay = Long.MAX_VALUE

        fun dayEntry(dayKey: Long): MutableVitalsDay {
            val cutoff = dayKey - VitalsHistory.KEEP_DAYS
            if (minDay <= cutoff && days.isNotEmpty()) {
                days.keys.removeAll { it != dayKey && it <= cutoff }
                minDay = days.keys.minOrNull() ?: Long.MAX_VALUE
            }
            if (dayKey < minDay) minDay = dayKey
            return days.getOrPut(dayKey) { MutableVitalsDay(dayKey) }
        }

        for (s in spo2) {
            val entry = dayEntry(VitalsBaseline.dayOf(s.tsMs, s.context, zoneId))
            when {
                s.context == HrContext.SLEEP -> {
                    entry.spo2Night[s.percent] = (entry.spo2Night[s.percent] ?: 0) + 1
                    if (!s.lowConfidence && s.percent < nightLowBelow) {
                        entry.nightLow += 1
                    }
                }
                s.percent >= limit -> {
                    entry.spo2Day[s.percent] = (entry.spo2Day[s.percent] ?: 0) + 1
                }
            }
        }
        for (t in temps) {
            if (!t.counted) continue
            val entry = dayEntry(VitalsBaseline.dayOf(t.tsMs, HrContext.SLEEP, zoneId))
            entry.temps += (t.skinC * 100).roundToInt() / 100f
        }
        return VitalsHistory(days = days.values.sortedBy { it.day }.map { it.freeze() })
    }
}

/** Pure mapping from stored records to display values, shared with Home tiles. */
object MetricFormat {
    private fun displayTemp(c: Float, fahrenheit: Boolean): Float = if (fahrenheit) c * 9f / 5f + 32f else c

    private fun tempUnit(fahrenheit: Boolean): String = if (fahrenheit) "°F" else "°C"

    fun reading(
        record: HealthRecord,
        previous: List<HealthRecord>,
        formatter: RecordFormatter,
        fahrenheit: Boolean = false,
    ): MetricReading? {
        val date = formatter.date(record.startedAtMs)
        val time = formatter.time(record.startedAtMs)
        return when (val s = record.summary) {
            is RecordSummary.Spo2 -> MetricReading(
                record.id,
                date,
                time,
                "${s.percent}",
                "%",
                s.percent.toFloat(),
                listOfNotNull(s.heartRate?.let { R.string.detail_heart_rate to "$it bpm" }),
                lowConfidence = s.lowConfidence,
            )
            is RecordSummary.SkinTemperature -> {
                val history = previous.mapNotNull { (it.summary as? RecordSummary.SkinTemperature)?.skinCelsius }
                val deviation = TemperatureBaseline.deviation(s.skinCelsius, history)?.let { if (fahrenheit) it * 9f / 5f else it }
                val skin = displayTemp(s.skinCelsius, fahrenheit)
                val ambient = s.ambientCelsius?.let { displayTemp(it, fahrenheit) }
                val unit = tempUnit(fahrenheit)
                MetricReading(
                    record.id,
                    date,
                    time,
                    deviation?.let { String.format(Locale.US, "%+.1f", it) } ?: String.format(Locale.US, "%.1f", skin),
                    unit,
                    skin,
                    listOfNotNull(
                        R.string.detail_skin to String.format(Locale.US, "%.1f %s", skin, unit),
                        ambient?.let { R.string.detail_ambient to String.format(Locale.US, "%.1f %s", it, unit) },
                    ),
                )
            }
            is RecordSummary.BodyComposition -> MetricReading(
                record.id,
                date,
                time,
                String.format(Locale.US, "%.1f", s.bodyFatPercent),
                "%",
                s.bodyFatPercent,
                listOfNotNull(
                    s.skeletalMuscleKg?.let { R.string.detail_muscle to String.format(Locale.US, "%.1f kg", it) },
                    s.bodyWaterKg?.let { R.string.detail_water to String.format(Locale.US, "%.1f kg", it) },
                    s.bmrKcal?.let { R.string.detail_bmr to "$it kcal" },
                ),
            )
            is RecordSummary.Stress -> MetricReading(
                record.id,
                date,
                time,
                "${s.score}",
                null,
                s.score.toFloat(),
                listOfNotNull(
                    R.string.detail_level to StressIndex.level(s.score).name.lowercase().replaceFirstChar { it.uppercase() },
                    s.rmssdMs?.let { R.string.detail_hrv to "${it.toInt()} ms" },
                    s.skinConductanceMicroSiemens?.let { R.string.detail_eda to String.format(Locale.US, "%.1f µS", it) },
                ),
            )
            else -> null
        }
    }

    fun readings(records: List<HealthRecord>, formatter: RecordFormatter, fahrenheit: Boolean = false) =
        records.mapIndexedNotNull { i, r -> reading(r, records.drop(i + 1), formatter, fahrenheit)?.copy(atMs = r.startedAtMs) }
}

/**
 * The watch's background readings where measurements are shown: the newest one on Home and the
 * widgets, and one row per day in a metric's history (they used to appear only in the "Measured
 * by your watch" card, so everything else still showed the last manual measurement).
 */
object BackgroundReadings {
    private fun temp(c: Float) = String.format(Locale.US, "%.1f", c)

    private fun displayTemp(c: Float, fahrenheit: Boolean) = if (fahrenheit) c * 9f / 5f + 32f else c

    /** The newest background reading of [metric], when it is newer than [manualAtMs]. */
    fun tile(
        metric: Metric,
        latest: BackgroundLatest,
        manualAtMs: Long,
        formatter: RecordFormatter,
        fahrenheit: Boolean = false,
    ): TileValue? {
        val (at, value, unit) = when (metric) {
            Metric.SPO2 -> latest.spo2?.let { Triple(it.tsMs, "${it.percent}", "%") }
            Metric.SKIN_TEMPERATURE -> latest.temp?.let {
                Triple(it.tsMs, temp(displayTemp(it.skinC, fahrenheit)), if (fahrenheit) "°F" else "°C")
            }
            Metric.STRESS -> latest.stress?.score?.let { Triple(latest.stress.tsMs, "$it", null) }
            else -> null
        } ?: return null
        if (at <= manualAtMs) return null
        return TileValue(value, unit, "${formatter.date(at)} ${formatter.time(at)}", formatter.backgroundLabel)
    }

    fun spo2Days(samples: List<Spo2Sample>, formatter: RecordFormatter, zone: ZoneId = ZoneId.systemDefault()) =
        days(Metric.SPO2, samples, { it.tsMs }, { it.percent.toFloat() }, "%", zone, formatter, low = true) { "${it.toInt()}" }

    /** A night's readings, when there are any, give the day's value (the day's own vary with the air). */
    fun tempDays(
        samples: List<TempSample>,
        formatter: RecordFormatter,
        zone: ZoneId = ZoneId.systemDefault(),
        fahrenheit: Boolean = false,
    ) = days(
        Metric.SKIN_TEMPERATURE,
        samples,
        { it.tsMs },
        { displayTemp(it.skinC, fahrenheit) },
        if (fahrenheit) "°F" else "°C",
        zone,
        formatter,
        prefer = { it.context == HrContext.SLEEP },
    ) { temp(it) }

    fun stressDays(samples: List<StressSample>, formatter: RecordFormatter, zone: ZoneId = ZoneId.systemDefault()) =
        days(Metric.STRESS, samples.filter { it.score != null }, { it.tsMs }, { it.score!!.toFloat() }, null, zone, formatter) { "${it.toInt()}" }

    /** Readings further apart than this start a new row (a night and an afternoon nap are two). */
    private const val SESSION_GAP_MS = 3 * 3_600_000L

    /**
     * One row per stretch of readings (a night, a nap, an afternoon), not per calendar day: a day
     * row mixed last night's readings with the evening's and sorted them above a measurement
     * taken in between, so the night looked as if it came after it.
     */
    private fun <T> days(
        metric: Metric,
        samples: List<T>,
        ts: (T) -> Long,
        value: (T) -> Float,
        unit: String?,
        @Suppress("UNUSED_PARAMETER") zone: ZoneId,
        formatter: RecordFormatter,
        low: Boolean = false,
        prefer: (T) -> Boolean = { true },
        format: (Float) -> String,
    ): List<MetricReading> {
        val groups = mutableListOf<MutableList<T>>()
        samples.sortedBy(ts).forEach { s ->
            val last = groups.lastOrNull()
            if (last == null || ts(s) - ts(last.last()) > SESSION_GAP_MS) groups += mutableListOf(s) else last += s
        }
        return groups.map { sorted ->
            val counted = sorted.filter(prefer).ifEmpty { sorted }.map(value).sorted()
            val median = counted[counted.size / 2]
            val first = ts(sorted.first())
            val last = ts(sorted.last())
            MetricReading(
                id = "watch-${metric.name}-$first",
                date = formatter.date(last),
                time = if (first == last) formatter.time(last) else "${formatter.time(first)}–${formatter.time(last)}",
                value = format(median),
                unit = unit,
                plot = median,
                details = listOfNotNull(
                    if (low) R.string.detail_lowest to "${format(sorted.minOf(value))}${if (unit == "%") " %" else ""}" else null,
                    R.string.detail_readings to "${sorted.size}",
                ),
                atMs = last,
                fromWatch = true,
                entries = sorted.reversed().map { formatter.time(ts(it)) to listOfNotNull(format(value(it)), unit).joinToString(" ") },
            )
        }
    }

    /** Manual measurements and the watch's stretches together, newest first. */
    fun merge(manual: List<MetricReading>, watch: List<MetricReading>) = (manual + watch).sortedByDescending { it.atMs }
}
