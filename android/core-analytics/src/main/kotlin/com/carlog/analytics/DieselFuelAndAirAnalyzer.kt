package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.analytics.SeriesMath.round3
import com.carlog.model.DieselFuelAirSummary
import com.carlog.model.DrivingEventRecord
import com.carlog.model.FillupRecord
import com.carlog.model.FuelSettings
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sqrt

data class CalibratedFuelCoeffs(
    val cLoad: Double,
    val cIdle: Double,
    val calibrated: Boolean,
    val windowsUsed: Int,
)

data class CalibrationWindow(
    val litres: Double,
    val loadRpmHours: Double,
    val runningHours: Double,
)

/**
 * Calibrated diesel fuel model, least-squares fill-up calibration, AC-on vs AC-off warm-idle
 * split, and live diesel Air-Fuel Ratio (AFR) black-smoke margin check.
 */
object DieselFuelAndAirAnalyzer {
    data class FuelAnalysisOutput(
        val summary: DieselFuelAirSummary,
        val rateLphAtStep: DoubleArray,
        val events: List<DrivingEventRecord>,
    )

    fun analyze(
        grid: UniformGrid,
        settings: FuelSettings,
        coeffs: CalibratedFuelCoeffs? = null,
        distanceKm: Double,
    ): FuelAnalysisOutput {
        val active = coeffs ?: CalibratedFuelCoeffs(
            cLoad = settings.cLoadSeed,
            cIdle = settings.cIdleSeed,
            calibrated = false,
            windowsUsed = 0,
        )
        val n = grid.size
        if (n == 0) {
            return FuelAnalysisOutput(
                summary = DieselFuelAirSummary(
                    fuelLitres = 0.0, idleFuelLitres = 0.0, acOnIdleS = 0.0, acOffIdleS = 0.0,
                    acExtraFuelLitres = 0.0, fuelMethod = "none", kmPerL = null, costInr = 0.0,
                    costPerKmInr = null, loadRpmHours = 0.0, runningHours = 0.0,
                    cLoad = active.cLoad, cIdle = active.cIdle, minLoadedAfr = null, smokeRiskSeconds = 0.0,
                ),
                rateLphAtStep = DoubleArray(0),
                events = emptyList(),
            )
        }

        val dtS = grid.dtS
        val dtH = dtS / 3600.0
        val rpm = grid.colOrZeros("rpm")
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val load = grid.colOrZeros("engine_load_pct")
        val coolant = grid.col("coolant_c")
        val maf = grid.col("maf_gps")
        val directRate = grid.col("fuel_rate_lph")

        val rateLph = DoubleArray(n)
        var loadRpmHours = 0.0
        var runningHours = 0.0
        var fuelL = 0.0
        var idleFuelL = 0.0

        var acOnSteps = 0
        var acOffSteps = 0
        val acOnRates = mutableListOf<Double>()
        val acOffRates = mutableListOf<Double>()

        val method = when {
            directRate != null -> "direct_fuel_rate"
            active.calibrated -> "calibrated_load_rpm"
            else -> "seed_load_rpm"
        }

        for (i in 0 until n) {
            val r = rpm[i].coerceAtLeast(0.0)
            val v = speed[i].coerceAtLeast(0.0)
            val l = load[i].coerceIn(0.0, 100.0)
            val dfco = v > 15.0 && r > 1000.0 && l < 2.0
            val activeFuel = r > 300.0 && !dfco

            val stepLoadRpm = if (activeFuel) (l / 100.0) * r else 0.0
            if (activeFuel) {
                loadRpmHours += stepLoadRpm * dtH
                runningHours += dtH
            }

            val rate = when {
                directRate != null -> directRate[i].coerceAtLeast(0.0)
                activeFuel -> active.cLoad * stepLoadRpm + active.cIdle
                else -> 0.0
            }
            rateLph[i] = rate
            fuelL += rate * dtH

            val isIdle = v < 1.0 && r > 300.0
            if (isIdle) {
                idleFuelL += rate * dtH
                val warm = coolant == null || coolant[i] >= 75.0
                if (warm) {
                    if (l >= 25.0) {
                        acOnSteps++
                        acOnRates.add(rate)
                    } else {
                        acOffSteps++
                        acOffRates.add(rate)
                    }
                }
            }
        }

        val acOnS = acOnSteps * dtS
        val acOffS = acOffSteps * dtS
        val baseOffRate = if (acOffRates.size >= 4) SeriesMath.median(acOffRates) else 0.65
        val onRate = if (acOnRates.size >= 4) SeriesMath.median(acOnRates) else baseOffRate
        val acExtraL = maxOf(0.0, (onRate - baseOffRate) * (acOnS / 3600.0))

        // Live Diesel AFR = (maf_gps * 3600) / (fuel_rate_lph * 835 g/L)
        val events = mutableListOf<DrivingEventRecord>()
        var minLoadedAfr: Double? = null
        var smokeRiskS = 0.0
        if (maf != null) {
            val smokeMask = BooleanArray(n)
            for (i in 0 until n) {
                if (load[i] >= 70.0 && rateLph[i] >= 1.5 && maf[i] > 1.0) {
                    val afr = (maf[i] * 3600.0) / (rateLph[i] * settings.dieselDensityGpL)
                    if (minLoadedAfr == null || afr < minLoadedAfr!!) minLoadedAfr = afr
                    if (afr < 16.0) {
                        smokeMask[i] = true
                        smokeRiskS += dtS
                    }
                }
            }
            for ((t0, t1) in SeriesMath.contiguousRuns(smokeMask, grid.t, minDurationS = 1.5, dtS = dtS)) {
                events.add(
                    DrivingEventRecord(
                        type = "rich_smoke_limit",
                        tStart = round2(t0),
                        tEnd = round2(t1),
                        severity = round1(minLoadedAfr ?: 15.0),
                        details = mapOf(
                            "min_afr" to "${round1(minLoadedAfr ?: 15.0)}:1",
                            "duration_s" to "${round1(t1 - t0)}s",
                        ),
                    )
                )
            }
        }

        val kmPerL = if (fuelL >= 0.02 && distanceKm >= 0.1) round2(distanceKm / fuelL) else null
        val costInr = round2(fuelL * settings.pricePerLitre)
        val costPerKm = if (distanceKm >= 0.1) round2(costInr / distanceKm) else null

        return FuelAnalysisOutput(
            summary = DieselFuelAirSummary(
                fuelLitres = round3(fuelL),
                idleFuelLitres = round3(idleFuelL),
                acOnIdleS = round1(acOnS),
                acOffIdleS = round1(acOffS),
                acExtraFuelLitres = round3(acExtraL),
                fuelMethod = method,
                kmPerL = kmPerL,
                costInr = costInr,
                costPerKmInr = costPerKm,
                loadRpmHours = round(loadRpmHours * 10000.0) / 10000.0,
                runningHours = round(runningHours * 10000.0) / 10000.0,
                cLoad = round(active.cLoad * 1_000_000.0) / 1_000_000.0,
                cIdle = round(active.cIdle * 10000.0) / 10000.0,
                minLoadedAfr = minLoadedAfr?.let { round1(it) },
                smokeRiskSeconds = round1(smokeRiskS),
            ),
            rateLphAtStep = rateLph,
            events = events,
        )
    }

