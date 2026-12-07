// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.sleep

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.heartline.phone.R
import com.heartline.phone.ui.components.CardTitle
import com.heartline.phone.ui.components.Chip
import com.heartline.phone.ui.components.MetricValue
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.ShareAction
import com.heartline.phone.ui.components.StatColumn
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.ecg.EmptyCard
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.sleep.SleepStageEpoch
import kotlin.math.abs
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepInsightKind
import com.heartline.shared.sleep.SleepNightVitals
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.SleepStage
import kotlin.math.abs

@Composable
fun SleepScreen(
    state: SleepUi,
    onSelectDay: (Long) -> Unit = {},
    onBack: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
) {
    val colors = HeartlineTheme.colors
    ReachabilityScaffold(
        title = stringResource(R.string.sleep_title),
        subtitle = state.subtitle,
        onBack = onBack,
        actions = { if (onShare != null && state.hasData) ShareAction(onShare) },
        listState = listState,
    ) {
        if (!state.hasData || state.selected == null) {
            item { EmptyCard(stringResource(R.string.sleep_empty_title), stringResource(R.string.sleep_empty_body)) }
            item { AboutSleepCard() }
        } else {
            val night = state.selected
            item(key = "selected-night") {
                SelectedNightCard(night, color = colors.sleep)
            }
            night.stages?.let { stages ->
                item(key = "sleep-stages") {
                    SleepStagesCard(stages, night.bedtime, night.wakeTime)
                }
            }
            night.vitals?.takeIf { it.hasAny }?.let { vitals ->
                item(key = "night-vitals") {
                    NightVitalsCard(vitals, state.fahrenheit, state.hrvUnreadable)
                }
            }
            item(key = "sleep-trends") {
                SleepTrendsCard(state, onSelectDay)
            }
            item(key = "about-sleep") {
                AboutSleepCard()
            }
        }
    }
}

