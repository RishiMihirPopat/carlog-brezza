package com.carlog.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface CarLogDao {
    // --- Vehicles ---
    @Query("SELECT * FROM vehicles LIMIT 1")
    suspend fun getDefaultVehicle(): VehicleEntity?

    @Upsert
    suspend fun upsertVehicle(v: VehicleEntity)

    // --- Trips ---
    // CRITICAL: Must use @Upsert (INSERT OR ABORT + UPDATE), never OnConflictStrategy.REPLACE,
    // because REPLACE performs DELETE + INSERT and triggers ON DELETE CASCADE on child tables
    // (samples, gps_points, imu_samples, events, trip_stats).
    @Upsert
    suspend fun upsertTrip(trip: TripEntity)

    @Query("SELECT * FROM trips ORDER BY startedAt DESC")
    fun observeTripsDesc(): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips ORDER BY startedAt ASC")
    suspend fun getTripsAsc(): List<TripEntity>

    @Query("SELECT * FROM trips ORDER BY startedAt DESC LIMIT 1")
    suspend fun getLatestTrip(): TripEntity?

    @Query("SELECT * FROM trips WHERE id = :tripId LIMIT 1")
    suspend fun getTrip(tripId: String): TripEntity?

    @Query("SELECT * FROM trips WHERE id = :tripId LIMIT 1")
    fun observeTrip(tripId: String): Flow<TripEntity?>

    // --- Telemetry Samples / GPS / IMU ---
    @Insert
    suspend fun insertSamples(rows: List<SampleEntity>)

    @Query("SELECT * FROM samples WHERE tripId = :tripId ORDER BY t ASC")
    suspend fun getSamplesForTrip(tripId: String): List<SampleEntity>

    @Query("SELECT MAX(t) FROM samples WHERE tripId = :tripId")
    suspend fun getMaxSampleTimeForTrip(tripId: String): Double?

    @Query("SELECT COUNT(*) FROM samples WHERE tripId = :tripId")
    suspend fun getSampleCountForTrip(tripId: String): Int

    @Insert
    suspend fun insertGpsPoints(rows: List<GpsPointEntity>)

    @Query("SELECT * FROM gps_points WHERE tripId = :tripId ORDER BY t ASC")
    suspend fun getGpsForTrip(tripId: String): List<GpsPointEntity>

    @Query("SELECT MAX(t) FROM gps_points WHERE tripId = :tripId")
    suspend fun getMaxGpsTimeForTrip(tripId: String): Double?

    @Query("SELECT COUNT(*) FROM gps_points WHERE tripId = :tripId")
    suspend fun getGpsCountForTrip(tripId: String): Int

    @Insert
    suspend fun insertImuSamples(rows: List<ImuSampleEntity>)

    @Query("SELECT * FROM imu_samples WHERE tripId = :tripId ORDER BY t ASC")
    suspend fun getImuForTrip(tripId: String): List<ImuSampleEntity>

    // --- Events & Stats ---
    @Query("DELETE FROM events WHERE tripId = :tripId")
    suspend fun deleteEventsForTrip(tripId: String)

    @Upsert
    suspend fun insertEvents(events: List<EventEntity>)

    @Query("SELECT * FROM events WHERE tripId = :tripId ORDER BY tStart ASC")
    suspend fun getEventsForTrip(tripId: String): List<EventEntity>

    @Query("SELECT * FROM events WHERE tripId = :tripId ORDER BY tStart ASC")
    fun observeEventsForTrip(tripId: String): Flow<List<EventEntity>>

    @Upsert
    suspend fun upsertTripStats(stats: TripStatsEntity)

    @Query("SELECT * FROM trip_stats WHERE tripId = :tripId LIMIT 1")
    suspend fun getTripStats(tripId: String): TripStatsEntity?

    @Query("SELECT * FROM trip_stats WHERE tripId = :tripId LIMIT 1")
    fun observeTripStats(tripId: String): Flow<TripStatsEntity?>

    @Query("SELECT * FROM trip_stats")
    suspend fun getAllTripStats(): List<TripStatsEntity>

    @Query("SELECT * FROM trip_stats")
    fun observeAllTripStats(): Flow<List<TripStatsEntity>>

    // --- Health & DTCs ---
    @Query("DELETE FROM health_snapshots WHERE tripId = :tripId")
    suspend fun deleteHealthForTrip(tripId: String)

    @Upsert
    suspend fun insertHealthSnapshots(rows: List<HealthSnapshotEntity>)

    @Query("SELECT * FROM health_snapshots ORDER BY t ASC")
    fun observeHealthSnapshotsAsc(): Flow<List<HealthSnapshotEntity>>

    @Query("SELECT * FROM health_snapshots ORDER BY t ASC")
    suspend fun getHealthSnapshotsAsc(): List<HealthSnapshotEntity>

    @Query("SELECT * FROM health_snapshots WHERE tripId = :tripId")
    suspend fun getHealthForTrip(tripId: String): List<HealthSnapshotEntity>

    @Query("SELECT * FROM dtc_log ORDER BY lastSeen DESC")
    fun observeDtcs(): Flow<List<DtcLogEntity>>

    @Query("SELECT * FROM dtc_log WHERE code = :code AND kind = :kind AND clearedAt IS NULL LIMIT 1")
    suspend fun findActiveDtc(code: String, kind: String): DtcLogEntity?

    @Upsert
    suspend fun upsertDtc(dtc: DtcLogEntity)

    @Query("UPDATE dtc_log SET clearedAt = :clearedAt, updatedAt = :clearedAt WHERE clearedAt IS NULL")
    suspend fun markAllDtcsCleared(clearedAt: String): Int

    // --- Fillups & Odometer ---
    @Query("SELECT * FROM fillups ORDER BY t DESC")
    fun observeFillupsDesc(): Flow<List<FillupEntity>>

    @Query("SELECT * FROM fillups ORDER BY t ASC")
    suspend fun getFillupsAsc(): List<FillupEntity>

    @Query("SELECT * FROM fillups WHERE id = :id LIMIT 1")
    suspend fun getFillup(id: String): FillupEntity?

    @Upsert
    suspend fun upsertFillup(f: FillupEntity)

    @Query("DELETE FROM fillups WHERE id = :id")
    suspend fun deleteFillup(id: String)

    @Upsert
    suspend fun insertOdometerReading(o: OdometerReadingEntity)

    @Query("SELECT * FROM odometer_readings ORDER BY t ASC")
    suspend fun getOdometerReadingsAsc(): List<OdometerReadingEntity>

    @Query("SELECT * FROM odometer_readings ORDER BY t DESC")
    fun observeOdometerReadingsDesc(): Flow<List<OdometerReadingEntity>>

    // --- Maintenance ---
    @Query("SELECT * FROM maintenance ORDER BY item ASC")
    fun observeMaintenance(): Flow<List<MaintenanceEntity>>

    @Query("SELECT * FROM maintenance ORDER BY item ASC")
    suspend fun getMaintenance(): List<MaintenanceEntity>

    @Upsert
    suspend fun upsertMaintenance(m: MaintenanceEntity)

    @RawQuery
    suspend fun checkpoint(query: SupportSQLiteQuery): Int
}
