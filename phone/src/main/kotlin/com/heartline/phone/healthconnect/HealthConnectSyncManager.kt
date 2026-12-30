// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import android.content.Context
import android.content.Intent
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.time.TimeRangeFilter
import com.heartline.logging.HLog
import com.heartline.phone.data.HealthRecord
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class HealthConnectStatus(
    val availability: HealthConnectAvailability = HealthConnectAvailability.UNAVAILABLE,
    val skinTemperatureSupported: Boolean = false,
    val enabled: Boolean = false,
    val importProfile: Boolean = false,
    val grantedPermissions: Set<String> = emptySet(),
    val requiredWritePermissions: Set<String> = HealthConnectPermissions.writePermissions(includeSkinTemp = false),
    val lastSyncMs: Long = 0L,
    val lastSyncedCount: Int = 0,
    val syncing: Boolean = false,
    val lastError: String? = null,
    val deniedAttempts: Int = 0,
) {
    val hasAnyWritePermission: Boolean
        get() = grantedPermissions.any { it in requiredWritePermissions }

    val hasAllWritePermissions: Boolean
        get() = requiredWritePermissions.isNotEmpty() && grantedPermissions.containsAll(requiredWritePermissions)

    val hasProfileReadPermission: Boolean
        get() = grantedPermissions.any { it in HealthConnectPermissions.PROFILE_READ_PERMISSIONS }

    val hasAllProfileReadPermissions: Boolean
        get() = grantedPermissions.containsAll(HealthConnectPermissions.PROFILE_READ_PERMISSIONS)

    val hasAllRequestedPermissions: Boolean
        get() = hasAllWritePermissions && (!importProfile || hasAllProfileReadPermissions)

    val needsSettingsRedirect: Boolean
        get() = deniedAttempts >= 2 && !hasAnyWritePermission
}