    /**
     * Pure Kotlin column-normalized 2-parameter least squares fit for (cLoad, cIdle).
     * Solves `litres_i ~= cLoad * loadRpmHours_i + cIdle * runningHours_i`.
     */
    fun calibrateCoefficients(
        windows: List<CalibrationWindow>,
        settings: FuelSettings,
    ): CalibratedFuelCoeffs {
        if (windows.isEmpty()) {
            return CalibratedFuelCoeffs(settings.cLoadSeed, settings.cIdleSeed, false, 0)
        }

        if (windows.size >= 2) {
            val norm0 = sqrt(windows.sumOf { it.loadRpmHours * it.loadRpmHours })
            val norm1 = sqrt(windows.sumOf { it.runningHours * it.runningHours })
            if (norm0 > 1e-9 && norm1 > 1e-9) {
                var a00 = 0.0
                var a01 = 0.0
                var a11 = 0.0
                var b0 = 0.0
                var b1 = 0.0
                for (w in windows) {
                    val x0 = w.loadRpmHours / norm0
                    val x1 = w.runningHours / norm1
                    a00 += x0 * x0
                    a01 += x0 * x1
                    a11 += x1 * x1
                    b0 += x0 * w.litres
                    b1 += x1 * w.litres
                }
                val det = a00 * a11 - a01 * a01
                val trace = a00 + a11
                // Check well-conditioned 2x2 normal matrix (det / trace^2 > 1e-4 => cond < ~100)
                if (det > 1e-8 && (det / (trace * trace)) > 1e-5) {
                    val s0 = (a11 * b0 - a01 * b1) / det
                    val s1 = (-a01 * b0 + a00 * b1) / det
                    val cLoadRaw = s0 / norm0
                    val cIdleRaw = s1 / norm1
                    if (cLoadRaw in 0.0010..0.0120 && cIdleRaw in 0.02..2.0) {
                        return CalibratedFuelCoeffs(
                            cLoad = round(cLoadRaw * 1_000_000.0) / 1_000_000.0,
                            cIdle = round(cIdleRaw * 10000.0) / 10000.0,
                            calibrated = true,
                            windowsUsed = windows.size,
                        )
                    }
                }
            }
        }

        // Single window or collinear history: scale seed coefficients proportionally
        val predSeed = windows.sumOf {
            it.loadRpmHours * settings.cLoadSeed + it.runningHours * settings.cIdleSeed
        }
        if (predSeed <= 1e-6) {
            return CalibratedFuelCoeffs(settings.cLoadSeed, settings.cIdleSeed, false, 0)
        }
        val ratio = (windows.sumOf { it.litres } / predSeed).coerceIn(0.5, 2.0)
        return CalibratedFuelCoeffs(
            cLoad = round((settings.cLoadSeed * ratio).coerceIn(0.0010, 0.0120) * 1_000_000.0) / 1_000_000.0,
            cIdle = round((settings.cIdleSeed * ratio).coerceIn(0.02, 2.0) * 10000.0) / 10000.0,
            calibrated = true,
            windowsUsed = windows.size,
        )
    }

