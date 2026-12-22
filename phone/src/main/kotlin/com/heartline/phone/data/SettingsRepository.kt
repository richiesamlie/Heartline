// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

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
import com.heartline.shared.AppInfo
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.stress.StressLimits
import com.heartline.shared.vitals.VitalsLimits
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.sync.Protocol
import kotlinx.serialization.encodeToString
import com.heartline.shared.profile.ReportName
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        HLog.w("Heartline/Data", "resetting corrupt settings preferences", e)
        emptyPreferences()
    },
)

/** Monitoring settings (source of truth on the phone; mirrored to the watch). */
class SettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, now: () -> Long = System::currentTimeMillis) :
        this(context.settingsStore, now)

    private object Keys {
        val IRN = booleanPreferencesKey("irn")
        val HR_ALERTS = booleanPreferencesKey("hr_alerts")
        val HIGH = intPreferencesKey("high_bpm")
        val LOW = intPreferencesKey("low_bpm")
        val ONBOARDED = booleanPreferencesKey("onboarded")
        val INTRO = intPreferencesKey("introduction_step")
        val EMERGENCY_HOME = booleanPreferencesKey("emergency_home")
        val PENDING_BASE = stringPreferencesKey("monitor_before_edits")
        val CONFIRMED_MONITOR = longPreferencesKey("confirmed_monitor")
        val DEMO_SEEDED = booleanPreferencesKey("demo_seeded")
        val DEMO_PURGED = booleanPreferencesKey("demo_purged")
        val MONITOR_JSON = stringPreferencesKey("monitor_json")
        val AI_CONSENT = booleanPreferencesKey("ai_consent")
        val AI_ENABLED = booleanPreferencesKey("ai_enabled")
        val AI_LANGUAGE = stringPreferencesKey("ai_language")
        val AI_PROMPT = stringPreferencesKey("ai_prompt")
        val AI_ATTACH_PDF = booleanPreferencesKey("ai_attach_pdf")
        val REPORT_NAME = stringPreferencesKey("report_name")
        val TERMS_VERSION = intPreferencesKey("accepted_terms_version")
        val HEART_LIMITS = stringPreferencesKey("heart_limits")
        val VITALS_LIMITS = stringPreferencesKey("vitals_limits")
        val STRESS_LIMITS = stringPreferencesKey("stress_limits")
        val MONITORING_SETUP = intPreferencesKey("monitoring_setup_version")
    }

    /**
     * Earlier debug builds always seeded demo data, including a synthetic BP calibration that made
     * every watch reading come out the same. Returns true once, for installs that were seeded.
     */
    suspend fun claimDemoPurge(): Boolean {
        var purge = false
        store.edit {
            purge = it[Keys.DEMO_SEEDED] == true && it[Keys.DEMO_PURGED] != true
            it[Keys.DEMO_PURGED] = true
        }
        return purge
    }

    /** Phone-only sharing preferences: "Share with AI", and the name printed on exports (nickname by default). */
    data class SharingPrefs(
        val consent: Boolean = false,
        val prompt: String? = null,
        val attachPdf: Boolean = true,
        val reportName: ReportName = ReportName.PREFERRED_NAME,
        val aiEnabled: Boolean = true,
        val language: String = "auto",
    )

    val sharing: Flow<SharingPrefs> = store.data.map {
        SharingPrefs(
            it[Keys.AI_CONSENT] ?: false,
            it[Keys.AI_PROMPT],
            it[Keys.AI_ATTACH_PDF] ?: true,
            ReportName.entries.firstOrNull { name -> name.name == it[Keys.REPORT_NAME] } ?: ReportName.PREFERRED_NAME,
            it[Keys.AI_ENABLED] ?: it[Keys.AI_ATTACH_PDF] ?: true,
            it[Keys.AI_LANGUAGE] ?: "auto",
        )
    }.distinctUntilChanged()

    suspend fun setReportName(choice: ReportName) {
        store.edit { it[Keys.REPORT_NAME] = choice.name }
    }

    suspend fun setAiConsent() {
        store.edit { it[Keys.AI_CONSENT] = true }
    }

    suspend fun setAiPrompt(prompt: String?) {
        store.edit { if (prompt.isNullOrBlank()) it.remove(Keys.AI_PROMPT) else it[Keys.AI_PROMPT] = prompt }
    }

    suspend fun setAiEnabled(on: Boolean) {
        store.edit { it[Keys.AI_ENABLED] = on }
    }

    suspend fun setAiLanguage(code: String) {
        store.edit { it[Keys.AI_LANGUAGE] = code }
    }

    suspend fun setAiAttachPdf(on: Boolean) {
        store.edit {
            if (it[Keys.AI_ENABLED] == null) it[Keys.AI_ENABLED] = it[Keys.AI_ATTACH_PDF] ?: true
            it[Keys.AI_ATTACH_PDF] = on
        }
    }

    suspend fun clearLimits() {
        store.edit {
            it.remove(Keys.HEART_LIMITS)
            it.remove(Keys.VITALS_LIMITS)
            it.remove(Keys.STRESS_LIMITS)
        }
    }

    suspend fun reset(monitor: MonitorSettings) {
        store.edit {
            it.clear()
            it[Keys.MONITOR_JSON] = Protocol.json.encodeToString(monitor)
        }
    }

    val emergencyShortcut: Flow<Boolean> = store.data.map { it[Keys.EMERGENCY_HOME] ?: false }.distinctUntilChanged()

    suspend fun showEmergencyShortcut(show: Boolean) {
        store.edit { it[Keys.EMERGENCY_HOME] = show }
    }

    val introduction: Flow<Int> = store.data.map { it[Keys.INTRO] ?: 0 }.distinctUntilChanged()

    suspend fun step(index: Int) {
        store.edit { it[Keys.INTRO] = index }
    }

    val confirmedRevision: Flow<Long?> = store.data.map { it[Keys.CONFIRMED_MONITOR] }.distinctUntilChanged()

    val onboarded: Flow<Boolean> = store.data.map { it[Keys.ONBOARDED] ?: false }.distinctUntilChanged()

    suspend fun setOnboarded() {
        store.edit { it[Keys.ONBOARDED] = true }
    }

    /** Version of the Terms of Use / Privacy Policy the user accepted; 0 = never. */
    val acceptedTermsVersion: Flow<Int> = store.data.map { it[Keys.TERMS_VERSION] ?: 0 }.distinctUntilChanged()

    /** The current terms ([AppInfo.TERMS_VERSION]) are accepted. */
    val termsAccepted: Flow<Boolean> = acceptedTermsVersion.map { it >= AppInfo.TERMS_VERSION }.distinctUntilChanged()

    suspend fun acceptTerms(version: Int = AppInfo.TERMS_VERSION) {
        store.edit { it[Keys.TERMS_VERSION] = version }
    }

    /**
     * All app and watch settings, stored as one JSON document. Installs from before the full
     * settings model still have the four legacy keys; they seed the first value.
     */
    val monitor: Flow<MonitorSettings> = store.data
        .distinctUntilChanged { a, b ->
            a[Keys.MONITOR_JSON] == b[Keys.MONITOR_JSON] &&
                a[Keys.IRN] == b[Keys.IRN] &&
                a[Keys.HR_ALERTS] == b[Keys.HR_ALERTS] &&
                a[Keys.HIGH] == b[Keys.HIGH] &&
                a[Keys.LOW] == b[Keys.LOW]
        }
        .map(::decodeMonitor)
        .distinctUntilChanged()

    private fun decodeMonitor(p: Preferences): MonitorSettings =
        p[Keys.MONITOR_JSON]?.let { runCatching { Protocol.json.decodeFromString<MonitorSettings>(it) }.getOrNull() }
            ?: MonitorSettings().let { d ->
                d.copy(
                    irregularRhythmEnabled = p[Keys.IRN] ?: d.irregularRhythmEnabled,
                    heartRateAlertsEnabled = p[Keys.HR_ALERTS] ?: d.heartRateAlertsEnabled,
                    highBpm = p[Keys.HIGH] ?: d.highBpm,
                    lowBpm = p[Keys.LOW] ?: d.lowBpm,
                )
            }

    suspend fun current() = monitor.first()

    /** The personal heart-rate limits the watch uses now (sent with its heart-rate batches). */
    val heartLimits: Flow<HeartLimits?> = store.data
        .map { it[Keys.HEART_LIMITS] }
        .distinctUntilChanged()
        .map { raw -> raw?.let { runCatching { Protocol.json.decodeFromString<HeartLimits>(it) }.getOrNull() } }
        .distinctUntilChanged()

    /** Blood-oxygen and temperature normals and limits from the watch. */
    val vitalsLimits: Flow<VitalsLimits?> = store.data
        .map { it[Keys.VITALS_LIMITS] }
        .distinctUntilChanged()
        .map { raw -> raw?.let { runCatching { Protocol.json.decodeFromString<VitalsLimits>(it) }.getOrNull() } }
        .distinctUntilChanged()

    /** The stress normal and today's summary from the watch. */
    val stressLimits: Flow<StressLimits?> = store.data
        .map { it[Keys.STRESS_LIMITS] }
        .distinctUntilChanged()
        .map { raw -> raw?.let { runCatching { Protocol.json.decodeFromString<StressLimits>(it) }.getOrNull() } }
        .distinctUntilChanged()

    suspend fun saveStressLimits(limits: StressLimits) {
        val encoded = Protocol.json.encodeToString(limits)
        store.edit { if (it[Keys.STRESS_LIMITS] != encoded) it[Keys.STRESS_LIMITS] = encoded }
    }

    /**
     * Version of the monitoring setup the user went through (0 = never). Below
     * [MonitorSettings.SETUP_VERSION] the setup is shown once, after onboarding or an update.
     */
    val monitoringSetupVersion: Flow<Int> = store.data.map { it[Keys.MONITORING_SETUP] ?: 0 }.distinctUntilChanged()

    suspend fun setMonitoringSetupDone(version: Int = MonitorSettings.SETUP_VERSION) {
        store.edit { it[Keys.MONITORING_SETUP] = version }
    }

    suspend fun saveVitalsLimits(limits: VitalsLimits) {
        val encoded = Protocol.json.encodeToString(limits)
        store.edit { if (it[Keys.VITALS_LIMITS] != encoded) it[Keys.VITALS_LIMITS] = encoded }
    }

    suspend fun saveHeartLimits(limits: HeartLimits) {
        val encoded = Protocol.json.encodeToString(limits)
        store.edit { if (it[Keys.HEART_LIMITS] != encoded) it[Keys.HEART_LIMITS] = encoded }
    }

    /** A change made on this phone: stamped monotonically so it wins over older copies on the watch. */
    suspend fun update(completeSetup: Boolean = false, transform: (MonitorSettings) -> MonitorSettings): MonitorSettings {
        val saved = store.edit { prefs ->
            val old = decodeMonitor(prefs)
            if (prefs[Keys.PENDING_BASE] == null) prefs[Keys.PENDING_BASE] = Protocol.json.encodeToString(old)
            val next = transform(old).copy(updatedAtMs = maxOf(now(), old.updatedAtMs + 1))
            prefs[Keys.MONITOR_JSON] = Protocol.json.encodeToString(next)
            prefs.remove(Keys.CONFIRMED_MONITOR)
            if (completeSetup) {
                prefs[Keys.MONITORING_SETUP] = MonitorSettings.SETUP_VERSION
                if (prefs[Keys.INTRO] == 3) prefs[Keys.INTRO] = 4
            }
        }
        return decodeMonitor(saved)
    }

    /** A matching echo confirms the stored revision, never the running state of a sensor. */
    suspend fun applyRemote(incoming: MonitorSettings, echo: Boolean = false): Boolean {
        var changed = false
        store.edit { prefs ->
            val old = decodeMonitor(prefs)
            val collision = old.updatedAtMs > 0 && incoming.updatedAtMs == old.updatedAtMs && incoming != old
            if (incoming.isNewerThan(old) || collision) {
                val base = prefs[Keys.PENDING_BASE]?.let {
                    runCatching { Protocol.json.decodeFromString<MonitorSettings>(it) }.getOrNull()
                }
                val merged = when {
                    base != null -> mergeWatch(base, old, incoming)
                    collision -> old
                    else -> incoming
                }
                val next = if (merged == incoming) incoming else merged.copy(updatedAtMs = incoming.updatedAtMs + 1)
                prefs[Keys.MONITOR_JSON] = Protocol.json.encodeToString(next)
                if (next != incoming) prefs[Keys.PENDING_BASE] = Protocol.json.encodeToString(incoming)
                changed = true
            }
            if ((changed || echo) && incoming == decodeMonitor(prefs)) {
                prefs[Keys.CONFIRMED_MONITOR] = incoming.updatedAtMs
                prefs.remove(Keys.PENDING_BASE)
            }
        }
        return changed
    }

    /** The watch can edit these switches. Keep phone-only edits (including sleep goal) made while disconnected. */
    private fun mergeWatch(base: MonitorSettings, local: MonitorSettings, watch: MonitorSettings): MonitorSettings =
        local.copy(
            updatedAtMs = watch.updatedAtMs,
            heartAlerts = if (watch.heartAlerts != base.heartAlerts) watch.heartAlerts else local.heartAlerts,
            spo2Monitoring = if (watch.spo2Monitoring != base.spo2Monitoring) watch.spo2Monitoring else local.spo2Monitoring,
            skinTempMonitoring = if (watch.skinTempMonitoring != base.skinTempMonitoring) watch.skinTempMonitoring else local.skinTempMonitoring,
            stressMonitoring = if (watch.stressMonitoring != base.stressMonitoring) watch.stressMonitoring else local.stressMonitoring,
            backgroundHeartRate = if (watch.backgroundHeartRate != base.backgroundHeartRate) watch.backgroundHeartRate else local.backgroundHeartRate,
            haptics = if (watch.haptics != base.haptics) watch.haptics else local.haptics,
            liveWave = if (watch.liveWave != base.liveWave) watch.liveWave else local.liveWave,
            alertSensitivity = if (watch.alertSensitivity != base.alertSensitivity) watch.alertSensitivity else local.alertSensitivity,
        ).withMonitoring(if (watch.heartMonitoring != base.heartMonitoring) watch.heartMonitoring else local.heartMonitoring)
}
