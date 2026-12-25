// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.history

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.ui.MissingRecord
import com.heartline.phone.ui.body.BodyCompositionScreen
import com.heartline.phone.ui.body.BodyCompositionViewModel
import com.heartline.phone.ui.components.CardTitle
import com.heartline.phone.ui.components.LinkButton
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.ResultActions
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.ShareAction
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.components.ValueTrend
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.share.ShareRequest
import com.heartline.phone.ui.sleep.SleepFormat
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.TrendPoint
import org.koin.androidx.compose.koinViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToInt

@Composable
fun ReportsRoute(
    navigation: NavController,
    owner: NavBackStackEntry,
    share: (ShareRequest) -> Unit,
    onHistory: (Metric?) -> Unit,
    onOpenSleep: () -> Unit,
    onOpenPostural: () -> Unit,
    metric: Metric? = null,
    weekEnd: Long? = null,
    onBack: (() -> Unit)? = null,
    vm: ReportsViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val now = today()
    var dates by rememberSaveable(weekEnd) { mutableStateOf(DateFilter(7, weekEnd?.let(LocalDate::ofEpochDay))) }
    var selected by rememberSaveable { mutableStateOf(metric) }
    var sleepSelected by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(navigation, owner) {
        val listener = NavController.OnDestinationChangedListener { controller, _, _ ->
            if (controller.currentBackStackEntry != owner) {
                dates = DateFilter(7, weekEnd?.let(LocalDate::ofEpochDay))
                selected = metric
                sleepSelected = false
            }
        }
        navigation.addOnDestinationChangedListener(listener)
        onDispose { navigation.removeOnDestinationChangedListener(listener) }
    }
    var retry by remember { mutableIntStateOf(0) }
    val period = dates.period(now)
    val result = key(period, selected, retry) {
        remember(vm, period, selected, retry) { vm.observe(context.resources, period, selected) }
            .collectAsStateWithLifecycle(null).value
    }
    val loaded = result?.getOrNull()
    val snapshot = loaded?.snapshot
    val hasExportable = snapshot != null && (
        if (sleepSelected) {
            snapshot.sleepNights.isNotEmpty()
        } else {
            snapshot.rows.any { row -> selected == null || row.metric == selected } ||
                (selected == null && snapshot.sleepNights.isNotEmpty()) ||
                ((selected == null || selected == Metric.HEART_RATE) && !snapshot.rises?.events.isNullOrEmpty())
        }
        )
    ReportsScreen(
        dates = dates,
        now = now,
        selected = selected,
        report = loaded?.report,
        failed = result?.isFailure == true,
        changeDates = { dates = it },
        select = {
            selected = it
            sleepSelected = false
        },
        sleepSelected = sleepSelected,
        onSelectSleep = {
            selected = null
            sleepSelected = true
        },
        export = if (hasExportable) {
            { share(vm.request(context.applicationContext, snapshot, selected, sleepOnly = sleepSelected)) }
        } else {
            null
        },
        onHistory = onHistory,
        onOpenSleep = onOpenSleep,
        onOpenPostural = onOpenPostural,
        onRetry = { retry++ },
        onBack = onBack,
        rises = snapshot?.rises,
        sleepNights = snapshot?.sleepNights.orEmpty(),
        sleepSri = snapshot?.sleepRegularitySri,
    )
}

