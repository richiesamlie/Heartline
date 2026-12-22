// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.export

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.heartline.phone.data.BackgroundAll
import com.heartline.phone.data.HealthRecord
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.model.EcgPoorReason
import com.heartline.shared.model.RecordSummary
import java.io.File
import java.time.Instant

/**
 * Exports every record as one CSV, and the watch's background readings (source=background);
 * waveforms stay in the PDF reports.
 */
object CsvFormat {
    const val HEADER = "timestamp_utc,type,value,unit,details"

    fun backgroundRows(all: BackgroundAll): List<Pair<Long, String>> {
        val sleepRows = all.sleep.flatMap { day ->
            val mainRow = day.main?.let { b ->
                b.startMs to line(
                    b.startMs,
                    "SLEEP",
                    "${b.asleepMs / 60_000L}",
                    "min",
                    "source=background;kind=main;end_utc=${Instant.ofEpochMilli(b.endMs)};awake_min=${b.awakeMs / 60_000L};wakeups=${b.wakeupCount};precision=${b.precision.name.lowercase(java.util.Locale.US)}",
                )
            }
            val napRows = day.naps.map { b ->
                b.startMs to line(
                    b.startMs,
                    "SLEEP",
                    "${b.asleepMs / 60_000L}",
                    "min",
                    "source=background;kind=nap;end_utc=${Instant.ofEpochMilli(b.endMs)};awake_min=${b.awakeMs / 60_000L};wakeups=${b.wakeupCount};precision=${b.precision.name.lowercase(java.util.Locale.US)}",
                )
            }
            listOfNotNull(mainRow) + napRows
        }
        return all.spo2.map { it.tsMs to line(it.tsMs, "SPO2", "${it.percent}", "%", "source=background;context=${it.context};recheck=${it.confirmation}") } +
            all.temps.map { it.tsMs to line(it.tsMs, "SKIN_TEMPERATURE", "${it.skinC}", "C", "source=background;ambient=${it.ambientC ?: ""};context=${it.context}") } +
            all.stress.map { it.tsMs to line(it.tsMs, "STRESS", it.score?.toString().orEmpty(), "score", "source=background;rmssd_ms=${"%.1f".format(java.util.Locale.US, it.rmssdMs)};bpm=${it.bpm};context=${it.context}") } +
            sleepRows
    }

    private fun line(atMs: Long, type: String, value: String, unit: String, details: String) =
        listOf(Instant.ofEpochMilli(atMs).toString(), type, value, unit, details).joinToString(",") { escape(it) }

