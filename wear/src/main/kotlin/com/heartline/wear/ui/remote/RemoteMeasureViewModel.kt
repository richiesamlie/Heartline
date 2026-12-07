// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.remote

import androidx.lifecycle.ViewModel
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.sync.MeasureOutcome
import com.heartline.shared.sync.MeasureProblem
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.remote.RemoteMeasureCoordinator
import com.heartline.wear.remote.RemoteMeasureReporter
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

internal val DEFAULT_MONITOR_SETTINGS: StateFlow<MonitorSettings> = MutableStateFlow(MonitorSettings())
internal val EMPTY_REMOTE_CANCELS: SharedFlow<String> = MutableSharedFlow<String>().asSharedFlow()

internal fun WatchSettingsStore?.settingsFlow(): StateFlow<MonitorSettings> =
    this?.settings ?: DEFAULT_MONITOR_SETTINGS

internal fun RemoteMeasureCoordinator?.cancelsFlow(): SharedFlow<String> =
    this?.cancels ?: EMPTY_REMOTE_CANCELS

/** Exposes [RemoteMeasureCoordinator] and watch settings to the remote measurement flows. */
class RemoteMeasureViewModel(
    private val coordinator: RemoteMeasureCoordinator,
    settingsStore: WatchSettingsStore,
) : ViewModel() {
    private val reporterLock = Any()
    private var activeReporter: RemoteMeasureReporter? = null

    val settings: StateFlow<MonitorSettings> = settingsStore.settings
    val cancels: SharedFlow<String> get() = coordinator.cancels
    val busy: Boolean get() = coordinator.busy
    val hasActiveReporter: Boolean get() = synchronized(reporterLock) { activeReporter != null }

    fun isBusyFor(sessionId: String): Boolean = coordinator.isBusyFor(sessionId)

    fun isCancelled(sessionId: String): Boolean = coordinator.isCancelled(sessionId)

    fun isFinished(sessionId: String): Boolean = coordinator.isFinished(sessionId)

    fun reject(link: RemoteMeasureLink, problem: MeasureProblem) = coordinator.reject(link, problem)

    fun acquireReporter(link: RemoteMeasureLink): RemoteMeasureReporter = synchronized(reporterLock) {
        val current = activeReporter
        if (current != null && current.link.sessionId == link.sessionId) {
            current
        } else {
            coordinator.reporter(link).also { activeReporter = it }
        }
    }

    fun reporter(link: RemoteMeasureLink): RemoteMeasureReporter = acquireReporter(link)

    fun logHidden(link: RemoteMeasureLink) = RemoteMeasureCoordinator.logHidden(link)

    override fun onCleared() {
        synchronized(reporterLock) { activeReporter }?.finish(MeasureOutcome.CANCELLED, MeasureProblem.WATCH_LEFT)
        super.onCleared()
    }
}
