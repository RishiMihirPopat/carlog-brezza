package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.analytics.SeriesMath.round3
import com.carlog.model.TripCoreSummary
import kotlin.math.pow

object TripSummaryAndTerrainAnalyzer {
    private val SPEED_BANDS = listOf(
        Triple("0-40", 0.0, 40.0),
        Triple("40-80", 40.0, 80.0),
        Triple("80-100", 80.0, 100.0),
        Triple("100-120", 100.0, 120.0),
        Triple("120+", 120.0, Double.POSITIVE_INFINITY),
    )

    fun analyze(grid: UniformGrid, obdDistanceCorrectionFactor: Double = 1.0): TripCoreSummary {
        if (grid.isEmpty) {
            return TripCoreSummary(
                durationS = 0.0, distanceKm = 0.0, rawObdDistanceKm = 0.0,
                distanceSource = "none", movingS = 0.0, idleS = 0.0,
                avgSpeedKmh = 0.0, avgMovingSpeedKmh = 0.0, maxSpeedKmh = 0.0,
                avgRpm = 0.0, maxRpm = 0.0, stopCount = 0, stopsPerKm = 0.0,
                speedBandsPct = SPEED_BANDS.associate { it.first to 0.0 },
                driveType = "city", terrainTag = "flat", elevationGainM = 0.0, elevationLossM = 0.0,
            )
        }

        val dtS = grid.dtS
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val rpmCol = grid.col("rpm")
        val hasRpm = rpmCol != null
        val rpm = rpmCol ?: DoubleArray(grid.size)

        // Trim trailing engine-off grace samples (rpm == 0 and stationary) matching Python trip_stats.py
        val activeMask = grid.activeMask
        var lastActiveIdx = grid.size - 1
        while (lastActiveIdx > 0) {
            val v = speed[lastActiveIdx].let { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.0 }
            val r = rpm[lastActiveIdx].let { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.0 }
            if (activeMask[lastActiveIdx] && (r > 0.0 || v >= 1.0)) break
            lastActiveIdx--
        }
        val activeLen = lastActiveIdx + 1
        var activeStepCount = 0
        for (i in 0 until activeLen) {
            if (activeMask[i]) activeStepCount++
        }
        val durationS = maxOf(dtS, activeStepCount * dtS)

        var rawObdKm = 0.0
        for (i in 0 until activeLen) {
            if (!activeMask[i]) continue
            val v = speed[i]
            if (v.isFinite()) rawObdKm += v.coerceAtLeast(0.0) / 3600.0
        }
        rawObdKm *= dtS
        val gpsKm = computeGpsTrackKm(grid)

        val (distanceKm, distSource) = if (gpsKm >= 0.15 && (rawObdKm < 0.05 || (gpsKm / rawObdKm) in 0.70..1.35)) {
            gpsKm to "gps_fused"
        } else {
            (rawObdKm * obdDistanceCorrectionFactor) to "obd_calibrated"
        }

        var movingSteps = 0
        var idleSteps = 0
        var maxSpeed = 0.0
        var maxRpm = 0.0
        var rpmSum = 0.0
        var rpmCount = 0
        var highwayMovingSteps = 0
        val bandCounts = IntArray(SPEED_BANDS.size)

        for (i in 0 until activeLen) {
            if (!activeMask[i]) continue
            val v = speed[i].let { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.0 }
            val r = rpm[i].let { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.0 }
            if (v > maxSpeed) maxSpeed = v
            if (hasRpm) {
                if (r > maxRpm) maxRpm = r
                if (r > 0.0) {
                    rpmSum += r
                    rpmCount++
                }
            }
            if (v >= 1.0) movingSteps++
            if (v < 1.0 && (if (hasRpm) r > 300.0 else true)) idleSteps++
            if (v >= 70.0) highwayMovingSteps++

            if ((hasRpm && r > 0.0) || (!hasRpm) || v >= 1.0) {
                for (b in SPEED_BANDS.indices) {
                    val (_, lo, hi) = SPEED_BANDS[b]
                    if (v >= lo && v < hi) {
                        bandCounts[b]++
                        break
                    }
                }
            }
        }

        val movingS = movingSteps * dtS
        val idleS = idleSteps * dtS
        val avgSpeed = if (durationS > 0) distanceKm / (durationS / 3600.0) else 0.0
        val avgMovingSpeed = if (movingS > 0) distanceKm / (movingS / 3600.0) else 0.0
        val avgRpm = if (rpmCount > 0) rpmSum / rpmCount else 0.0

        val stopCount = countStops(speed, activeMask, activeLen, dtS)
        val stopsPerKm = if (distanceKm >= 0.2) stopCount / distanceKm else 0.0

        val totalBandSteps = maxOf(1, bandCounts.sum())
        val bandsPct = SPEED_BANDS.mapIndexed { idx, (label, _, _) ->
            label to round1(bandCounts[idx] * 100.0 / totalBandSteps)
        }.toMap()

        val highwayShare = if (movingSteps > 0) highwayMovingSteps.toDouble() / movingSteps else 0.0
        val driveType = when {
            highwayShare >= 0.50 && stopsPerKm < 0.35 -> "highway"
            avgMovingSpeed < 35.0 || stopsPerKm >= 0.80 -> "city"
            else -> "mixed"
        }

        val (gainM, lossM) = computeElevationChange(grid)
        val gradePct = if (distanceKm >= 0.5) (gainM / (distanceKm * 1000.0)) * 100.0 else 0.0
        val terrainTag = when {
            gainM >= 120.0 || gradePct >= 2.5 -> "hill_climb"
            gainM >= 45.0 || lossM >= 60.0 -> "rolling"
            else -> "flat"
        }

        return TripCoreSummary(
            durationS = round1(durationS),
            distanceKm = round3(distanceKm),
            rawObdDistanceKm = round3(rawObdKm),
            distanceSource = distSource,
            movingS = round1(movingS),
            idleS = round1(idleS),
            avgSpeedKmh = round1(avgSpeed),
            avgMovingSpeedKmh = round1(avgMovingSpeed),
            maxSpeedKmh = round1(maxSpeed),
            avgRpm = round1(avgRpm),
            maxRpm = round1(maxRpm),
            stopCount = stopCount,
            stopsPerKm = round2(stopsPerKm),
            speedBandsPct = bandsPct,
            driveType = driveType,
            terrainTag = terrainTag,
            elevationGainM = round1(gainM),
            elevationLossM = round1(lossM),
            legCount = grid.legCount,
            pausedS = round1(grid.pausedS),
        )
    }