    fun row(record: HealthRecord): String {
        val summary = record.summary
        val demoTag = if (record.id.startsWith("demo-")) listOf("demo=true") else emptyList()
        val (value, unit, baseDetails) = when (summary) {
            is RecordSummary.Ecg -> Triple(
                summary.averageBpm?.toString().orEmpty(),
                "bpm",
                listOfNotNull(
                    "result=${summary.result}",
                    "symptoms=${summary.symptoms.joinToString("|")}",
                    if (summary.leadOffRatio > 0f) "lead_off_ratio=${"%.2f".format(java.util.Locale.US, summary.leadOffRatio)}" else null,
                    summary.metrics?.takeIf { it.poorReason != EcgPoorReason.NONE }?.let { "poor_reason=${it.poorReason}" },
                    summary.metrics?.let { "quality=${it.qualityScore}" },
                    summary.metrics?.secondOpinion?.let { "second_opinion=$it" },
                ).joinToString(";"),
            )
            is RecordSummary.BloodPressure -> Triple(
                "${summary.systolic}/${summary.diastolic}",
                "mmHg",
                listOfNotNull(
                    "pulse=${summary.pulse ?: ""}",
                    summary.uncertainty?.let { "uncertainty=$it" },
                    if (summary.beyondCalibration) "beyond_calibration=true" else null,
                    if (summary.confirmed) "confirmed=true" else null,
                    if (summary.rangeOnly) "range_only=true" else null,
                    if (summary.heartRateDominated) "heart_rate_dominated=true" else null,
                    if (summary.safety != BpSafety.NONE) "safety=${summary.safety}" else null,
                    summary.bodyState?.let { "body_state=$it" },
                    summary.channels?.let { "channels=$it" },
                    summary.watchSystolic?.let { "watch_bp=$it/${summary.watchDiastolic ?: 0}" },
                ).joinToString(";"),
            )
            is RecordSummary.Spo2 -> Triple(
                "${summary.percent}",
                "%",
                listOfNotNull(
                    "heart_rate=${summary.heartRate ?: ""}",
                    if (summary.lowConfidence) "low_confidence=true" else null,
                ).joinToString(";"),
            )
            is RecordSummary.SkinTemperature -> Triple("${summary.skinCelsius}", "C", "ambient=${summary.ambientCelsius ?: ""}")
            is RecordSummary.BodyComposition -> Triple(
                "${summary.bodyFatPercent}",
                "%",
                listOf(
                    "weight_kg" to summary.weightKg,
                    "height_cm" to summary.heightCm,
                    "fat_mass_kg" to summary.bodyFatMassKg,
                    "muscle_kg" to summary.skeletalMuscleKg,
                    "muscle_pct" to summary.skeletalMusclePercent,
                    "water_kg" to summary.bodyWaterKg,
                    "fat_free_kg" to summary.fatFreeMassKg,
                    "fat_free_pct" to summary.fatFreePercent,
                    "bmr" to summary.bmrKcal,
                    "impedance_ohm" to summary.impedanceOhm,
                    // The SDK's impedance angle (−90…0°): the phase angle is its magnitude, as the app shows it.
                    "phase_angle_deg" to summary.phaseAngleDeg?.let { kotlin.math.abs(it) },
                ).joinToString(";") { (k, v) -> "$k=${v ?: ""}" },
            )
            is RecordSummary.Stress -> Triple("${summary.score}", "score", "rmssd_ms=${summary.rmssdMs ?: ""}")
            is RecordSummary.HeartRate -> Triple("${summary.bpm}", "bpm", "min=${summary.minBpm};max=${summary.maxBpm};samples=${summary.samples}")
        }
        val details = (listOf(baseDetails) + demoTag).filter { it.isNotEmpty() }.joinToString(";")
        return listOf(Instant.ofEpochMilli(record.startedAtMs).toString(), record.kind.name, value, unit, details).joinToString(",") { escape(it) }
    }

    private val PLAIN_NUMBER = Regex("^-?\\d+(?:\\.\\d+)?$")
    private val FORMULA_PREFIXES = charArrayOf('=', '+', '-', '@', '\t', '\r')

    internal fun escape(value: String): String {
        val safe = if (value.isNotEmpty() && value[0] in FORMULA_PREFIXES && !PLAIN_NUMBER.matches(value)) {
            "'$value"
        } else {
            value
        }
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${safe.replace("\"", "\"\"")}\""
        } else {
            safe
        }
    }
}

internal fun pruneCacheDir(dir: File, maxAgeMs: Long = 3_600_000L, nowMs: Long = System.currentTimeMillis()) {
    val cutoff = nowMs - maxAgeMs
    dir.listFiles()?.forEach { entry ->
        if (entry.isFile && entry.lastModified() < cutoff) {
            entry.delete()
        } else if (entry.isDirectory) {
            val newest = entry.walkTopDown().maxOfOrNull { it.lastModified() } ?: entry.lastModified()
            if (newest < cutoff) entry.deleteRecursively()
        }
    }
}

class DataExporter(private val context: Context) {
    fun export(records: List<HealthRecord>, fileName: String = "heartline-export.csv", background: BackgroundAll = BackgroundAll()): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        pruneCacheDir(dir)
        val file = File(dir, fileName)
        file.bufferedWriter().use { w ->
            w.appendLine(CsvFormat.HEADER)
            (records.map { it.startedAtMs to CsvFormat.row(it) } + CsvFormat.backgroundRows(background))
                .sortedBy { it.first }
                .forEach { w.appendLine(it.second) }
        }
        return file
    }

    fun shareIntent(file: File): Intent = Intent(Intent.ACTION_SEND)
        .setType("text/csv")
        .putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(context, "${context.packageName}.reports", file))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
