// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.heartline.logging.HLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.healthConnectStore by preferencesDataStore(
    name = "health_connect",
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        HLog.w("Heartline/HC", "resetting corrupt health connect preferences", e)
        emptyPreferences()
    },
)

/** Persistent user preferences and last sync metadata for optional on-device Health Connect sync. */
data class HealthConnectSettings(
    val enabled: Boolean = false,
    val importProfile: Boolean = false,
    val lastSyncMs: Long = 0L,
    val lastSyncedCount: Int = 0,
    val lastError: String? = null,
    val deniedAttempts: Int = 0,
)

class HealthConnectPrefs internal constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.healthConnectStore)

    private object Keys {
        val ENABLED = booleanPreferencesKey("enabled")
        val IMPORT_PROFILE = booleanPreferencesKey("import_profile")
        val LAST_SYNC_MS = longPreferencesKey("last_sync_ms")
        val LAST_SYNCED_COUNT = intPreferencesKey("last_synced_count")
        val LAST_ERROR = stringPreferencesKey("last_error")
        val DENIED_ATTEMPTS = intPreferencesKey("denied_attempts")
    }

    val settings: Flow<HealthConnectSettings> = store.data.map { p ->
        HealthConnectSettings(
            enabled = p[Keys.ENABLED] ?: false,
            importProfile = p[Keys.IMPORT_PROFILE] ?: false,
            lastSyncMs = p[Keys.LAST_SYNC_MS] ?: 0L,
            lastSyncedCount = p[Keys.LAST_SYNCED_COUNT] ?: 0,
            lastError = p[Keys.LAST_ERROR],
            deniedAttempts = p[Keys.DENIED_ATTEMPTS] ?: 0,
        )
    }.distinctUntilChanged()

    suspend fun current(): HealthConnectSettings = settings.first()

    suspend fun setEnabled(on: Boolean) {
        store.edit {
            it[Keys.ENABLED] = on
            if (!on) it.remove(Keys.LAST_ERROR)
        }
    }

    suspend fun setImportProfile(on: Boolean) {
        store.edit { it[Keys.IMPORT_PROFILE] = on }
    }

    suspend fun recordSyncSuccess(atMs: Long, count: Int) {
        store.edit {
            it[Keys.LAST_SYNC_MS] = atMs
            it[Keys.LAST_SYNCED_COUNT] = count
            it.remove(Keys.LAST_ERROR)
        }
    }

    suspend fun recordSyncError(code: String?) {
        store.edit {
            if (code.isNullOrBlank()) it.remove(Keys.LAST_ERROR) else it[Keys.LAST_ERROR] = code
        }
    }

    suspend fun recordPermissionOutcome(grantedAny: Boolean) {
        store.edit {
            if (grantedAny) {
                it[Keys.DENIED_ATTEMPTS] = 0
            } else {
                it[Keys.DENIED_ATTEMPTS] = (it[Keys.DENIED_ATTEMPTS] ?: 0) + 1
            }
        }
    }

    suspend fun reset() {
        store.edit { it.clear() }
    }
}
