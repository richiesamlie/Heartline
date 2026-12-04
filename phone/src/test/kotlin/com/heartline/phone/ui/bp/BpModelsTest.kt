// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.bp

import com.heartline.shared.bp.BpCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class BpModelsTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 9, 24).toEpochDay()

    private fun at(dayOffset: Int, hour: Int): Long =
        (today + dayOffset) * 86_400_000L + hour * 3_600_000L

    @Test
    fun pulsePressureAndMapAreComputedCorrectly() {
        val reading = BpReadingUi("1", "Today", "8:00 AM", systolic = 120, diastolic = 75, pulse = 64)
        assertEquals(45, reading.pulsePressure)
        assertEquals(90, reading.mapMmHg)
    }

    @Test
    fun summarizeComputesWindowsMorningEveningAndCategoryShare() {
        val nowMs = at(0, 21)
        val readings = listOf(
            // Morning readings (hours 7, 9) within 7 & 30 days
            BpReadingUi("m1", "Today", "8:00 AM", 116, 74, 62, uncertainty = 6, atMs = at(0, 8)),
            BpReadingUi("m2", "Yesterday", "9:00 AM", 118, 76, 64, uncertainty = 6, atMs = at(-1, 9)),
            // Evening readings (hours 20, 19) within 7 & 30 days
            BpReadingUi("e1", "Today", "8:00 PM", 126, 82, 68, uncertainty = 6, atMs = at(0, 20)),
            BpReadingUi("e2", "Sep 20", "7:00 PM", 132, 84, 70, uncertainty = 6, atMs = at(-4, 19)),
            // Wide range reading older than 7 days, within 30 days -> excluded from categoryShare30
            BpReadingUi("w1", "Sep 10", "8:00 AM", 142, 92, 72, uncertainty = 20, atMs = at(-14, 8)),
            // Afternoon reading older than 30 days -> excluded from 30d window
            BpReadingUi("old", "Aug 1", "3:00 PM", 150, 96, 75, uncertainty = 6, atMs = at(-54, 15)),
        )

        val summary = BpSummaryFormat.summarize(readings, nowMs, zone)
        // 7-day average: m1, m2, e1, e2 -> sys (116+118+126+132)/4 = 123, dia (74+76+82+84)/4 = 79
        assertEquals(123 to 79, summary.average7)
        // 30-day average: includes w1 -> sys (116+118+126+132+142)/5 = 127 (126.8), dia (74+76+82+84+92)/5 = 82 (81.6)
        assertEquals(127 to 82, summary.average30)
        // Morning (hours 4..11 within 30d): m1 (116/74), m2 (118/76), w1 (142/92) -> sys 125.3->125, dia 80.6->81
        assertEquals(125 to 81, summary.morningAverage)
        // Evening (hours 17..23 within 30d): e1 (126/82), e2 (132/84) -> 129/83
        assertEquals(129 to 83, summary.eveningAverage)

        val share = summary.categoryShare30!!
        assertEquals(4, share.total)
        assertEquals(2, share.normal) // m1, m2 (BpCategory.NORMAL)
        assertEquals(0, share.elevated) // e1 has dia 82 -> HIGH_STAGE_1
        assertEquals(2, share.stage1) // e1 (126/82), e2 (132/84)
        assertEquals(BpCategory.HIGH_STAGE_1, readings[2].category)
    }

    @Test
    fun summarizeReturnsNullCategoryShareWithFewerThanTwoCategorizedReadings() {
        val nowMs = at(0, 12)
        val readings = listOf(
            BpReadingUi("1", "Today", "8:00 AM", 118, 76, 62, uncertainty = 6, atMs = at(0, 8)),
            BpReadingUi("2", "Today", "9:00 AM", 122, 80, 65, uncertainty = 20, atMs = at(0, 9)),
        )
        val summary = BpSummaryFormat.summarize(readings, nowMs, zone)
        assertNull(summary.categoryShare30)
    }
}
