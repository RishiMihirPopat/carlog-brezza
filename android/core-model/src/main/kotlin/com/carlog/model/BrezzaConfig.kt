package com.carlog.model

import kotlinx.serialization.Serializable

@Serializable
data class BrezzaConfig(
    val vehicleName: String = "Brezza ZDi+",
    val fuel: String = "diesel",
    val transmission: String = "manual",
    val engineCc: Int = 1248,
    val tankLitres: Double = 48.0,
    val roadMassKg: Double = 1285.0,
    val dragAreaCdA: Double = 0.82,
    val rollingResistanceCrr: Double = 0.011,
    val adapterMac: String = "00:1D:A5:68:98:8A",
    val adapterName: String = "OBDII",
    val kwpProtocol: String = "5",
    val endGraceSeconds: Double = 90.0,
    val tripContinuationWindowSeconds: Double = 3600.0,
    val autoConnectEnabled: Boolean = true,
    val upiAutoFillupEnabled: Boolean = true,
    val gpsLoggingEnabled: Boolean = true,
    val mapTileMode: String = "osm_dark",
    val behaviour: BehaviourThresholds = BehaviourThresholds(),
    val fuelSettings: FuelSettings = FuelSettings(),
    val health: HealthThresholds = HealthThresholds(),
)

@Serializable
data class BehaviourThresholds(
    val harshAccelMs2: Double = 2.5,
    val harshBrakeMs2: Double = 3.5,
    val harshCornerMs2: Double = 3.2,
    val overRevRpm: Double = 4000.0,
    val lugRpm: Double = 1400.0,
    val lugLoadPct: Double = 70.0,
    val coldCoolantC: Double = 60.0,
    val coldRpm: Double = 2500.0,
    val coldLoadPct: Double = 70.0,
    val longIdleS: Double = 120.0,
    val turboHotWindowS: Double = 60.0,
    val turboHotLoadPct: Double = 70.0,
)

@Serializable
data class FuelSettings(
    val pricePerLitre: Double = 104.0,
    val currency: String = "INR",
    val cLoadSeed: Double = 0.0036,
    val cIdleSeed: Double = 0.10,
    val dieselDensityGpL: Double = 835.0,
)

@Serializable
data class HealthThresholds(
    val crankDipWarnV: Double = 9.6,
    val chargeMinV: Double = 13.8,
    val chargeMaxV: Double = 14.7,
    val overheatCoolantC: Double = 102.0,
    val warmupTargetC: Double = 80.0,
    val driftZThreshold: Double = 2.5,
    val baselineWindow: Int = 30,
)
