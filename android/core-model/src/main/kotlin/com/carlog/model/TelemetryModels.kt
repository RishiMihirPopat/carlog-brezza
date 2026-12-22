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
