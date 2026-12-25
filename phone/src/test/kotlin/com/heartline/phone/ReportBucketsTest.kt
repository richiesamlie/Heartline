// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.ui.history.Automatic
import com.heartline.phone.ui.history.DateFilter
import com.heartline.phone.ui.history.ExportSnapshot
import com.heartline.phone.ui.history.FilterSelection
import com.heartline.phone.ui.history.Period
import com.heartline.phone.ui.history.Point
import com.heartline.phone.ui.history.ReportDocument
import com.heartline.phone.ui.history.ReportEditor
import com.heartline.phone.ui.history.Rises
import com.heartline.phone.ui.history.SleepTimelineNight
import com.heartline.phone.ui.history.TimelineEntry
import com.heartline.phone.ui.history.buckets
import com.heartline.phone.ui.history.parseMinute
import com.heartline.phone.ui.history.points
import com.heartline.phone.ui.history.stats
import com.heartline.shared.hr.HrContext
import com.heartline.shared.model.Metric
import com.heartline.shared.pots.OrthostaticEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReportBucketsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val period = Period(LocalDate.of(2026, 12, 20), 1, ZoneOffset.UTC)
    private val hr = TimelineEntry(Metric.HEART_RATE, period.from, automatic = listOf(Automatic(period.from, HrContext.REST, 77)))
    private val oxygen = TimelineEntry(Metric.SPO2, period.from, automatic = listOf(Automatic(period.from, HrContext.REST, 65, lowConfidence = true)))
    private val rises = Rises(listOf(OrthostaticEvent(period.from, 61, 110)), emptyMap(), 0)
    private val nights = listOf(
        SleepTimelineNight(
            dayEpoch = period.end.minusDays(1).toEpochDay(),
            startMs = period.from - 86_400_000L - 3_600_000L,
            endMs = period.from - 60_000_000L,
            asleepMinutes = 420,
            awakeMinutes = 22,
            wakeups = 1,
            efficiencyPercent = 95,
            avgHrBpm = 54,
            medianRmssdMs = 42,
            spo2Median = 96,
            skinTempDeltaC = 0.2f,
        ),
        SleepTimelineNight(
            dayEpoch = period.end.toEpochDay(),
            startMs = period.from - 3_600_000L,
            endMs = period.from + 25_000_000L,
            asleepMinutes = 450,
            awakeMinutes = 15,
            wakeups = 1,
            efficiencyPercent = 97,
            deepMinutes = 95,
            lightMinutes = 250,
            remMinutes = 105,
            avgHrBpm = 52,
        ),
    )
    private val source = ExportSnapshot(period, listOf(hr, oxygen), false, rises = rises, previous = listOf(hr, oxygen), sleepNights = nights, sleepRegularitySri = 84)

    @Test
    fun archivedDayAndHoursUseExclusiveEnd() {
        val date = period.end.minusDays(2)
        val filter = FilterSelection(DateFilter(30)).pickDate(date)
        assertEquals(1, filter.dates.days)
        assertEquals(1440, parseMinute("24:00"))
        assertNull(parseMinute("24:01"))
        assertNull(parseMinute("12:05:45"))
        val window = filter.dates.copy(firstMinute = 550, lastMinute = 620).period(period)
        assertEquals(70 * 60000L, window.until - window.from)
        assertTrue(window.label().contains("09:10–10:20"))
        assertEquals(window.from - 86400000L, window.previous.from)
    }

    @Test
    fun repeatedLocalHoursStaySeparate() {
        val autumn = Period(LocalDate.of(2026, 11, 1), 1, ZoneId.of("America/New_York"))
        val points = (1..2).map { Point(autumn.from + it * 3600000L, 72.0) }
        val snapshot = source.copy(period = autumn)
        assertEquals(2, snapshot.buckets(points, true).size)
        assertEquals(1, snapshot.buckets(points, false).size)
    }

    @Test
    fun exclusionsApplyToRelatedDataAndSleepToggle() {
        val editor = ReportEditor(source, null)
        assertEquals(2, editor.count)
        assertTrue(editor.snapshot().waves)
        assertTrue(editor.sleep)
        assertEquals(2, editor.snapshot().sleepNights.size)
        assertEquals(84, editor.snapshot().sleepRegularitySri)
        assertEquals(rises, editor.snapshot().rises)
        assertTrue(editor.snapshot().previous.isEmpty())
        editor.comparison = true
        editor.excluded = setOf(hr.key)
        editor.sleep = false
        assertEquals(listOf(oxygen), editor.snapshot().previous)
        assertNull(editor.snapshot().rises)
        assertTrue(editor.snapshot().sleepNights.isEmpty())
        assertNull(editor.snapshot().sleepRegularitySri)
        assertEquals(listOf(hr), ReportEditor(source, Metric.HEART_RATE).snapshot().rows)
        assertFalse(ReportEditor(source, Metric.HEART_RATE).sleep)
        val sleepOnly = ReportEditor(source, null, sleepOnly = true)
        assertTrue(sleepOnly.sleep)
        assertTrue(sleepOnly.snapshot().rows.isEmpty())
        assertEquals(2, sleepOnly.snapshot().sleepNights.size)
    }

    @Test
    fun reportDocumentRendersWithSleepCoverAndSection() = runBlocking {
        val doc = ReportDocument(context, source, "Health overview", "Sara", "34 years old")
        val bitmaps = mutableListOf<Bitmap>()
        val pages = doc.render {
            Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888).also { bitmaps += it }.let(::Canvas)
        }
        assertTrue("expected cover + details pages, got $pages", pages >= 2)
        assertEquals(pages, bitmaps.size)
        bitmaps.forEach { it.recycle() }
    }

    @Test
    fun uncertainSamplesCannotDistortAverages() {
        assertNull(listOf(oxygen).points().single().value)
        val line = stats(context.resources, listOf(oxygen).points() + Point(period.from, 98.0), Metric.SPO2, false)
        assertTrue(line.contains("98"))
        assertTrue(line.contains("1 excluded"))
        assertFalse(line.contains("65"))
    }

    @Test
    fun risingHeartRateCanStandAloneAndRespectsFilters() {
        val isolated = source.copy(rows = emptyList())
        val editor = ReportEditor(isolated, Metric.HEART_RATE)
        assertEquals(1, editor.count)
        assertEquals(rises, editor.snapshot().rises)
        assertNull(ReportEditor(isolated, Metric.SPO2).snapshot().rises)
        assertFalse(ReportEditor(isolated, null, sleepOnly = true).postural)
        editor.postural = false
        assertEquals(0, editor.count)
    }

    @Test
    fun onlyAvailablePosturalEventsAreSummarized() {
        assertTrue(rises.copy(events = emptyList()).summary(context, period).isEmpty())
        assertTrue(rises.summary(context, period).any { it.contains("+49 bpm") })
    }

    @Test
    fun stepSplitHandlesEnglishAndChineseSentences() {
        assertEquals(
            listOf("Rest quietly.", "Retake the reading."),
            "Rest quietly. Retake the reading.".split(com.heartline.phone.ui.history.STEP_SPLIT).filter { it.isNotBlank() },
        )
        assertEquals(
            listOf("请先静坐休息。", "然后重新测量。"),
            "请先静坐休息。然后重新测量。".split(com.heartline.phone.ui.history.STEP_SPLIT).filter { it.isNotBlank() },
        )
    }

    @Test
    fun reportBucketsLocalizeToSimplifiedChinese() {
        val zhConfig = android.content.res.Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
        }
        val zhContext = context.createConfigurationContext(zhConfig)
        val line = stats(zhContext.resources, listOf(oxygen).points() + Point(period.from, 98.0), Metric.SPO2, false)
        assertTrue(line.contains("平均 98.0%"))
        assertTrue(line.contains("已排除 1 条"))
        val riseSummary = rises.summary(zhContext, period)
        assertTrue(riseSummary.first().contains("次升高"))
        assertTrue(riseSummary.any { it.contains("静息中位数") })
    }
}
