// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heartline.phone.data.HeartlineDatabase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Upgrading from every shipped schema must keep existing records (P9). */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), HeartlineDatabase::class.java, emptyList(), windowsSafeOpenFactory())

    @Test
    fun migrate1To3KeepsRecords() {
        helper.createDatabase(DB, 1).use { db ->
            db.execSQL(
                "INSERT INTO records (id, kind, startedAtMs, durationMs, sampleRateHz, sampleCount, summaryJson, wavePath, note, receivedAtMs) " +
                    "VALUES ('e1', 'ECG', 1, 30000, 500, 15000, '{}', 'waves/e1.bin', NULL, 2)",
            )
        }
        helper.runMigrationsAndValidate(DB, 3, true, HeartlineDatabase.MIGRATION_1_2, HeartlineDatabase.MIGRATION_2_3).use { db ->
            db.query("SELECT COUNT(*) FROM records").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM bp_calibrations").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate3To4AddsValidations() {
        helper.createDatabase(DB, 3).use { db ->
            db.execSQL("INSERT INTO bp_calibrations (id, createdAtMs, json) VALUES ('c1', 1, '{}')")
        }
        helper.runMigrationsAndValidate(DB, 4, true, HeartlineDatabase.MIGRATION_3_4).use { db ->
            db.query("SELECT COUNT(*) FROM bp_calibrations").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
            db.execSQL("INSERT INTO bp_validations (id, readingId, atMs, watchSystolic, watchDiastolic, cuffSystolic, cuffDiastolic) VALUES ('v', 'r', 1, 120, 80, 118, 79)")
        }
    }

    @Test
    fun migrate4To5LabelsHeartMinutes() {
        helper.createDatabase(DB, 4).use { db ->
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting) VALUES (0, 60, 58, 62, NULL, 1)")
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting) VALUES (60000, 110, 100, 120, NULL, 0)")
            db.execSQL("INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) VALUES ('a', 'HIGH_HEART_RATE', 1, 130, 0, 0)")
        }
        helper.runMigrationsAndValidate(DB, 5, true, HeartlineDatabase.MIGRATION_4_5).use { db ->
            db.query("SELECT activity FROM hr_minutes ORDER BY minuteStartMs").use { c ->
                c.moveToFirst()
                assertEquals("REST", c.getString(0))
                c.moveToNext()
                assertEquals("ACTIVE", c.getString(0))
            }
            db.query("SELECT threshold, context FROM alerts").use { c ->
                c.moveToFirst()
                assertEquals(true, c.isNull(0) && c.isNull(1))
            }
        }
    }

    @Test
    fun migrate5To6AddsAlertNormalAndTrend() {
        helper.createDatabase(DB, 5).use { db ->
            db.execSQL("INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read, threshold, context) VALUES ('a', 'HIGH_HEART_RATE', 1, 130, 0, 0, 120, 'REST')")
        }
        helper.runMigrationsAndValidate(DB, 6, true, HeartlineDatabase.MIGRATION_5_6).use { db ->
            db.query("SELECT threshold, normal, trend FROM alerts").use { c ->
                c.moveToFirst()
                assertEquals(120, c.getInt(0))
                assertEquals(true, c.isNull(1) && c.isNull(2))
            }
        }
    }

    @Test
    fun migrate6To7AddsOxygenAndTemperatureTables() {
        helper.createDatabase(DB, 6).close()
        helper.runMigrationsAndValidate(DB, 7, true, HeartlineDatabase.MIGRATION_6_7).use { db ->
            db.execSQL("INSERT INTO spo2_samples (tsMs, percent, context, confirmation) VALUES (1, 96, 'SLEEP', 0)")
            db.execSQL("INSERT INTO skin_temp_samples (tsMs, skinC, ambientC, context, counted) VALUES (1, 34.1, NULL, 'SLEEP', 1)")
            db.query("SELECT COUNT(*) FROM spo2_samples").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate7To8AddsStressAndAlertVitals() {
        helper.createDatabase(DB, 7).use { db ->
            db.execSQL("INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) VALUES ('a', 'LOW_HEART_RATE', 1, 88, 0, 0)")
        }
        helper.runMigrationsAndValidate(DB, 8, true, HeartlineDatabase.MIGRATION_7_8).use { db ->
            db.execSQL("INSERT INTO stress_samples (tsMs, rmssdMs, bpm, score, context) VALUES (1, 42.0, 66, 31, 'REST')")
            db.query("SELECT vital, value FROM alerts").use { c ->
                c.moveToFirst()
                assertEquals(true, c.isNull(0) && c.isNull(1))
            }
        }
    }

    @Test
    fun migrate8To9KeepsTheWatchVersionOfAnAlert() {
        helper.createDatabase(DB, 8).use { db ->
            db.execSQL("INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) VALUES ('a', 'IRREGULAR_RHYTHM', 1, 90, 5, 0)")
        }
        helper.runMigrationsAndValidate(DB, 9, true, HeartlineDatabase.MIGRATION_8_9).use { db ->
            db.query("SELECT watchVersion FROM alerts").use { c ->
                c.moveToFirst()
                assertEquals(true, c.isNull(0))
            }
        }
    }

    @Test
    fun migrate9To10AddsBloodOxygenTries() {
        helper.createDatabase(DB, 9).use { db ->
            db.execSQL("INSERT INTO spo2_samples (tsMs, percent, context, confirmation) VALUES (1, 96, 'SLEEP', 0)")
        }
        helper.runMigrationsAndValidate(DB, 10, true, HeartlineDatabase.MIGRATION_9_10).use { db ->
            db.execSQL("INSERT INTO spo2_attempts (tsMs, outcome, percent, retryAtMs) VALUES (2, 'MOVING', NULL, 600002)")
            db.query("SELECT COUNT(*) FROM spo2_samples").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate10To11MarksNoOldOxygenReadingLowConfidence() {
        helper.createDatabase(DB, 10).use { db ->
            db.execSQL("INSERT INTO spo2_samples (tsMs, percent, context, confirmation) VALUES (1, 88, 'SLEEP', 0)")
        }
        helper.runMigrationsAndValidate(DB, 11, true, HeartlineDatabase.MIGRATION_10_11).use { db ->
            db.query("SELECT lowConfidence FROM spo2_samples WHERE tsMs = 1").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate11To12AddsStepsToHeartMinutes() {
        helper.createDatabase(DB, 11).use { db ->
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity) VALUES (0, 60, 58, 62, NULL, 1, 'REST')")
        }
        helper.runMigrationsAndValidate(DB, 12, true, HeartlineDatabase.MIGRATION_11_12).use { db ->
            // Older minutes have no step count: unknown, not zero.
            db.query("SELECT steps FROM hr_minutes WHERE minuteStartMs = 0").use { c ->
                c.moveToFirst()
                assertEquals(true, c.isNull(0))
            }
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity, steps) VALUES (60000, 95, 90, 99, NULL, 0, 'ACTIVE', 42)")
        }
    }

    @Test
    fun migrate12To13AddsStandProbesAndRiseSymptoms() {
        helper.createDatabase(DB, 12).use { db ->
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity, steps) VALUES (0, 60, 58, 62, NULL, 1, 'REST', 0)")
        }
        helper.runMigrationsAndValidate(DB, 13, true, HeartlineDatabase.MIGRATION_12_13).use { db ->
            db.execSQL("INSERT INTO stand_probes (startMs, readingsJson, stepsPerMinute) VALUES (1, '[]', NULL)")
            db.execSQL("INSERT INTO rise_symptoms (startMs, symptoms) VALUES (1, 'DIZZINESS')")
            db.query("SELECT COUNT(*) FROM hr_minutes").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate13To14AddsIndicesAndDeletedRecordsTable() {
        helper.createDatabase(DB, 13).use { db ->
            db.execSQL(
                "INSERT INTO records (id, kind, startedAtMs, durationMs, sampleRateHz, sampleCount, summaryJson, wavePath, note, receivedAtMs) " +
                    "VALUES ('e1', 'ECG', 1000, 30000, 500, 0, '{}', NULL, NULL, 2000)",
            )
            db.execSQL("INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) VALUES ('a1', 'HIGH_HEART_RATE', 1000, 130, 1, 0)")
            db.execSQL("INSERT INTO bp_calibrations (id, createdAtMs, json) VALUES ('c1', 1000, '{}')")
            db.execSQL("INSERT INTO bp_validations (id, readingId, atMs, watchSystolic, watchDiastolic, cuffSystolic, cuffDiastolic) VALUES ('v1', 'e1', 1000, 120, 80, 118, 79)")
        }
        helper.runMigrationsAndValidate(DB, 14, true, HeartlineDatabase.MIGRATION_13_14).use { db ->
            db.execSQL("INSERT INTO deleted_records (id, deletedAtMs) VALUES ('e2', 5000)")
            db.query("SELECT COUNT(*) FROM deleted_records").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM records").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate14To15AddsActivityChangesTable() {
        helper.createDatabase(DB, 14).use { db ->
            db.execSQL("INSERT INTO hr_minutes (minuteStartMs, avgBpm, minBpm, maxBpm, rmssdMs, resting, activity) VALUES (0, 56, 54, 58, NULL, 0, 'SLEEP')")
        }
        helper.runMigrationsAndValidate(DB, 15, true, HeartlineDatabase.MIGRATION_14_15).use { db ->
            db.execSQL("INSERT INTO activity_changes (atMs, activity) VALUES (1000, 'ASLEEP')")
            db.query("SELECT activity FROM activity_changes WHERE atMs = 1000").use { c ->
                c.moveToFirst()
                assertEquals("ASLEEP", c.getString(0))
            }
            db.query("SELECT COUNT(*) FROM hr_minutes").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun migrate15To16AddsSleepEpochsAndStagesTables() {
        helper.createDatabase(DB, 15).use { db ->
            db.execSQL("INSERT INTO activity_changes (atMs, activity) VALUES (1000, 'ASLEEP')")
        }
        helper.runMigrationsAndValidate(DB, 16, true, HeartlineDatabase.MIGRATION_15_16).use { db ->
            db.execSQL(
                "INSERT INTO sleep_epochs (epochStartMs, nMot, enmoMean, enmoStd, enmoP90, enmoMax, vmStd, madVm, " +
                    "axisStdSum, anglezMean, anglezStd, nHr, hrMean, hrStd, hrMin, hrMax, hrRmssdProxy) " +
                    "VALUES (30000, 600, 0.01, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 30, 56.0, NULL, NULL, NULL, NULL)",
            )
            db.execSQL(
                "INSERT INTO sleep_stages (epochStartMs, sleepDay, stage, wakeProb, lightProb, deepProb, remProb) " +
                    "VALUES (30000, 20000, 'DEEP', 0.05, 0.15, 0.75, 0.05)",
            )
            db.query("SELECT activity FROM activity_changes WHERE atMs = 1000").use { c ->
                c.moveToFirst()
                assertEquals("ASLEEP", c.getString(0))
            }
            db.query("SELECT stage FROM sleep_stages WHERE sleepDay = 20000").use { c ->
                c.moveToFirst()
                assertEquals("DEEP", c.getString(0))
            }
        }
    }

    @Test
    fun migrate16To17AddsAlertDeliveryAndBpColumns() {
        helper.createDatabase(DB, 16).use { db ->
            db.execSQL(
                "INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) " +
                    "VALUES ('a1', 'HIGH_HEART_RATE', 5000, 145, 3, 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 17, true, HeartlineDatabase.MIGRATION_16_17).use { db ->
            db.query(
                "SELECT id, bpRecordId, bpSystolic, bpDiastolic, watchPosted, phonePosted, pendingSinceMs " +
                    "FROM alerts WHERE id = 'a1'",
            ).use { c ->
                c.moveToFirst()
                assertEquals("a1", c.getString(0))
                assertEquals(true, c.isNull(1))
                assertEquals(true, c.isNull(2))
                assertEquals(true, c.isNull(3))
                assertEquals(true, c.isNull(4))
                assertEquals(true, c.isNull(5))
                assertEquals(true, c.isNull(6))
            }
            db.execSQL(
                "INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read, bpRecordId, bpSystolic, bpDiastolic, " +
                    "watchPosted, phonePosted, pendingSinceMs) " +
                    "VALUES ('bp-r1', 'HIGH_HEART_RATE', 6000, NULL, 0, 0, 'r1', 186, 106, 0, 1, 6000)",
            )
            db.query("SELECT bpRecordId, bpSystolic, bpDiastolic, watchPosted, phonePosted, pendingSinceMs FROM alerts WHERE id = 'bp-r1'").use { c ->
                c.moveToFirst()
                assertEquals("r1", c.getString(0))
                assertEquals(186, c.getInt(1))
                assertEquals(106, c.getInt(2))
                assertEquals(0, c.getInt(3))
                assertEquals(1, c.getInt(4))
                assertEquals(6000L, c.getLong(5))
            }
        }
    }

    @Test
    fun migrate17To18StartsWithNoContacts() {
        helper.createDatabase(DB, 17).use { db ->
            db.execSQL(
                "INSERT INTO records (id, kind, startedAtMs, durationMs, sampleRateHz, sampleCount, summaryJson, wavePath, note, receivedAtMs) " +
                    "VALUES ('r1', 'ECG', 1000, 30000, 500, 0, '{}', NULL, NULL, 2000)",
            )
            db.execSQL(
                "INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read, bpRecordId, bpSystolic, bpDiastolic, watchPosted, phonePosted, pendingSinceMs) " +
                    "VALUES ('a1', 'HIGH_HEART_RATE', 5000, 140, 2, 0, NULL, NULL, NULL, 1, 1, NULL)",
            )
            db.execSQL(
                "INSERT INTO sleep_epochs (epochStartMs, nMot, enmoMean, enmoStd, enmoP90, enmoMax, vmStd, madVm, " +
                    "axisStdSum, anglezMean, anglezStd, nHr, hrMean, hrStd, hrMin, hrMax, hrRmssdProxy) " +
                    "VALUES (30000, 600, 0.01, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 30, 56.0, NULL, NULL, NULL, NULL)",
            )
            db.execSQL(
                "INSERT INTO sleep_stages (epochStartMs, sleepDay, stage, wakeProb, lightProb, deepProb, remProb) " +
                    "VALUES (30000, 20000, 'DEEP', 0.05, 0.15, 0.75, 0.05)",
            )
        }
        helper.runMigrationsAndValidate(DB, 18, true, HeartlineDatabase.MIGRATION_17_18).use { db ->
            listOf("emergency_contacts", "emergency_events", "emergency_delivery").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table").use { c ->
                    c.moveToFirst()
                    assertEquals(0, c.getInt(0))
                }
            }
            listOf("records", "alerts", "sleep_epochs", "sleep_stages").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table").use { c ->
                    c.moveToFirst()
                    assertEquals(1, c.getInt(0))
                }
            }
            db.execSQL("INSERT INTO emergency_contacts (id, payload) VALUES (1, X'0102')")
            db.execSQL(
                "INSERT INTO emergency_events (id, at, signals, phase, revision, due, boot, origin) " +
                    "VALUES ('ev1', 1000, '[]', 'Cancelled', 'rev1', 0, 1, 'Health alert')",
            )
            db.execSQL(
                "INSERT INTO emergency_delivery (event, person, part, status) VALUES ('ev1', 'c1', 0, 'Sent')",
            )
            db.query("SELECT status FROM emergency_delivery WHERE event = 'ev1'").use { c ->
                c.moveToFirst()
                assertEquals("Sent", c.getString(0))
            }
        }
    }

    @Test
    fun migrate16To18PreservesDataAcrossChain() {
        helper.createDatabase(DB, 16).use { db ->
            db.execSQL(
                "INSERT INTO records (id, kind, startedAtMs, durationMs, sampleRateHz, sampleCount, summaryJson, wavePath, note, receivedAtMs) " +
                    "VALUES ('r16', 'BLOOD_PRESSURE', 1000, 30000, 100, 0, '{}', NULL, NULL, 2000)",
            )
            db.execSQL(
                "INSERT INTO alerts (id, kind, atMs, bpm, windowCount, read) VALUES ('a16', 'HIGH_HEART_RATE', 5000, 145, 3, 0)",
            )
            db.execSQL(
                "INSERT INTO sleep_stages (epochStartMs, sleepDay, stage, wakeProb, lightProb, deepProb, remProb) " +
                    "VALUES (60000, 20001, 'REM', 0.05, 0.10, 0.10, 0.75)",
            )
        }
        helper.runMigrationsAndValidate(
            DB,
            18,
            true,
            HeartlineDatabase.MIGRATION_16_17,
            HeartlineDatabase.MIGRATION_17_18,
        ).use { db ->
            db.query("SELECT COUNT(*) FROM records WHERE id = 'r16'").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
            db.query("SELECT bpRecordId FROM alerts WHERE id = 'a16'").use { c ->
                c.moveToFirst()
                assertEquals(true, c.isNull(0))
            }
            db.query("SELECT stage FROM sleep_stages WHERE sleepDay = 20001").use { c ->
                c.moveToFirst()
                assertEquals("REM", c.getString(0))
            }
            db.query("SELECT COUNT(*) FROM emergency_events").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        }
    }

    private companion object {
        const val DB = "migration-test.db"

        // Upstream SupportSQLiteDriver.open() splits file paths only on '/', failing on Windows when
        // Room MigrationTestHelper passes context.getDatabasePath(...).absolutePath with '\'.
        fun windowsSafeOpenFactory(): SupportSQLiteOpenHelper.Factory {
            val delegate = FrameworkSQLiteOpenHelperFactory()
            return object : SupportSQLiteOpenHelper.Factory {
                override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
                    val helper = delegate.create(configuration)
                    if (File.separatorChar == '/') return helper
                    return object : SupportSQLiteOpenHelper by helper {
                        override val databaseName: String?
                            get() = helper.databaseName?.let { configuration.context.getDatabasePath(it).absolutePath }
                    }
                }
            }
        }
    }
}
