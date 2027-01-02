package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.model.BrezzaConfig
import com.carlog.model.SamplePoint
import kotlin.math.abs
import kotlin.math.pow

/**
 * Real-time live dashboard snapshot combining the Brezza's 14 confirmed OBD channels
 * with instant derived diesel & 5-speed manual metrics.
 */
data class LiveTelemetrySnapshot(
    val updatedAtSec: Double = 0.0,
    val isLiveObd: Boolean = false,
    val isDemoMode: Boolean = false,
    // Core dynamics
    val rpm: Double = 0.0,
    val speedKmh: Double = 0.0,
    val engineLoadPct: Double = 0.0,
    val pedalRawPct: Double = 14.9,
    val pedalNormPct: Double = 0.0,
    val pedalTrackErrPct: Double? = null,
    // 5-speed manual & ZDi+ badges
    val estimatedGear: Int = 0, // 0 = N / clutch, 1..5 = gear
    val isCruiseActive: Boolean = false,
    val isLugging: Boolean = false,
    val isColdEngine: Boolean = false,
    val isDfcoCoasting: Boolean = false,
    val isInTorqueSweetSpot: Boolean = false,
    // Turbo, common-rail & diesel breathing
    val mapKpa: Double = 97.0,
    val baroKpa: Double = 97.0,
    val boostKpa: Double = 0.0,
    val boostBar: Double = 0.0,
    val railPressureBar: Double = 0.0,
    val mafGps: Double = 0.0,
    val egrCmdPct: Double = 0.0,
    val actualEgrPct: Double? = null,
    // Instant fuel & AFR
    val instantFuelLph: Double = 0.0,
    val instantKmPerL: Double? = null, // null when stationary or DFCO (use isDfcoCoasting for infinity)
    val liveDieselAfr: Double? = null,
    val isSmokeRisk: Boolean = false,
    // Thermal, electrical & altitude
    val coolantC: Double? = null,
    val iatC: Double? = null,
    val batteryV: Double? = null,
    val ecuVoltageV: Double? = null,
    val busVoltageOffsetV: Double? = null,
    val altitudeM: Double? = null,
    // Running trip accumulators
    val tripDurationS: Double = 0.0,
    val tripDistanceKm: Double = 0.0,
    val tripFuelLitres: Double = 0.0,
    val tripAvgKmPerL: Double? = null,
    // Live GPS fix status & GPS-only mode
    val isLiveGpsOnly: Boolean = false,
    val gpsHasFix: Boolean = false,
    val gpsAccuracyM: Float? = null,
    val gpsPointsCount: Int = 0,
    val gpsLat: Double? = null,
    val gpsLon: Double? = null,
)

/**
 * Stateful, allocation-light real-time telemetry calculator updated on every OBD poll cycle.
 */
