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

/** Per-record content digest and last written monotonic Health Connect version. */
internal data class SyncRecordState(val hash: String, val version: Long)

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
        val LEGACY_SLEEP_MIGRATED = booleanPreferencesKey("legacy_sleep_migrated")
        val SYNC_FINGERPRINTS = stringPreferencesKey("sync_fingerprints")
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

    suspend fun isLegacySleepMigrated(): Boolean =
        store.data.first()[Keys.LEGACY_SLEEP_MIGRATED] ?: false

    suspend fun markLegacySleepMigrated() {
        store.edit { it[Keys.LEGACY_SLEEP_MIGRATED] = true }
    }

    internal suspend fun readSyncState(): Map<String, SyncRecordState> =
        decodeSyncState(store.data.first()[Keys.SYNC_FINGERPRINTS])

    internal suspend fun putSyncState(
        updates: Map<String, SyncRecordState>,
        retainKeys: Set<String>? = null,
    ) {
        if (updates.isEmpty() && retainKeys == null) return
        store.edit { prefs ->
            val current = decodeSyncState(prefs[Keys.SYNC_FINGERPRINTS]).toMutableMap()
            current.putAll(updates)
            val next = if (retainKeys != null) {
                current.filterKeys { it in retainKeys }
            } else {
                current
            }
            if (next.isEmpty()) {
                prefs.remove(Keys.SYNC_FINGERPRINTS)
            } else {
                prefs[Keys.SYNC_FINGERPRINTS] = encodeSyncState(next)
            }
        }
    }

    internal suspend fun removeSyncStateKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        store.edit { prefs ->
            val current = decodeSyncState(prefs[Keys.SYNC_FINGERPRINTS]).toMutableMap()
            var changed = false
            for (k in keys) {
                if (current.remove(k) != null) changed = true
            }
            if (changed) {
                if (current.isEmpty()) {
                    prefs.remove(Keys.SYNC_FINGERPRINTS)
                } else {
                    prefs[Keys.SYNC_FINGERPRINTS] = encodeSyncState(current)
                }
            }
        }
    }

    internal suspend fun clearSyncState() {
        store.edit { it.remove(Keys.SYNC_FINGERPRINTS) }
    }

    suspend fun reset() {
        store.edit { it.clear() }
    }

    private fun decodeSyncState(raw: String?): Map<String, SyncRecordState> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, SyncRecordState>()
        for (line in raw.lineSequence()) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            if (parts.size != 3) continue
            val version = parts[2].toLongOrNull() ?: continue
            out[parts[0]] = SyncRecordState(hash = parts[1], version = version)
        }
        return out
    }

    private fun encodeSyncState(map: Map<String, SyncRecordState>): String =
        map.entries.sortedBy { it.key }.joinToString("\n") { (key, state) ->
            "$key\t${state.hash}\t${state.version}"
        }
}
