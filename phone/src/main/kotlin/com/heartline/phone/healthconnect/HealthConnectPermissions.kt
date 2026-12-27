// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.healthconnect

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import kotlin.reflect.KClass

/** Central registry of Android Health Connect record types and runtime permission strings used by Heartline. */
object HealthConnectPermissions {
    val CORE_WRITE_TYPES: List<KClass<out Record>> = listOf(
        HeartRateRecord::class,
        HeartRateVariabilityRmssdRecord::class,
        BloodPressureRecord::class,
        OxygenSaturationRecord::class,
        SleepSessionRecord::class,
        WeightRecord::class,
        HeightRecord::class,
        BodyFatRecord::class,
        BodyWaterMassRecord::class,
        LeanBodyMassRecord::class,
        BasalMetabolicRateRecord::class,
        StepsRecord::class,
    )

    val PROFILE_READ_PERMISSIONS: Set<String> = setOf(
        HealthPermission.getReadPermission(WeightRecord::class),
        HealthPermission.getReadPermission(HeightRecord::class),
    )

    fun writeRecordTypes(includeSkinTemp: Boolean): List<KClass<out Record>> =
        if (includeSkinTemp) CORE_WRITE_TYPES + SkinTemperatureRecord::class else CORE_WRITE_TYPES

    fun writePermissions(includeSkinTemp: Boolean): Set<String> =
        writeRecordTypes(includeSkinTemp).map { HealthPermission.getWritePermission(it) }.toSet()

    fun requestedPermissions(includeSkinTemp: Boolean, includeProfileRead: Boolean): Set<String> =
        if (includeProfileRead) {
            writePermissions(includeSkinTemp) + PROFILE_READ_PERMISSIONS
        } else {
            writePermissions(includeSkinTemp)
        }

    fun writePermissionFor(record: Record): String = HealthPermission.getWritePermission(record::class)
}
