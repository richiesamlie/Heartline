// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.history

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.heartline.bubbles.icons.CalendarMonth
import com.heartline.bubbles.icons.Tune
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.ui.components.OneUiSwitch
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.phone.widget.shortLabel
import com.heartline.shared.model.Metric
import java.io.Serializable
import java.time.LocalDate
import java.time.ZoneId

/** Reports share the date controls but have no history event filters. */
internal data class FilterSelection(val dates: DateFilter, val history: HistoryFilter? = null) : Serializable {
    val defaultDates get() = if (history == null) DateFilter(7) else DateFilter.recentHistory
    val hasDate get() = dates != defaultDates

    fun reset() = FilterSelection(defaultDates, history?.let { HistoryFilter(it.metric, Source.ALL, ResultFilter.ALL, sleepOnly = it.sleepOnly) })

    fun pickDate(day: LocalDate) = copy(dates = DateFilter(1, day))

    fun clearDate() = copy(dates = defaultDates)

    fun labels() = buildList {
        history?.let {
            if (it.category != EventCategory.ALL) add(it.category.label)
            if (it.alertsOnly && it.category != EventCategory.UNREAD) add(R.string.alerts_title)
            if (it.source != Source.ALL) add(it.source.label)
            if (it.result != ResultFilter.ALL) add(it.result.label)
        }
    }

    val count get() = labels().size + if (hasDate) 1 else 0
}

@Composable
private fun DateFilter.description() = when {
    end == null && days == 1 -> stringResource(R.string.filter_today)
    end == null -> stringResource(R.string.filter_latest, days)
    days == 1 -> end.displayDate() + hourLabel(firstMinute, lastMinute)
    else -> stringResource(R.string.filter_until, days, end.displayDate())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterActions(selection: FilterSelection, today: LocalDate, apply: (FilterSelection) -> Unit) {
    var sheet by rememberSaveable { mutableStateOf(false) }
    var calendar by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { calendar = true }) {
        Icon(Icons.Rounded.CalendarMonth, stringResource(R.string.timeline_day), tint = HeartlineTheme.colors.onBackground)
    }
    IconButton(onClick = { sheet = true }) {
        BadgedBox(
            badge = {
                if (selection.count > 0) {
                    Badge(
                        modifier = Modifier.offset(x = 3.dp, y = (-3).dp),
                        containerColor = HeartlineTheme.colors.primary,
                        contentColor = HeartlineTheme.colors.background,
                    ) {
                        Text(selection.count.toString())
                    }
                }
            },
        ) { Icon(Icons.Rounded.Tune, stringResource(R.string.filters_title), tint = HeartlineTheme.colors.onBackground) }
    }
    if (calendar) DateDialog(selection.dates.end ?: today, today, { calendar = false }) { apply(selection.pickDate(it)) }
    if (sheet) {
        ModalBottomSheet(
            onDismissRequest = { sheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = HeartlineTheme.colors.surface,
        ) {
            FilterPanel(selection, today) {
                sheet = false
                apply(it)
            }
        }
    }
}

private sealed interface FilterTab {
    data object All : FilterTab
    data object Sleep : FilterTab
    data class OfMetric(val metric: Metric) : FilterTab
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterStrip(
    metric: Metric?,
    selection: FilterSelection,
    select: (Metric?) -> Unit,
    clear: () -> Unit,
    sleepSelected: Boolean = false,
    onSelectSleep: (() -> Unit)? = null,
) {
    val colors = HeartlineTheme.colors
    val haptic = LocalHapticFeedback.current
    val tabs = remember(onSelectSleep != null) {
        val first = listOf(Metric.ECG, Metric.HEART_RATE, Metric.SPO2, Metric.STRESS)
        buildList {
            add(FilterTab.All)
            first.forEach { add(FilterTab.OfMetric(it)) }
            if (onSelectSleep != null) add(FilterTab.Sleep)
            (Metric.entries - first.toSet()).forEach { add(FilterTab.OfMetric(it)) }
        }
    }
    val selectedTab: FilterTab = when {
        sleepSelected && onSelectSleep != null -> FilterTab.Sleep
        metric != null -> FilterTab.OfMetric(metric)
        else -> FilterTab.All
    }
    val index = tabs.indexOf(selectedTab).coerceAtLeast(0)
    val tint by animateColorAsState(
        when (selectedTab) {
            FilterTab.All -> colors.primary
            FilterTab.Sleep -> colors.sleep
            is FilterTab.OfMetric -> colors.metric(selectedTab.metric)
        },
        label = "metric",
    )
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        PrimaryScrollableTabRow(
            selectedTabIndex = index,
            containerColor = colors.background,
            edgePadding = 8.dp,
            minTabWidth = 48.dp,
            divider = {},
            indicator = { TabRowDefaults.PrimaryIndicator(Modifier.tabIndicatorOffset(index, matchContentSize = true), width = 24.dp, color = tint) },
        ) {
            tabs.forEach { tab ->
                val fullName = when (tab) {
                    FilterTab.All -> stringResource(R.string.timeline_metrics)
                    FilterTab.Sleep -> stringResource(R.string.sleep_title)
                    is FilterTab.OfMetric -> stringResource(tab.metric.label)
                }
                val labelText = when (tab) {
                    FilterTab.All -> stringResource(R.string.filter_all)
                    FilterTab.Sleep -> stringResource(R.string.sleep_title)
                    is FilterTab.OfMetric -> stringResource(tab.metric.shortLabel)
                }
                Tab(
                    modifier = Modifier.semantics { contentDescription = fullName },
                    selected = selectedTab == tab,
                    onClick = {
                        if (selectedTab != tab) {
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            when (tab) {
                                FilterTab.All -> select(null)
                                FilterTab.Sleep -> onSelectSleep?.invoke()
                                is FilterTab.OfMetric -> select(tab.metric)
                            }
                        }
                    },
                    selectedContentColor = tint,
                    unselectedContentColor = colors.onSurfaceVariant,
                    text = { Text(labelText, maxLines = 1) },
                )
            }
        }
        if (selection.count > 0) {
            val tags = selection.labels().map { stringResource(it) } +
                if (selection.hasDate) listOf(selection.dates.description()) else emptyList()
            Row(Modifier.gutter().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tags.joinToString(" · "), Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = clear) { Text(stringResource(R.string.filter_clear)) }
            }
        }
    }
}

