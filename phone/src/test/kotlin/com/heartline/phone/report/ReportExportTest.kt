// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.report

import com.heartline.phone.SampleData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.phone.report.EcgReportBuilder
import com.heartline.phone.report.EcgReportPainter
import com.heartline.shared.report.EcgStripLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric has no native PdfDocument, so this checks the report content and paints the page
 * onto a real bitmap canvas (the same painter the PDF uses). PDF bytes are checked on device (P10).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReportExportTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun reportDataIsLocalisedAndComplete() {
        val data = EcgReportBuilder(context).data(SampleData.ecgRecords[1].toSummary())
        assertEquals("Heartline ECG report", data.title)
        assertEquals("Signs of AFib", data.result)
        assertTrue(data.details.any { it.second == "94 bpm" })
        assertTrue(data.details.any { it.second.contains("Fatigue") })
        assertTrue(data.footer.contains("500 Hz"))
        assertEquals(15_000, data.samples.size)
    }

    @Test
    fun painterDrawsTraceInsideEachStrip() {
        val data = EcgReportBuilder(context).data(SampleData.ecgRecords[0].toSummary())
        val bitmap = Bitmap.createBitmap(EcgStripLayout.PAGE_WIDTH_PT, EcgStripLayout.PAGE_HEIGHT_PT, Bitmap.Config.ARGB_8888)
        EcgReportPainter().draw(Canvas(bitmap), data)
        EcgStripLayout.strips(data.samples.size, data.sampleRateHz).forEach { strip ->
            val y0 = strip.top.toInt()
            val y1 = (strip.top + strip.height).toInt()
            val left = strip.left.toInt()
            val right = (strip.left + strip.width).toInt()
            fun hasTrace(x: Int) = (y0 until y1).any { y -> Color.red(bitmap.getPixel(x, y)) < 120 }
            // The thin (0.7 pt) antialiased trace must run from the start to the end of the strip.
            assertTrue("strip ${strip.index} start", (left until left + 30).any(::hasTrace))
            assertTrue("strip ${strip.index} end", (right - 30 until right).any(::hasTrace))
            assertTrue("strip ${strip.index}", (left until right step 3).count(::hasTrace) > 60)
        }
    }

    @Test
    fun imageExportIsASharpPngOfThePage() {
        val file = EcgReportBuilder(context).exportImage(SampleData.ecgRecords[0].toSummary(), name = "Sara", fileName = "ecg.png")
        val bitmap = android.graphics.BitmapFactory.decodeFile(file.path)
        assertEquals(EcgStripLayout.PAGE_WIDTH_PT * 3, bitmap.width)
        assertEquals(EcgStripLayout.PAGE_HEIGHT_PT * 3, bitmap.height)
        assertEquals(Color.WHITE, bitmap.getPixel(2, 2))
    }

    @Test
    fun nameFollowsTheSettingsChoice() {
        val profile = com.heartline.shared.profile.UserProfile("Sara", "Karimi", "Sari", "1990-06-12")
        val builder = EcgReportBuilder(context)
        assertTrue(builder.data(SampleData.ecgRecords[0].toSummary(), profile, "Sari").recordedAt.startsWith("Sari, "))
        assertTrue(!builder.data(SampleData.ecgRecords[0].toSummary(), profile, null).recordedAt.contains("Sar"))
    }

    @Test
    fun painterHandlesNonFiniteSamplesAndLongUnbrokenExplanation() {
        val base = EcgReportBuilder(context).data(SampleData.ecgRecords[0].toSummary())
        val noisy = base.samples.copyOf().apply {
            this[10] = Float.NaN
            this[250] = Float.POSITIVE_INFINITY
        }
        val data = base.copy(
            samples = noisy,
            explanation = "A".repeat(400) + " " + "Long explanatory sentence repeated. ".repeat(30),
        )
        val bitmap = Bitmap.createBitmap(EcgStripLayout.PAGE_WIDTH_PT, EcgStripLayout.PAGE_HEIGHT_PT, Bitmap.Config.ARGB_8888)
        EcgReportPainter().draw(Canvas(bitmap), data)
    }

    @Test
    fun shareIntentUsesPngMimeForImageExportsAndPdfForPdfExports() {
        val builder = EcgReportBuilder(context)
        val exporter = com.heartline.phone.report.EcgPdfExporter(context) { file ->
            android.net.Uri.parse("content://${context.packageName}.reports/reports/${file.name}")
        }
        val reportsDir = java.io.File(context.cacheDir, "reports").apply { mkdirs() }
        val pdf = java.io.File(reportsDir, "ecg.pdf").apply { writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46)) }
        val png = builder.exportImage(SampleData.ecgRecords[0].toSummary(), fileName = "ecg.png")
        assertEquals("application/pdf", exporter.shareIntent(pdf, "ECG").type)
        val pngIntent = exporter.shareIntent(png, "ECG")
        assertEquals("image/png", pngIntent.type)
        assertTrue((pngIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    }

    @Test
    fun posturalPainterPaginatesWhenFortyFiveRisesOverflowFirstPage() {
        val base = com.heartline.phone.report.PosturalReportBuilder(context, "0.1.0", java.time.ZoneOffset.UTC, java.util.Locale.US)
            .data(SampleData.posturalReport, name = "Alex")
        val longRows = List(45) { i ->
            listOf("Sep ${(i % 28) + 1}", "08:${"%02d".format(i % 60)}", "62", "98", "+36", "Dizziness, palpitations", "Watch")
        }
        val overflowing = base.copy(rows = longRows)
        val painter = com.heartline.phone.report.PosturalReportPainter()
        val bitmap = Bitmap.createBitmap(
            com.heartline.phone.report.PosturalReportPainter.PAGE_WIDTH,
            com.heartline.phone.report.PosturalReportPainter.PAGE_HEIGHT,
            Bitmap.Config.ARGB_8888,
        )
        val afterPage1 = painter.draw(Canvas(bitmap), overflowing, 0)
        assertTrue("expected first page to draw some rows and defer rest, was $afterPage1", afterPage1 in 1 until overflowing.rows.size)
        var next = afterPage1
        var pages = 1
        while (next < overflowing.rows.size && pages < 10) {
            val advanced = painter.draw(Canvas(bitmap), overflowing, next)
            assertTrue("expected pagination progress beyond $next, got $advanced", advanced > next)
            next = advanced
            pages++
        }
        assertEquals(overflowing.rows.size, next)
    }
}
