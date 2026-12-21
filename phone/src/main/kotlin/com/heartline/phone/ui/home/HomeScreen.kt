// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import com.heartline.bubbles.icons.Bedtime
import com.heartline.bubbles.icons.Shield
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.heartline.datalayer.headline
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.link.WatchLinkUi
import com.heartline.phone.report.interpretation
import com.heartline.phone.summary.TileValue
import com.heartline.phone.ui.bp.bpCategory
import com.heartline.phone.ui.components.IconBadge
import com.heartline.phone.ui.components.MetricValue
import com.heartline.phone.ui.components.MiniWave
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.ResultBadge
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.SectionHeader
import com.heartline.phone.ui.components.WatchLinkCard
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.components.icon
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.model.Metric
import com.heartline.shared.profile.StressLevel
import com.heartline.shared.sync.PeerProbe

@Composable
fun HomeScreen(
    state: HomeState,
    onOpenEcg: () -> Unit = {},
    onOpenMetric: (Metric) -> Unit = {},
    onOpenSleep: () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    watchLink: WatchLinkUi? = null,
    onWatchRetry: () -> Unit = {},
    onOpenWatch: () -> Unit = {},
    /** The watch app's version when it differs from this phone's (watch, phone), or null. */
    versionMismatch: Pair<String, String>? = null,
    /** A downloaded update waiting to be installed. */
    updateReady: String? = null,
    onUpdates: () -> Unit = {},
    unread: Int = state.hrMeta?.unreadAlerts ?: 0,
    onAlerts: () -> Unit = {},
    today: (@Composable () -> Unit)? = null,
    onInstallUpdate: () -> Unit = onUpdates,
    emergency: (() -> Unit)? = null,
) {
    val latest = state.latestEcg
    // A live probe wins over the stored name, so the header never says "connected" above a "no watch" card.
    val connectedName = when {
        watchLink == null -> state.watchName
        watchLink.probe == PeerProbe.REACHABLE -> watchLink.name ?: stringResource(R.string.link_your_watch)
        else -> null
    }
    ReachabilityScaffold(
        title = homeGreeting(state),
        subtitle = connectedName?.let { stringResource(R.string.home_watch_connected, it.substringBeforeLast(" (")) },
        listState = listState,
        actions = {
            if (emergency != null) {
                IconButton(onClick = emergency) {
                    Icon(Icons.Rounded.Shield, stringResource(R.string.emergency_title), tint = HeartlineTheme.colors.statusAlert)
                }
            }
            IconButton(onClick = onAlerts) {
                BadgedBox(badge = { if (unread > 0) Badge { Text(unread.toString()) } }) {
                    Icon(Icons.Rounded.Notifications, stringResource(R.string.alerts_title), tint = HeartlineTheme.colors.primary)
                }
            }
        },
    ) {
        if (watchLink != null && watchLink.probe != PeerProbe.REACHABLE) {
            item { WatchLinkCard(watchLink, onRetry = onWatchRetry, onOpenWatch = onOpenWatch, modifier = Modifier.gutter()) }
        }
        today?.let { content -> item { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } } }
        updateReady?.let { version ->
            item {
                RoundedCard(Modifier.gutter()) {
                    com.heartline.phone.ui.components.CardTitle(stringResource(R.string.home_update_ready_title, version))
                    Spacer(Modifier.height(6.dp))
                    SmallCaption(stringResource(R.string.home_update_ready_text))
                    Spacer(Modifier.height(12.dp))
                    com.heartline.phone.ui.components.TonalPillButton(stringResource(R.string.updates_install_now), onClick = onInstallUpdate)
                }
            }
        }
        // A watch on another version runs other monitoring algorithms: its notices may not match this app.
        versionMismatch?.let { (watch, phone) ->
            item {
                var expanded by rememberSaveable { mutableStateOf(false) }
                RoundedCard(Modifier.gutter(), onClick = { expanded = !expanded }) {
                    com.heartline.phone.ui.components.CardTitle(stringResource(R.string.home_watch_version_title) + if (expanded) "  −" else "  +")
                    Spacer(Modifier.height(6.dp))
                    if (expanded) SmallCaption(stringResource(R.string.home_watch_version_text, watch, phone))
                    Spacer(Modifier.height(12.dp))
                    com.heartline.phone.ui.components.TonalPillButton(stringResource(R.string.home_watch_version_action), onClick = onUpdates)
                }
            }
        }
        item {
            SectionHeader(stringResource(R.string.dash_health))
        }
        item {
            MetricCard(
                Metric.ECG,
                caption = latest?.let { "${it.date} ${it.time}" } ?: stringResource(R.string.measure_on_watch),
                onClick = onOpenEcg,
                modifier = Modifier.gutter(),
            ) {
                if (latest == null) {
                    SmallCaption(stringResource(R.string.ecg_empty_title))
                } else {
                    latest.toSummary().interpretation.headline()?.let { Text(stringResource(it), color = HeartlineTheme.colors.onBackground) }
                    ResultBadge(latest.result)
                    latest.summaryBpm?.let {
                        Spacer(Modifier.height(4.dp))
                        SmallCaption(stringResource(R.string.ecg_bpm_value, it))
                    }
                    latest.samples?.takeIf { it.isNotEmpty() && latest.sampleRateHz > 0 }?.let { samples ->
                        val preview = remember(samples, latest.sampleRateHz) {
                            samples.copyOfRange(0, minOf(samples.size, latest.sampleRateHz * 5))
                        }
                        Spacer(Modifier.height(12.dp))
                        MiniWave(
                            preview,
                            HeartlineTheme.colors.ecg,
                            Modifier.fillMaxWidth().height(44.dp),
                        )
                    }
                }
            }
        }
        item {
            BpTileCard(
                value = state.tiles[Metric.BLOOD_PRESSURE],
                meta = state.bpMeta,
                onClick = { onOpenMetric(Metric.BLOOD_PRESSURE) },
                modifier = Modifier.gutter(),
            )
        }
        item {
            Row(Modifier.gutter().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HrTileCard(
                    value = state.tiles[Metric.HEART_RATE],
                    meta = state.hrMeta,
                    onClick = { onOpenMetric(Metric.HEART_RATE) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                Spo2TileCard(
                    value = state.tiles[Metric.SPO2],
                    meta = state.spo2Meta,
                    onClick = { onOpenMetric(Metric.SPO2) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
        item {
            Row(Modifier.gutter().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TempTileCard(
                    value = state.tiles[Metric.SKIN_TEMPERATURE],
                    meta = state.tempMeta,
                    onClick = { onOpenMetric(Metric.SKIN_TEMPERATURE) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                BodyTileCard(
                    value = state.tiles[Metric.BODY_COMPOSITION],
                    meta = state.bodyMeta,
                    onClick = { onOpenMetric(Metric.BODY_COMPOSITION) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
        item {
            Row(Modifier.gutter().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StressTileCard(
                    value = state.tiles[Metric.STRESS],
                    meta = state.stressMeta,
                    onClick = { onOpenMetric(Metric.STRESS) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                SleepTileCard(
                    value = state.sleepTile,
                    meta = state.sleepMeta,
                    onClick = onOpenSleep,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun BpTileCard(
    value: TileValue?,
    meta: HomeBpMeta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HeartlineTheme.colors
    MetricCard(
        Metric.BLOOD_PRESSURE,
        caption = value?.caption,
        compact = false,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricValue(value.value, value.unit, large = true)
                meta?.category?.let { cat ->
                    StatusPill(stringResource(cat.label), colors.bpCategory(cat))
                }
            }
            val secondary = when {
                meta?.uncertainty != null && meta.pulse != null ->
                    stringResource(R.string.home_bp_meta_pulse_unc, meta.uncertainty, meta.pulse)
                meta?.uncertainty != null ->
                    stringResource(R.string.home_bp_meta_unc, meta.uncertainty)
                meta?.pulse != null ->
                    stringResource(R.string.bp_pulse, meta.pulse)
                else -> null
            }
            secondary?.let {
                Spacer(Modifier.height(4.dp))
                SmallCaption(it)
            }
            value.detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun HrTileCard(
    value: TileValue?,
    meta: HomeHrMeta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HeartlineTheme.colors
    MetricCard(
        Metric.HEART_RATE,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricValue(value.value, value.unit, large = false)
                if ((meta?.unreadAlerts ?: 0) > 0) {
                    StatusPill(stringResource(R.string.alerts_unread, meta!!.unreadAlerts), colors.statusWarn)
                }
            }
            val detail = when {
                meta?.restingBpm != null && meta.minBpm != null && meta.maxBpm != null ->
                    stringResource(R.string.home_hr_resting_range, meta.restingBpm, meta.minBpm, meta.maxBpm)
                meta?.restingBpm != null ->
                    stringResource(R.string.home_hr_resting, meta.restingBpm)
                meta?.minBpm != null && meta.maxBpm != null ->
                    stringResource(R.string.home_hr_range, meta.minBpm, meta.maxBpm)
                else -> value.detail
            }
            detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun Spo2TileCard(
    value: TileValue?,
    meta: HomeSpo2Meta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MetricCard(
        Metric.SPO2,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            MetricValue(value.value, value.unit, large = false)
            val detail = when {
                meta?.lastNightLow != null -> stringResource(R.string.home_spo2_night_low, meta.lastNightLow)
                meta?.asleep == true -> stringResource(R.string.home_spo2_asleep)
                meta?.asleep == false -> stringResource(R.string.home_spo2_awake)
                else -> value.detail
            }
            detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun TempTileCard(
    value: TileValue?,
    meta: HomeTempMeta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MetricCard(
        Metric.SKIN_TEMPERATURE,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            MetricValue(value.value, value.unit, large = false)
            val detail = when {
                meta?.vsUsual == true -> stringResource(R.string.home_temp_vs_usual)
                meta?.learning == true -> stringResource(R.string.home_temp_learning)
                else -> value.detail
            }
            detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun BodyTileCard(
    value: TileValue?,
    meta: HomeBodyMeta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MetricCard(
        Metric.BODY_COMPOSITION,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            MetricValue(value.value, value.unit, large = false)
            val detail = when {
                meta?.weightKg != null -> stringResource(R.string.home_body_fat_weight, meta.weightKg)
                meta?.muscleKg != null -> stringResource(R.string.home_body_fat_muscle, meta.muscleKg)
                else -> value.detail
            }
            detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun StressTileCard(
    value: TileValue?,
    meta: HomeStressMeta?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HeartlineTheme.colors
    MetricCard(
        Metric.STRESS,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricValue(value.value, value.unit, large = false)
                meta?.let { m ->
                    val (labelRes, tint) = when (m.level) {
                        StressLevel.LOW -> R.string.widget_stress_low to colors.statusNormal
                        StressLevel.MEDIUM -> R.string.widget_stress_medium to colors.stress
                        StressLevel.HIGH -> R.string.widget_stress_high to colors.statusAlert
                    }
                    StatusPill(stringResource(labelRes), tint)
                }
            }
            val detail = meta?.rmssdMs?.let { stringResource(R.string.home_stress_hrv, it) } ?: value.detail
            detail?.let { SmallCaption(it) }
        }
    }
}

/** Compact Sleep tile paired beside Stress, using the indigo Sleep accent. */
@Composable
private fun SleepTileCard(
    value: TileValue?,
    meta: HomeSleepMeta? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HeartlineTheme.colors
    CompactCardShell(
        title = stringResource(R.string.sleep_title),
        icon = Icons.Rounded.Bedtime,
        tint = colors.sleep,
        caption = value?.caption,
        compact = true,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (value == null) {
            SmallCaption(stringResource(R.string.no_data_yet))
        } else {
            MetricValue(value.value, value.unit, large = false)
            if (meta != null && meta.totalMinutes > 0) {
                Spacer(Modifier.height(6.dp))
                SleepMiniStageBar(meta)
                Spacer(Modifier.height(4.dp))
            }
            value.detail?.let { SmallCaption(it) }
        }
    }
}

@Composable
private fun SleepMiniStageBar(meta: HomeSleepMeta) {
    val colors = HeartlineTheme.colors
    val wakeColor = colors.statusWarn
    val remColor = colors.spo2
    val lightColor = colors.sleep.copy(alpha = 0.55f)
    val deepColor = colors.sleep
    val total = meta.totalMinutes.toFloat().coerceAtLeast(1f)
    val parts = listOf(
        meta.deepMinutes to deepColor,
        meta.lightMinutes to lightColor,
        meta.remMinutes to remColor,
        meta.wakeMinutes to wakeColor,
    ).filter { it.first > 0 }
    Canvas(Modifier.fillMaxWidth().height(6.dp)) {
        val r = CornerRadius(size.height / 2f, size.height / 2f)
        val clip = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, r)) }
        clipPath(clip) {
            var x = 0f
            parts.forEachIndexed { idx, (minutes, color) ->
                val w = if (idx == parts.lastIndex) (size.width - x) else (minutes / total) * size.width
                if (w > 0f) {
                    drawRect(color = color, topLeft = Offset(x, 0f), size = Size(w, size.height))
                    x += w
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        maxLines = 1,
    )
}

@Composable
private fun SmallCaption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = HeartlineTheme.colors.onSurfaceVariant, maxLines = Int.MAX_VALUE)
}

/** Samsung Health-style tile: coloured icon, metric name and time, then free content. */
@Composable
fun MetricCard(
    metric: Metric,
    caption: String?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    CompactCardShell(
        title = stringResource(metric.label),
        icon = metric.icon,
        tint = HeartlineTheme.colors.metric(metric),
        caption = caption,
        modifier = modifier,
        compact = compact,
        onClick = onClick,
        content = content,
    )
}

@Composable
private fun CompactCardShell(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    caption: String?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = HeartlineTheme.colors
    RoundedCard(modifier, onClick = onClick, contentPadding = if (compact) 16.dp else 20.dp) {
        if (compact) {
            // Samsung Health-style tile: title top-left, icon top-right.
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onBackground,
                    maxLines = Int.MAX_VALUE,
                    modifier = Modifier.weight(1f).padding(top = 4.dp),
                )
                Spacer(Modifier.width(8.dp))
                IconBadge(icon, tint, size = 30)
            }
            caption?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(icon, tint, size = 36)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onBackground)
                    caption?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                }
            }
        }
        Spacer(Modifier.height(if (compact) 8.dp else 14.dp))
        content()
    }
}

/** "Good evening, Sara" (or just "Good evening" before a name is set); "Happy birthday, Sara!" on the day. */
@Composable
private fun homeGreeting(state: HomeState): String {
    val name = state.name
    if (state.birthday && name != null) return stringResource(R.string.home_greeting_birthday, name)
    val part = stringResource(
        when (state.dayPart) {
            com.heartline.shared.profile.DayPart.MORNING -> R.string.home_greeting_morning
            com.heartline.shared.profile.DayPart.AFTERNOON -> R.string.home_greeting_afternoon
            com.heartline.shared.profile.DayPart.EVENING -> R.string.home_greeting_evening
            com.heartline.shared.profile.DayPart.NIGHT -> R.string.home_greeting_night
        },
    )
    return if (name == null) part else stringResource(R.string.home_greeting_named, part, name)
}
