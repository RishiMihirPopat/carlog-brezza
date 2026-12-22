package com.carlog.model

import kotlinx.serialization.Serializable

@Serializable
data class HealthAlert(
    val metric: String,
    val label: String,
    val severity: String, // warning | critical
    val latest: Double,
    val baselineMedian: Double?,
    val robustZ: Double?,
    val message: String,
)

@Serializable
data class HealthMetricTrend(
    val metric: String,
    val label: String,
    val unit: String,
    val count: Int,
    val latest: Double,
    val baselineMedian: Double?,
    val robustZ: Double?,
    val recentHistory: List<Double>,
)

@Serializable
data class FillupRecord(
    val id: String,
    val vehicleId: String,
    val timestampIso: String,
    val odometerKm: Double?,
    val odometerSource: String, // entered | estimated
    val litres: Double,
    val amountInr: Double,
    val pricePerLitre: Double,
    val fullTank: Boolean,
    val status: String, // pending | confirmed
    val source: String, // manual | upi_notification | fuel_level
    val merchant: String? = null,
    val notes: String? = null,
)

@Serializable
data class MaintenanceStatusItem(
    val id: String,
    val item: String,
    val intervalKm: Double?,
    val intervalDays: Int?,
    val lastDoneKm: Double?,
    val lastDoneAtIso: String?,
    val kmRemaining: Double?,
    val daysRemaining: Int?,
    val status: String, // overdue | due_soon | ok | unknown
)
