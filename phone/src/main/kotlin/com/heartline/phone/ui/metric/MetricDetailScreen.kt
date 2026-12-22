// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.metric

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.summary.BackgroundStressSummary
import com.heartline.phone.summary.BackgroundVitalsSummary
import com.heartline.phone.summary.MetricReading
import com.heartline.phone.summary.Spo2NightBarUi
import com.heartline.phone.summary.Spo2PointUi
import com.heartline.phone.summary.Spo2TodaySummary
import com.heartline.phone.summary.StressSlotUi
import com.heartline.phone.summary.StressWeekBarUi
import com.heartline.phone.summary.TempNightBarUi
import com.heartline.phone.summary.TempPointUi
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.CardTitle
import com.heartline.phone.ui.components.MetricValue
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.SectionHeader
import com.heartline.phone.ui.components.StatColumn
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.components.WeekBars
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.ecg.EmptyCard
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.model.Metric
import com.heartline.shared.profile.StressIndex
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.vitals.Spo2Outcome
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val METRIC_AXIS_WIDTH = 36.dp

private val Metric.about: Int
    get() = when (this) {
        Metric.SPO2 -> R.string.about_spo2
        Metric.SKIN_TEMPERATURE -> R.string.about_temp
        Metric.BODY_COMPOSITION -> R.string.about_body
        else -> R.string.about_stress
    }

private val Metric.valueLabel: Int
    get() = when (this) {
        Metric.SPO2 -> R.string.value_spo2
        Metric.SKIN_TEMPERATURE -> R.string.value_temp
        Metric.BODY_COMPOSITION -> R.string.value_body
        else -> R.string.value_stress
    }