    private fun computeGpsTrackKm(grid: UniformGrid): Double {
        val pts = grid.gpsPoints
        if (pts.size < 2) return 0.0
        var sumKm = 0.0
        for (i in 1 until pts.size) {
            val rawDt = pts[i].tSec - pts[i - 1].tSec
            if (rawDt > SeriesMath.SESSION_GAP_THRESHOLD_S) continue
            val seg = SeriesMath.haversineKm(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
            // Ignore GPS jitter < 3 m or impossible teleports > 75 m/s
            val dt = maxOf(0.5, rawDt)
            if (seg >= 0.003 && (seg * 1000.0 / dt) <= 75.0) {
                sumKm += seg
            }
        }
        return sumKm
    }

    private fun computeElevationChange(grid: UniformGrid): Pair<Double, Double> {
        // Prefer smoothed GPS altitude; fall back to PID 0133 barometric pressure (~85 m per kPa)
        val altSeries: DoubleArray = when {
            grid.col("gps_alt_m") != null -> SeriesMath.rollingMean(grid.col("gps_alt_m")!!, 16)
            grid.col("baro_kpa") != null -> {
                val baro = SeriesMath.rollingMean(grid.col("baro_kpa")!!, 20)
                DoubleArray(baro.size) { i ->
                    val p = baro[i].coerceIn(60.0, 108.0)
                    44330.0 * (1.0 - (p / 101.325).pow(0.1903))
                }
            }
            else -> return 0.0 to 0.0
        }
        if (altSeries.size < 8) return 0.0 to 0.0

        // Deadband hysteresis (3.5 m) avoids accumulating sensor noise as elevation gain;
        // reset anchor across parked leg breaks so barometric drift isn't counted as climbing.
        var anchor: Double? = null
        var gain = 0.0
        var loss = 0.0
        for (i in altSeries.indices) {
            if (!grid.activeMask[i]) {
                anchor = null
                continue
            }
            val v = altSeries[i]
            val curAnchor = anchor
            if (curAnchor == null) {
                anchor = v
                continue
            }
            val diff = v - curAnchor
            if (diff >= 3.5) {
                gain += diff
                anchor = v
            } else if (diff <= -3.5) {
                loss += -diff
                anchor = v
            }
        }
        return gain to loss
    }

    private fun countStops(speed: DoubleArray, activeMask: BooleanArray, activeLen: Int, dtS: Double): Int {
        val minStopSteps = maxOf(1, (2.0 / dtS).toInt())
        var wasCruising = false
        var stoppedSteps = 0
        var counted = false
        var stops = 0
        for (i in 0 until activeLen) {
            if (!activeMask[i]) {
                wasCruising = false
                stoppedSteps = 0
                counted = false
                continue
            }
            val v = speed[i]
            if (v >= 10.0) {
                wasCruising = true
                stoppedSteps = 0
                counted = false
            } else if (v < 1.0 && wasCruising) {
                stoppedSteps++
                if (stoppedSteps >= minStopSteps && !counted) {
                    stops++
                    counted = true
                }
            } else if (v >= 3.0) {
                stoppedSteps = 0
            }
        }
        return stops
    }
}
