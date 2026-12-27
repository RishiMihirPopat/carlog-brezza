package com.carlog.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        VehicleEntity::class,
        TripEntity::class,
        SampleEntity::class,
        GpsPointEntity::class,
        ImuSampleEntity::class,
        EventEntity::class,
        TripStatsEntity::class,
        HealthSnapshotEntity::class,
        DtcLogEntity::class,
        FillupEntity::class,
        OdometerReadingEntity::class,
        MaintenanceEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class CarLogDatabase : RoomDatabase() {
    abstract fun dao(): CarLogDao

    companion object {
        const val DB_NAME = "carlog_brezza.db"

        /**
         * v1 -> v2: Adds foreign keys (ON DELETE CASCADE) on child tables (`health_snapshots`,
         * `dtc_log`, `fillups`, `odometer_readings`, `maintenance`) and indexes on
         * `health_snapshots(tripId)` and `maintenance(vehicleId)` while preserving all user data.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. health_snapshots
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `health_snapshots_new` (
                        `id` TEXT NOT NULL,
                        `vehicleId` TEXT NOT NULL,
                        `tripId` TEXT,
                        `t` TEXT NOT NULL,
                        `metric` TEXT NOT NULL,
                        `value` REAL NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vehicleId`) REFERENCES `vehicles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`tripId`) REFERENCES `trips`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `health_snapshots_new` (`id`, `vehicleId`, `tripId`, `t`, `metric`, `value`, `createdAt`, `updatedAt`)
                    SELECT `id`, `vehicleId`,
                           CASE WHEN `tripId` IS NOT NULL AND EXISTS(SELECT 1 FROM `trips` WHERE `trips`.`id` = `health_snapshots`.`tripId`)
                                THEN `tripId` ELSE NULL END,
                           `t`, `metric`, `value`, `createdAt`, `updatedAt`
                    FROM `health_snapshots`
                    WHERE EXISTS(SELECT 1 FROM `vehicles` WHERE `vehicles`.`id` = `health_snapshots`.`vehicleId`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `health_snapshots`")
                db.execSQL("ALTER TABLE `health_snapshots_new` RENAME TO `health_snapshots`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_health_snapshots_vehicleId_metric_t` ON `health_snapshots` (`vehicleId`, `metric`, `t`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_health_snapshots_tripId` ON `health_snapshots` (`tripId`)")

                // 2. dtc_log
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `dtc_log_new` (
                        `id` TEXT NOT NULL,
                        `vehicleId` TEXT NOT NULL,
                        `code` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `firstSeen` TEXT NOT NULL,
                        `lastSeen` TEXT NOT NULL,
                        `clearedAt` TEXT,
                        `description` TEXT NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vehicleId`) REFERENCES `vehicles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `dtc_log_new` (`id`, `vehicleId`, `code`, `kind`, `firstSeen`, `lastSeen`, `clearedAt`, `description`, `createdAt`, `updatedAt`)
                    SELECT `id`, `vehicleId`, `code`, `kind`, `firstSeen`, `lastSeen`, `clearedAt`, `description`, `createdAt`, `updatedAt`
                    FROM `dtc_log`
                    WHERE EXISTS(SELECT 1 FROM `vehicles` WHERE `vehicles`.`id` = `dtc_log`.`vehicleId`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `dtc_log`")
                db.execSQL("ALTER TABLE `dtc_log_new` RENAME TO `dtc_log`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_dtc_log_vehicleId_code_kind` ON `dtc_log` (`vehicleId`, `code`, `kind`)")

                // 3. fillups
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `fillups_new` (
                        `id` TEXT NOT NULL,
                        `vehicleId` TEXT NOT NULL,
                        `t` TEXT NOT NULL,
                        `odometerKm` REAL,
                        `odometerSource` TEXT NOT NULL,
                        `litres` REAL NOT NULL,
                        `amountInr` REAL NOT NULL,
                        `pricePerLitre` REAL NOT NULL,
                        `fullTank` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `merchant` TEXT,
                        `notes` TEXT,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vehicleId`) REFERENCES `vehicles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `fillups_new` (`id`, `vehicleId`, `t`, `odometerKm`, `odometerSource`, `litres`, `amountInr`, `pricePerLitre`, `fullTank`, `status`, `source`, `merchant`, `notes`, `createdAt`, `updatedAt`)
                    SELECT `id`, `vehicleId`, `t`, `odometerKm`, `odometerSource`, `litres`, `amountInr`, `pricePerLitre`, `fullTank`, `status`, `source`, `merchant`, `notes`, `createdAt`, `updatedAt`
                    FROM `fillups`
                    WHERE EXISTS(SELECT 1 FROM `vehicles` WHERE `vehicles`.`id` = `fillups`.`vehicleId`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `fillups`")
                db.execSQL("ALTER TABLE `fillups_new` RENAME TO `fillups`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fillups_vehicleId_t` ON `fillups` (`vehicleId`, `t`)")

                // 4. odometer_readings
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `odometer_readings_new` (
                        `id` TEXT NOT NULL,
                        `vehicleId` TEXT NOT NULL,
                        `t` TEXT NOT NULL,
                        `odometerKm` REAL NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vehicleId`) REFERENCES `vehicles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `odometer_readings_new` (`id`, `vehicleId`, `t`, `odometerKm`, `createdAt`, `updatedAt`)
                    SELECT `id`, `vehicleId`, `t`, `odometerKm`, `createdAt`, `updatedAt`
                    FROM `odometer_readings`
                    WHERE EXISTS(SELECT 1 FROM `vehicles` WHERE `vehicles`.`id` = `odometer_readings`.`vehicleId`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `odometer_readings`")
                db.execSQL("ALTER TABLE `odometer_readings_new` RENAME TO `odometer_readings`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_odometer_readings_vehicleId_t` ON `odometer_readings` (`vehicleId`, `t`)")

                // 5. maintenance
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `maintenance_new` (
                        `id` TEXT NOT NULL,
                        `vehicleId` TEXT NOT NULL,
                        `item` TEXT NOT NULL,
                        `intervalKm` REAL,
                        `intervalDays` INTEGER,
                        `lastDoneKm` REAL,
                        `lastDoneAt` TEXT,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vehicleId`) REFERENCES `vehicles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `maintenance_new` (`id`, `vehicleId`, `item`, `intervalKm`, `intervalDays`, `lastDoneKm`, `lastDoneAt`, `createdAt`, `updatedAt`)
                    SELECT `id`, `vehicleId`, `item`, `intervalKm`, `intervalDays`, `lastDoneKm`, `lastDoneAt`, `createdAt`, `updatedAt`
                    FROM `maintenance`
                    WHERE EXISTS(SELECT 1 FROM `vehicles` WHERE `vehicles`.`id` = `maintenance`.`vehicleId`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `maintenance`")
                db.execSQL("ALTER TABLE `maintenance_new` RENAME TO `maintenance`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_maintenance_vehicleId` ON `maintenance` (`vehicleId`)")
            }
        }

        @Volatile
        private var instance: CarLogDatabase? = null

        fun getInstance(context: Context): CarLogDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CarLogDatabase::class.java,
                    DB_NAME,
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}
