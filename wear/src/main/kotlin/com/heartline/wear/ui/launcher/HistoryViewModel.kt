// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.launcher

import android.text.format.DateUtils
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.shared.model.RecordSummary
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.format.WatchRecordFormat
import com.heartline.wear.monitor.WatchSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class HistoryViewModel(
    store: WatchRecordStore,
    settings: WatchSettingsStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val fahrenheitFlow = settings?.settings?.map { it.temperatureFahrenheit }?.distinctUntilChanged() ?: MutableStateFlow(false)

    val items: StateFlow<List<HistoryItem>> = combine(store.historyEntries, fahrenheitFlow) { rows, fahrenheit ->
        rows.map { row ->
            val meta = row.meta
            HistoryItem(
                id = meta.id,
                metric = meta.kind.metric,
                result = (meta.summary as? RecordSummary.Ecg)?.result,
                value = WatchRecordFormat.lastValue(meta, fahrenheit),
                time = DateUtils.getRelativeTimeSpanString(meta.startedAtMs, now(), DateUtils.MINUTE_IN_MILLIS).toString(),
                synced = row.delivered,
                meta = meta,
            )
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}