class LiveTelemetryAccumulator(
    private val config: BrezzaConfig = BrezzaConfig(),
    private val gearRatios: List<Double> = ManualDrivetrainAndCruiseAnalyzer.BREZZA_SEED_RATIOS,
    private val cLoad: Double = config.fuelSettings.cLoadSeed,
    private val cIdle: Double = config.fuelSettings.cIdleSeed,
) {
    private val latestValues = mutableMapOf<String, Double>()
    private var lastStepT: Double? = null
    private var tripStartT: Double? = null
    private var priorDurationS = 0.0
    private var tripDistKm = 0.0
    private var tripFuelL = 0.0
    private var cruiseHoldStartT: Double? = null
    private var pedalMin = 14.9

    fun resetTrip() {
        lastStepT = null
        tripStartT = null
        priorDurationS = 0.0
        tripDistKm = 0.0
        tripFuelL = 0.0
        cruiseHoldStartT = null
    }

    fun seedTripTotals(priorDistanceKm: Double, priorFuelLitres: Double, priorDurationS: Double) {
        lastStepT = null
        tripStartT = null
        cruiseHoldStartT = null
        tripDistKm = priorDistanceKm.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
        tripFuelL = priorFuelLitres.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
        this.priorDurationS = priorDurationS.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    }

    fun update(
        samples: List<SamplePoint>,
        nowSec: Double,
        isLiveObd: Boolean = true,
        isDemoMode: Boolean = false,
    ): LiveTelemetrySnapshot {
        for (s in samples) {
            latestValues[s.pid] = s.value
        }

        val rpm = (latestValues["rpm"] ?: 0.0).coerceAtLeast(0.0)
        val speed = (latestValues["speed_kmh"] ?: 0.0).coerceAtLeast(0.0)
        val load = (latestValues["engine_load_pct"] ?: 0.0).coerceIn(0.0, 100.0)
        val pedalRaw = latestValues["pedal_pct"] ?: pedalMin
        val pedalE = latestValues["pedal_e_pct"]

        // Track minimum resting pedal at idle for accurate normalization
        if (speed < 1.0 && rpm in 650.0..1050.0 && pedalRaw in 5.0..20.0) {
            pedalMin = minOf(pedalMin, pedalRaw)
        }
        val pedalNorm = (((pedalRaw - pedalMin) / (82.0 - pedalMin)) * 100.0).coerceIn(0.0, 100.0)
        val pedalErr = pedalE?.let { round2(abs(pedalRaw - 2.0 * it)) }

        // Gear estimation against learned 5-speed Brezza ratios
        val gear = estimateInstantGear(speed, rpm)

        // Turbo boost & common-rail pressure
        val baro = latestValues["baro_kpa"] ?: 97.0
        val map = latestValues["map_kpa"] ?: baro
        val boostKpa = (map - baro).coerceAtLeast(-20.0)
        val boostBar = round2(boostKpa / 100.0)
        val railBar = round1((latestValues["rail_pressure_kpa"] ?: 0.0) / 100.0)

        // MAF, EGR command & live actual EGR exhaust displacement %
        val maf = latestValues["maf_gps"] ?: 0.0
        val egrCmd = latestValues["egr_cmd_pct"] ?: 0.0
        val iat = latestValues["iat_c"]
        val coolant = latestValues["coolant_c"]
        val actualEgrPct = computeInstantEgrPct(rpm, map, iat ?: 28.0, maf, egrCmd)

        // Instant fuel rate (L/h), DFCO coasting, instant km/L & live diesel AFR
        val dfco = speed > 15.0 && rpm > 1000.0 && load < 2.0
        val running = rpm > 300.0
        val directRate = latestValues["fuel_rate_lph"]
        val fuelRateLph = when {
            !running -> 0.0
            directRate != null -> directRate.coerceAtLeast(0.0)
            dfco -> 0.0
            else -> (cLoad * (load / 100.0) * rpm + cIdle).coerceAtLeast(0.0)
        }
        val instantKml = if (!dfco && speed >= 3.0 && fuelRateLph >= 0.15) {
            round1((speed / fuelRateLph).coerceAtMost(99.9))
        } else {
            null
        }
        val liveAfr = if (maf > 1.0 && fuelRateLph >= 0.4) {
            round1(((maf * 3600.0) / (fuelRateLph * config.fuelSettings.dieselDensityGpL)).coerceAtMost(99.0))
        } else {
            null
        }
        val smokeRisk = liveAfr != null && load >= 70.0 && liveAfr < 16.0

        // ZDi+ Cruise Control live detection (>= 45 km/h, in-gear >= 3rd, RPM >= 1100, load >= 20%, foot off pedal >= 3 s)
        val cruiseCandidate = latestValues.containsKey("pedal_pct") &&
            gear >= 3 &&
            rpm >= 1100.0 &&
            speed >= 45.0 &&
            load >= 20.0 &&
            pedalNorm <= 2.0
        val isCruise = if (cruiseCandidate) {
            val start = cruiseHoldStartT ?: nowSec.also { cruiseHoldStartT = it }
            (nowSec - start) >= 3.0
        } else {
            cruiseHoldStartT = null
            false
        }

        // Behaviour & thermal badges
        val isLugging = speed >= 8.0 && rpm in 400.0..config.behaviour.lugRpm && load > config.behaviour.lugLoadPct
        val isCold = coolant != null && coolant < config.behaviour.coldCoolantC
        val inSweetSpot = speed >= 10.0 && load >= 40.0 && rpm in 1750.0..2650.0

        // Electrical & barometric altitude
        val battV = latestValues["battery_v"]
        val ecuV = latestValues["ecu_voltage_v"]
        val busOffset = if (battV != null && ecuV != null) round2(ecuV - battV) else null
        val altM = latestValues["baro_kpa"]?.let { p ->
            round1(44330.0 * (1.0 - (p.coerceIn(60.0, 108.0) / 101.325).pow(0.1903)))
        }

        // Running trip accumulators
        if (running && tripStartT == null) tripStartT = nowSec
        val prevT = lastStepT
        if (prevT != null && nowSec > prevT) {
            val dtS = (nowSec - prevT).coerceAtMost(5.0)
            tripDistKm += speed * (dtS / 3600.0)
            tripFuelL += fuelRateLph * (dtS / 3600.0)
        }
        lastStepT = nowSec
        val tripDur = priorDurationS + (if (tripStartT != null) (nowSec - tripStartT!!).coerceAtLeast(0.0) else 0.0)
        val tripAvgKml = if (tripDistKm >= 0.1 && tripFuelL >= 0.01) round1(tripDistKm / tripFuelL) else null

        return LiveTelemetrySnapshot(
            updatedAtSec = nowSec,
            isLiveObd = isLiveObd,
            isDemoMode = isDemoMode,
            rpm = round1(rpm),
            speedKmh = round1(speed),
            engineLoadPct = round1(load),
            pedalRawPct = round1(pedalRaw),
            pedalNormPct = round1(pedalNorm),
            pedalTrackErrPct = pedalErr,
            estimatedGear = gear,
            isCruiseActive = isCruise,
            isLugging = isLugging,
            isColdEngine = isCold,
            isDfcoCoasting = dfco,
            isInTorqueSweetSpot = inSweetSpot,
            mapKpa = round1(map),
            baroKpa = round1(baro),
            boostKpa = round1(boostKpa),
            boostBar = boostBar,
            railPressureBar = railBar,
            mafGps = round2(maf),
            egrCmdPct = round1(egrCmd),
            actualEgrPct = actualEgrPct,
            instantFuelLph = round2(fuelRateLph),
            instantKmPerL = instantKml,
            liveDieselAfr = liveAfr,
            isSmokeRisk = smokeRisk,
            coolantC = coolant?.let { round1(it) },
            iatC = iat?.let { round1(it) },
            batteryV = battV?.let { round2(it) },
            ecuVoltageV = ecuV?.let { round2(it) },
            busVoltageOffsetV = busOffset,
            altitudeM = altM,
            tripDurationS = round1(tripDur),
            tripDistanceKm = round2(tripDistKm),
            tripFuelLitres = SeriesMath.round3(tripFuelL),
            tripAvgKmPerL = tripAvgKml,
        )
    }

    private fun estimateInstantGear(speedKmh: Double, rpm: Double): Int {
        if (speedKmh < 4.0 || rpm < 750.0) return 0
        val ratio = speedKmh / (rpm / 1000.0)
        var bestIdx = -1
        var bestDist = Double.MAX_VALUE
        for (i in gearRatios.indices) {
            val d = abs(ratio - gearRatios[i])
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return if (bestIdx >= 0 && bestDist <= 0.18 * gearRatios[bestIdx]) bestIdx + 1 else 0
    }

    private fun computeInstantEgrPct(
        rpm: Double,
        mapKpa: Double,
        iatC: Double,
        mafGps: Double,
        egrCmdPct: Double,
    ): Double? {
        if (rpm < 650.0 || mafGps <= 0.5 || egrCmdPct < 5.0) return null
        val vdM3 = config.engineCc / 1_000_000.0
        val mIdealGps = 0.96 * (vdM3 / 2.0) * (rpm / 60.0) * ((mapKpa * 1000.0) / (287.05 * (iatC + 273.15))) * 1000.0
        if (mIdealGps <= 2.0) return null
        return round1(((1.0 - (mafGps / mIdealGps)).coerceIn(0.0, 0.85)) * 100.0)
    }
}