@Composable
internal fun ReportsScreen(
    dates: DateFilter,
    now: Period,
    selected: Metric?,
    report: HealthReport?,
    failed: Boolean,
    changeDates: (DateFilter) -> Unit,
    select: (Metric?) -> Unit,
    export: (() -> Unit)?,
    onHistory: (Metric?) -> Unit,
    onOpenSleep: () -> Unit = {},
    onOpenPostural: () -> Unit,
    onRetry: () -> Unit,
    onBack: (() -> Unit)?,
    rises: Rises? = null,
    sleepSelected: Boolean = false,
    onSelectSleep: (() -> Unit)? = null,
    sleepNights: List<SleepTimelineNight> = emptyList(),
    sleepSri: Int? = null,
) {
    val selection = FilterSelection(dates)
    val period = dates.period(now)
    ReachabilityScaffold(
        title = stringResource(R.string.tab_reports),
        subtitle = period.label(),
        onBack = onBack,
        actions = {
            FilterActions(selection, now.end) { changeDates(it.dates) }
            if (export != null) ShareAction(export)
        },
    ) {
        item {
            FilterStrip(
                metric = selected,
                selection = selection,
                select = select,
                clear = {
                    select(null)
                    changeDates(selection.reset().dates)
                },
                sleepSelected = sleepSelected,
                onSelectSleep = onSelectSleep,
            )
        }
        if (report == null) {
            item { LoadStatus(failed, onRetry) }
        } else {
            item {
                RoundedCard(Modifier.gutter()) {
                    CardTitle(
                        when {
                            sleepSelected -> stringResource(R.string.sleep_title)
                            selected == null -> report.title
                            else -> stringResource(R.string.timeline_overview)
                        },
                    )
                    // The date range is already displayed in the page header.
                    report.header.drop(1).forEach { Caption(it) }
                    val empty = if (sleepSelected) {
                        sleepNights.isEmpty()
                    } else {
                        !report.hasData &&
                            (selected != null || sleepNights.isEmpty()) &&
                            ((selected != null && selected != Metric.HEART_RATE) || rises?.events.isNullOrEmpty())
                    }
                    if (empty) Caption(stringResource(R.string.timeline_empty))
                }
            }
            if (!sleepSelected) {
                report.sections.forEach { section ->
                    item(key = section.metric) {
                        RoundedCard(Modifier.animateItem().gutter(), onClick = { onHistory(section.metric) }) {
                            CardTitle(section.title)
                            section.lines.forEach { Caption(it) }
                            LinkButton(stringResource(R.string.action_view_all), { onHistory(section.metric) })
                        }
                    }
                }
            }
            if ((selected == null || sleepSelected) && sleepNights.isNotEmpty()) {
                item(key = "sleep_section") {
                    val meanMin = sleepNights.map { it.asleepMinutes }.average().roundToInt()
                    RoundedCard(Modifier.gutter(), onClick = onOpenSleep) {
                        CardTitle(stringResource(R.string.sleep_title))
                        Caption(stringResource(R.string.timeline_sleep_duration, SleepFormat.durationMinutes(meanMin)))
                        sleepSri?.let { Caption(stringResource(R.string.ai_sleep_regularity, it)) }
                        Caption(androidx.compose.ui.res.pluralStringResource(R.plurals.timeline_sleep_nights, sleepNights.size, sleepNights.size))
                        LinkButton(stringResource(R.string.action_view_all), onOpenSleep)
                    }
                }
            }
            if (!sleepSelected && (selected == null || selected == Metric.HEART_RATE) && rises != null && rises.events.isNotEmpty()) {
                item {
                    RoundedCard(Modifier.gutter(), onClick = onOpenPostural) {
                        CardTitle(stringResource(R.string.postural_report_title))
                        val context = androidx.compose.ui.platform.LocalContext.current
                        rises.summary(context, period).forEach { Caption(it) }
                        LinkButton(stringResource(R.string.action_view_all), onOpenPostural)
                    }
                }
            }
            if (export != null) {
                item {
                    PillButton(stringResource(R.string.create_report), export, Modifier.gutter())
                }
            }
        }
    }
}

