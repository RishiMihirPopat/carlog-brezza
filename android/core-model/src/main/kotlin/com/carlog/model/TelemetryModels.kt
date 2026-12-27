package com.carlog.model

import kotlinx.serialization.Serializable

@Serializable
data class SamplePoint(
    val tSec: Double,
    val pid: String,
    val value: Double,
)

@Serializable
data class GpsSample(
    val tSec: Double,
    val lat: Double,
    val lon: Double,
    val speedMps: Double? = null,
    val altitudeM: Double? = null,
    val accuracyM: Float? = null,
)

@Serializable
data class ImuSample(
    val tSec: Double,
    val linAx: Float,
    val linAy: Float,
    val linAz: Float,
    val gravX: Float,
    val gravY: Float,
    val gravZ: Float,
    val gyroNormRadS: Float = 0f,
)

@Serializable
data class DtcEntry(
    val code: String,
    val kind: String, // stored | pending
    val description: String,
)

@Serializable
data class MonitorStatus(
    val name: String,
    val available: Boolean,
    val complete: Boolean,
)

@Serializable
data class ReadinessReport(
    val milOn: Boolean,
    val dtcCount: Int,
    val compressionIgnition: Boolean,
    val monitors: List<MonitorStatus>,
)

@Serializable
data class RoutePoint(
    val tSec: Double,
    val lat: Double,
    val lon: Double,
    val altitudeM: Double? = null,
    val speedKmh: Double,
    val instantKmPerL: Double? = null,
    val isDfco: Boolean = false,
    val fuelRateLph: Double? = null,
    val rpm: Double? = null,
    val gear: Int? = null,
    val engineLoadPct: Double? = null,
    val boostBar: Double? = null,
    val cumDistanceKm: Double = 0.0,
    val cumFuelLitres: Double = 0.0,
    val runningAvgKmPerL: Double? = null,
)

@Serializable
data class RoutePreviewPoint(
    val lat: Double,
    val lon: Double,
    val speedKmh: Double,
    val instantKmPerL: Double? = null,
)

@Serializable
data class RouteEventPin(
    val type: String,
    val tStart: Double,
    val lat: Double,
    val lon: Double,
    val severity: Double,
    val label: String,
)

@Serializable
data class TripRoutePreview(
    val points: List<RoutePreviewPoint>,
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
    val pointCount: Int,
)

@Serializable
data class TripRouteTrace(
    val points: List<RoutePoint>,
    val eventPins: List<RouteEventPin> = emptyList(),
    val minLat: Double = 0.0,
    val maxLat: Double = 0.0,
    val minLon: Double = 0.0,
    val maxLon: Double = 0.0,
    val hasObdTelemetry: Boolean = false,
)