    fun summarizeFillupMileage(confirmedAsc: List<FillupRecord>): Pair<Double?, Double?> {
        val fullIdx = confirmedAsc.indices.filter {
            confirmedAsc[it].fullTank && confirmedAsc[it].odometerKm != null
        }
        if (fullIdx.size >= 2) {
            var totDist = 0.0
            var totLitres = 0.0
            var totCost = 0.0
            for (k in 0 until fullIdx.size - 1) {
                val i0 = fullIdx[k]
                val i1 = fullIdx[k + 1]
                val d = confirmedAsc[i1].odometerKm!! - confirmedAsc[i0].odometerKm!!
                val l = ((i0 + 1)..i1).sumOf { confirmedAsc[it].litres }
                val c = ((i0 + 1)..i1).sumOf { confirmedAsc[it].amountInr }
                if (d > 0 && l > 0) {
                    totDist += d
                    totLitres += l
                    totCost += c
                }
            }
            if (totDist > 0 && totLitres > 0) {
                return round2(totDist / totLitres) to round2(totCost / totDist)
            }
        }
        val withOdo = confirmedAsc.filter { it.odometerKm != null }
        if (withOdo.size >= 2) {
            val i0 = confirmedAsc.indexOf(withOdo.first())
            val i1 = confirmedAsc.indexOf(withOdo.last())
            val dist = withOdo.last().odometerKm!! - withOdo.first().odometerKm!!
            val litres = ((i0 + 1)..i1).sumOf { confirmedAsc[it].litres }
            val cost = ((i0 + 1)..i1).sumOf { confirmedAsc[it].amountInr }
            if (dist > 50.0 && litres > 0) {
                return round2(dist / litres) to round2(cost / dist)
            }
        }
        return null to null
    }
}
