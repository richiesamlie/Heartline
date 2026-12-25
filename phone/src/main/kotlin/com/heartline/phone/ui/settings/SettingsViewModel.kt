// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.settings

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.PrivacyManager
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.export.DataExporter
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.model.Metric
import com.heartline.shared.sync.EraseScope
import com.heartline.shared.sync.PhoneSyncSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private val WHILE_SUBSCRIBED = SharingStarted.WhileSubscribed(5_000)

class SettingsViewModel(
    private val repository: RecordRepository,
    private val heart: HeartRepository,
    private val privacy: PrivacyManager,
    private val settings: SettingsRepository,
    private val sync: PhoneSyncSender,
    private val exporter: DataExporter? = null,
    quickTileMetricFlow: Flow<Metric> = flowOf(Metric.SPO2),
    private val onQuickTileMetric: suspend (Metric) -> Unit = {},
    private val watchFeatures: com.heartline.phone.measure.WatchFeatures? = null,
    updates: com.heartline.phone.update.UpdateRepository? = null,
    private val onApplied: (MonitorSettings) -> Unit = {},
) : ViewModel() {
    val monitor: StateFlow<MonitorSettings> = settings.monitor.stateIn(viewModelScope, WHILE_SUBSCRIBED, MonitorSettings())

    val confirmedRevision: StateFlow<Long?> = settings.confirmedRevision.stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    val watchVersion: StateFlow<String?> =
        (updates?.prefs?.map { it.watchVersion } ?: flowOf(null)).stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    val watchFeaturesAdvertised: StateFlow<List<String>?> =
        (watchFeatures?.advertised ?: flowOf(null)).stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    private val saveFailedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val saveFailed: SharedFlow<Unit> = saveFailedEvents.asSharedFlow()

    val heartLimits: StateFlow<com.heartline.shared.hr.HeartLimits?> = settings.heartLimits.stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    val vitalsLimits: StateFlow<com.heartline.shared.vitals.VitalsLimits?> = settings.vitalsLimits.stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    val stressLimits: StateFlow<com.heartline.shared.stress.StressLimits?> = settings.stressLimits.stateIn(viewModelScope, WHILE_SUBSCRIBED, null)

    val sharing: StateFlow<SettingsRepository.SharingPrefs> = settings.sharing.stateIn(viewModelScope, WHILE_SUBSCRIBED, SettingsRepository.SharingPrefs())

    val quickTileMetric: StateFlow<Metric> = quickTileMetricFlow.stateIn(viewModelScope, WHILE_SUBSCRIBED, Metric.SPO2)

    val privacyPending: StateFlow<Int> = privacy.pending

    val privacyState: StateFlow<PrivacyManager.State> = privacy.state

    fun setQuickTileMetric(metric: Metric) = viewModelScope.launch { onQuickTileMetric(metric) }

    fun setAiPrompt(prompt: String?) = viewModelScope.launch { settings.setAiPrompt(prompt) }

    fun setAiEnabled(on: Boolean) = viewModelScope.launch { settings.setAiEnabled(on) }

    fun setAiLanguage(code: String) = viewModelScope.launch { settings.setAiLanguage(code) }

    fun setAiAttachPdf(on: Boolean) = viewModelScope.launch { settings.setAiAttachPdf(on) }

    fun setReportName(choice: com.heartline.shared.profile.ReportName) = viewModelScope.launch { settings.setReportName(choice) }

    /** Re-sends the current settings to the watch to request confirmation. */
    fun retrySync() = viewModelScope.launch {
        runCatching { sync.sendSettings(settings.current()) }
    }

    /** Saves the change here, pushes it to the watch and re-arms the phone reminders. */
    fun change(change: SettingChange) = viewModelScope.launch {
        val next = try {
            settings.update { change.applyTo(it) }
        } catch (_: IOException) {
            saveFailedEvents.tryEmit(Unit)
            return@launch
        }
        runCatching { sync.sendSettings(next) }
        onApplied(next)
    }

    fun export(exporter: DataExporter, onReady: (Intent) -> Unit) = viewModelScope.launch {
        val file = withContext(Dispatchers.IO) { exporter.export(repository.all(), background = heart.backgroundAll()) }
        onReady(exporter.shareIntent(file))
    }

    /** The CSV under a chosen name, for the share sheet. */
    suspend fun exportFile(fileName: String) = withContext(Dispatchers.IO) {
        checkNotNull(exporter) { "DataExporter missing" }.export(repository.all(), fileName, heart.backgroundAll())
    }

    /** The CSV under a chosen name, for the share sheet. */
    suspend fun exportFile(exporter: DataExporter, fileName: String) = withContext(Dispatchers.IO) {
        exporter.export(repository.all(), fileName, heart.backgroundAll())
    }

    fun deleteAll() {
        privacy.clear(EraseScope.HISTORY)
    }

    fun resetAll() {
        privacy.clear(EraseScope.RESET)
    }

    fun retryErasure() {
        privacy.retry()
    }
}