@Composable
private fun SelectedNightCard(night: SleepNightUi, color: Color) {
    val colors = HeartlineTheme.colors
    RoundedCard(Modifier.gutter()) {
        CardTitle(
            night.dateLabel,
            trailing = if (night.approximate) {
                {
                    Text(
                        stringResource(R.string.sleep_approximate_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else {
                null
            },
        )
        Spacer(Modifier.height(8.dp))
        MetricValue(night.duration, null, large = true)
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(
                R.string.sleep_goal_efficiency,
                SleepFormat.durationMinutes(night.goalMinutes),
                night.efficiencyPercent,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        if (night.segments.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            SleepTimelineBar(
                segments = night.segments,
                bedtime = night.bedtime,
                wakeTime = night.wakeTime,
                asleepColor = color,
                awakeColor = colors.statusWarn,
                trackColor = colors.surfaceVariant,
                labelColor = colors.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(14.dp))
        val awakeText = when {
            night.wakeups > 0 -> pluralStringResource(R.plurals.sleep_awake_stat, night.wakeups, night.awakeMinutes, night.wakeups)
            night.awakeMinutes > 0 -> stringResource(R.string.sleep_awake_only, night.awakeMinutes)
            else -> stringResource(R.string.sleep_no_wakeups)
        }
        Row(Modifier.fillMaxWidth()) {
            StatColumn(stringResource(R.string.sleep_bedtime), night.bedtime, Modifier.weight(1f))
            StatColumn(stringResource(R.string.sleep_wake_up), night.wakeTime, Modifier.weight(1f))
            StatColumn(stringResource(R.string.sleep_awake_label), awakeText, Modifier.weight(1f))
        }
        if (night.naps.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = colors.divider)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.sleep_naps_title), style = MaterialTheme.typography.labelLarge, color = colors.onBackground)
            Spacer(Modifier.height(4.dp))
            night.naps.forEach { nap ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(nap.range, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    Text(nap.duration, style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
                }
            }
        }
    }
}

@Composable
private fun SleepTimelineBar(
    segments: List<SleepSegment>,
    bedtime: String,
    wakeTime: String,
    asleepColor: Color,
    awakeColor: Color,
    trackColor: Color,
    labelColor: Color,
) {
    val start = segments.first().startMs
    val total = (segments.last().endMs - start).coerceAtLeast(1L).toFloat()
    val a11y = stringResource(R.string.a11y_sleep_timeline, bedtime, wakeTime)
    Column(Modifier.semantics { contentDescription = a11y }) {
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            drawRoundRect(trackColor, cornerRadius = CornerRadius(size.height / 2, size.height / 2))
            segments.forEach { seg ->
                val left = ((seg.startMs - start) / total) * size.width
                val width = ((seg.durationMs / total) * size.width).coerceAtLeast(3.dp.toPx())
                val color = if (seg.kind == SleepSegmentKind.ASLEEP) asleepColor else awakeColor
                drawRoundRect(
                    color = color,
                    topLeft = Offset(left, 0f),
                    size = Size(width.coerceAtMost(size.width - left), size.height),
                    cornerRadius = CornerRadius(size.height / 2, size.height / 2),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(bedtime, style = MaterialTheme.typography.labelSmall, color = labelColor)
            Text(wakeTime, style = MaterialTheme.typography.labelSmall, color = labelColor)
        }
    }
}

internal object HypnogramAxis {
    const val EPOCH_MS = 30_000L

    fun xFraction(tsMs: Long, startMs: Long, endMs: Long): Float =
        ((tsMs - startMs).toFloat() / (endMs - startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)

    fun nearestEpochIndex(epochs: List<SleepStageEpoch>, startMs: Long, endMs: Long, fraction: Float): Int {
        if (epochs.isEmpty()) return 0
        val spanMs = (endMs - startMs).coerceAtLeast(1L)
        val targetMs = startMs + (fraction.coerceIn(0f, 1f) * spanMs).toLong()
        var bestIdx = 0
        var bestDist = Long.MAX_VALUE
        for (i in epochs.indices) {
            val midMs = epochs[i].epochStartMs + EPOCH_MS / 2L
            val dist = abs(midMs - targetMs)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }
}

@Composable
private fun SleepStagesCard(stages: SleepStageSummaryUi, bedtime: String, wakeTime: String) {
    val colors = HeartlineTheme.colors
    val wakeColor = colors.statusWarn
    val remColor = colors.spo2
    val lightColor = colors.sleep.copy(alpha = 0.55f)
    val deepColor = colors.sleep
    val a11y = stringResource(R.string.a11y_sleep_stages_chart, bedtime, wakeTime)
    val hrA11y = stringResource(R.string.a11y_sleep_hr_chart, bedtime, wakeTime)
    var scrubbedEpochIdx by rememberSaveable(stages.startMs, stages.epochs.size) { mutableStateOf<Int?>(null) }

    fun stageBand(stage: SleepStage) = when (stage) {
        SleepStage.WAKE -> 0
        SleepStage.REM -> 1
        SleepStage.LIGHT -> 2
        SleepStage.DEEP -> 3
    }

    fun stageColor(stage: SleepStage) = when (stage) {
        SleepStage.WAKE -> wakeColor
        SleepStage.REM -> remColor
        SleepStage.LIGHT -> lightColor
        SleepStage.DEEP -> deepColor
    }

    fun stageLabelRes(stage: SleepStage) = when (stage) {
        SleepStage.WAKE -> R.string.sleep_stage_wake
        SleepStage.REM -> R.string.sleep_stage_rem
        SleepStage.LIGHT -> R.string.sleep_stage_light
        SleepStage.DEEP -> R.string.sleep_stage_deep
    }

    fun epochForX(x: Float, width: Float): Int =
        HypnogramAxis.nearestEpochIndex(stages.epochs, stages.startMs, stages.endMs, x / width.coerceAtLeast(1f))

    val scrubbedRun = scrubbedEpochIdx?.let { idx ->
        stages.runs.firstOrNull { idx in it.startEpochIdx until it.endEpochIdxExclusive }
    }
    val scrubbedEpoch = scrubbedEpochIdx?.let { stages.epochs.getOrNull(it) }
    val scrubbedHrPoint = if (scrubbedEpoch != null && stages.hrSeries.isNotEmpty()) {
        val targetMs = scrubbedEpoch.epochStartMs + 15_000L
        stages.hrSeries.minByOrNull { abs(it.tsMs - targetMs) }?.takeIf { abs(it.tsMs - targetMs) <= 90_000L }
    } else {
        null
    }

    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.sleep_stages_title))
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(R.string.sleep_stages_note),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        if (scrubbedRun != null) {
            val hrValue = scrubbedHrPoint?.bpm ?: scrubbedRun.avgHrBpm
            val hrSuffix = hrValue?.let { " · ${stringResource(R.string.sleep_stages_hr_avg, it)}" }.orEmpty()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(stageColor(scrubbedRun.stage)))
                Text(
                    "${stringResource(stageLabelRes(scrubbedRun.stage))} · ${scrubbedRun.timeRange} " +
                        "(${SleepFormat.durationMinutes(scrubbedRun.durationMinutes)})$hrSuffix",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                stringResource(R.string.sleep_stages_scrub_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(8.dp))
        Column(Modifier.semantics { contentDescription = a11y }) {
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .pointerInput(stages) {
                        detectTapGestures { offset ->
                            if (stages.epochs.isEmpty()) return@detectTapGestures
                            val idx = epochForX(offset.x, size.width.toFloat())
                            val curRun = scrubbedEpochIdx?.let { cur ->
                                stages.runs.firstOrNull { cur in it.startEpochIdx until it.endEpochIdxExclusive }
                            }
                            scrubbedEpochIdx = if (curRun != null && idx in curRun.startEpochIdx until curRun.endEpochIdxExclusive) {
                                null
                            } else {
                                idx
                            }
                        }
                    }
                    .pointerInput(stages) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                if (stages.epochs.isNotEmpty()) scrubbedEpochIdx = epochForX(offset.x, size.width.toFloat())
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                if (stages.epochs.isNotEmpty()) scrubbedEpochIdx = epochForX(change.position.x, size.width.toFloat())
                            },
                        )
                    },
            ) {
                val bandH = size.height / 4f
                val radius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                for (row in 1..3) {
                    val py = row * bandH
                    drawLine(colors.divider, Offset(0f, py), Offset(size.width, py), strokeWidth = 1f)
                }
                var runStart = 0
                while (runStart < stages.epochs.size) {
                    val stage = stages.epochs[runStart].stage
                    var runEnd = runStart + 1
                    while (
                        runEnd < stages.epochs.size &&
                        stages.epochs[runEnd].stage == stage &&
                        stages.epochs[runEnd].epochStartMs == stages.epochs[runEnd - 1].epochStartMs + HypnogramAxis.EPOCH_MS
                    ) {
                        runEnd++
                    }
                    val left = HypnogramAxis.xFraction(stages.epochs[runStart].epochStartMs, stages.startMs, stages.endMs) * size.width
                    val right = HypnogramAxis.xFraction(stages.epochs[runEnd - 1].epochStartMs + HypnogramAxis.EPOCH_MS, stages.startMs, stages.endMs) * size.width
                    val top = stageBand(stage) * bandH + 2.dp.toPx()
                    val height = (bandH - 4.dp.toPx()).coerceAtLeast(4.dp.toPx())
                    drawRoundRect(
                        color = stageColor(stage),
                        topLeft = Offset(left, top),
                        size = Size((right - left).coerceAtLeast(2.dp.toPx()), height),
                        cornerRadius = radius,
                    )
                    runStart = runEnd
                }
                scrubbedEpoch?.let { epoch ->
                    val cx = HypnogramAxis.xFraction(epoch.epochStartMs + HypnogramAxis.EPOCH_MS / 2L, stages.startMs, stages.endMs) * size.width
                    drawLine(
                        colors.onBackground.copy(alpha = 0.65f),
                        Offset(cx, 0f),
                        Offset(cx, size.height),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }
            }
            if (stages.hrSeries.size >= 2 && stages.endMs > stages.startMs) {
                val minHr = stages.hrSeries.minOf { it.bpm }
                val maxHr = stages.hrSeries.maxOf { it.bpm }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.sleep_stages_hr_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.sleep_stages_hr_range, minHr, maxHr),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .semantics { contentDescription = hrA11y }
                        .pointerInput(stages) {
                            detectTapGestures { offset ->
                                if (stages.epochs.isEmpty()) return@detectTapGestures
                                val idx = epochForX(offset.x, size.width.toFloat())
                                scrubbedEpochIdx = if (scrubbedEpochIdx == idx) null else idx
                            }
                        }
                        .pointerInput(stages) {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    if (stages.epochs.isNotEmpty()) scrubbedEpochIdx = epochForX(offset.x, size.width.toFloat())
                                },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    if (stages.epochs.isNotEmpty()) scrubbedEpochIdx = epochForX(change.position.x, size.width.toFloat())
                                },
                            )
                        },
                ) {
                    val spanMs = (stages.endMs - stages.startMs).coerceAtLeast(1L).toFloat()
                    val lo = (minHr - 3).toFloat()
                    val hi = maxOf((maxHr + 3).toFloat(), lo + 6f)
                    fun xFor(tsMs: Long) = ((tsMs - stages.startMs) / spanMs).coerceIn(0f, 1f) * size.width
                    fun yFor(bpm: Int) = size.height - ((bpm - lo) / (hi - lo)).coerceIn(0f, 1f) * size.height

                    drawLine(colors.divider, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = 1f)
                    val path = Path()
                    stages.hrSeries.forEachIndexed { idx, point ->
                        val px = xFor(point.tsMs)
                        val py = yFor(point.bpm)
                        if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    drawPath(
                        path = path,
                        color = colors.heartRate,
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    scrubbedEpoch?.let { epoch ->
                        val cx = HypnogramAxis.xFraction(epoch.epochStartMs + HypnogramAxis.EPOCH_MS / 2L, stages.startMs, stages.endMs) * size.width
                        drawLine(
                            colors.onBackground.copy(alpha = 0.65f),
                            Offset(cx, 0f),
                            Offset(cx, size.height),
                            strokeWidth = 1.5.dp.toPx(),
                        )
                        scrubbedHrPoint?.let { hp ->
                            drawCircle(colors.heartRate, radius = 4.dp.toPx(), center = Offset(xFor(hp.tsMs), yFor(hp.bpm)))
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(bedtime, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Text(wakeTime, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val summary = listOf(
                Triple(SleepStage.WAKE, wakeColor, Triple(stages.wakeMinutes, stages.wakePercent, R.string.sleep_stage_ref_wake)),
                Triple(SleepStage.REM, remColor, Triple(stages.remMinutes, stages.remPercent, R.string.sleep_stage_ref_rem)),
                Triple(SleepStage.LIGHT, lightColor, Triple(stages.lightMinutes, stages.lightPercent, R.string.sleep_stage_ref_light)),
                Triple(SleepStage.DEEP, deepColor, Triple(stages.deepMinutes, stages.deepPercent, R.string.sleep_stage_ref_deep)),
            )
            summary.forEach { (stage, dotColor, stats) ->
                val (minutes, percent, refRes) = stats
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                        Text(
                            stringResource(stageLabelRes(stage)),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(SleepFormat.durationMinutes(minutes), style = MaterialTheme.typography.titleSmall, color = colors.onBackground)
                    Text("$percent%", style = MaterialTheme.typography.bodySmall, color = colors.onBackground)
                    Text(stringResource(refRes), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    stages.stageAvgHr[stage]?.let { avgHr ->
                        Text(
                            stringResource(R.string.sleep_stages_hr_avg, avgHr),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (stages.runs.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = colors.divider)
            Spacer(Modifier.height(12.dp))
            val wasoValue = if (stages.awakenings.isNotEmpty()) {
                "${SleepFormat.durationMinutes(stages.wasoMinutes)} · ${stages.awakenings.size}×"
            } else {
                SleepFormat.durationMinutes(stages.wasoMinutes)
            }
            Row(Modifier.fillMaxWidth()) {
                StatColumn(
                    stringResource(R.string.sleep_arch_onset),
                    SleepFormat.durationMinutes(stages.onsetLatencyMinutes),
                    Modifier.weight(1f),
                )
                StatColumn(stringResource(R.string.sleep_arch_waso), wasoValue, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                StatColumn(
                    stringResource(R.string.sleep_arch_rem_latency),
                    stages.remLatencyMinutes?.let { SleepFormat.durationMinutes(it) } ?: "—",
                    Modifier.weight(1f),
                )
                StatColumn(
                    stringResource(R.string.sleep_arch_longest),
                    SleepFormat.durationMinutes(stages.longestSleepStretchMinutes),
                    Modifier.weight(1f),
                )
            }
            if (stages.awakenings.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                val shown = stages.awakenings.take(3).joinToString(", ") { aw ->
                    "${aw.timeRange} (${SleepFormat.durationMinutes(aw.durationMinutes)})"
                }
                val suffix = if (stages.awakenings.size > 3) {
                    ", ${stringResource(R.string.sleep_arch_more_awakenings, stages.awakenings.size - 3)}"
                } else {
                    ""
                }
                Text(
                    stringResource(R.string.sleep_arch_awakenings, "$shown$suffix"),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            if (stages.transitions > 0) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.sleep_arch_transitions, stages.transitions),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun NightVitalsCard(vitals: SleepNightVitals, fahrenheit: Boolean, hrvUnreadable: Boolean) {
    val colors = HeartlineTheme.colors
    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.sleep_vitals_title))
        Spacer(Modifier.height(12.dp))
        val items = buildList {
            vitals.avgHrBpm?.let { avg ->
                val sub = listOfNotNull(
                    vitals.minHrBpm?.let { stringResource(R.string.sleep_hr_min, it) },
                    vitals.hrDipPercent?.let { dip ->
                        if (dip >= 0) stringResource(R.string.sleep_hr_dip, dip) else stringResource(R.string.sleep_hr_above_rest, -dip)
                    },
                ).joinToString(" · ").takeIf { it.isNotEmpty() }
                add(Triple(stringResource(R.string.metric_hr), "$avg bpm", sub))
            }
            if (!hrvUnreadable) {
                vitals.medianRmssdMs?.let { rmssd ->
                    add(Triple(stringResource(R.string.sleep_hrv), "${rmssd.toInt()} ms", null))
                }
            }
            vitals.spo2Median?.let { med ->
                val sub = vitals.spo2Min?.let { stringResource(R.string.sleep_spo2_low, it) }
                add(Triple(stringResource(R.string.metric_spo2), "$med%", sub))
            }
            vitals.skinTempDeltaC?.let { delta ->
                add(Triple(stringResource(R.string.metric_skin_temp), SleepFormat.tempDelta(delta, fahrenheit), stringResource(R.string.sleep_temp_vs_usual)))
            }
        }
        items.chunked(2).forEachIndexed { rowIdx, row ->
            if (rowIdx > 0) Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { (label, value, sub) ->
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text(value, style = MaterialTheme.typography.titleMedium, color = colors.onBackground)
                        if (sub != null) {
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SleepTrendsCard(state: SleepUi, onSelectDay: (Long) -> Unit) {
    val colors = HeartlineTheme.colors
    var period by rememberSaveable { mutableStateOf(SleepPeriod.WEEK) }
    var showStageBars by rememberSaveable { mutableStateOf(false) }
    val bars = if (period == SleepPeriod.WEEK) state.weekBars else state.monthBars
    val hasStageBars = bars.any { it?.hasStages == true }

    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.sleep_trends_title))
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SleepPeriod.entries.forEach { p -> Chip(stringResource(p.label), period == p) { period = p } }
        }
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.sleep_duration_chart_title), style = MaterialTheme.typography.labelLarge, color = colors.onBackground)
            if (hasStageBars) {
                Chip(stringResource(R.string.sleep_trends_stages_chip), showStageBars) { showStageBars = !showStageBars }
            }
        }
        if (showStageBars && hasStageBars) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val legend = listOf(
                    R.string.sleep_stage_deep to colors.sleep,
                    R.string.sleep_stage_light to colors.sleep.copy(alpha = 0.55f),
                    R.string.sleep_stage_rem to colors.spo2,
                    R.string.sleep_stage_wake to colors.statusWarn,
                )
                legend.forEach { (resId, dotColor) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                        Text(stringResource(resId), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        SleepDurationChart(
            bars = bars,
            goalMinutes = state.goalMinutes,
            color = colors.sleep,
            showStages = showStageBars && hasStageBars,
            onSelectDay = onSelectDay,
        )
        Spacer(Modifier.height(18.dp))
        Text(stringResource(R.string.sleep_schedule_chart_title), style = MaterialTheme.typography.labelLarge, color = colors.onBackground)
        Spacer(Modifier.height(6.dp))
        SleepScheduleChart(
            bars = bars,
            color = colors.sleep,
            onSelectDay = onSelectDay,
        )

        if (state.usualDuration != null && state.usualSchedule != null) {
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = colors.divider)
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.sleep_usual_title), style = MaterialTheme.typography.labelLarge, color = colors.onBackground)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                StatColumn(stringResource(R.string.sleep_usual_duration), state.usualDuration, Modifier.weight(1f))
                StatColumn(stringResource(R.string.sleep_usual_schedule), state.usualSchedule, Modifier.weight(1.35f))
            }
            state.regularitySri?.let { sri ->
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    StatColumn(stringResource(R.string.sleep_usual_regularity), stringResource(R.string.sleep_sri_value, sri), Modifier.weight(1f))
                    Spacer(Modifier.weight(1.35f))
                }
            }
        }
        state.insight?.let { insight ->
            Spacer(Modifier.height(12.dp))
            val insightSri = insight.sri
            val text = when (insight.kind) {
                SleepInsightKind.SHORTER_WEEK -> if (insight.comparedToGoal) {
                    stringResource(
                        R.string.sleep_insight_shorter_goal,
                        abs(insight.deltaMinutes),
                        SleepFormat.durationMinutes(state.goalMinutes),
                    )
                } else {
                    stringResource(R.string.sleep_insight_shorter, abs(insight.deltaMinutes))
                }
                SleepInsightKind.IRREGULAR_SCHEDULE -> if (insightSri != null && insightSri < SleepAnalyzer.SRI_LOW_THRESHOLD) {
                    stringResource(R.string.sleep_insight_irregular_sri, insightSri)
                } else {
                    stringResource(R.string.sleep_insight_irregular, insight.spreadMinutes)
                }
                SleepInsightKind.CONSISTENT_WEEK -> if (insightSri != null) {
                    stringResource(R.string.sleep_insight_consistent_sri, insightSri)
                } else {
                    stringResource(R.string.sleep_insight_consistent)
                }
            }
            Text(text, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun SleepDurationChart(
    bars: List<SleepChartBar?>,
    goalMinutes: Int,
    color: Color,
    showStages: Boolean = false,
    onSelectDay: (Long) -> Unit,
) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val maxMin = maxOf(
        600,
        goalMinutes + 60,
        bars.filterNotNull().maxOfOrNull { if (showStages && it.hasStages) it.totalMinutes else it.asleepMinutes } ?: 0,
    )
    val maxHours = ((maxMin + 59) / 60).coerceAtLeast(10)
    val axisMaxMin = maxHours * 60f
    val a11y = stringResource(R.string.a11y_sleep_duration_chart)
    val currentOnSelectDay by rememberUpdatedState(onSelectDay)

    Column(Modifier.semantics { contentDescription = a11y }) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(130.dp)
                .pointerInput(bars) {
                    detectTapGestures { offset ->
                        val plotW = size.width - AXIS_WIDTH.toPx()
                        if (bars.isEmpty() || plotW <= 0f) return@detectTapGestures
                        val idx = (offset.x / plotW * bars.size).toInt().coerceIn(0, bars.lastIndex)
                        bars[idx]?.let { currentOnSelectDay(it.day) }
                    }
                },
        ) {
            val plotW = size.width - AXIS_WIDTH.toPx()
            fun y(min: Float) = size.height - (min / axisMaxMin).coerceIn(0f, 1f) * size.height

            val stepHours = if (maxHours >= 10) 4 else 2
            var h = stepHours
            while (h <= maxHours) {
                val py = y(h * 60f)
                drawLine(colors.divider, Offset(0f, py), Offset(plotW, py), strokeWidth = 1f)
                val t = textMeasurer.measure("${h}h", axisStyle)
                val top = (py - t.size.height / 2).coerceIn(0f, size.height - t.size.height)
                drawText(t, topLeft = Offset(plotW + 6.dp.toPx(), top))
                h += stepHours
            }

            val goalY = y(goalMinutes.toFloat())
            drawLine(
                colors.onSurfaceVariant.copy(alpha = 0.6f),
                Offset(0f, goalY),
                Offset(plotW, goalY),
                strokeWidth = 1.5f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)),
            )

            val slot = plotW / bars.size.coerceAtLeast(1)
            val barW = (slot * 0.58f).coerceIn(3.dp.toPx(), 16.dp.toPx())
            val deepColor = color
            val lightColor = color.copy(alpha = 0.55f)
            val remColor = colors.spo2
            val wakeColor = colors.statusWarn
            bars.forEachIndexed { i, b ->
                val left = i * slot + (slot - barW) / 2
                drawRoundRect(colors.surfaceVariant.copy(alpha = 0.55f), Offset(left, 0f), Size(barW, size.height), CornerRadius(barW / 2))
                if (b != null) {
                    if (showStages && b.hasStages) {
                        val total = b.totalMinutes.coerceAtLeast(1).toFloat()
                        val top = y(total)
                        val barH = (size.height - top).coerceAtLeast(barW)
                        val clip = Path().apply {
                            addRoundRect(RoundRect(left, top, left + barW, top + barH, CornerRadius(barW / 2, barW / 2)))
                        }
                        val slices = listOf(
                            b.deepMinutes to deepColor,
                            b.lightMinutes to lightColor,
                            b.remMinutes to remColor,
                            b.wakeMinutes to wakeColor,
                        )
                        val alphaScale = if (b.isSelected) 1f else 0.45f
                        clipPath(clip) {
                            var cursorBottom = top + barH
                            for ((mins, segColor) in slices) {
                                if (mins <= 0) continue
                                val sliceH = (mins / total) * barH
                                val sliceTop = cursorBottom - sliceH
                                drawRect(
                                    color = segColor.copy(alpha = segColor.alpha * alphaScale),
                                    topLeft = Offset(left, sliceTop),
                                    size = Size(barW, sliceH + 0.5f),
                                )
                                cursorBottom = sliceTop
                            }
                        }
                    } else {
                        val top = y(b.asleepMinutes.toFloat())
                        val barColor = if (b.isSelected) color else color.copy(alpha = 0.4f)
                        drawRoundRect(
                            barColor,
                            Offset(left, top),
                            Size(barW, (size.height - top).coerceAtLeast(barW)),
                            CornerRadius(barW / 2),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        ChartXLabels(bars, Modifier.fillMaxWidth().padding(end = AXIS_WIDTH))
    }
}

@Composable
private fun SleepScheduleChart(
    bars: List<SleepChartBar?>,
    color: Color,
    onSelectDay: (Long) -> Unit,
) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val nonEmpty = bars.filterNotNull()
    val minRel = ((nonEmpty.minOfOrNull { it.bedRelMin } ?: 240) / 120) * 120
    val maxRel = (((nonEmpty.maxOfOrNull { it.wakeRelMin } ?: 840) + 119) / 120) * 120
    val lo = minOf(minRel, 240) // at least 22:00
    val hi = maxOf(maxRel, 840) // at least 08:00
    val span = (hi - lo).coerceAtLeast(240).toFloat()
    val a11y = stringResource(R.string.a11y_sleep_schedule_chart)
    val currentOnSelectDay by rememberUpdatedState(onSelectDay)

    Column(Modifier.semantics { contentDescription = a11y }) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(130.dp)
                .pointerInput(bars) {
                    detectTapGestures { offset ->
                        val plotW = size.width - AXIS_WIDTH.toPx()
                        if (bars.isEmpty() || plotW <= 0f) return@detectTapGestures
                        val idx = (offset.x / plotW * bars.size).toInt().coerceIn(0, bars.lastIndex)
                        bars[idx]?.let { currentOnSelectDay(it.day) }
                    }
                },
        ) {
            val plotW = size.width - AXIS_WIDTH.toPx()
            fun y(relMin: Int) = ((relMin - lo) / span).coerceIn(0f, 1f) * size.height

            var tick = lo
            while (tick <= hi) {
                val py = y(tick)
                drawLine(colors.divider, Offset(0f, py), Offset(plotW, py), strokeWidth = 1f)
                val hour = Math.floorMod(SleepAnalyzer.NIGHT_CUTOFF_HOUR + tick / 60, 24)
                val t = textMeasurer.measure("%02d".format(hour), axisStyle)
                val top = (py - t.size.height / 2).coerceIn(0f, size.height - t.size.height)
                drawText(t, topLeft = Offset(plotW + 6.dp.toPx(), top))
                tick += 240
            }

            val slot = plotW / bars.size.coerceAtLeast(1)
            val barW = (slot * 0.52f).coerceIn(3.dp.toPx(), 14.dp.toPx())
            bars.forEachIndexed { i, b ->
                if (b != null) {
                    val left = i * slot + (slot - barW) / 2
                    val top = y(b.bedRelMin)
                    val bottom = maxOf(y(b.wakeRelMin), top + barW)
                    val barColor = if (b.isSelected) color else color.copy(alpha = 0.4f)
                    drawRoundRect(
                        barColor,
                        Offset(left, top),
                        Size(barW, (bottom - top).coerceAtLeast(barW)),
                        CornerRadius(barW / 2),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        ChartXLabels(bars, Modifier.fillMaxWidth().padding(end = AXIS_WIDTH))
    }
}

@Composable
private fun ChartXLabels(bars: List<SleepChartBar?>, modifier: Modifier = Modifier) {
    val colors = HeartlineTheme.colors
    if (bars.size <= 7) {
        Row(modifier) {
            bars.forEach { b ->
                Text(
                    b?.axisLabel ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    } else {
        val labels = bars.mapNotNull { it?.axisLabel }
        Row(modifier, horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEach { lbl ->
                Text(lbl, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AboutSleepCard() {
    val colors = HeartlineTheme.colors
    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.sleep_about_title))
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.sleep_about_body), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

private val AXIS_WIDTH = 34.dp
