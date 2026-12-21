// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.history

import android.content.Context
import android.graphics.pdf.PdfDocument
import androidx.compose.runtime.Composable
import com.heartline.phone.R
import com.heartline.phone.export.pruneCacheDir
import com.heartline.phone.format.label
import com.heartline.phone.report.drawSummary
import com.heartline.phone.ui.share.ExportTrend
import com.heartline.phone.ui.share.ShareFormat
import com.heartline.phone.ui.share.ShareRequest
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import java.io.File

/** The same immutable text that the user previews, with identity fields opt-in per export. */
fun summaryRequest(
    context: Context,
    kind: String,
    title: String,
    summary: String,
    trend: ExportTrend? = null,
) = ShareRequest(
    kind = kind,
    readingText = summary.removeSuffix(context.getString(R.string.not_a_diagnosis)).trim(),
    title = title,
    subtitle = trend?.title?.let { "${summary.lineSequence().first()} · $it" } ?: summary.lineSequence().take(2).joinToString(" · "),
    trend = trend,
    formats = listOf(summaryPdf(context, title, summary, trend)),
    text = { prompt, person -> listOfNotNull(prompt.takeIf { it.isNotBlank() }, title, person, summary).joinToString("\n") },
)

fun summaryPdf(context: Context, title: String, summary: String, trend: ExportTrend? = null): ShareFormat =
    ShareFormat("pdf", "application/pdf", R.string.share_format_pdf) { filename, name, profile ->
        val age = profile?.age()?.let { context.resources.getQuantityString(R.plurals.profile_age, it, it) }
        val subject = listOfNotNull(name, age).joinToString(" · ")
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        pruneCacheDir(dir)
        val file = File(dir, filename)
        val document = PdfDocument()
        try {
            drawSummary(document, title, listOf(subject, summary).filter { it.isNotBlank() }.joinToString("\n\n"))
            trend?.appendTo(document)
            file.outputStream().use { document.writeTo(it) }
        } catch (failure: Exception) {
            file.delete()
            throw failure
        } finally {
            document.close()
        }
        file
    }

/** Keep the record's measured values separate from the app's quality and safety notes. */
@Composable
internal fun readingRequest(
    context: Context,
    metric: Metric,
    summary: RecordSummary,
    at: String?,
    fahrenheit: Boolean,
    details: List<String> = summary.details(context.resources, fahrenheit),
): ShareRequest {
    val res = context.resources
    val badge = summary.badge(res)
    val measurements = listOfNotNull(at, summary.displayValue(res, fahrenheit))
    val reason = guidanceFor(summary)
    val assessment = listOfNotNull(reason?.let { res.getString(it.titleFor(summary)) }, badge).distinct()
    val key = when (summary) {
        is RecordSummary.BloodPressure -> setOf(res.getString(R.string.bp_safety_high), res.getString(R.string.bp_safety_low))
        is RecordSummary.Stress -> setOf(details.firstOrNull())
        else -> emptySet()
    }
    val extra = details.filter { it in key }
    val facts = details.filterNot { it in key || it in assessment }
    val full = (measurements + listOfNotNull(badge) + details + res.getString(R.string.not_a_diagnosis)).distinct()
    return summaryRequest(context, metric.name, res.getString(metric.label), full.joinToString("\n")).copy(
        readingText = if (metric == Metric.ECG) null else (measurements + facts).joinToString("\n"),
        assessment = (assessment + extra).distinct().joinToString("\n").ifBlank { null },
    )
}
