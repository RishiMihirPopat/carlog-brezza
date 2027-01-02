package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.model.BehaviourThresholds
import com.carlog.model.DrivingEventRecord
import com.carlog.model.ManualDrivetrainSummary
import com.carlog.model.ShiftPairSummary
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 5-speed manual gear ratio clustering, shift smoothness, clutch-slip detector,
 * and ZDi+ factory Cruise Control auto-detection & km/L split.
 */
object ManualDrivetrainAndCruiseAnalyzer {
    val BREZZA_SEED_RATIOS = listOf(8.5, 15.5, 23.8, 33.2, 42.5)

    data class DrivetrainResult(
        val summary: ManualDrivetrainSummary,
        val gearAtStep: IntArray,
        val normalizedPedal: DoubleArray,
        val cruiseMask: BooleanArray,
        val events: List<DrivingEventRecord>,
    )

    fun analyze(
        grid: UniformGrid,
        cfg: BehaviourThresholds,
        fuelRateLph: DoubleArray,
        priorRatios: List<Double>? = null,
        nGears: Int = 5,
    ): DrivetrainResult {
        val n = grid.size
        if (n == 0) {
            return DrivetrainResult(
                summary = ManualDrivetrainSummary(
                    gearRatiosKmhPer1000Rpm = emptyMap(),
                    timeInGearS = emptyMap(),
                    timeInGearPct = emptyMap(),
                    neutralCoastS = 0.0,
                    avgUpshiftRpm = null,
                    upshiftsByPair = emptyMap(),
                    shiftSmoothnessScore = null,
                    luggingByGearS = emptyMap(),
                    maxClutchSlipPct = 0.0,
                    clutchSlipEvents = 0,
                    cruiseActiveS = 0.0,
                    cruiseDistanceKm = 0.0,
                    cruiseShareOfHighwayPct = 0.0,
                    cruiseKmPerL = null,
                    manualHighwayKmPerL = null,
                ),
                gearAtStep = IntArray(0),
                normalizedPedal = DoubleArray(0),
                cruiseMask = BooleanArray(0),
                events = emptyList(),
            )
        }

        val dtS = grid.dtS
        val activeMask = grid.activeMask
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val rpm = grid.colOrZeros("rpm")
        val load = grid.colOrZeros("engine_load_pct")
        val rawPedal = grid.col("pedal_pct")

        val normPedal = normalizePedal(rawPedal, speed, rpm, n)

        val ratio = DoubleArray(n) { i ->
            if (activeMask[i] && rpm[i] >= 600.0) speed[i] / (rpm[i] / 1000.0) else 0.0
        }
        val dr = DoubleArray(n) { i ->
            if (i == 0 || !activeMask[i] || !activeMask[i - 1]) 0.0 else abs(ratio[i] - ratio[i - 1])
        }

        val stableRatios = mutableListOf<Double>()
        for (i in 0 until n) {
            if (activeMask[i] && speed[i] >= 6.0 && rpm[i] >= 900.0 && dr[i] <= 1.5 && ratio[i] in 5.0..55.0) {
                stableRatios.add(ratio[i])
            }
        }

        val seeds = if (priorRatios != null && priorRatios.size == nGears) priorRatios else BREZZA_SEED_RATIOS
        val learned = learnGearRatios(stableRatios, nGears, seeds)

        val gears = IntArray(n)
        for (i in 0 until n) {
            if (activeMask[i] && speed[i] >= 4.0 && rpm[i] >= 750.0 && ratio[i] >= 4.5 && dr[i] <= 2.0) {
                var bestG = 0
                var bestDist = Double.MAX_VALUE
                for (g in 0 until nGears) {
                    val d = abs(ratio[i] - learned[g])
                    if (d < bestDist) {
                        bestDist = d
                        bestG = g
                    }
                }
                if (bestDist <= 0.18 * learned[bestG]) {
                    gears[i] = bestG + 1
                }
            }
        }

        // Debounce transient (< 1.0 s) false gear hits during clutch press RPM sweeps
        val minHoldSteps = maxOf(2, (1.0 / dtS).roundToInt())
        for ((g, sIdx, eIdx) in gearRuns(gears)) {
            if (g != 0 && (eIdx - sIdx) < minHoldSteps) {
                for (k in sIdx until eIdx) gears[k] = 0
            }
        }

        val timeInGearS = (1..nGears).associate { g ->
            g.toString() to round1(gears.count { it == g } * dtS)
        }
        val neutralCoastS = round1((0 until n).count { activeMask[it] && gears[it] == 0 && speed[it] >= 4.0 } * dtS)
        val totalEngaged = timeInGearS.values.sum()
        val timeInGearPct = timeInGearS.mapValues { (_, sec) ->
            if (totalEngaged > 0) round1(sec * 100.0 / totalEngaged) else 0.0
        }

        // Upshift RPM, shift duration & post-engagement shift smoothness
        val maxShiftGapSteps = maxOf(2, (4.0 / dtS).roundToInt())
        val upshifts = mutableMapOf<String, MutableList<Pair<Double, Double>>>()
        val allUpshiftRpms = mutableListOf<Double>()
        val shiftJerks = mutableListOf<Double>()
        val aLong = grid.col("imu_long_ms2") ?: computeSpeedAccel(speed, dtS, activeMask)

        val runs = gearRuns(gears)
        for (idx in 0 until runs.size - 1) {
            val (gCurr, startC, endC) = runs[idx]
            if (gCurr == 0 || (endC - startC) < minHoldSteps) continue
            var nextRun = runs[idx + 1]
            var shiftGapS = dtS
            if (nextRun.first == 0 && idx + 2 < runs.size && (nextRun.third - nextRun.second) <= maxShiftGapSteps) {
                shiftGapS = (nextRun.third - nextRun.second) * dtS
                nextRun = runs[idx + 2]
            }
            val (gNext, startN, endN) = nextRun
            if (gNext == gCurr + 1 && (endN - startN) >= minHoldSteps) {
                val lookback = maxOf(startC, endC - maxOf(2, (1.5 / dtS).roundToInt()))
                val peakRpm = (lookback until endC).maxOf { rpm[it] }
                val key = "$gCurr->$gNext"
                upshifts.getOrPut(key) { mutableListOf() }.add(peakRpm to shiftGapS)
                allUpshiftRpms.add(peakRpm)

                // Post-engagement jerk over 1.0 s after gNext locks in
                val jerkEnd = minOf(n - 1, startN + maxOf(2, (1.0 / dtS).roundToInt()))
                if (jerkEnd > startN) {
                    val peakJerk = ((startN + 1)..jerkEnd).maxOfOrNull { abs(aLong[it] - aLong[it - 1]) / dtS } ?: 0.0
                    shiftJerks.add(peakJerk)
                }
            }
        }

        val upshiftSummary = upshifts.mapValues { (_, list) ->
            ShiftPairSummary(
                count = list.size,
                avgRpm = round1(list.map { it.first }.average()),
                avgDurationS = round2(list.map { it.second }.average()),
            )
        }
        val avgUpshift = if (allUpshiftRpms.isNotEmpty()) round1(allUpshiftRpms.average()) else null
        val shiftSmoothness = if (shiftJerks.isNotEmpty()) {
            val avgJerk = shiftJerks.average()
            round1((100.0 - (avgJerk - 1.2).coerceAtLeast(0.0) * 12.0).coerceIn(30.0, 100.0))
        } else {
            null
        }

        // Lugging per gear
        val luggingByGear = (1..nGears).associate { g ->
            val sec = (0 until n).count { i ->
                activeMask[i] && gears[i] == g && speed[i] >= 8.0 && rpm[i] in 400.0..cfg.lugRpm && load[i] > cfg.lugLoadPct
            } * dtS
            g.toString() to round1(sec)
        }.filterValues { it > 0.0 }

        // Clutch Slip Detector: Gears 3..5 near 200 Nm peak torque (1700-2700 RPM, load >= 75%, pedal >= 40%)
        val events = mutableListOf<DrivingEventRecord>()
        val slipPctArr = DoubleArray(n)
        val slipMask = BooleanArray(n)
        for (i in 1 until n) {
            if (!activeMask[i] || !activeMask[i - 1]) continue
            val g = gears[i]
            if (g in 3..nGears && rpm[i] in 1700.0..2800.0 && load[i] >= 75.0 && normPedal[i] >= 40.0) {
                val targetR = learned[g - 1]
                val currR = ratio[i]
                val slipPct = ((targetR - currR) / targetR) * 100.0
                val dRpmPerS = (rpm[i] - rpm[i - 1]) / dtS
                if (slipPct in 4.5..22.0 && dRpmPerS > 60.0) {
                    slipPctArr[i] = slipPct
                    slipMask[i] = true
                }
            }
        }
        val slipRuns = SeriesMath.contiguousRuns(slipMask, grid.t, minDurationS = 1.0, dtS = dtS)
        var maxSlip = 0.0
        for ((t0, t1) in slipRuns) {
            val peak = (0 until n)
                .filter { grid.t[it] >= t0 && grid.t[it] < t1 }
                .maxOfOrNull { slipPctArr[it] } ?: 0.0
            if (peak > maxSlip) maxSlip = peak
            events.add(
                DrivingEventRecord(
                    type = "clutch_slip",
                    tStart = round2(t0),
                    tEnd = round2(t1),
                    severity = round1(peak),
                    details = mapOf("peak_slip_pct" to "${round1(peak)}%", "duration_s" to "${round1(t1 - t0)}s"),
                )
            )
        }

        // ZDi+ Factory Cruise Control Auto-Detection:
        // Requires real pedal_pct sensor, engaged in gear >= 3 (never neutral coasting at idle RPM),
        // speed >= 45 km/h, load >= 20% (actively fueling), pedal resting (<= 2%) for >= 5 s
        val cruiseMask = BooleanArray(n)
        if (rawPedal != null) {
            val rawCandidate = BooleanArray(n) { i ->
                activeMask[i] && gears[i] >= 3 && rpm[i] >= 1100.0 && speed[i] >= 45.0 && load[i] >= 20.0 && normPedal[i] <= 2.0
            }
            for ((t0, t1) in SeriesMath.contiguousRuns(rawCandidate, grid.t, minDurationS = 5.0, dtS = dtS)) {
                for (i in 0 until n) {
                    if (grid.t[i] >= t0 && grid.t[i] < t1) cruiseMask[i] = true
                }
            }
        }

        val dtH = dtS / 3600.0
        var cruiseS = 0.0
        var cruiseKm = 0.0
        var cruiseFuelL = 0.0
        var manualHwyKm = 0.0
        var manualHwyFuelL = 0.0
        var totalHwyKm = 0.0

        for (i in 0 until n) {
            if (!activeMask[i]) continue
            val stepKm = speed[i].coerceAtLeast(0.0) * dtH
            val stepFuel = fuelRateLph.getOrElse(i) { 0.0 } * dtH
            if (speed[i] >= 45.0) totalHwyKm += stepKm
            if (cruiseMask[i]) {
                cruiseS += dtS
                cruiseKm += stepKm
                cruiseFuelL += stepFuel
            } else if (speed[i] >= 60.0) {
                manualHwyKm += stepKm
                manualHwyFuelL += stepFuel
            }
        }

        val cruiseSharePct = if (totalHwyKm >= 0.2) round1((cruiseKm / totalHwyKm) * 100.0) else 0.0
        val cruiseKml = if (cruiseKm >= 0.3 && cruiseFuelL >= 0.01) round2(cruiseKm / cruiseFuelL) else null
        val manualHwyKml = if (manualHwyKm >= 0.3 && manualHwyFuelL >= 0.01) round2(manualHwyKm / manualHwyFuelL) else null

        return DrivetrainResult(
            summary = ManualDrivetrainSummary(
                gearRatiosKmhPer1000Rpm = learned.mapIndexed { i, r -> (i + 1).toString() to round2(r) }.toMap(),
                timeInGearS = timeInGearS,
                timeInGearPct = timeInGearPct,
                neutralCoastS = neutralCoastS,
                avgUpshiftRpm = avgUpshift,
                upshiftsByPair = upshiftSummary,
                shiftSmoothnessScore = shiftSmoothness,
                luggingByGearS = luggingByGear,
                maxClutchSlipPct = round1(maxSlip),
                clutchSlipEvents = slipRuns.size,
                cruiseActiveS = round1(cruiseS),
                cruiseDistanceKm = round2(cruiseKm),
                cruiseShareOfHighwayPct = cruiseSharePct,
                cruiseKmPerL = cruiseKml,
                manualHighwayKmPerL = manualHwyKml,
            ),
            gearAtStep = gears,
            normalizedPedal = normPedal,
            cruiseMask = cruiseMask,
            events = events,
        )
    }

