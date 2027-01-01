// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.heartline.shared.profile.UserProfile
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass

enum class HealthConnectAvailability { AVAILABLE, UPDATE_REQUIRED, UNAVAILABLE }

data class ImportedMeasure(val value: Float, val timeMs: Long)

/** Thin abstraction over [HealthConnectClient] so sync and erasure logic can be unit-tested without IPC. */
interface HealthConnectGateway {
    fun availability(): HealthConnectAvailability
    suspend fun isSkinTemperatureAvailable(): Boolean
    suspend fun grantedPermissions(): Set<String>
    suspend fun insertRecords(records: List<Record>)
    suspend fun deleteRecordsByClientIds(recordType: KClass<out Record>, clientRecordIds: List<String>)
    suspend fun deleteRecordsByTimeRange(recordType: KClass<out Record>, filter: TimeRangeFilter)
    suspend fun readLatestWeight(ownPackageName: String): ImportedMeasure?
    suspend fun readLatestHeight(ownPackageName: String): ImportedMeasure?
    fun openHealthConnectSettingsIntent(): Intent
    fun openProviderStoreIntent(): Intent
}

class AndroidHealthConnectGateway(private val context: Context) : HealthConnectGateway {
    private val clientOrNull: HealthConnectClient?
        get() = if (availability() == HealthConnectAvailability.AVAILABLE) {
            runCatching { HealthConnectClient.getOrCreate(context) }.getOrNull()
        } else {
            null
        }

    override fun availability(): HealthConnectAvailability = runCatching {
        when (HealthConnectClient.getSdkStatus(context, PROVIDER_PACKAGE)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectAvailability.UPDATE_REQUIRED
            else -> HealthConnectAvailability.UNAVAILABLE
        }
    }.getOrDefault(HealthConnectAvailability.UNAVAILABLE)

    override suspend fun isSkinTemperatureAvailable(): Boolean {
        val client = clientOrNull ?: return false
        return runCatching {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)
    }

    override suspend fun grantedPermissions(): Set<String> {
        val client = clientOrNull ?: return emptySet()
        return runCatching { client.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
    }

    override suspend fun insertRecords(records: List<Record>) {
        if (records.isEmpty()) return
        val client = clientOrNull ?: return
        records.chunked(BATCH_SIZE).forEach { chunk ->
            client.insertRecords(chunk)
        }
    }

    override suspend fun deleteRecordsByClientIds(recordType: KClass<out Record>, clientRecordIds: List<String>) {
        if (clientRecordIds.isEmpty()) return
        val client = clientOrNull ?: return
        clientRecordIds.chunked(BATCH_SIZE).forEach { chunk ->
            client.deleteRecords(
                recordType = recordType,
                recordIdsList = emptyList(),
                clientRecordIdsList = chunk,
            )
        }
    }

    override suspend fun deleteRecordsByTimeRange(recordType: KClass<out Record>, filter: TimeRangeFilter) {
        val client = clientOrNull ?: return
        client.deleteRecords(recordType = recordType, timeRangeFilter = filter)
    }

    override suspend fun readLatestWeight(ownPackageName: String): ImportedMeasure? {
        val client = clientOrNull ?: return null
        val end = Instant.now()
        val endMs = end.toEpochMilli()
        val start = end.minus(IMPORT_LOOKBACK_DAYS, ChronoUnit.DAYS)
        return try {
            var pageToken: String? = null
            var pages = 0
            var best: ImportedMeasure? = null
            do {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        recordType = WeightRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                        ascendingOrder = false,
                        pageToken = pageToken,
                    ),
                )
                pages++
                val candidate = response.records
                    .filter { it.metadata.dataOrigin.packageName != ownPackageName }
                    .mapNotNull { record ->
                        val kg = record.weight.inKilograms.toFloat()
                        val timeMs = record.time.toEpochMilli()
                        if (kg.isFinite() && kg in UserProfile.WEIGHT_KG && timeMs <= endMs) {
                            ImportedMeasure(kg, timeMs)
                        } else {
                            null
                        }
                    }
                    .maxByOrNull { it.timeMs }
                if (candidate != null && (best == null || candidate.timeMs > best.timeMs)) {
                    best = candidate
                }
                if (best != null) break
                pageToken = response.pageToken
            } while (!pageToken.isNullOrEmpty() && pages < MAX_IMPORT_PAGES)
            best
        } catch (_: SecurityException) {
            null
        }
    }

    override suspend fun readLatestHeight(ownPackageName: String): ImportedMeasure? {
        val client = clientOrNull ?: return null
        val end = Instant.now()
        val endMs = end.toEpochMilli()
        val start = end.minus(IMPORT_LOOKBACK_DAYS, ChronoUnit.DAYS)
        return try {
            var pageToken: String? = null
            var pages = 0
            var best: ImportedMeasure? = null
            do {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        recordType = HeightRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                        ascendingOrder = false,
                        pageToken = pageToken,
                    ),
                )
                pages++
                val candidate = response.records
                    .filter { it.metadata.dataOrigin.packageName != ownPackageName }
                    .mapNotNull { record ->
                        val cm = (record.height.inMeters * 100.0).toFloat()
                        val timeMs = record.time.toEpochMilli()
                        if (cm.isFinite() && cm in UserProfile.HEIGHT_CM && timeMs <= endMs) {
                            ImportedMeasure(cm, timeMs)
                        } else {
                            null
                        }
                    }
                    .maxByOrNull { it.timeMs }
                if (candidate != null && (best == null || candidate.timeMs > best.timeMs)) {
                    best = candidate
                }
                if (best != null) break
                pageToken = response.pageToken
            } while (!pageToken.isNullOrEmpty() && pages < MAX_IMPORT_PAGES)
            best
        } catch (_: SecurityException) {
            null
        }
    }

    override fun openHealthConnectSettingsIntent(): Intent =
        Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)

    override fun openProviderStoreIntent(): Intent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("market://details?id=$PROVIDER_PACKAGE&url=healthconnect%3A%2F%2Fonboarding"),
    ).apply {
        setPackage("com.android.vending")
        putExtra("overlay", true)
        putExtra("callerId", context.packageName)
    }

    companion object {
        const val PROVIDER_PACKAGE = "com.google.android.apps.healthdata"
        private const val BATCH_SIZE = 500
        private const val IMPORT_LOOKBACK_DAYS = 30L
        private const val MAX_IMPORT_PAGES = 20
    }
}
