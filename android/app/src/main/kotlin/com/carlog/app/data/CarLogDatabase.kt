package com.carlog.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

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
    version = 1,
    exportSchema = false,
)
abstract class CarLogDatabase : RoomDatabase() {
    abstract fun dao(): CarLogDao

    companion object {
        const val DB_NAME = "carlog_brezza.db"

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
                    .build()
                    .also { instance = it }
            }
    }
}