@Composable
internal fun FilterPanel(selection: FilterSelection, today: LocalDate, apply: (FilterSelection) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(selection) }
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    var calendar by rememberSaveable { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    fun toggle(id: Int) {
        open = id.takeUnless { open == id }
    }
    fun update(next: FilterSelection) {
        draft = next
        open = null
        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }
    var custom by rememberSaveable { mutableStateOf(false) }
    var hours by rememberSaveable { mutableStateOf(false) }
    if (custom) {
        RangeDialog(today, { custom = false }) {
            custom = false
            update(draft.copy(dates = it))
        }
    }
    if (hours) {
        HoursDialog(draft.dates, today, { hours = false }) {
            hours = false
            update(draft.copy(dates = it))
        }
    }
    if (calendar) DateDialog(draft.dates.end ?: today, today, { calendar = false }) { update(draft.pickDate(it)) }
    Column(Modifier.fillMaxWidth().gutter().padding(bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.filters_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { update(draft.reset()) }) { Text(stringResource(R.string.filter_reset)) }
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).animateContentSize()) {
            ChoiceRow(R.string.filter_range, draft.dates.description(), open, ::toggle) {
                for (days in listOf(1, 7, 30)) {
                    val range = DateFilter(days)
                    Option(range.description(), draft.dates == range) { update(draft.copy(dates = range)) }
                }
                Option(stringResource(R.string.timeline_day), false) { calendar = true }
                if (draft.history == null) {
                    Option(stringResource(R.string.custom_dates), false) { custom = true }
                    if (draft.dates.days == 1) Option(stringResource(R.string.custom_hours), false) { hours = true }
                }
                if (draft.dates.end != null) Option(stringResource(R.string.timeline_clear_date), false) { update(draft.clearDate()) }
            }
            draft.history?.let { filter ->
                ChoiceRow(R.string.filter_event, stringResource(filter.category.label), open, ::toggle) {
                    EventCategory.entries.filter(filter::supports).forEach { category ->
                        Option(stringResource(category.label), category == filter.category) {
                            val next = when (category) {
                                EventCategory.ALL, EventCategory.READINGS -> filter.copy(category = category, alertsOnly = false)
                                else -> HistoryFilter(filter.metric, Source.ALL, ResultFilter.ALL, category == EventCategory.UNREAD, category, filter.sleepOnly)
                            }
                            update(draft.copy(history = next))
                        }
                    }
                }
                if (!filter.alertsOnly && !filter.sleepOnly && filter.category in listOf(EventCategory.ALL, EventCategory.READINGS)) {
                    ChoiceRow(R.string.timeline_source, stringResource(filter.source.label), open, ::toggle) {
                        Source.entries.forEach { source ->
                            Option(stringResource(source.label), filter.source == source) {
                                update(draft.copy(history = filter.copy(source = source).compatible()))
                            }
                        }
                    }
                    val results = ResultFilter.entries.filter(filter::supports)
                    if (results.size > 1) {
                        ChoiceRow(R.string.timeline_result, stringResource(filter.result.label), open, ::toggle) {
                            results.forEach { result ->
                                Option(stringResource(result.label), filter.result == result) { update(draft.copy(history = filter.copy(result = result))) }
                            }
                        }
                    }
                }
                if (!filter.sleepOnly && filter.category != EventCategory.EMERGENCY) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(filter.alertsOnly, role = Role.Switch) {
                            update(draft.copy(history = HistoryFilter(filter.metric, Source.ALL, ResultFilter.ALL, it)))
                        }.heightIn(min = 60.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.filter_notifications), Modifier.weight(1f))
                        OneUiSwitch(filter.alertsOnly, null, true)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        PillButton(stringResource(R.string.filter_apply), { apply(draft) })
    }
}

