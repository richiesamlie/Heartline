// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.sleep

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepSegment
import com.heartline.shared.sleep.SleepSegmentKind
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.wear.R
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.ui.theme.WearColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

data class WatchSleepNapUi(
    val range: String,
    val duration: String,
)

data class WatchSleepUi(
    val duration: String? = null,
    val range: String? = null,
    val awakeMinutes: Int = 0,
    val wakeups: Int = 0,
    val segments: List<SleepSegment> = emptyList(),
    val naps: List<WatchSleepNapUi> = emptyList(),
    val needsActivityPermission: Boolean = false,
)

/** Lightweight read-only ViewModel for the watch Sleep screen. */
class WatchSleepViewModel(
    store: WatchSettingsStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val hasActivityPermission: () -> Boolean = { true },
) : ViewModel() {
    private val permissionTick = MutableStateFlow(0)

    val state: StateFlow<WatchSleepUi> = combine(store.activityFlow, store.stagedSleepFlow, permissionTick) { timeline, staged, _ ->
        format(
            timeline.changes,
            now(),
            zone(),
            needsActivityPermission = !hasActivityPermission(),
            stagedSleep = staged,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WatchSleepUi())

    fun refreshPermission() {
        permissionTick.value++
    }

    companion object {
        private const val RECENT_WINDOW_MS = 48 * 3_600_000L

        fun formatDuration(asleepMs: Long): String {
            val totalMin = (asleepMs / 60_000L).toInt().coerceAtLeast(0)
            val h = totalMin / 60
            val m = totalMin % 60
            return when {
                h > 0 && m > 0 -> "${h}h ${m}m"
                h > 0 -> "${h}h"
                else -> "${m}m"
            }
        }

        fun format(
            changes: List<com.heartline.shared.hr.ActivityChange>,
            nowMs: Long,
            zone: ZoneId,
            locale: Locale = Locale.getDefault(),
            needsActivityPermission: Boolean = false,
            stagedSleep: StagedSleepSummary? = null,
        ): WatchSleepUi {
            val bouts = SleepAnalyzer.extractBouts(changes, nowMs = nowMs)
            val days = SleepAnalyzer.groupByDay(bouts, zone)
            val latest = days.lastOrNull { it.main != null && it.main!!.endMs >= nowMs - RECENT_WINDOW_MS }
            val recentStaged = stagedSleep?.takeIf { it.endMs >= nowMs - RECENT_WINDOW_MS }
            val activeStaged = recentStaged?.takeIf { latest == null || it.day >= latest.day }
            val main = latest?.main
            if (activeStaged == null && main == null) {
                return WatchSleepUi(needsActivityPermission = needsActivityPermission)
            }
            val timeFmt = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
            fun t(ms: Long) = timeFmt.format(Instant.ofEpochMilli(ms).atZone(zone))
            val naps = latest?.naps.orEmpty().map { nap ->
                WatchSleepNapUi("${t(nap.startMs)}–${t(nap.endMs)}", formatDuration(nap.asleepMs))
            }
            if (activeStaged != null) {
                return WatchSleepUi(
                    duration = formatDuration(activeStaged.asleepMinutes * 60_000L),
                    range = "${t(activeStaged.startMs)}–${t(activeStaged.endMs)}",
                    awakeMinutes = activeStaged.awakeMinutes,
                    wakeups = activeStaged.wakeupCount,
                    segments = activeStaged.segments.ifEmpty { main?.segments.orEmpty() },
                    naps = naps,
                    needsActivityPermission = needsActivityPermission,
                )
            }
            return WatchSleepUi(
                duration = formatDuration(main!!.asleepMs),
                range = "${t(main.startMs)}–${t(main.endMs)}",
                awakeMinutes = (main.awakeMs / 60_000L).toInt(),
                wakeups = main.wakeupCount,
                segments = main.segments,
                naps = naps,
                needsActivityPermission = needsActivityPermission,
            )
        }
    }
}

/** Lightweight read-only sleep summary on the watch. */
@Composable
fun WatchSleepScreen(state: WatchSleepUi, onAllowActivity: () -> Unit = {}) {
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item {
                Text(
                    stringResource(R.string.sleep),
                    style = MaterialTheme.typography.titleMedium,
                    color = WearColors.sleep,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 2.dp),
                )
            }
            if (state.needsActivityPermission) {
                item {
                    Card(onClick = {}, enabled = false, colors = CardDefaults.cardColors(containerColor = WearColors.surface)) {
                        Text(
                            stringResource(R.string.sleep_activity_permission_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = WearColors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                }
                item {
                    Button(
                        onClick = onAllowActivity,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = WearColors.primary, contentColor = Color.Black),
                        label = {
                            Text(
                                stringResource(R.string.action_allow),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
            }
            if (state.duration == null && !state.needsActivityPermission) {
                item {
                    Card(onClick = {}, enabled = false, colors = CardDefaults.cardColors(containerColor = WearColors.surface)) {
                        Text(
                            stringResource(R.string.sleep_empty_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = WearColors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                }
            } else if (state.duration != null) {
                item {
                    Card(onClick = {}, enabled = false, colors = CardDefaults.cardColors(containerColor = WearColors.surface)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                state.duration,
                                style = MaterialTheme.typography.displayMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = WearColors.onSurface,
                                textAlign = TextAlign.Center,
                            )
                            state.range?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = WearColors.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            if (state.segments.isNotEmpty()) {
                                Spacer(Modifier.height(2.dp))
                                WatchSleepBar(state.segments, Modifier.fillMaxWidth().height(8.dp))
                            }
                            val awakeLine = when {
                                state.wakeups > 0 -> pluralStringResource(R.plurals.sleep_awake_wakeups, state.wakeups, state.awakeMinutes, state.wakeups)
                                state.awakeMinutes > 0 -> stringResource(R.string.sleep_awake_only, state.awakeMinutes)
                                else -> stringResource(R.string.sleep_no_wakeups)
                            }
                            Text(
                                awakeLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = WearColors.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
                if (state.naps.isNotEmpty()) {
                    item {
                        Card(onClick = {}, enabled = false, colors = CardDefaults.cardColors(containerColor = WearColors.surface)) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.sleep_naps_title), style = MaterialTheme.typography.labelMedium, color = WearColors.sleep)
                                state.naps.forEach { nap ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(nap.range, style = MaterialTheme.typography.bodySmall, color = WearColors.onSurfaceVariant)
                                        Text(nap.duration, style = MaterialTheme.typography.bodySmall, color = WearColors.onSurface)
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    Text(
                        stringResource(R.string.sleep_details_on_phone),
                        style = MaterialTheme.typography.bodySmall,
                        color = WearColors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun WatchSleepBar(segments: List<SleepSegment>, modifier: Modifier = Modifier) {
    val start = segments.first().startMs
    val total = (segments.last().endMs - start).coerceAtLeast(1L).toFloat()
    val asleepColor = WearColors.sleep
    val awakeColor = WearColors.warn
    val trackColor = WearColors.surfaceHigh
    Canvas(modifier) {
        drawRoundRect(trackColor, cornerRadius = CornerRadius(size.height / 2, size.height / 2))
        segments.forEach { seg ->
            val left = ((seg.startMs - start) / total) * size.width
            val width = ((seg.durationMs / total) * size.width).coerceAtLeast(2.dp.toPx())
            val color = if (seg.kind == SleepSegmentKind.ASLEEP) asleepColor else awakeColor
            drawRoundRect(
                color = color,
                topLeft = Offset(left, 0f),
                size = Size(width.coerceAtMost(size.width - left), size.height),
                cornerRadius = CornerRadius(size.height / 2, size.height / 2),
            )
        }
    }
}