@Composable
fun RecordRoute(
    id: String,
    onBack: () -> Unit,
    share: (ShareRequest) -> Unit,
    onDelete: ((String) -> Unit)? = null,
    onRepeat: ((Metric) -> Unit)? = null,
    onViewHistory: ((Metric) -> Unit)? = null,
    vm: RecordViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val prefs by vm.monitor.collectAsStateWithLifecycle()
    val checks by vm.validations.collectAsStateWithLifecycle()
    val row by remember(vm, id) { vm.observe(id) }.collectAsStateWithLifecycle(null)
    var deleting by rememberSaveable { mutableStateOf(false) }
    val reading = row
    if (reading == null) {
        MissingRecord(onBack)
        return
    }
    val metric = reading.kind.metric
    if (deleting && onDelete != null) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.result_confirm_delete)) },
            text = { Text(stringResource(R.string.result_delete_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = false
                        onDelete(id)
                    },
                ) { Text(stringResource(R.string.result_remove)) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    if (metric == Metric.BODY_COMPOSITION) {
        val bodyVm: BodyCompositionViewModel = koinViewModel()
        val body by bodyVm.state.collectAsStateWithLifecycle()
        val anchored = body.through(id)
        if (anchored != null) {
            key(id) {
                BodyCompositionScreen(
                    anchored,
                    onBack = onBack,
                    onHistory = onViewHistory?.let { open -> { open(metric) } },
                    onMeasureOnWatch = { onRepeat?.invoke(metric) },
                    onDelete = onDelete?.let { { deleting = true } },
                    onShare = share,
                )
            }
        } else {
            CircularProgressIndicator()
        }
        return
    }
    val title = stringResource(metric.label)
    val time = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(today().zone)
        .format(Instant.ofEpochMilli(reading.startedAtMs))
    val f = prefs?.temperatureFahrenheit == true
    val summary = reading.summary
    val details = summary.details(context.resources, f, checks.firstOrNull { it.readingId == id })
    val lines = listOfNotNull(summary.badge(context.resources)) + details
    val at = reading.startedAtMs
    val history by remember(vm, id, at) { vm.observeHistory(at) }.collectAsStateWithLifecycle(emptyList())
    val trend = remember(history, metric, f) {
        history.filter { it.kind == reading.kind }.map { TimelineEntry(metric, it.startedAtMs, it) }
            .points().sortedBy { it.at }.map { point ->
                val unit = when (summary) {
                    is RecordSummary.BloodPressure -> "mmHg"
                    is RecordSummary.HeartRate -> "bpm"
                    is RecordSummary.Stress -> "/100"
                    is RecordSummary.SkinTemperature -> if (f) "°F" else "°C"
                    else -> "%"
                }
                val value = point.value?.takeIf { it.isFinite() }?.toFloat()
                TrendPoint(
                    point.at,
                    if (unit == "°F") value?.let { it * 1.8f + 32f } else value,
                    unit,
                    lower = point.second?.takeIf { value != null }?.toFloat(),
                )
            }
    }
    val result = readingRequest(context, metric, summary, time, f, details)
    ReachabilityScaffold(
        title = title,
        subtitle = time,
        onBack = onBack,
        actions = {
            ResultActions(
                share = { share(result) },
                history = onViewHistory?.let { open -> { open(metric) } },
                delete = onDelete?.let { { deleting = true } },
            )
        },
    ) {
        item {
            RecordOverview(summary, f, lines, Modifier.gutter())
        }
        item { Guidance(summary, Modifier.gutter(), onAsk = { share(result.copy(destination = it)) }) }
        if (metric != Metric.ECG && trend.count { it.value != null } >= 3 && trend.lastOrNull()?.value != null) {
            item {
                RoundedCard(Modifier.gutter()) {
                    CardTitle(stringResource(R.string.result_trend))
                    ValueTrend(
                        trend,
                        HeartlineTheme.colors.onBackground,
                        decimals = if (metric == Metric.SKIN_TEMPERATURE || metric == Metric.BODY_COMPOSITION) 1 else 0,
                    )
                }
            }
        }
        onRepeat?.let { repeat -> item { TonalPillButton(stringResource(R.string.measure_again), { repeat(metric) }, Modifier.gutter()) } }
    }
}