    fun learnGearRatios(
        stableRatios: List<Double>,
        nGears: Int = 5,
        priorRatios: List<Double> = BREZZA_SEED_RATIOS,
    ): List<Double> {
        val valid = stableRatios.filter { it in 5.0..55.0 }
        if (valid.size < 15) return priorRatios.take(nGears)

        // 0.5-wide histogram peak detection over [5.0, 55.0]
        val nBins = 100
        val counts = DoubleArray(nBins)
        for (v in valid) {
            val b = ((v - 5.0) / 0.5).toInt().coerceIn(0, nBins - 1)
            counts[b] += 1.0
        }
        val smooth = DoubleArray(nBins) { i ->
            val l = if (i > 0) counts[i - 1] else 0.0
            val r = if (i + 1 < nBins) counts[i + 1] else 0.0
            0.2 * l + 0.6 * counts[i] + 0.2 * r
        }
        val minHeight = maxOf(2.0, 0.02 * valid.size)
        val candBins = (1 until nBins - 1).filter { i ->
            smooth[i] >= minHeight && smooth[i] >= smooth[i - 1] && smooth[i] > smooth[i + 1]
        }.sortedByDescending { smooth[it] }

        val peaks = mutableListOf<Double>()
        for (idx in candBins) {
            val center = 5.25 + idx * 0.5
            if (peaks.all { abs(center - it) >= 3.5 }) peaks.add(center)
            if (peaks.size == nGears) break
        }
        peaks.sort()

        val centroids = if (peaks.size == nGears) peaks.toDoubleArray() else priorRatios.take(nGears).toDoubleArray()
        val minPts = if (peaks.size == nGears) 3 else 5

        repeat(20) {
            val buckets = Array(nGears) { mutableListOf<Double>() }
            for (v in valid) {
                var best = 0
                var bestD = Double.MAX_VALUE
                for (g in 0 until nGears) {
                    val d = abs(v - centroids[g])
                    if (d < bestD) {
                        bestD = d
                        best = g
                    }
                }
                if (bestD <= 0.18 * centroids[best]) {
                    buckets[best].add(v)
                }
            }
            var maxShift = 0.0
            for (g in 0 until nGears) {
                if (buckets[g].size >= minPts) {
                    val med = SeriesMath.median(buckets[g])
                    maxShift = maxOf(maxShift, abs(med - centroids[g]))
                    centroids[g] = med
                }
            }
            centroids.sort()
            if (maxShift < 1e-3) return@repeat
        }
        return centroids.map { round2(it) }
    }

