// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.metric

import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.summary.BackgroundStress
import com.heartline.phone.summary.BackgroundVitals
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.stress.StressLimits
import com.heartline.shared.stress.StressSample
import com.heartline.shared.vitals.Spo2Sample
import com.heartline.shared.vitals.TempSample
import com.heartline.shared.vitals.VitalsHistory
import com.heartline.shared.vitals.VitalsLimits
import com.heartline.shared.vitals.VitalsMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class VitalsDetailSummariesTest {
    private val zone = ZoneOffset.UTC
    private val todayDate = LocalDate.of(2026, 9, 24)
    private val todayEpoch = todayDate.toEpochDay()
    private val formatter = RecordFormatter("Today", "Yesterday", zone = zone, locale = Locale.US) { todayDate }

    private fun at(dayEpoch: Long, hour: Int, minute: Int = 0): Long =
        dayEpoch * 86_400_000L + hour * 3_600_000L + minute * 60_000L

    @Test
    fun spo2PopulatesTimelineNightBarsAndDipCounts() {
        val samples = listOf(
            // Night 1 (todayEpoch - 1): 3 sleep readings
            Spo2Sample(at(todayEpoch - 1, 2, 0), 96, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch - 1, 3, 0), 94, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch - 1, 4, 0), 95, HrContext.SLEEP),
            // Night 2 (todayEpoch): 4 sleep readings + 2 awake readings
            Spo2Sample(at(todayEpoch, 1, 0), 97, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch, 2, 0), 89, HrContext.SLEEP, lowConfidence = true),
            Spo2Sample(at(todayEpoch, 2, 5), 93, HrContext.SLEEP, confirmation = true),
            Spo2Sample(at(todayEpoch, 4, 0), 96, HrContext.SLEEP),
            Spo2Sample(at(todayEpoch, 10, 0), 98, HrContext.REST),
            Spo2Sample(at(todayEpoch, 14, 0), 97, HrContext.REST),
        )
        val summary = BackgroundVitals.spo2(samples, null, todayEpoch, formatter, zone)!!

        assertEquals(6, summary.spo2Timeline.size)
        assertEquals(2, summary.spo2Below95Count) // 89 and 93
        assertEquals(1, summary.spo2Below90Count) // 89
        assertEquals(90, summary.spo2LowLimit)
        assertTrue(summary.spo2Timeline.any { it.confirmation && it.percent == 93 })
        assertTrue(summary.spo2Timeline.any { it.lowConfidence && it.percent == 89 })

        assertEquals(2, summary.spo2NightBars.size)
        val latestBar = summary.spo2NightBars.last()
        assertEquals("Today", latestBar.dayLabel)
        assertEquals(89, latestBar.min)
        assertEquals(97, latestBar.max)
        assertEquals(4, latestBar.count)
    }

    @Test
    fun temperaturePopulatesSignedDeviationsTypicalBandAndTimelineInFahrenheit() {
        val samples = buildList {
            for (d in (todayEpoch - 3)..(todayEpoch - 1)) {
                repeat(4) { k ->
                    add(TempSample(at(d, 1, k * 15), 34.0f, 22.0f, HrContext.SLEEP, counted = true))
                }
            }
            repeat(4) { k ->
                add(TempSample(at(todayEpoch, 2, k * 15), 35.0f, 23.0f, HrContext.SLEEP, counted = true))
            }
        }
        val summary = BackgroundVitals.temperature(samples, null, todayEpoch, formatter, zone, fahrenheit = true)!!
        assertFalse(summary.learning)
        assertEquals(4, summary.tempNightBars.size)
        assertEquals(1.8f, summary.tempNightBars.last().deviation!!, 0.05f)
        assertEquals(95.0f, summary.tempNightBars.last().absolute, 0.05f)
        assertNotNull(summary.tempTypicalBand)
        assertEquals(0.36f, summary.tempTypicalBand!!, 0.05f)
        assertNotNull(summary.tempRiseLimit)
        assertEquals(1.8f, summary.tempRiseLimit!!, 0.05f)
        assertEquals(4, summary.tempTimeline.size)
        assertEquals(95.0f, summary.tempTimeline.last().skin, 0.05f)
        assertEquals(73.4f, summary.tempTimeline.last().ambient!!, 0.05f)
    }

    @Test
    fun stressPopulatesSlotDetailsDistributionWeekBarsAndSleepHrvTrend() {
        val samples = listOf(
            // Older sleep HRV samples with null stress score (2 nights ago and yesterday night)
            StressSample(at(todayEpoch - 2, 2, 0), rmssdMs = 50.0, bpm = 52, score = null, context = HrContext.SLEEP),
            StressSample(at(todayEpoch - 2, 3, 0), rmssdMs = 54.0, bpm = 51, score = null, context = HrContext.SLEEP),
            StressSample(at(todayEpoch - 1, 2, 0), rmssdMs = 42.0, bpm = 55, score = null, context = HrContext.SLEEP),
            StressSample(at(todayEpoch - 1, 3, 0), rmssdMs = 46.0, bpm = 54, score = null, context = HrContext.SLEEP),
            StressSample(at(todayEpoch - 1, 14, 0), rmssdMs = 35.0, bpm = 70, score = 40, context = HrContext.REST),
            // Today sleep HRV + awake stress slots
            StressSample(at(todayEpoch, 2, 0), rmssdMs = 48.0, bpm = 53, score = null, context = HrContext.SLEEP),
            StressSample(at(todayEpoch, 9, 0), rmssdMs = 52.0, bpm = 60, score = 20, context = HrContext.REST),
            StressSample(at(todayEpoch, 11, 15), rmssdMs = 30.0, bpm = 72, score = 50, context = HrContext.REST),
            StressSample(at(todayEpoch, 15, 30), rmssdMs = 18.0, bpm = 88, score = 78, context = HrContext.REST),
        )
        val limits = StressLimits(usualNightRmssd = 50.0, lastNightRmssd = 48.0, confidence = 0.9)
        val summary = BackgroundStress.ui(samples, limits, todayDate, formatter, zone)!!

        assertEquals(15, summary.lowMinutes)
        assertEquals(15, summary.mediumMinutes)
        assertEquals(15, summary.highMinutes)

        // 15:30 -> slot (15 - 7) * 4 + 2 = 34
        val slot34 = summary.todaySlots[34]!!
        assertEquals("15:30", slot34.time)
        assertEquals(78, slot34.score)
        assertEquals(18, slot34.rmssdMs)
        assertEquals(88, slot34.bpm)

        assertEquals(2, summary.weekBars.size)
        assertEquals(49, summary.weekBars.last().avgScore)
        assertEquals(78, summary.weekBars.last().peakScore)

        assertEquals(28, summary.sleepHrvTrend.size)
        assertEquals(48, summary.sleepHrvTrend.last().second)
        assertEquals(46, summary.sleepHrvTrend[26].second)
        assertEquals(54, summary.sleepHrvTrend[25].second)
        assertNull(summary.sleepHrvTrend[0].second)
    }

    @Test
    fun singlePassVitalsHistoryMatchesSequentialVitalsMonitorAcrossOver35Days() {
        val startDay = todayEpoch - 45
        val spo2Samples = buildList {
            for (d in startDay..todayEpoch) {
                add(Spo2Sample(at(d, 1, 0), 87, HrContext.SLEEP, lowConfidence = false))
                add(Spo2Sample(at(d, 2, 0), 88, HrContext.SLEEP, lowConfidence = true))
                add(Spo2Sample(at(d, 3, 0), 95, HrContext.SLEEP))
                add(Spo2Sample(at(d, 11, 0), 85, HrContext.REST))
                add(Spo2Sample(at(d, 15, 0), 97, HrContext.REST))
            }
            // Out-of-order older sample should be kept if within 35d of latest, then evicted by a newer day.
            add(Spo2Sample(at(todayEpoch - 10, 12, 0), 96, HrContext.REST))
        }
        val tempSamples = buildList {
            for (d in startDay..todayEpoch) {
                add(TempSample(at(d, 1, 30), 34.123f, 22.0f, HrContext.SLEEP, counted = false))
                add(TempSample(at(d, 2, 30), 34.567f, 22.0f, HrContext.SLEEP, counted = true))
                add(TempSample(at(d, 3, 30), 34.891f, 22.0f, HrContext.SLEEP, counted = true))
            }
        }

        val monitor = VitalsMonitor(zone) { "" }
        val off = MonitorSettings().copy(spo2Monitoring = false)
        var expected = VitalsHistory()
        spo2Samples.forEach { expected = monitor.onSpo2(expected, it, emptyList(), off).first }
        tempSamples.forEach { expected = monitor.onTemp(expected, it) }

        val actual = BackgroundVitals.vitalsHistory(spo2Samples, tempSamples, zone)
        assertEquals(expected, actual)
    }
}
