package com.carlog.model

import kotlinx.serialization.Serializable

@Serializable
data class DrivingEventRecord(
    val type: String,
    val tStart: Double,
    val tEnd: Double,
    val severity: Double,
    val details: Map<String, String> = emptyMap(),
)

@Serializable
data class ShiftPairSummary(
    val count: Int,
    val avgRpm: Double,
    val avgDurationS: Double,
)

@Serializable
data class TripCoreSummary(
    val durationS: Double,
    val distanceKm: Double,
    val rawObdDistanceKm: Double,
    val distanceSource: String,
    val movingS: Double,
    val idleS: Double,
    val avgSpeedKmh: Double,
    val avgMovingSpeedKmh: Double,
    val maxSpeedKmh: Double,
    val avgRpm: Double,
    val maxRpm: Double,
    val stopCount: Int,
    val stopsPerKm: Double,
    val speedBandsPct: Map<String, Double>,
    val driveType: String,
    val terrainTag: String,
    val elevationGainM: Double,
    val elevationLossM: Double,
    val legCount: Int = 1,
    val pausedS: Double = 0.0,
)

@Serializable
data class BehaviourSkillSummary(
    val eventCounts: Map<String, Int>,
    val luggingS: Double,
    val overRevS: Double,
    val coldAbuseS: Double,
    val coastingPct: Double,
    val hotTurboShutdown: Boolean,
    val torqueBandSweetSpotPct: Double,
    val turboLagZonePct: Double,
    val highRpmZonePct: Double,
    val pedalSteadinessIndex: Double?,
    val ecoScore: Double,
    val ecoPenalties: Map<String, Double>,
)

@Serializable
data class ManualDrivetrainSummary(
    val gearRatiosKmhPer1000Rpm: Map<String, Double>,
    val timeInGearS: Map<String, Double>,
    val timeInGearPct: Map<String, Double>,
    val neutralCoastS: Double,
    val avgUpshiftRpm: Double?,
    val upshiftsByPair: Map<String, ShiftPairSummary>,
    val shiftSmoothnessScore: Double?,
    val luggingByGearS: Map<String, Double>,
    val maxClutchSlipPct: Double,
    val clutchSlipEvents: Int,
    val cruiseActiveS: Double,
    val cruiseDistanceKm: Double,
    val cruiseShareOfHighwayPct: Double,
    val cruiseKmPerL: Double?,
    val manualHighwayKmPerL: Double?,
)

@Serializable
data class DieselFuelAirSummary(
    val fuelLitres: Double,
    val idleFuelLitres: Double,
    val acOnIdleS: Double,
    val acOffIdleS: Double,
    val acExtraFuelLitres: Double,
    val fuelMethod: String,
    val kmPerL: Double?,
    val costInr: Double,
    val costPerKmInr: Double?,
    val loadRpmHours: Double,
    val runningHours: Double,
    val cLoad: Double,
    val cIdle: Double,
    val minLoadedAfr: Double?,
    val smokeRiskSeconds: Double,
)

@Serializable
data class DdisEngineSnapshot(
    val restingBatteryV: Double? = null,
    val crankMinV: Double? = null,
    val chargingVoltageV: Double? = null,
    val voltageBusOffsetV: Double? = null,
    val warmupTo80cS: Double? = null,
    val maxCoolantC: Double? = null,
    val egrFlowRatio: Double? = null,
    val actualEgrPctMedian: Double? = null,
    val vgtSpoolTo50kpaS: Double? = null,
    val boostAtLoadKpa: Double? = null,
    val maxBoostKpa: Double? = null,
    val warmIdleRailStdBar: Double? = null,
    val peakRailBar: Double? = null,
    val warmIdleRpmStd: Double? = null,
    val warmIdleMafGps: Double? = null,
    val pedalTrackMaxErrPct: Double? = null,
) {
    fun toMetricMap(): Map<String, Double> = buildMap {
        restingBatteryV?.let { put("resting_battery_v", it) }
        crankMinV?.let { put("crank_min_v", it) }
        chargingVoltageV?.let { put("charging_voltage_v", it) }
        voltageBusOffsetV?.let { put("voltage_bus_offset_v", it) }
        warmupTo80cS?.let { put("warmup_to_80c_s", it) }
        maxCoolantC?.let { put("max_coolant_c", it) }
        egrFlowRatio?.let { put("egr_flow_ratio", it) }
        actualEgrPctMedian?.let { put("actual_egr_pct", it) }
        vgtSpoolTo50kpaS?.let { put("vgt_spool_to_50kpa_s", it) }
        boostAtLoadKpa?.let { put("boost_at_load_kpa", it) }
        maxBoostKpa?.let { put("max_boost_kpa", it) }
        warmIdleRailStdBar?.let { put("warm_idle_rail_std_bar", it) }
        peakRailBar?.let { put("peak_rail_bar", it) }
        warmIdleRpmStd?.let { put("warm_idle_rpm_std", it) }
        warmIdleMafGps?.let { put("warm_idle_maf_gps", it) }
        pedalTrackMaxErrPct?.let { put("pedal_track_max_err_pct", it) }
    }
}

@Serializable
data class VirtualDynoSummary(
    val pull3rd40To80S: Double? = null,
    val pull4th60To100S: Double? = null,
    val estimatedPeakWheelBhp: Double? = null,
    val estimatedPeakWheelNm: Double? = null,
    val pullsDetected: Int = 0,
)

@Serializable
data class FullTripStats(
    val trip: TripCoreSummary,
    val behaviour: BehaviourSkillSummary,
    val drivetrain: ManualDrivetrainSummary,
    val fuel: DieselFuelAirSummary,
    val engineHealth: DdisEngineSnapshot,
    val virtualDyno: VirtualDynoSummary,
    val distanceCorrectionFactor: Double = 1.0,
    val routePreview: TripRoutePreview? = null,
    val algoVersion: Int = 4,
)