/** Coordinates opt-in on-device Health Connect writes, optional profile imports, and erasure mirroring. */
class HealthConnectSyncManager(
    private val context: Context,
    private val gateway: HealthConnectGateway,
    private val prefs: HealthConnectPrefs,
    private val records: RecordRepository,
    private val heart: HeartRepository,
    private val settings: SettingsRepository,
    private val profiles: ProfileRepository,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val lock = Mutex()
    private val enabledCache = AtomicBoolean(false)
    private val mutable = MutableStateFlow(HealthConnectStatus())
    val status: StateFlow<HealthConnectStatus> = mutable.asStateFlow()

    fun isEnabledFast(): Boolean = enabledCache.get()

    /** Reads persisted opt-in state (cached in memory by DataStore) so cold-start sync hooks never miss an enabled user. */
    suspend fun shouldSync(): Boolean = prefs.current().enabled.also { enabledCache.set(it) }

    fun openHealthConnectSettingsIntent(): Intent = gateway.openHealthConnectSettingsIntent()

    fun openProviderStoreIntent(): Intent = gateway.openProviderStoreIntent()

    suspend fun requestedPermissions(forceProfileRead: Boolean = false): Set<String> {
        val availability = gateway.availability()
        val skinTemp = availability == HealthConnectAvailability.AVAILABLE && gateway.isSkinTemperatureAvailable()
        val current = prefs.current()
        enabledCache.set(current.enabled)
        return HealthConnectPermissions.requestedPermissions(
            includeSkinTemp = skinTemp,
            includeProfileRead = forceProfileRead || current.importProfile,
        )
    }

    suspend fun refreshStatus(): HealthConnectStatus = lock.withLock {
        refreshStatusLocked()
    }

    private suspend fun refreshStatusLocked(syncing: Boolean = mutable.value.syncing): HealthConnectStatus {
        val availability = gateway.availability()
        val skinTemp = availability == HealthConnectAvailability.AVAILABLE && gateway.isSkinTemperatureAvailable()
        val granted = if (availability == HealthConnectAvailability.AVAILABLE) gateway.grantedPermissions() else emptySet()
        val p = prefs.current()
        enabledCache.set(p.enabled)
        return HealthConnectStatus(
            availability = availability,
            skinTemperatureSupported = skinTemp,
            enabled = p.enabled,
            importProfile = p.importProfile,
            grantedPermissions = granted,
            requiredWritePermissions = HealthConnectPermissions.writePermissions(includeSkinTemp = skinTemp),
            lastSyncMs = p.lastSyncMs,
            lastSyncedCount = p.lastSyncedCount,
            syncing = syncing,
            lastError = p.lastError,
            deniedAttempts = p.deniedAttempts,
        ).also { mutable.value = it }
    }

    suspend fun setEnabled(on: Boolean): HealthConnectStatus = lock.withLock {
        prefs.setEnabled(on)
        enabledCache.set(on)
        val updated = refreshStatusLocked()
        if (on && updated.availability == HealthConnectAvailability.AVAILABLE && updated.hasAnyWritePermission) {
            return@withLock runSyncAllLocked(importProfile = updated.importProfile)
        }
        updated
    }

    suspend fun setImportProfile(on: Boolean): HealthConnectStatus = lock.withLock {
        prefs.setImportProfile(on)
        refreshStatusLocked()
    }

    suspend fun onPermissionsResult(granted: Set<String>): HealthConnectStatus = lock.withLock {
        val relevant = granted.any {
            it in HealthConnectPermissions.writePermissions(includeSkinTemp = true) ||
                it in HealthConnectPermissions.PROFILE_READ_PERMISSIONS
        }
        prefs.recordPermissionOutcome(grantedAny = relevant)
        val updated = refreshStatusLocked()
        if (updated.enabled && updated.availability == HealthConnectAvailability.AVAILABLE && updated.hasAnyWritePermission) {
            return@withLock runSyncAllLocked(importProfile = updated.importProfile)
        }
        updated
    }

    suspend fun syncAll(importProfile: Boolean = false): HealthConnectStatus = lock.withLock {
        runSyncAllLocked(importProfile = importProfile)
    }

    private suspend fun runSyncAllLocked(importProfile: Boolean): HealthConnectStatus {
        val current = refreshStatusLocked(syncing = true)
        if (!current.enabled || current.availability != HealthConnectAvailability.AVAILABLE || !current.hasAnyWritePermission) {
            return refreshStatusLocked(syncing = false)
        }
        val z = zone()
        val nowMs = now()
        val fromMs = alignedLookbackStart(nowMs, FULL_SYNC_LOOKBACK_DAYS * DAY_MS, z)
        return try {
            val all = mutableListOf<Record>()
            records.all().forEach { rec -> all.addAll(HealthConnectMapper.fromRecord(rec, z)) }

            val minutes = heart.minutesBetween(fromMs, Long.MAX_VALUE)
            minutes.groupBy { it.minuteStartMs / HOUR_MS }.forEach { (hour, group) ->
                all.addAll(HealthConnectMapper.fromHrHour(hour, group, z))
            }
            all.addAll(HealthConnectMapper.fromStressSamples(heart.stressSince(fromMs).first(), z))
            all.addAll(HealthConnectMapper.fromSpo2Samples(heart.spo2Since(fromMs).first(), z))

            val baselineC = settings.vitalsLimits.first()?.tempBaseline?.toDouble()?.takeIf { it.isFinite() }
            val temps = heart.tempsSince(fromMs).first()
            temps.groupBy { Instant.ofEpochMilli(it.tsMs).atZone(z).toLocalDate().toEpochDay() }.forEach { (dayBucket, list) ->
                HealthConnectMapper.fromTempDay(dayBucket, list, baselineC, z)?.let { all += it }
            }

            val bg = heart.backgroundAll(nowMs, z)
            val stagesByDay = heart.allSleepStages().groupBy({ it.first }, { it.second })
            val staleSleepIds = mutableListOf<String>()
            bg.sleep.forEach { day ->
                val stages = stagesByDay[day.day].orEmpty()
                val main = day.main
                if (main != null && isAllWakeStaged(stages)) {
                    staleSleepIds += HealthConnectMapper.clientRecordIdForSleepBout(day.day, main.startMs)
                }
                all.addAll(HealthConnectMapper.fromSleepDay(day, stages, z))
            }

            val permitted = HealthConnectMapper.deduplicate(
                all.filter { HealthConnectPermissions.writePermissionFor(it) in current.grantedPermissions },
            )
            if (permitted.isNotEmpty()) {
                gateway.insertRecords(permitted)
            }
            deleteStaleAllWakeSleep(current.grantedPermissions, staleSleepIds)
            if (importProfile && current.importProfile) {
                importProfileLocked(current.grantedPermissions, nowMs)
            }
            prefs.recordSyncSuccess(nowMs, permitted.size)
            HLog.i(TAG, "full sync wrote ${permitted.size} record(s)")
            refreshStatusLocked(syncing = false)
        } catch (e: CancellationException) {
            refreshStatusLocked(syncing = false)
            throw e
        } catch (t: Throwable) {
            HLog.w(TAG, "full sync failed", t)
            prefs.recordSyncError(t::class.simpleName ?: "error")
            refreshStatusLocked(syncing = false)
        }
    }

    private suspend fun importProfileLocked(granted: Set<String>, nowMs: Long) {
        val currentProfile = profiles.profile.first() ?: return
        var updated = currentProfile
        val pkg = context.packageName
        if (HealthConnectPermissions.PROFILE_READ_PERMISSIONS.any { it.endsWith("READ_WEIGHT") && it in granted }) {
            gateway.readLatestWeight(pkg)?.let { latest ->
                if (latest.value.isFinite() &&
                    latest.value in UserProfile.WEIGHT_KG &&
                    latest.timeMs <= nowMs &&
                    latest.timeMs > (updated.weightUpdatedAtMs ?: 0L) &&
                    latest.value != updated.weightKg
                ) {
                    updated = updated.copy(weightKg = latest.value, weightUpdatedAtMs = latest.timeMs)
                }
            }
        }
        if (HealthConnectPermissions.PROFILE_READ_PERMISSIONS.any { it.endsWith("READ_HEIGHT") && it in granted }) {
            gateway.readLatestHeight(pkg)?.let { latest ->
                if (latest.value.isFinite() &&
                    latest.value in UserProfile.HEIGHT_CM &&
                    latest.timeMs <= nowMs &&
                    updated.heightCm <= 0f
                ) {
                    updated = updated.copy(heightCm = latest.value)
                }
            }
        }
        if (updated != currentProfile) {
            profiles.save(updated)
            HLog.i(TAG, "imported profile measurement(s) from Health Connect")
        }
    }

    suspend fun syncRecord(recordId: String): Unit = lock.withLock {
        val p = prefs.current()
        enabledCache.set(p.enabled)
        if (!p.enabled || gateway.availability() != HealthConnectAvailability.AVAILABLE) return@withLock
        val granted = gateway.grantedPermissions()
        if (granted.isEmpty()) return@withLock
        val record = records.get(recordId) ?: return@withLock
        try {
            val mapped = HealthConnectMapper.fromRecord(record, zone())
                .filter { HealthConnectPermissions.writePermissionFor(it) in granted }
            if (mapped.isNotEmpty()) {
                gateway.insertRecords(mapped)
                prefs.recordSyncSuccess(now(), mapped.size)
                HLog.i(TAG, "record sync wrote ${mapped.size} record(s) for ${record.kind.name}")
                refreshStatusLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            HLog.w(TAG, "record sync failed for $recordId", t)
            prefs.recordSyncError(t::class.simpleName ?: "error")
            refreshStatusLocked()
        }
    }

    suspend fun syncRecentBackground(windowMs: Long = RECENT_WINDOW_MS): Unit = lock.withLock {
        val p = prefs.current()
        enabledCache.set(p.enabled)
        if (!p.enabled || gateway.availability() != HealthConnectAvailability.AVAILABLE) return@withLock
        val granted = gateway.grantedPermissions()
        if (granted.isEmpty()) return@withLock
        val nowMs = now()
        val fromMs = alignedLookbackStart(nowMs, windowMs, zone())
        val z = zone()
        try {
            val batch = mutableListOf<Record>()
            val minutes = heart.minutesBetween(fromMs, Long.MAX_VALUE)
            minutes.groupBy { it.minuteStartMs / HOUR_MS }.forEach { (hour, group) ->
                batch.addAll(HealthConnectMapper.fromHrHour(hour, group, z))
            }
            batch.addAll(HealthConnectMapper.fromStressSamples(heart.stressSince(fromMs).first(), z))
            batch.addAll(HealthConnectMapper.fromSpo2Samples(heart.spo2Since(fromMs).first(), z))

            val baselineC = settings.vitalsLimits.first()?.tempBaseline?.toDouble()?.takeIf { it.isFinite() }
            val temps = heart.tempsSince(fromMs).first()
            temps.groupBy { Instant.ofEpochMilli(it.tsMs).atZone(z).toLocalDate().toEpochDay() }.forEach { (dayBucket, list) ->
                HealthConnectMapper.fromTempDay(dayBucket, list, baselineC, z)?.let { batch += it }
            }

            val staleSleepIds = mutableListOf<String>()
            heart.recentSleepDays(RECENT_SLEEP_DAYS, nowMs, z).forEach { day ->
                val stages = heart.sleepStagesForDay(day.day)
                val main = day.main
                if (main != null && isAllWakeStaged(stages)) {
                    staleSleepIds += HealthConnectMapper.clientRecordIdForSleepBout(day.day, main.startMs)
                }
                batch.addAll(HealthConnectMapper.fromSleepDay(day, stages, z))
            }

            val permitted = HealthConnectMapper.deduplicate(
                batch.filter { HealthConnectPermissions.writePermissionFor(it) in granted },
            )
            if (permitted.isNotEmpty()) {
                gateway.insertRecords(permitted)
                prefs.recordSyncSuccess(nowMs, permitted.size)
                HLog.i(TAG, "background sync wrote ${permitted.size} record(s)")
                refreshStatusLocked()
            }
            deleteStaleAllWakeSleep(granted, staleSleepIds)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            HLog.w(TAG, "recent background sync failed", t)
            prefs.recordSyncError(t::class.simpleName ?: "error")
            refreshStatusLocked()
        }
    }

    suspend fun syncSleepDay(dayEpoch: Long): Unit = lock.withLock {
        val p = prefs.current()
        enabledCache.set(p.enabled)
        if (!p.enabled || gateway.availability() != HealthConnectAvailability.AVAILABLE) return@withLock
        val granted = gateway.grantedPermissions()
        val sleepPerm = HealthConnectPermissions.writePermissions(includeSkinTemp = false)
            .firstOrNull { it.endsWith("WRITE_SLEEP") } ?: return@withLock
        if (sleepPerm !in granted) return@withLock
        val z = zone()
        val nowMs = now()
        try {
            val fromMs = nowMs - FULL_SYNC_LOOKBACK_DAYS * DAY_MS
            val activities = heart.activitiesSinceOnce(fromMs)
            val minutes = heart.minutesBetween(fromMs, Long.MAX_VALUE)
            val day = SleepAnalyzer.groupByDay(SleepAnalyzer.extractBouts(activities, minutes, nowMs), z)
                .firstOrNull { it.day == dayEpoch } ?: return@withLock
            val stages = heart.sleepStagesForDay(dayEpoch)
            val main = day.main
            if (main != null && isAllWakeStaged(stages)) {
                gateway.deleteRecordsByClientIds(
                    SleepSessionRecord::class,
                    listOf(HealthConnectMapper.clientRecordIdForSleepBout(day.day, main.startMs)),
                )
                HLog.i(TAG, "sleep sync cleared all-wake session for day=$dayEpoch")
            }
            val mapped = HealthConnectMapper.fromSleepDay(day, stages, z)
            if (mapped.isNotEmpty()) {
                gateway.insertRecords(mapped)
                prefs.recordSyncSuccess(nowMs, mapped.size)
                HLog.i(TAG, "sleep sync wrote ${mapped.size} record(s) for day=$dayEpoch")
                refreshStatusLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            HLog.w(TAG, "sleep day sync failed for $dayEpoch", t)
            prefs.recordSyncError(t::class.simpleName ?: "error")
            refreshStatusLocked()
        }
    }

    private fun isAllWakeStaged(stages: List<SleepStageEpoch>): Boolean =
        stages.isNotEmpty() && stages.all { it.stage == SleepStage.WAKE }

    private suspend fun deleteStaleAllWakeSleep(granted: Set<String>, staleIds: List<String>) {
        if (staleIds.isEmpty()) return
        val sleepPerm = HealthConnectPermissions.writePermissions(includeSkinTemp = false)
            .firstOrNull { it.endsWith("WRITE_SLEEP") } ?: return
        if (sleepPerm !in granted) return
        gateway.deleteRecordsByClientIds(SleepSessionRecord::class, staleIds.distinct())
    }

    suspend fun deleteRecord(record: HealthRecord): Unit = lock.withLock {
        if (gateway.availability() != HealthConnectAvailability.AVAILABLE) return@withLock
        val granted = gateway.grantedPermissions()
        if (granted.isEmpty()) return@withLock
        val idMap = HealthConnectMapper.clientRecordIdsForRecord(record)
        idMap.forEach { (type, ids) ->
            val perm = androidx.health.connect.client.permission.HealthPermission.getWritePermission(type)
            if (perm !in granted) return@forEach
            runCatching { gateway.deleteRecordsByClientIds(type, ids) }
                .onFailure { t ->
                    if (t is CancellationException) throw t
                    HLog.w(TAG, "failed deleting ${type.simpleName} for ${record.id}", t)
                }
        }
    }

    suspend fun deleteAll(resetPrefs: Boolean): Unit = lock.withLock {
        if (gateway.availability() == HealthConnectAvailability.AVAILABLE) {
            val granted = gateway.grantedPermissions()
            val filter = TimeRangeFilter.between(Instant.EPOCH, Instant.ofEpochMilli(now() + DAY_MS))
            HealthConnectPermissions.writeRecordTypes(includeSkinTemp = true).forEach { type ->
                val perm = androidx.health.connect.client.permission.HealthPermission.getWritePermission(type)
                if (perm !in granted) return@forEach
                runCatching { gateway.deleteRecordsByTimeRange(type, filter) }
                    .onFailure { t ->
                        if (t is CancellationException) throw t
                        HLog.w(TAG, "failed clearing ${type.simpleName} in Health Connect", t)
                    }
            }
        }
        if (resetPrefs) {
            prefs.reset()
            enabledCache.set(false)
        }
        refreshStatusLocked(syncing = false)
    }

    private fun alignedLookbackStart(nowMs: Long, lookbackMs: Long, zone: ZoneId): Long {
        val raw = nowMs - lookbackMs
        val localMidnight = Instant.ofEpochMilli(raw).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val utcHour = (raw / HOUR_MS) * HOUR_MS
        return minOf(localMidnight, utcHour)
    }

    companion object {
        private const val TAG = "Heartline/HC"
        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 86_400_000L
        private const val FULL_SYNC_LOOKBACK_DAYS = 30L
        private const val RECENT_WINDOW_MS = 24 * HOUR_MS
        private const val RECENT_SLEEP_DAYS = 3
    }
}