/** Today's background blood oxygen: how many readings, and what happened to the last try. */
@Composable
private fun Spo2TodayCard(t: Spo2TodaySummary) {
    val colors = HeartlineTheme.colors
    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.spo2_today_title))
        Spacer(Modifier.height(12.dp))
        Row {
            StatColumn(stringResource(R.string.spo2_today_awake), "${t.awake}", Modifier.weight(1f))
            StatColumn(stringResource(R.string.spo2_today_asleep), "${t.asleep}", Modifier.weight(1f))
        }
        val outcome = t.lastOutcome
        if (t.lastTime != null && outcome != null) {
            Spacer(Modifier.height(12.dp))
            val why = if (outcome == Spo2Outcome.MEASURED && t.lastPercent != null) {
                stringResource(R.string.spo2_try_measured, t.lastPercent)
            } else {
                stringResource(spo2OutcomeText(outcome))
            }
            Text(stringResource(R.string.spo2_today_last, t.lastTime, why), style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
        }
        t.next?.let {
            Text(stringResource(R.string.spo2_today_next, it), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

private fun spo2OutcomeText(outcome: Spo2Outcome) = when (outcome) {
    Spo2Outcome.MEASURED -> R.string.spo2_try_measured_plain
    Spo2Outcome.MOVING -> R.string.spo2_try_moving
    Spo2Outcome.LOW_BATTERY -> R.string.spo2_try_battery
    Spo2Outcome.CHARGING -> R.string.spo2_try_charging
    Spo2Outcome.OFF_WRIST -> R.string.spo2_try_off_wrist
    Spo2Outcome.APP_OPEN -> R.string.spo2_try_app_open
    Spo2Outcome.OFF_IN_SLEEP -> R.string.spo2_try_off_in_sleep
    Spo2Outcome.NO_SIGNAL -> R.string.spo2_try_no_signal
    Spo2Outcome.REJECTED -> R.string.spo2_try_rejected
    Spo2Outcome.LOW_UNCONFIRMED -> R.string.spo2_try_low_unconfirmed
}

/** What the watch measured by itself: usual values, last night, 28 nights and today's readings. */
@Composable
private fun BackgroundCard(metric: Metric, bg: BackgroundVitalsSummary) {
    val colors = HeartlineTheme.colors
    val spo2 = metric == Metric.SPO2
    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.vitals_background_title))
        Text(
            stringResource(if (spo2) R.string.vitals_background_spo2_caption else R.string.vitals_background_temp_caption),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        if (spo2) {
            Spo2BackgroundContent(bg)
        } else {
            TemperatureBackgroundContent(bg)
        }
    }
}

@Composable
private fun Spo2BackgroundContent(bg: BackgroundVitalsSummary) {
    val colors = HeartlineTheme.colors
    Row {
        StatColumn(stringResource(R.string.vitals_usual_awake), bg.usualDay?.let { "${it.toInt()} %" } ?: "–", Modifier.weight(1f))
        StatColumn(stringResource(R.string.vitals_usual_asleep), bg.usualNight?.let { "${it.toInt()} %" } ?: "–", Modifier.weight(1f))
        StatColumn(
            stringResource(R.string.vitals_last_night),
            bg.lastNight?.let { n -> bg.lastNightLow?.let { stringResource(R.string.vitals_spo2_night_value, n.toInt(), it.toInt()) } }
                ?: "–",
            Modifier.weight(1f),
        )
    }
    if (bg.spo2Timeline.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Row {
            StatColumn(stringResource(R.string.spo2_below_95), "${bg.spo2Below95Count}", Modifier.weight(1f))
            StatColumn(stringResource(R.string.spo2_below_90), "${bg.spo2Below90Count}", Modifier.weight(1f))
        }
        Spacer(Modifier.height(14.dp))
        Spo2TimelineChart(bg.spo2Timeline, bg.spo2LowLimit)
    }
    if (bg.spo2NightBars.isNotEmpty()) {
        Spacer(Modifier.height(16.dp))
        Spo2NightRangeChart(bg.spo2NightBars, bg.spo2LowLimit)
    } else if (bg.nights.any { it != null }) {
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.vitals_nights_title), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        val floor = (bg.nights.filterNotNull().minOrNull() ?: 0f) - 2f
        WeekBars(
            bg.nights.map { it?.let { v -> v - floor } },
            bg.nights.map { "" },
            colors.spo2,
            contentDescription = stringResource(R.string.vitals_nights_title),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.vitals_nights_start),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(stringResource(R.string.vitals_last_night), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
    if (bg.spo2Timeline.isEmpty() && bg.recent.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.vitals_recent, bg.recent.joinToString(" · ") { (time, value) -> "$time $value" }),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun Spo2TimelineChart(points: List<Spo2PointUi>, lowLimit: Int) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_spo2_timeline)
    var selectedIdx by rememberSaveable(points.size, points.firstOrNull()?.tsMs) { mutableStateOf<Int?>(null) }
    val selected = selectedIdx?.let { points.getOrNull(it) }

    val minVal = minOf(lowLimit - 2, (points.minOfOrNull { it.percent } ?: 90) - 2).coerceAtLeast(70)
    val maxVal = 100
    val span = (maxVal - minVal).coerceAtLeast(4).toFloat()

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected != null) {
                val contextTag = stringResource(if (selected.asleep) R.string.spo2_tag_asleep else R.string.spo2_tag_awake)
                val extras = listOfNotNull(
                    contextTag,
                    if (selected.confirmation) stringResource(R.string.spo2_tag_recheck) else null,
                    if (selected.lowConfidence) stringResource(R.string.spo2_tag_low_conf) else null,
                ).joinToString(" · ")
                "${selected.time} · ${selected.percent}% · $extras"
            } else {
                stringResource(R.string.spo2_timeline_title)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected == null) {
            Text(
                stringResource(R.string.spo2_ref_range),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    val t0 = points.first().tsMs
    val t1 = points.last().tsMs
    fun nearestIdx(x: Float, plotW: Float): Int {
        if (points.size <= 1 || t1 <= t0) return (x / plotW.coerceAtLeast(1f) * points.size).toInt().coerceIn(0, points.lastIndex)
        val targetMs = t0 + ((x / plotW.coerceAtLeast(1f)).coerceIn(0f, 1f) * (t1 - t0)).toLong()
        return points.indices.minByOrNull { abs(points[it].tsMs - targetMs) } ?: 0
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(104.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(points) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val idx = nearestIdx(offset.x, plotW)
                    selectedIdx = if (selectedIdx == idx) null else idx
                }
            }
            .pointerInput(points) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 6.dp.toPx()
        val bottomPad = 6.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        fun yFor(pct: Int) = topPad + chartH - ((pct - minVal) / span).coerceIn(0f, 1f) * chartH
        fun xFor(i: Int, p: Spo2PointUi): Float {
            if (points.size == 1) return plotW / 2f
            if (t1 <= t0) return (i + 0.5f) / points.size * plotW
            return ((p.tsMs - t0).toFloat() / (t1 - t0)) * (plotW - 12.dp.toPx()) + 6.dp.toPx()
        }

        val ticks = listOf(100, 95, lowLimit).distinct().filter { it in minVal..maxVal }
        ticks.forEach { tick ->
            val py = yFor(tick)
            val isLimit = tick == lowLimit
            val isRef = tick == 95
            drawLine(
                color = when {
                    isLimit -> colors.statusAlert.copy(alpha = 0.55f)
                    isRef -> colors.statusNormal.copy(alpha = 0.45f)
                    else -> colors.divider
                },
                start = Offset(0f, py),
                end = Offset(plotW, py),
                strokeWidth = 1.dp.toPx(),
                pathEffect = if (isLimit || isRef) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null,
            )
            val measured = textMeasurer.measure("$tick%", axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }

        if (points.size >= 2) {
            val line = Path().apply {
                points.forEachIndexed { idx, pt ->
                    val px = xFor(idx, pt)
                    val py = yFor(pt.percent)
                    if (idx == 0) moveTo(px, py) else lineTo(px, py)
                }
            }
            drawPath(
                line,
                colors.spo2.copy(alpha = 0.45f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        points.forEachIndexed { idx, pt ->
            val px = xFor(idx, pt)
            val py = yFor(pt.percent)
            val dotColor = when {
                pt.percent >= 95 -> colors.spo2
                pt.percent >= lowLimit -> colors.statusWarn
                else -> colors.statusAlert
            }
            val isSel = idx == selectedIdx
            if (isSel) {
                drawLine(colors.onBackground.copy(alpha = 0.5f), Offset(px, topPad), Offset(px, size.height - bottomPad), strokeWidth = 1.5.dp.toPx())
            }
            val radius = (if (isSel) 5.5f else 3.5f).dp.toPx()
            if (pt.lowConfidence) {
                drawCircle(colors.surface, radius = radius, center = Offset(px, py))
                drawCircle(dotColor, radius = radius, center = Offset(px, py), style = Stroke(width = 2.dp.toPx()))
            } else {
                if (isSel) drawCircle(colors.surface, radius = radius + 2.dp.toPx(), center = Offset(px, py))
                drawCircle(dotColor, radius = radius, center = Offset(px, py))
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(points.first().time, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Text(points.last().time, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun Spo2NightRangeChart(bars: List<Spo2NightBarUi>, lowLimit: Int) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_spo2_nights)
    val useDayIndex = bars.any { it.dayIndex > 0 } && bars.map { it.dayIndex }.distinct().size == bars.size
    val totalSlots = if (useDayIndex) 28 else bars.size.coerceAtLeast(1)
    val slotMap = bars.mapIndexed { idx, bar -> (if (useDayIndex) bar.dayIndex else idx) to bar }.toMap()
    var selectedSlot by rememberSaveable(bars.size, bars.lastOrNull()?.dayLabel) { mutableStateOf<Int?>(null) }
    val selected = selectedSlot?.let { slotMap[it] }

    val minVal = minOf(lowLimit - 2, (bars.minOfOrNull { it.min } ?: 90) - 2).coerceAtLeast(70)
    val maxVal = 100
    val span = (maxVal - minVal).coerceAtLeast(4).toFloat()

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected != null) {
                stringResource(R.string.spo2_night_callout, selected.dayLabel, selected.median, selected.min, selected.max)
            } else {
                stringResource(R.string.vitals_nights_title)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (selected != null) {
                stringResource(R.string.spo2_readings_count, selected.count)
            } else {
                stringResource(R.string.spo2_scrub_hint)
            },
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
    }
    Spacer(Modifier.height(6.dp))
    fun nearestSlot(x: Float, plotW: Float): Int? {
        if (slotMap.isEmpty()) return null
        val approx = ((x / plotW.coerceAtLeast(1f)) * totalSlots).toInt().coerceIn(0, totalSlots - 1)
        return slotMap.keys.minByOrNull { abs(it - approx) }
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(108.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(bars, totalSlots) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val s = nearestSlot(offset.x, plotW)
                    selectedSlot = if (selectedSlot == s) null else s
                }
            }
            .pointerInput(bars, totalSlots) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = nearestSlot(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = nearestSlot(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 6.dp.toPx()
        val bottomPad = 6.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        fun yFor(pct: Int) = topPad + chartH - ((pct - minVal) / span).coerceIn(0f, 1f) * chartH

        val ticks = listOf(100, 95, lowLimit).distinct().filter { it in minVal..maxVal }
        ticks.forEach { tick ->
            val py = yFor(tick)
            val isLimit = tick == lowLimit
            val isRef = tick == 95
            drawLine(
                color = when {
                    isLimit -> colors.statusAlert.copy(alpha = 0.55f)
                    isRef -> colors.statusNormal.copy(alpha = 0.45f)
                    else -> colors.divider
                },
                start = Offset(0f, py),
                end = Offset(plotW, py),
                strokeWidth = 1.dp.toPx(),
                pathEffect = if (isLimit || isRef) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null,
            )
            val measured = textMeasurer.measure("$tick%", axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }

        val slotW = plotW / totalSlots
        val barW = (slotW * 0.56f).coerceIn(3.dp.toPx(), 12.dp.toPx())
        for (slot in 0 until totalSlots) {
            val left = slot * slotW + (slotW - barW) / 2f
            drawRoundRect(
                colors.surfaceVariant.copy(alpha = 0.45f),
                Offset(left, topPad),
                Size(barW, chartH),
                CornerRadius(barW / 2f),
            )
            val bar = slotMap[slot] ?: continue
            val isSel = selectedSlot == slot
            val dim = if (selectedSlot == null || isSel) 1f else 0.35f
            val baseColor = when {
                bar.min < lowLimit -> colors.statusAlert
                bar.median < 95 -> colors.statusWarn
                else -> colors.spo2
            }
            val topY = yFor(bar.max)
            val bottomY = maxOf(yFor(bar.min), topY + barW)
            drawRoundRect(
                baseColor.copy(alpha = dim),
                Offset(left, topY),
                Size(barW, bottomY - topY),
                CornerRadius(barW / 2f),
            )
            val cx = slot * slotW + slotW / 2f
            val my = yFor(bar.median)
            if (isSel) {
                drawLine(colors.onBackground.copy(alpha = 0.5f), Offset(cx, topPad), Offset(cx, size.height - bottomPad), strokeWidth = 1.5.dp.toPx())
            }
            drawCircle(colors.surface, radius = (barW * 0.42f).coerceAtLeast(2.5.dp.toPx()), center = Offset(cx, my))
            drawCircle(colors.onBackground.copy(alpha = dim), radius = (barW * 0.24f).coerceAtLeast(1.5.dp.toPx()), center = Offset(cx, my))
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH)) {
        Text(
            stringResource(R.string.vitals_nights_start),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(stringResource(R.string.vitals_last_night), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun TemperatureBackgroundContent(bg: BackgroundVitalsSummary) {
    val colors = HeartlineTheme.colors
    val unit = if (bg.fahrenheit) "°F" else "°C"
    Row {
        StatColumn(
            stringResource(R.string.vitals_usual_night),
            bg.usualNight?.let { String.format(Locale.US, "%.1f %s", it, unit) } ?: "–",
            Modifier.weight(1f),
        )
        StatColumn(
            stringResource(R.string.vitals_last_night),
            if (bg.learning) {
                stringResource(R.string.vitals_learning)
            } else {
                bg.lastNight?.let { String.format(Locale.US, "%+.1f %s", it, unit) } ?: "–"
            },
            Modifier.weight(1f),
        )
        bg.tempTypicalBand?.let { band ->
            StatColumn(
                stringResource(R.string.temp_typical_range),
                stringResource(R.string.temp_typical_value, band, unit),
                Modifier.weight(1f),
            )
        }
    }
    if (bg.tempNightBars.isNotEmpty()) {
        Spacer(Modifier.height(16.dp))
        TempNightChart(bg.tempNightBars, bg.tempTypicalBand, bg.tempRiseLimit, bg.learning, unit)
    } else if (bg.nights.any { it != null }) {
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.vitals_nights_title), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        val floor = (bg.nights.filterNotNull().minOrNull() ?: 0f) - if (bg.fahrenheit) 0.54f else 0.3f
        WeekBars(
            bg.nights.map { it?.let { v -> v - floor } },
            bg.nights.map { "" },
            colors.temp,
            contentDescription = stringResource(R.string.vitals_nights_title),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.vitals_nights_start),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(stringResource(R.string.vitals_last_night), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
    if (bg.tempTimeline.size >= 2) {
        Spacer(Modifier.height(16.dp))
        TempTimelineChart(bg.tempTimeline, unit)
    } else if (bg.recent.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.vitals_recent, bg.recent.joinToString(" · ") { (time, value) -> "$time $value" }),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun TempNightChart(
    bars: List<TempNightBarUi>,
    typicalBand: Float?,
    riseLimit: Float?,
    learning: Boolean,
    unit: String,
) {
    val colors = HeartlineTheme.colors
    val coolColor = Color(0xFF5C9CE6)
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_temp_nights)
    val signedMode = !learning && bars.any { it.deviation != null }
    val useDayIndex = bars.any { it.dayIndex > 0 } && bars.map { it.dayIndex }.distinct().size == bars.size
    val totalSlots = if (useDayIndex) 28 else bars.size.coerceAtLeast(1)
    val slotMap = bars.mapIndexed { idx, bar -> (if (useDayIndex) bar.dayIndex else idx) to bar }.toMap()
    var selectedSlot by rememberSaveable(bars.size, bars.lastOrNull()?.dayLabel) { mutableStateOf<Int?>(null) }
    val selected = selectedSlot?.let { slotMap[it] }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when {
                selected != null && selected.deviation != null ->
                    stringResource(R.string.temp_callout_dev, selected.dayLabel, selected.deviation, unit, selected.absolute)
                selected != null ->
                    "${selected.dayLabel} · ${String.format(Locale.US, "%.1f %s", selected.absolute, unit)}"
                signedMode ->
                    stringResource(R.string.temp_nights_deviation_title)
                else ->
                    stringResource(R.string.vitals_nights_title)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected == null && signedMode && riseLimit != null) {
            Text(
                stringResource(R.string.temp_alert_line, riseLimit),
                style = MaterialTheme.typography.labelSmall,
                color = colors.statusAlert,
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    fun nearestSlot(x: Float, plotW: Float): Int? {
        if (slotMap.isEmpty()) return null
        val approx = ((x / plotW.coerceAtLeast(1f)) * totalSlots).toInt().coerceIn(0, totalSlots - 1)
        return slotMap.keys.minByOrNull { abs(it - approx) }
    }

    val minBound = if (unit == "°F") 1.5f else 0.8f
    val maxAbsDev = bars.mapNotNull { it.deviation?.let(::abs) }.maxOrNull() ?: 0f
    val bound = maxOf(maxAbsDev * 1.2f, (riseLimit ?: 0f) * 1.15f, (typicalBand ?: 0f) * 1.5f, minBound)

    val absLo = (bars.minOfOrNull { it.absolute } ?: 32f) - 0.5f
    val absHi = maxOf((bars.maxOfOrNull { it.absolute } ?: 35f) + 0.5f, absLo + 1f)

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(116.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(bars, totalSlots) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val s = nearestSlot(offset.x, plotW)
                    selectedSlot = if (selectedSlot == s) null else s
                }
            }
            .pointerInput(bars, totalSlots) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = nearestSlot(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = nearestSlot(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 6.dp.toPx()
        val bottomPad = 6.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        val slotW = plotW / totalSlots
        val barW = (slotW * 0.56f).coerceIn(3.dp.toPx(), 12.dp.toPx())

        if (signedMode) {
            fun yDev(v: Float) = topPad + chartH / 2f - (v / bound).coerceIn(-1f, 1f) * (chartH / 2f)
            val zeroY = yDev(0f)
            typicalBand?.let { band ->
                val bandTop = yDev(band)
                val bandBottom = yDev(-band)
                drawRect(
                    color = colors.temp.copy(alpha = 0.14f),
                    topLeft = Offset(0f, bandTop),
                    size = Size(plotW, (bandBottom - bandTop).coerceAtLeast(2f)),
                )
            }
            riseLimit?.takeIf { it <= bound }?.let { rl ->
                val ry = yDev(rl)
                drawLine(
                    colors.statusAlert.copy(alpha = 0.55f),
                    Offset(0f, ry),
                    Offset(plotW, ry),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
                )
            }
            drawLine(colors.onSurfaceVariant.copy(alpha = 0.5f), Offset(0f, zeroY), Offset(plotW, zeroY), strokeWidth = 1.dp.toPx())
            listOf(bound to String.format(Locale.US, "+%.1f", bound), 0f to "0.0", -bound to String.format(Locale.US, "-%.1f", bound)).forEach { (v, lbl) ->
                val py = yDev(v)
                val measured = textMeasurer.measure(lbl, axisStyle)
                drawText(
                    measured,
                    topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
                )
            }

            for (slot in 0 until totalSlots) {
                val bar = slotMap[slot] ?: continue
                val dev = bar.deviation ?: continue
                val isSel = selectedSlot == slot
                val dim = if (selectedSlot == null || isSel) 1f else 0.35f
                val left = slot * slotW + (slotW - barW) / 2f
                val barColor = when {
                    riseLimit != null && dev >= riseLimit -> colors.statusAlert
                    dev >= 0f -> colors.temp
                    else -> coolColor
                }
                val vy = yDev(dev)
                val top = minOf(zeroY, vy)
                val h = abs(vy - zeroY).coerceAtLeast(3.dp.toPx())
                drawRoundRect(barColor.copy(alpha = dim), Offset(left, top), Size(barW, h), CornerRadius(barW / 2f))
                if (isSel) {
                    val cx = slot * slotW + slotW / 2f
                    drawLine(colors.onBackground.copy(alpha = 0.5f), Offset(cx, topPad), Offset(cx, size.height - bottomPad), strokeWidth = 1.5.dp.toPx())
                }
            }
        } else {
            fun yAbs(v: Float) = topPad + chartH - ((v - absLo) / (absHi - absLo)).coerceIn(0f, 1f) * chartH
            listOf(absHi to String.format(Locale.US, "%.1f", absHi), absLo to String.format(Locale.US, "%.1f", absLo)).forEach { (v, lbl) ->
                val py = yAbs(v)
                drawLine(colors.divider, Offset(0f, py), Offset(plotW, py), strokeWidth = 1.dp.toPx())
                val measured = textMeasurer.measure(lbl, axisStyle)
                drawText(
                    measured,
                    topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
                )
            }
            for (slot in 0 until totalSlots) {
                val left = slot * slotW + (slotW - barW) / 2f
                drawRoundRect(colors.surfaceVariant.copy(alpha = 0.45f), Offset(left, topPad), Size(barW, chartH), CornerRadius(barW / 2f))
                val bar = slotMap[slot] ?: continue
                val isSel = selectedSlot == slot
                val dim = if (selectedSlot == null || isSel) 1f else 0.35f
                val top = yAbs(bar.absolute)
                drawRoundRect(colors.temp.copy(alpha = dim), Offset(left, top), Size(barW, (size.height - bottomPad - top).coerceAtLeast(3.dp.toPx())), CornerRadius(barW / 2f))
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH)) {
        Text(
            stringResource(R.string.vitals_nights_start),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(stringResource(R.string.vitals_last_night), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun TempTimelineChart(points: List<TempPointUi>, unit: String) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_temp_timeline)
    val hasAmbient = points.any { it.ambient != null }
    var selectedIdx by rememberSaveable(points.size, points.firstOrNull()?.tsMs) { mutableStateOf<Int?>(null) }
    val selected = selectedIdx?.let { points.getOrNull(it) }

    val allVals = points.flatMap { listOfNotNull(it.skin, it.ambient) }
    val lo = (allVals.minOrNull() ?: 30f) - 0.5f
    val hi = maxOf((allVals.maxOrNull() ?: 36f) + 0.5f, lo + 1f)
    val span = hi - lo

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected != null) {
                val base = stringResource(R.string.temp_callout_point, selected.time, selected.skin, unit)
                selected.ambient?.let { "$base · ${stringResource(R.string.temp_callout_ambient, it, unit)}" } ?: base
            } else {
                stringResource(R.string.temp_timeline_title)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected == null && hasAmbient) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LegendChipDot(colors.temp, stringResource(R.string.temp_legend_skin))
                LegendChipDot(colors.onSurfaceVariant, stringResource(R.string.temp_legend_ambient))
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    val t0 = points.first().tsMs
    val t1 = points.last().tsMs
    fun nearestIdx(x: Float, plotW: Float): Int {
        if (points.size <= 1 || t1 <= t0) return (x / plotW.coerceAtLeast(1f) * points.size).toInt().coerceIn(0, points.lastIndex)
        val targetMs = t0 + ((x / plotW.coerceAtLeast(1f)).coerceIn(0f, 1f) * (t1 - t0)).toLong()
        return points.indices.minByOrNull { abs(points[it].tsMs - targetMs) } ?: 0
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(88.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(points) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val idx = nearestIdx(offset.x, plotW)
                    selectedIdx = if (selectedIdx == idx) null else idx
                }
            }
            .pointerInput(points) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 6.dp.toPx()
        val bottomPad = 6.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        fun yFor(v: Float) = topPad + chartH - ((v - lo) / span).coerceIn(0f, 1f) * chartH
        fun xFor(i: Int, p: TempPointUi): Float {
            if (points.size == 1) return plotW / 2f
            if (t1 <= t0) return i.toFloat() / (points.size - 1) * plotW
            return ((p.tsMs - t0).toFloat() / (t1 - t0)) * (plotW - 8.dp.toPx()) + 4.dp.toPx()
        }

        listOf(hi, (hi + lo) / 2f, lo).forEach { v ->
            val py = yFor(v)
            drawLine(colors.divider, Offset(0f, py), Offset(plotW, py), strokeWidth = 1.dp.toPx())
            val measured = textMeasurer.measure(String.format(Locale.US, "%.1f", v), axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }

        if (hasAmbient) {
            val ambPath = Path()
            var started = false
            points.forEachIndexed { idx, p ->
                val a = p.ambient
                if (a == null) {
                    started = false
                } else {
                    val px = xFor(idx, p)
                    val py = yFor(a)
                    if (!started) {
                        ambPath.moveTo(px, py)
                        started = true
                    } else {
                        ambPath.lineTo(px, py)
                    }
                }
            }
            drawPath(
                ambPath,
                colors.onSurfaceVariant.copy(alpha = 0.65f),
                style = Stroke(width = 1.8.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))),
            )
        }

        val skinPath = Path().apply {
            points.forEachIndexed { idx, p ->
                val px = xFor(idx, p)
                val py = yFor(p.skin)
                if (idx == 0) moveTo(px, py) else lineTo(px, py)
            }
        }
        drawPath(skinPath, colors.temp, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

        selectedIdx?.let { idx ->
            val pt = points[idx]
            val px = xFor(idx, pt)
            val py = yFor(pt.skin)
            drawLine(colors.onBackground.copy(alpha = 0.5f), Offset(px, topPad), Offset(px, size.height - bottomPad), strokeWidth = 1.5.dp.toPx())
            drawCircle(colors.surface, radius = 5.dp.toPx(), center = Offset(px, py))
            drawCircle(colors.temp, radius = 3.5.dp.toPx(), center = Offset(px, py))
            pt.ambient?.let { amb ->
                drawCircle(colors.onSurfaceVariant, radius = 3.dp.toPx(), center = Offset(px, yFor(amb)))
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(points.first().time, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Text(points.last().time, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun LegendChipDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = HeartlineTheme.colors.onSurfaceVariant)
    }
}

/** Stress the watch read by itself: today in 15-minute slots, the week, and sleep HRV. */
@Composable
private fun StressCard(st: BackgroundStressSummary) {
    val colors = HeartlineTheme.colors
    fun levelText(score: Int?) = when (score?.let { StressIndex.level(it) }) {
        StressLevel.LOW -> R.string.stress_level_low
        StressLevel.MEDIUM -> R.string.stress_level_medium
        StressLevel.HIGH -> R.string.stress_level_high
        null -> null
    }
    fun levelColor(score: Int) = when (StressIndex.level(score)) {
        StressLevel.LOW -> colors.statusNormal
        StressLevel.MEDIUM -> colors.stress
        StressLevel.HIGH -> colors.statusAlert
    }

    RoundedCard(Modifier.gutter()) {
        CardTitle(stringResource(R.string.vitals_background_title))
        Text(stringResource(R.string.stress_background_caption), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Row {
            StatColumn(
                stringResource(R.string.stress_today),
                st.todayAverage?.let { a -> "$a · ${levelText(a)?.let { stringResource(it) } ?: ""}" } ?: "–",
                Modifier.weight(1f),
            )
            StatColumn(stringResource(R.string.stress_high_time), stringResource(R.string.stress_minutes, st.highMinutes), Modifier.weight(1f))
            StatColumn(
                stringResource(R.string.stress_night_hrv),
                st.lastNightRmssd?.let { n -> st.usualNightRmssd?.let { u -> stringResource(R.string.stress_night_value, n, u) } ?: "$n ms" }
                    ?: "–",
                Modifier.weight(1f),
            )
        }
        val totalMin = st.lowMinutes + st.mediumMinutes + st.highMinutes
        if (totalMin > 0) {
            Spacer(Modifier.height(14.dp))
            StressDistributionBar(st.lowMinutes, st.mediumMinutes, st.highMinutes)
        }
        if (st.today.any { it != null }) {
            Spacer(Modifier.height(16.dp))
            StressTodayChart(st, ::levelText, ::levelColor)
        }
        if (st.weekBars.isNotEmpty() || st.week.any { it != null }) {
            Spacer(Modifier.height(16.dp))
            StressWeekChart(st, ::levelText, ::levelColor)
        }
        if (st.sleepHrvTrend.count { it.second != null } >= 2) {
            Spacer(Modifier.height(16.dp))
            SleepHrvTrendChart(st.sleepHrvTrend, st.usualNightRmssd)
        }
        st.weekAboveUsual?.let {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.stress_insight, it), style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
        }
        if (st.learning) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.stress_learning), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun StressDistributionBar(lowMin: Int, mediumMin: Int, highMin: Int) {
    val colors = HeartlineTheme.colors
    val total = (lowMin + mediumMin + highMin).toFloat().coerceAtLeast(1f)
    val parts = listOf(
        lowMin to colors.statusNormal,
        mediumMin to colors.stress,
        highMin to colors.statusAlert,
    ).filter { it.first > 0 }

    Canvas(Modifier.fillMaxWidth().height(7.dp)) {
        val r = CornerRadius(size.height / 2f, size.height / 2f)
        val clip = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, r)) }
        clipPath(clip) {
            var x = 0f
            parts.forEachIndexed { idx, (min, color) ->
                val w = if (idx == parts.lastIndex) (size.width - x) else (min / total) * size.width
                if (w > 0f) {
                    drawRect(color = color, topLeft = Offset(x, 0f), size = Size(w, size.height))
                    x += w
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        DistributionLegendItem(colors.statusNormal, stringResource(R.string.stress_low_time), lowMin)
        DistributionLegendItem(colors.stress, stringResource(R.string.stress_medium_time), mediumMin)
        DistributionLegendItem(colors.statusAlert, stringResource(R.string.stress_high_time), highMin)
    }
}

@Composable
private fun DistributionLegendItem(color: Color, label: String, minutes: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(
            "$label · ${stringResource(R.string.stress_minutes, minutes)}",
            style = MaterialTheme.typography.labelSmall,
            color = HeartlineTheme.colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun StressTodayChart(
    st: BackgroundStressSummary,
    levelText: (Int?) -> Int?,
    levelColor: (Int) -> Color,
) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_stress_today)
    var selectedSlot by rememberSaveable(st.today.size) { mutableStateOf<Int?>(null) }
    val detail: StressSlotUi? = selectedSlot?.let { st.todaySlots[it] }
    val rawScore: Int? = selectedSlot?.let { st.today.getOrNull(it) }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when {
                detail != null -> {
                    val lvl = levelText(detail.score)?.let { stringResource(it) } ?: ""
                    stringResource(R.string.stress_slot_callout, detail.time, detail.score, lvl, detail.rmssdMs, detail.bpm)
                }
                rawScore != null && selectedSlot != null -> {
                    val hour = 7 + selectedSlot!! / 4
                    val min = (selectedSlot!! % 4) * 15
                    val lvl = levelText(rawScore)?.let { stringResource(it) } ?: ""
                    "%02d:%02d · $rawScore ($lvl)".format(hour, min)
                }
                else -> stringResource(R.string.stress_today_chart)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (detail != null || rawScore != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (detail == null && rawScore == null) {
            Text(stringResource(R.string.spo2_scrub_hint), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
    Spacer(Modifier.height(6.dp))
    fun slotForX(x: Float, plotW: Float): Int? {
        val total = st.today.size.coerceAtLeast(1)
        val approx = ((x / plotW.coerceAtLeast(1f)) * total).toInt().coerceIn(0, total - 1)
        return st.today.indices.filter { st.today[it] != null }.minByOrNull { abs(it - approx) }
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(92.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(st.today) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val s = slotForX(offset.x, plotW)
                    selectedSlot = if (selectedSlot == s) null else s
                }
            }
            .pointerInput(st.today) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = slotForX(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedSlot = slotForX(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 4.dp.toPx()
        val bottomPad = 4.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        fun yFor(score: Int) = topPad + chartH - (score / 100f).coerceIn(0f, 1f) * chartH

        listOf(100, 67, 34, 0).forEach { tick ->
            val py = yFor(tick)
            val isCutoff = tick == 34 || tick == 67
            drawLine(
                color = if (isCutoff) colors.onSurfaceVariant.copy(alpha = 0.4f) else colors.divider,
                start = Offset(0f, py),
                end = Offset(plotW, py),
                strokeWidth = 1.dp.toPx(),
                pathEffect = if (isCutoff) PathEffect.dashPathEffect(floatArrayOf(6f, 5f)) else null,
            )
            val measured = textMeasurer.measure("$tick", axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }

        val slotW = plotW / st.today.size.coerceAtLeast(1)
        val w = slotW * 0.72f
        st.today.forEachIndexed { i, score ->
            val left = i * slotW + (slotW - w) / 2f
            drawRoundRect(colors.surfaceVariant.copy(alpha = 0.45f), Offset(left, topPad), Size(w, chartH), CornerRadius(w / 2f))
            if (score != null) {
                val isSel = selectedSlot == i
                val dim = if (selectedSlot == null || isSel) 1f else 0.35f
                val h = (score.coerceAtLeast(5) / 100f) * chartH
                drawRoundRect(
                    levelColor(score).copy(alpha = dim),
                    Offset(left, topPad + chartH - h),
                    Size(w, h),
                    CornerRadius(w / 2f),
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH)) {
        Text("7:00", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(
            "15:00",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
        )
        Text(
            "23:00",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun StressWeekChart(
    st: BackgroundStressSummary,
    levelText: (Int?) -> Int?,
    levelColor: (Int) -> Color,
) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_stress_week)

    val dayCount = maxOf(st.weekDays.size, st.week.size, 7)
    val barByDay: Map<Int, StressWeekBarUi> = if (st.weekBars.isNotEmpty()) {
        st.weekBars.associateBy { it.dayIndex.coerceIn(0, dayCount - 1) }
    } else {
        st.week.mapIndexedNotNull { idx, score ->
            score?.let {
                idx to StressWeekBarUi(
                    dayLabel = st.weekDays.getOrElse(idx) { "" },
                    fullDate = st.weekDays.getOrElse(idx) { "" },
                    avgScore = it,
                    peakScore = it,
                    highMinutes = 0,
                    dayIndex = idx,
                )
            }
        }.toMap()
    }
    var selectedDay by rememberSaveable(dayCount, st.weekDays.lastOrNull()) { mutableStateOf<Int?>(null) }
    val selected = selectedDay?.let { barByDay[it] }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected != null) {
                val lvl = levelText(selected.avgScore)?.let { stringResource(it) } ?: ""
                stringResource(R.string.stress_week_callout, selected.fullDate, selected.avgScore, lvl)
            } else {
                stringResource(R.string.stress_week)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected != null) {
            Text(
                stringResource(R.string.stress_week_peak, selected.peakScore),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    fun dayForX(x: Float, plotW: Float): Int? {
        if (barByDay.isEmpty()) return null
        val approx = ((x / plotW.coerceAtLeast(1f)) * dayCount).toInt().coerceIn(0, dayCount - 1)
        return barByDay.keys.minByOrNull { abs(it - approx) }
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(96.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(barByDay, dayCount) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val d = dayForX(offset.x, plotW)
                    selectedDay = if (selectedDay == d) null else d
                }
            }
            .pointerInput(barByDay, dayCount) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedDay = dayForX(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedDay = dayForX(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 4.dp.toPx()
        val bottomPad = 4.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        fun yFor(score: Int) = topPad + chartH - (score / 100f).coerceIn(0f, 1f) * chartH

        listOf(100, 67, 34).forEach { tick ->
            val py = yFor(tick)
            val isCutoff = tick == 34 || tick == 67
            drawLine(
                color = if (isCutoff) colors.onSurfaceVariant.copy(alpha = 0.4f) else colors.divider,
                start = Offset(0f, py),
                end = Offset(plotW, py),
                strokeWidth = 1.dp.toPx(),
                pathEffect = if (isCutoff) PathEffect.dashPathEffect(floatArrayOf(6f, 5f)) else null,
            )
            val measured = textMeasurer.measure("$tick", axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }

        val slotW = plotW / dayCount
        val barW = (slotW * 0.44f).coerceIn(6.dp.toPx(), 18.dp.toPx())
        for (i in 0 until dayCount) {
            val left = i * slotW + (slotW - barW) / 2f
            drawRoundRect(colors.surfaceVariant.copy(alpha = 0.45f), Offset(left, topPad), Size(barW, chartH), CornerRadius(barW / 2f))
            val bar = barByDay[i] ?: continue
            val isSel = selectedDay == i
            val dim = if (selectedDay == null || isSel) 1f else 0.35f
            val h = (bar.avgScore.coerceAtLeast(5) / 100f) * chartH
            drawRoundRect(
                levelColor(bar.avgScore).copy(alpha = dim),
                Offset(left, topPad + chartH - h),
                Size(barW, h),
                CornerRadius(barW / 2f),
            )
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH)) {
        st.weekDays.forEach { label ->
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SleepHrvTrendChart(trend: List<Pair<String, Int?>>, usualRmssd: Int?) {
    val colors = HeartlineTheme.colors
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val a11y = stringResource(R.string.a11y_stress_sleep_hrv)
    val validIndices = trend.indices.filter { trend[it].second != null }
    var selectedIdx by rememberSaveable(trend.size) { mutableStateOf<Int?>(null) }
    val selected = selectedIdx?.let { trend.getOrNull(it) }?.takeIf { it.second != null }

    val values = validIndices.mapNotNull { trend[it].second }
    val lo = ((minOf(values.min(), usualRmssd ?: values.min())) - 6).coerceAtLeast(5)
    val hi = maxOf(values.max(), usualRmssd ?: values.max()) + 6
    val span = (hi - lo).coerceAtLeast(10).toFloat()

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected != null) {
                stringResource(R.string.stress_sleep_hrv_callout, selected.first, selected.second!!)
            } else {
                stringResource(R.string.stress_sleep_hrv_title)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (selected != null) colors.onBackground else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected == null && usualRmssd != null) {
            Text(
                stringResource(R.string.stress_sleep_hrv_usual, usualRmssd),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    fun nearestIdx(x: Float, plotW: Float): Int? {
        val approx = ((x / plotW.coerceAtLeast(1f)) * (trend.size - 1).coerceAtLeast(1)).roundToInt()
        return validIndices.minByOrNull { abs(it - approx) }
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(88.dp)
            .semantics { contentDescription = a11y }
            .pointerInput(trend) {
                detectTapGestures { offset ->
                    val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                    val idx = nearestIdx(offset.x, plotW)
                    selectedIdx = if (selectedIdx == idx) null else idx
                }
            }
            .pointerInput(trend) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(offset.x, plotW)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
                        selectedIdx = nearestIdx(change.position.x, plotW)
                    },
                )
            },
    ) {
        val plotW = (size.width - METRIC_AXIS_WIDTH.toPx()).coerceAtLeast(1f)
        val topPad = 6.dp.toPx()
        val bottomPad = 6.dp.toPx()
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
        val n = (trend.size - 1).coerceAtLeast(1)
        fun xFor(i: Int) = (i.toFloat() / n) * (plotW - 8.dp.toPx()) + 4.dp.toPx()
        fun yFor(v: Int) = topPad + chartH - ((v - lo) / span).coerceIn(0f, 1f) * chartH

        listOf(hi, lo).forEach { v ->
            val py = yFor(v)
            drawLine(colors.divider, Offset(0f, py), Offset(plotW, py), strokeWidth = 1.dp.toPx())
            val measured = textMeasurer.measure("$v", axisStyle)
            drawText(
                measured,
                topLeft = Offset(plotW + 4.dp.toPx(), (py - measured.size.height / 2f).coerceIn(0f, size.height - measured.size.height)),
            )
        }
        usualRmssd?.takeIf { it in lo..hi }?.let { u ->
            val uy = yFor(u)
            drawLine(
                colors.onSurfaceVariant.copy(alpha = 0.55f),
                Offset(0f, uy),
                Offset(plotW, uy),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)),
            )
        }

        val pts = validIndices.map { i -> Offset(xFor(i), yFor(trend[i].second!!)) }
        if (pts.size >= 2) {
            val line = Path().apply {
                moveTo(pts.first().x, pts.first().y)
                for (k in 1 until pts.size) {
                    val prev = pts[k - 1]
                    val curr = pts[k]
                    val mid = (prev.x + curr.x) / 2f
                    cubicTo(mid, prev.y, mid, curr.y, curr.x, curr.y)
                }
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(pts.last().x, topPad + chartH)
                lineTo(pts.first().x, topPad + chartH)
                close()
            }
            drawPath(fill, Brush.verticalGradient(listOf(colors.stress.copy(alpha = 0.25f), colors.stress.copy(alpha = 0f)), startY = topPad, endY = topPad + chartH))
            drawPath(line, colors.stress, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        validIndices.forEach { i ->
            val p = Offset(xFor(i), yFor(trend[i].second!!))
            val isSel = selectedIdx == i
            if (isSel) {
                drawLine(colors.onBackground.copy(alpha = 0.5f), Offset(p.x, topPad), Offset(p.x, size.height - bottomPad), strokeWidth = 1.5.dp.toPx())
                drawCircle(colors.surface, radius = 5.5.dp.toPx(), center = p)
                drawCircle(colors.stress, radius = 3.8.dp.toPx(), center = p)
            } else {
                drawCircle(colors.stress, radius = 2.5.dp.toPx(), center = p)
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    Row(Modifier.fillMaxWidth().padding(end = METRIC_AXIS_WIDTH)) {
        Text(
            stringResource(R.string.vitals_nights_start),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(stringResource(R.string.vitals_last_night), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

/** Shared detail layout for SpO2, skin temperature, body composition and stress. */
@Composable
fun MetricDetailScreen(
    state: MetricDetailUi,
    onBack: (() -> Unit)? = null,
    onHistory: (() -> Unit)? = null,
    onReports: (() -> Unit)? = null,
    onMeasureOnWatch: (() -> Unit)? = null,
    onShare: ((com.heartline.phone.ui.share.ShareRequest) -> Unit)? = null,
) {
    val colors = HeartlineTheme.colors
    val color = colors.metric(state.metric)
    val context = androidx.compose.ui.platform.LocalContext.current
    val current = state.latest ?: state.newest
    ReachabilityScaffold(
        title = stringResource(state.metric.label),
        // A watch row's time is a range ("1:19–6:07 AM"): its last reading is the latest.
        subtitle = (state.latest ?: state.newest)?.let { stringResource(R.string.bp_last_measured, "${it.date} ${it.time.substringAfterLast('–')}") },
        actions = {
            if (current != null && onShare != null) {
                com.heartline.phone.ui.components.ShareAction {
                    val summary = buildList {
                        add("${current.date} · ${current.time}")
                        add(listOfNotNull(current.value, current.unit).joinToString(" "))
                        add(context.getString(if (current.fromWatch) R.string.timeline_auto else R.string.timeline_manual))
                        if (current.lowConfidence) add(context.getString(R.string.trend_limited))
                        current.details.forEach { (key, value) -> add("${context.getString(key)} · $value") }
                        add(context.getString(R.string.not_a_diagnosis))
                    }
                    onShare(
                        com.heartline.phone.ui.history.summaryRequest(
                            context,
                            state.metric.name,
                            context.getString(state.metric.label),
                            summary.joinToString("\n"),
                        ).let { request ->
                            if (current.fromWatch) {
                                request.copy(readingText = null)
                            } else {
                                request.copy(assessment = if (current.lowConfidence) context.getString(R.string.trend_limited) else null)
                            }
                        },
                    )
                }
            }
        },
        onBack = onBack,
    ) {
        onMeasureOnWatch?.let { measure ->
            item { TonalPillButton(stringResource(R.string.action_measure_now), onClick = measure, modifier = Modifier.gutter(), color = color) }
        }
        val latest = state.latest
        if (state.readings.isEmpty() && state.background == null && state.stress == null) {
            item { EmptyCard(stringResource(R.string.ecg_empty_title), stringResource(R.string.metric_empty_body)) }
        }
        if (latest != null) {
            item {
                RoundedCard(Modifier.gutter()) {
                    CardTitle(stringResource(state.metric.valueLabel))
                    Spacer(Modifier.height(8.dp))
                    MetricValue(latest.value, latest.unit, large = true)
                    Text(stringResource(R.string.timeline_manual), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (latest.lowConfidence) Text(stringResource(R.string.trend_limited), color = colors.statusWarn)
                    latest.details.forEach { (label, value) ->
                        Spacer(Modifier.height(8.dp))
                        Text("${stringResource(label)} · $value", style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
                    }
                }
            }
            if (state.manual.size >= 2) {
                item {
                    RoundedCard(Modifier.gutter()) {
                        CardTitle(stringResource(if (state.metric == Metric.SKIN_TEMPERATURE) R.string.trend_skin else R.string.bp_trend))
                        Spacer(Modifier.height(12.dp))
                        val recent = state.manual.take(7).reversed()
                        com.heartline.phone.ui.components.ValueTrend(
                            recent.mapIndexed { i, r ->
                                com.heartline.shared.model.TrendPoint(
                                    at = r.atMs.takeIf { it > 0 } ?: i.toLong(),
                                    value = r.plot,
                                    unit = r.unit ?: "/100",
                                    quality = if (r.lowConfidence) com.heartline.shared.model.MeasurementQuality.LIMITED else com.heartline.shared.model.MeasurementQuality.USABLE,
                                    label = "${r.date} · ${r.time}",
                                )
                            },
                            color,
                            decimals = if (state.metric == Metric.SKIN_TEMPERATURE) 1 else 0,
                        )
                    }
                }
            }
        }
        state.background?.let { bg -> item { BackgroundCard(state.metric, bg) } }
        state.stress?.let { st -> item { StressCard(st) } }
        state.spo2Today?.let { t -> item { Spo2TodayCard(t) } }
        if (state.readings.isNotEmpty() && onHistory == null) {
            item { SectionHeader(stringResource(R.string.bp_history)) }
            item { HistoryRows(state.readings.take(14)) }
        }
        onHistory?.let { open -> item { TonalPillButton(stringResource(R.string.tab_history), open, Modifier.gutter()) } }
        onReports?.let { open -> item { TonalPillButton(stringResource(R.string.tab_reports), open, Modifier.gutter()) } }
        item {
            Text(
                stringResource(state.metric.about),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 28.dp),
            )
        }
    }
}

/**
 * Measurements and the watch's days, newest first. A watch day shows its usual value and how many
 * readings it had; tapping it lists them.
 */
@Composable
private fun HistoryRows(rows: List<MetricReading>) {
    var open by remember { mutableStateOf<String?>(null) }
    RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
        rows.forEachIndexed { i, r ->
            val expanded = open == r.id
            CardRow(
                listOfNotNull(r.value, r.unit).joinToString(" "),
                subtitle = if (r.fromWatch) {
                    stringResource(R.string.history_watch_day, r.date, r.time, r.details.lastOrNull()?.second ?: "")
                } else {
                    "${r.date} · ${r.time}"
                },
                showDivider = i < rows.lastIndex || expanded,
                onClick = if (r.fromWatch) ({ open = if (expanded) null else r.id }) else null,
            )
            if (expanded) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    r.entries.take(48).forEach { (time, value) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            Text(time, style = MaterialTheme.typography.bodySmall, color = HeartlineTheme.colors.onSurfaceVariant, modifier = Modifier.weight(1f))
                            Text(value, style = MaterialTheme.typography.bodySmall, color = HeartlineTheme.colors.onBackground)
                        }
                    }
                }
            }
        }
    }
}
