package com.carlog.app.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "vehicles")
data class VehicleEntity(
    @PrimaryKey val id: String,
    val name: String,
    val calibrationId: String?,
    val fuel: String,
    val transmission: String,
    val engineCc: Int,
    val tankLitres: Double,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "trips",
    foreignKeys = [ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"])],
    indices = [Index(value = ["vehicleId", "startedAt"])],
)
data class TripEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val startedAt: String,
    val endedAt: String?,
    val status: String, // active | complete | interrupted
    val distanceKm: Double?,
    val fuelLEst: Double?,
    val fuelMethod: String?,
    val odoStartEst: Double?,
    val driveType: String?,
    val terrainTag: String?,
    val ecoScore: Double?,
    val cruiseDistanceKm: Double?,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "samples",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["tripId", "t"]), Index(value = ["tripId", "pid"])],
)
data class SampleEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val tripId: String,
    val t: Double,
    val pid: String,
    val value: Double,
)

@Entity(
    tableName = "gps_points",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["tripId", "t"])],
)
data class GpsPointEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val tripId: String,
    val t: Double,
    val lat: Double,
    val lon: Double,
    val speedMps: Double?,
    val altitudeM: Double?,
    val accuracyM: Float?,
)

@Entity(
    tableName = "imu_samples",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["tripId", "t"])],
)
data class ImuSampleEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val tripId: String,
    val t: Double,
    val linAx: Float,
    val linAy: Float,
    val linAz: Float,
    val gravX: Float,
    val gravY: Float,
    val gravZ: Float,
    val gyroNormRadS: Float,
)

@Entity(
    tableName = "events",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["tripId"])],
)
data class EventEntity(
    @PrimaryKey val id: String,
    val tripId: String,
    val tStart: Double,
    val tEnd: Double,
    val type: String,
    val severity: Double,
    val detailsJson: String,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "trip_stats",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
)
data class TripStatsEntity(
    @PrimaryKey val tripId: String,
    val statsJson: String,
    val algoVersion: Int,
    val updatedAt: String,
)

@Entity(
    tableName = "health_snapshots",
    foreignKeys = [
        ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [
        Index(value = ["vehicleId", "metric", "t"]),
        Index(value = ["tripId"]),
    ],
)
data class HealthSnapshotEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val tripId: String?,
    val t: String,
    val metric: String,
    val value: Double,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "dtc_log",
    foreignKeys = [
        ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["vehicleId", "code", "kind"])],
)
data class DtcLogEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val code: String,
    val kind: String,
    val firstSeen: String,
    val lastSeen: String,
    val clearedAt: String?,
    val description: String,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "fillups",
    foreignKeys = [
        ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["vehicleId", "t"])],
)
data class FillupEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val t: String,
    val odometerKm: Double?,
    val odometerSource: String,
    val litres: Double,
    val amountInr: Double,
    val pricePerLitre: Double,
    val fullTank: Boolean,
    val status: String, // pending | confirmed
    val source: String, // manual | upi_notification | fuel_level
    val merchant: String?,
    val notes: String?,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "odometer_readings",
    foreignKeys = [
        ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["vehicleId", "t"])],
)
data class OdometerReadingEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val t: String,
    val odometerKm: Double,
    val createdAt: String,
    val updatedAt: String,
)

@Entity(
    tableName = "maintenance",
    foreignKeys = [
        ForeignKey(entity = VehicleEntity::class, parentColumns = ["id"], childColumns = ["vehicleId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["vehicleId"])],
)
data class MaintenanceEntity(
    @PrimaryKey val id: String,
    val vehicleId: String,
    val item: String,
    val intervalKm: Double?,
    val intervalDays: Int?,
    val lastDoneKm: Double?,
    val lastDoneAt: String?,
    val createdAt: String,
    val updatedAt: String,
)