    private fun normalizePedal(
        rawPedal: DoubleArray?,
        speed: DoubleArray,
        rpm: DoubleArray,
        n: Int,
    ): DoubleArray {
        if (rawPedal == null) {
            return DoubleArray(n)
        }
        // Brezza 0149 rests at ~14.9% (0.75 V idle stop) and reaches ~82% at WOT
        val idleSamples = (0 until n).filter { speed[it] < 1.0 && rpm[it] in 600.0..1050.0 }.map { rawPedal[it] }
        val pedalMin = if (idleSamples.size >= 4) {
            SeriesMath.percentile(idleSamples, 0.10).coerceIn(0.0, 22.0)
        } else {
            minOf(14.9, rawPedal.minOrNull() ?: 14.9)
        }
        val pedalMax = maxOf(78.0, rawPedal.maxOrNull() ?: 82.0)
        val span = maxOf(20.0, pedalMax - pedalMin)
        return DoubleArray(n) { i ->
            (((rawPedal[i] - pedalMin) / span) * 100.0).coerceIn(0.0, 100.0)
        }
    }

    private fun computeSpeedAccel(speed: DoubleArray, dtS: Double, activeMask: BooleanArray): DoubleArray {
        val sm = SeriesMath.rollingMean(speed, maxOf(1, (1.0 / dtS).roundToInt()))
        return DoubleArray(speed.size) { i ->
            if (i == 0 || !activeMask[i] || !activeMask[i - 1]) 0.0 else ((sm[i] - sm[i - 1]) / 3.6) / dtS
        }
    }

    private fun gearRuns(gears: IntArray): List<Triple<Int, Int, Int>> {
        if (gears.isEmpty()) return emptyList()
        val out = mutableListOf<Triple<Int, Int, Int>>()
        var cur = gears[0]
        var start = 0
        for (i in 1 until gears.size) {
            if (gears[i] != cur) {
                out.add(Triple(cur, start, i))
                cur = gears[i]
                start = i
            }
        }
        out.add(Triple(cur, start, gears.size))
        return out
    }
}
