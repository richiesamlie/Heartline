// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.diagnostics

import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.logging.HLog
import com.heartline.phone.R
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.diag.PhoneLogExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

data class DiagnosticsUi(
    val enabled: Boolean = false,
    val shouldAsk: Boolean = false,
    /** This phone's kept log, compressed. */
    val keptBytes: Long = 0,
    val folder: String? = null,
    val progress: PhoneLogExporter.Progress? = null,
    val saved: PhoneLogExporter.Result? = null,
    @param:StringRes val errorRes: Int? = null,
    val error: String? = null,
) {
    val exporting: Boolean get() = progress != null
}

class DiagnosticsViewModel(
    private val repository: DiagnosticsRepository,
    private val exporter: PhoneLogExporter,
    settings: SettingsRepository,
) : ViewModel() {
    private val export = MutableStateFlow(DiagnosticsUi())

    val ui: StateFlow<DiagnosticsUi> = combine(repository.state, settings.monitor, export) { r, _, e ->
        e.copy(
            enabled = r.enabled,
            shouldAsk = r.shouldAsk,
            keptBytes = HLog.sizeBytes(),
            folder = r.folder,
        )
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DiagnosticsUi())

    fun setEnabled(on: Boolean) = viewModelScope.launch { repository.setChoice(on) }

    fun delete() = viewModelScope.launch {
        repository.deleteLogs()
        export.update { it.copy(saved = null) }
    }

    fun export(folder: Uri, phoneOnly: Boolean = false) = viewModelScope.launch {
        if (export.value.exporting) return@launch
        export.update {
            it.copy(
                progress = PhoneLogExporter.Progress(PhoneLogExporter.Step.PHONE),
                saved = null,
                errorRes = null,
                error = null,
            )
        }
        runCatching {
            repository.rememberFolder(folder.toString())
            exporter.export(folder, phoneOnly) { p -> export.update { it.copy(progress = p) } }
        }
            .onSuccess { result -> export.update { it.copy(progress = null, saved = result) } }
            .onFailure { e ->
                if (e is CancellationException) throw e
                when (e) {
                    is SecurityException -> export.update { it.copy(progress = null, errorRes = R.string.diag_err_folder_access, error = null) }
                    is IOException -> export.update { it.copy(progress = null, errorRes = R.string.diag_err_storage, error = null) }
                    else -> export.update { it.copy(progress = null, errorRes = R.string.diag_err_generic, error = null) }
                }
            }
    }
}
