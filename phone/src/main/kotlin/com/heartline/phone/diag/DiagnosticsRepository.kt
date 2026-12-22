// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.diag

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.heartline.logging.HLog
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.update.UpdateRepository
import com.heartline.shared.diag.DiagnosticsPolicy
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.diag.WatchLogArchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.update.AppVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

private val Context.diagnosticsStore by preferencesDataStore(
    name = "diagnostics",
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        HLog.w("Heartline/Data", "resetting corrupt diagnostics preferences", e)
        emptyPreferences()
    },
)

/**
 * Decides whether both apps keep a diagnostic log: beta users by default, stable users only when
 * they agree (asked once). The phone writes the result into the synced settings, so the watch
 * follows it.
 */
class DiagnosticsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val settings: SettingsRepository,
    updates: UpdateRepository,
    installedVersion: String,
    private val remote: RemoteLogs,
    private val sendSettings: suspend (MonitorSettings) -> Unit,
    /** The watch's logs kept here; erased with the rest. */
    private val archive: WatchLogArchive? = null,
    private val queue: com.heartline.phone.data.ErasureQueue? = null,
    private val releaseFolder: (String) -> Unit = {},
) {
    constructor(
        context: Context,
        settings: SettingsRepository,
        updates: UpdateRepository,
        installedVersion: String,
        remote: RemoteLogs,
        sendSettings: suspend (MonitorSettings) -> Unit,
        archive: WatchLogArchive? = null,
        queue: com.heartline.phone.data.ErasureQueue? = null,
    ) : this(
        store = context.diagnosticsStore,
        settings = settings,
        updates = updates,
        installedVersion = installedVersion,
        remote = remote,
        sendSettings = sendSettings,
        archive = archive,
        queue = queue,
        releaseFolder = { folder ->
            try {
                val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.releasePersistableUriPermission(android.net.Uri.parse(folder), flags)
            } catch (_: Exception) {
            }
        },
    )

    data class State(val choice: Boolean?, val betaUser: Boolean, val folder: String?) {
        val enabled: Boolean get() = DiagnosticsPolicy.enabled(choice, betaUser)
        val shouldAsk: Boolean get() = DiagnosticsPolicy.shouldAsk(choice, betaUser)
    }

    private object Keys {
        val CHOICE = booleanPreferencesKey("choice")
        val FOLDER = stringPreferencesKey("export_folder")
    }

    private val installedBeta = AppVersion.parse(installedVersion)?.channel != AppVersion.Channel.STABLE

    val state: Flow<State> = combine(store.data, updates.prefs) { p, u ->
        State(p[Keys.CHOICE], installedBeta || u.receivesBetas, p[Keys.FOLDER])
    }

    suspend fun current(): State = state.first()

    /** Keeps the synced settings and this phone's logger in step with the decision. */
    fun start(scope: CoroutineScope) {
        state.map { it.enabled }.distinctUntilChanged().onEach { enabled ->
            val current = settings.current()
            if (current.diagnosticLogs != enabled) {
                sendSettings(settings.update { it.copy(diagnosticLogs = enabled) })
            }
        }.launchIn(scope)
        settings.monitor.onEach {
            HLog.configure(it.diagnosticLogs)
            // Turning logs off frees the space the watch's logs take here too.
            if (!it.diagnosticLogs) withContext(Dispatchers.IO) { archive?.clear() }
        }.launchIn(scope)
    }

    suspend fun reset() {
        current().folder?.let { releaseFolder(it) }
        store.edit { it.clear() }
    }

    /** The user's answer (Settings switch or the one-time question). */
    suspend fun setChoice(on: Boolean) {
        store.edit { it[Keys.CHOICE] = on }
        if (!on && queue != null) deleteLogs()
    }

    suspend fun rememberFolder(uri: String) {
        store.edit { it[Keys.FOLDER] = uri }
    }

    /** Erases the kept logs on both devices (logging continues if it's on). */
    suspend fun deleteLogs() {
        if (queue != null) {
            val command = com.heartline.shared.sync.Erasure(
                java.util.UUID.randomUUID().toString(),
                com.heartline.shared.sync.EraseScope.LOGS,
                System.currentTimeMillis(),
            )
            withContext(Dispatchers.IO) { queue.remember(command) }
            queue.retry()
        } else {
            remote.delete()
        }
        clearLocalLogs()
    }

    suspend fun clearLocalLogs() = withContext(Dispatchers.IO) {
        HLog.clear()
        archive?.clear()
    }
}