@Composable
private fun ChoiceRow(title: Int, value: String, open: Int?, toggle: (Int) -> Unit, options: @Composable () -> Unit) {
    val colors = HeartlineTheme.colors
    Row(Modifier.fillMaxWidth().clickable { toggle(title) }.heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f))
        Text(
            value,
            Modifier.weight(1.3f),
            textAlign = TextAlign.End,
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }
    if (open == title) options()
    HorizontalDivider(color = colors.divider)
}

@Composable
private fun Option(text: String, selected: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (selected) Icon(Icons.Rounded.Check, null, tint = HeartlineTheme.colors.statusNormal)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeDialog(today: LocalDate, close: () -> Unit, apply: (DateFilter) -> Unit) {
    val state = rememberDateRangePickerState(
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= today.toEpochDay() * 86400000L
        },
    )
    val start = state.selectedStartDateMillis
    val end = state.selectedEndDateMillis
    DatePickerDialog(
        onDismissRequest = close,
        confirmButton = {
            Button(
                enabled = start != null && end != null,
                onClick = {
                    if (start != null && end != null) {
                        apply(DateFilter(((end - start) / 86400000L).toInt() + 1, LocalDate.ofEpochDay(end / 86400000L)))
                    }
                },
            ) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } },
    ) {
        DateRangePicker(state, Modifier.weight(1f), title = null)
    }
}

@Composable
private fun HoursDialog(dates: DateFilter, today: LocalDate, close: () -> Unit, apply: (DateFilter) -> Unit) {
    var start by rememberSaveable { mutableStateOf(clockLabel(dates.firstMinute)) }
    var end by rememberSaveable { mutableStateOf(clockLabel(dates.lastMinute)) }
    val first = parseMinute(start)
    val last = parseMinute(end)
    val day = dates.end ?: today
    val zone = ZoneId.systemDefault()
    fun exists(min: Int) = zone.rules.getValidOffsets(day.atStartOfDay().plusMinutes(min.toLong())).isNotEmpty()
    val valid = first != null && last != null && first < last && exists(first) && exists(last)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(day.displayDate()) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(start, { start = it }, singleLine = true, label = { Text(stringResource(R.string.start_time)) })
                OutlinedTextField(end, { end = it }, singleLine = true, label = { Text(stringResource(R.string.end_time)) })
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = { apply(DateFilter(1, day, first!!, last!!)) }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } },
    )
}
