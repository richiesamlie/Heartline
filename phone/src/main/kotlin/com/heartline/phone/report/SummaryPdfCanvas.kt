// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.report

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.heartline.shared.report.EcgStripLayout

/** Splits an ECG trace into A4-portrait report pages of 5 x 6 seconds each. */
internal fun EcgReportData.pages(): Sequence<EcgReportData> = sequence {
    val seconds = EcgStripLayout.STRIPS_PER_PAGE * EcgStripLayout.SECONDS_PER_STRIP
    val size = seconds * sampleRateHz
    if (size <= 0) return@sequence
    for (from in samples.indices step size) {
        val start = from / sampleRateHz
        yield(
            copy(
                title = if (samples.size > size) "$title (+$start s)" else title,
                samples = samples.copyOfRange(from, minOf(samples.size, from + size)),
                noisySeconds = noisySeconds.filter { it in start until start + seconds }.map { it - start },
            ),
        )
    }
}

/** A4 portrait. Wrap at measured width and paginate before drawing each line, including long notes. */
internal fun drawSummary(document: PdfDocument, title: String, body: String) {
    var page: PdfDocument.Page? = null
    try {
        paintSummary(title, body, document.pages.size) { number ->
            page?.let(document::finishPage)
            page = null
            document.startPage(PdfDocument.PageInfo.Builder(595, 842, number).create()).also { page = it }.canvas
        }
    } finally {
        page?.let(document::finishPage)
    }
}

internal fun paintSummary(title: String, body: String, start: Int, next: (Int) -> Canvas) {
    val ink = Color.rgb(27, 38, 57)
    val blue = Color.rgb(27, 77, 161)
    val gray = Color.rgb(65, 81, 103)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val margin = 40f
    val width = 595
    val height = 842
    var number = start

    fun startPage(): Canvas {
        val page = next(++number)
        with(page) {
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.color = blue
            paint.textSize = 11f
            drawText("Heartline", margin, 42f, paint)
            paint.color = ink
            paint.textSize = 18f
            drawText(title, margin, 71f, paint)
            paint.color = Color.rgb(211, 221, 238)
            drawLine(margin, 88f, width - margin, 88f, paint)
            drawLine(margin, height - 57f, width - margin, height - 57f, paint)
            paint.typeface = Typeface.DEFAULT
            paint.color = gray
            paint.textSize = 9f
            drawText("Heartline   ·   $number", margin, height - 35f, paint)
        }
        return page
    }

    var page = startPage()
    var y = 112f
    var heading = false
    for (paragraph in body.lineSequence()) {
        if (paragraph.isBlank()) {
            y += 9f
            heading = true
            continue
        }
        var rest = paragraph
        while (rest.isNotEmpty()) {
            if (y + (if (heading) 20f else 0f) > height - 76f) {
                page = startPage()
                y = 112f
            }
            paint.textSize = if (heading) 12f else 10.5f
            paint.typeface = if (heading) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            paint.color = if (heading) blue else ink
            var end = paint.breakText(rest, true, width - 2 * margin, null).coerceAtLeast(1)
            if (end < rest.length) {
                val space = rest.lastIndexOf(' ', end)
                if (space > 0) end = space
            }
            page.drawText(rest.substring(0, end), margin, y, paint)
            rest = rest.substring(end).trimStart()
            y += 17f
        }
        heading = false
    }
}
