// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RecordEntity::class,
        DeletedRecordEntity::class,
        HrMinuteEntity::class,
        AlertEntity::class,
        Spo2SampleEntity::class,
        TempSampleEntity::class,
        StressSampleEntity::class,
        BpCalibrationEntity::class,
        BpValidationEntity::class,
        Spo2AttemptEntity::class,
        StandProbeEntity::class,
        RiseSymptomsEntity::class,
        ActivityChangeEntity::class,
        SleepEpochEntity::class,
        SleepStageEntity::class,
        EmergencyDirectoryEntity::class,
        EmergencyEpisodeEntity::class,
        EmergencyReceiptEntity::class,
    ],
    version = 18,
    exportSchema = true,
)
abstract class HeartlineDatabase : RoomDatabase() {
    internal abstract fun records(): RecordDao

    internal abstract fun heart(): HeartDao

    internal abstract fun bp(): BpDao

    internal abstract fun emergency(): EmergencyDao

    companion object {
        /** v2 (P5): heart-rate minutes and heart alerts. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hr_minutes` (`minuteStartMs` INTEGER NOT NULL, `avgBpm` INTEGER NOT NULL, " +
                        "`minBpm` INTEGER NOT NULL, `maxBpm` INTEGER NOT NULL, `rmssdMs` REAL, `resting` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`minuteStartMs`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `alerts` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `atMs` INTEGER NOT NULL, " +
                        "`bpm` INTEGER, `windowCount` INTEGER NOT NULL, `read` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }

        /** v3 (P6): blood-pressure calibrations. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bp_calibrations` (`id` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, " +
                        "`json` TEXT NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }

        /** v4 (R7): watch-vs-cuff validation pairs. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bp_validations` (`id` TEXT NOT NULL, `readingId` TEXT NOT NULL, `atMs` INTEGER NOT NULL, " +
                        "`watchSystolic` INTEGER NOT NULL, `watchDiastolic` INTEGER NOT NULL, `cuffSystolic` INTEGER NOT NULL, " +
                        "`cuffDiastolic` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }

        /** v5: what the wearer was doing in each heart-rate minute; an alert's limit and context. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `hr_minutes` ADD COLUMN `activity` TEXT NOT NULL DEFAULT 'REST'")
                db.execSQL("UPDATE `hr_minutes` SET `activity` = 'ACTIVE' WHERE `resting` = 0")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `threshold` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `context` TEXT")
            }
        }

        /** v6: an alert's personal normal, and trend notices. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `normal` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `trend` TEXT")
            }
        }

        /** v7: background blood oxygen and skin temperature. */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `spo2_samples` (`tsMs` INTEGER NOT NULL, `percent` INTEGER NOT NULL, `context` TEXT NOT NULL, " +
                        "`confirmation` INTEGER NOT NULL, PRIMARY KEY(`tsMs`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `skin_temp_samples` (`tsMs` INTEGER NOT NULL, `skinC` REAL NOT NULL, `ambientC` REAL, " +
                        "`context` TEXT NOT NULL, `counted` INTEGER NOT NULL, PRIMARY KEY(`tsMs`))",
                )
            }
        }

        /** v8: background stress, and the kind and value of vital notices in the alert list. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `stress_samples` (`tsMs` INTEGER NOT NULL, `rmssdMs` REAL NOT NULL, `bpm` INTEGER NOT NULL, " +
                        "`score` INTEGER, `context` TEXT NOT NULL, PRIMARY KEY(`tsMs`))",
                )
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `vital` TEXT")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `value` REAL")
            }
        }

        /** v9: the watch app version that sent each alert. */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `watchVersion` TEXT")
            }
        }

        /** v10: every background SpO2 try and how it ended. */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `spo2_attempts` (`tsMs` INTEGER NOT NULL, `outcome` TEXT NOT NULL, `percent` INTEGER, " +
                        "`retryAtMs` INTEGER, PRIMARY KEY(`tsMs`))",
                )
            }
        }

        /** v11: a blood oxygen reading whose pulse didn't match the wrist's is kept, marked. */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spo2_samples` ADD COLUMN `lowConfidence` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v12: steps in each heart-rate minute, to tell getting up from brisk walking (POSTURAL_RISE.md). */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `hr_minutes` ADD COLUMN `steps` INTEGER")
            }
        }

        /** v13: the watch's measurements right after getting up, and how the wearer felt at each rise. */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `stand_probes` (`startMs` INTEGER NOT NULL, `readingsJson` TEXT NOT NULL, " +
                        "`stepsPerMinute` INTEGER, PRIMARY KEY(`startMs`))",
                )
                db.execSQL("CREATE TABLE IF NOT EXISTS `rise_symptoms` (`startMs` INTEGER NOT NULL, `symptoms` TEXT NOT NULL, PRIMARY KEY(`startMs`))")
            }
        }

        /** v14: query indices for records/alerts/BP tables, and delete tombstones for offline watch sync. */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_startedAtMs` ON `records` (`startedAtMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alerts_atMs` ON `alerts` (`atMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alerts_trend_atMs` ON `alerts` (`trend`, `atMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bp_calibrations_createdAtMs` ON `bp_calibrations` (`createdAtMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bp_validations_atMs` ON `bp_validations` (`atMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bp_validations_readingId` ON `bp_validations` (`readingId`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `deleted_records` (`id` TEXT NOT NULL, `deletedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            }
        }

        /** v15: exact watch activity transitions (ASLEEP/PASSIVE/EXERCISE) for sleep tracking. */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `activity_changes` (`atMs` INTEGER NOT NULL, `activity` TEXT NOT NULL, PRIMARY KEY(`atMs`))")
            }
        }

        /** v16: 30-second motion/HR sleep epochs and 4-class sleep stage predictions. */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sleep_epochs` (`epochStartMs` INTEGER NOT NULL, `nMot` INTEGER NOT NULL, " +
                        "`enmoMean` REAL, `enmoStd` REAL, `enmoP90` REAL, `enmoMax` REAL, `vmStd` REAL, `madVm` REAL, " +
                        "`axisStdSum` REAL, `anglezMean` REAL, `anglezStd` REAL, `nHr` INTEGER NOT NULL, `hrMean` REAL, " +
                        "`hrStd` REAL, `hrMin` REAL, `hrMax` REAL, `hrRmssdProxy` REAL, PRIMARY KEY(`epochStartMs`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sleep_stages` (`epochStartMs` INTEGER NOT NULL, `sleepDay` INTEGER NOT NULL, " +
                        "`stage` TEXT NOT NULL, `wakeProb` REAL NOT NULL, `lightProb` REAL NOT NULL, `deepProb` REAL NOT NULL, " +
                        "`remProb` REAL NOT NULL, PRIMARY KEY(`epochStartMs`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sleep_stages_sleepDay_epochStartMs` ON `sleep_stages` (`sleepDay`, `epochStartMs`)")
            }
        }

        /** v17: BP context and cross-device delivery/receipt state on alerts. */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `bpRecordId` TEXT")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `bpSystolic` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `bpDiastolic` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `watchPosted` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `phonePosted` INTEGER")
                db.execSQL("ALTER TABLE `alerts` ADD COLUMN `pendingSinceMs` INTEGER")
            }
        }

        /** v18: opt-in trusted contact alerts directory, events, and per-segment delivery receipts. */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `emergency_contacts` (`id` INTEGER NOT NULL, `payload` BLOB NOT NULL, PRIMARY KEY(`id`))")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `emergency_events` (`id` TEXT NOT NULL, `at` INTEGER NOT NULL, " +
                        "`signals` TEXT NOT NULL, `phase` TEXT NOT NULL, `revision` TEXT NOT NULL, " +
                        "`due` INTEGER NOT NULL, `boot` INTEGER NOT NULL, `origin` TEXT NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `emergency_delivery` (`event` TEXT NOT NULL, `person` TEXT NOT NULL, " +
                        "`part` INTEGER NOT NULL, `status` TEXT NOT NULL, PRIMARY KEY(`event`, `person`, `part`))",
                )
            }
        }

        fun create(context: Context): HeartlineDatabase =
            Room.databaseBuilder(context, HeartlineDatabase::class.java, "heartline.db")
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                    MIGRATION_13_14,
                    MIGRATION_14_15,
                    MIGRATION_15_16,
                    MIGRATION_16_17,
                    MIGRATION_17_18,
                )
                .build()

        fun inMemory(context: Context): HeartlineDatabase =
            Room.inMemoryDatabaseBuilder(context, HeartlineDatabase::class.java).allowMainThreadQueries().build()
    }
}
