package com.carlog.analytics

import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.SamplePoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class UniformGrid(
    val t: DoubleArray,
    val dtS: Double = 0.25,
    val cols: Map<String, DoubleArray>,
    val gpsPoints: List<GpsSample> = emptyList(),
    val activeMask: BooleanArray = BooleanArray(t.size) { true },
    val legCount: Int = if (t.isEmpty()) 0 else 1,
    val pausedS: Double = 0.0,
) {
    val size: Int get() = t.size
    val isEmpty: Boolean get() = t.isEmpty()

    fun col(name: String): DoubleArray? = cols[name]

    fun colOrZeros(name: String): DoubleArray = cols[name] ?: DoubleArray(t.size)
}

object SeriesMath {
    const val MAX_GRID_STEPS: Int = 288_000 // 20 hours at 4 Hz (0.25 s)
    const val SESSION_GAP_THRESHOLD_S: Double = 15.0

    private data class ActiveLeg(val startT: Double, val endT: Double)

    private val FAST_INTERP_METRICS = setOf(
        "rpm", "speed_kmh", "engine_load_pct", "fuel_rate_lph",
    )

    fun resampleToGrid(
        samples: List<SamplePoint>,
        gpsSamples: List<GpsSample> = emptyList(),
        imuSamples: List<ImuSample> = emptyList(),
        dtS: Double = 0.25,
        maxSteps: Int = MAX_GRID_STEPS,
    ): UniformGrid {
        if (dtS <= 0.0 || maxSteps <= 0) {
            return UniformGrid(DoubleArray(0), dtS, emptyMap(), emptyList())
        }
        val finiteSamples = samples.filter { it.tSec.isFinite() && it.value.isFinite() }
        val finiteGps = gpsSamples.filter { it.tSec.isFinite() && it.lat.isFinite() && it.lon.isFinite() }
        if (finiteSamples.isEmpty() && finiteGps.isEmpty()) {
            return UniformGrid(DoubleArray(0), dtS, emptyMap(), emptyList())
        }

        var sorted = finiteSamples.sortedBy { it.tSec }
        var cleanGps = finiteGps
            .filter { (it.accuracyM ?: 10f) <= TripRouteBuilder.MAX_ACCURACY_M }
            .sortedBy { it.tSec }

        var tMin = minOf(
            sorted.firstOrNull()?.tSec ?: Double.POSITIVE_INFINITY,
            cleanGps.firstOrNull()?.tSec ?: Double.POSITIVE_INFINITY,
        )
        var tMax = maxOf(
            sorted.lastOrNull()?.tSec ?: Double.NEGATIVE_INFINITY,
            cleanGps.lastOrNull()?.tSec ?: Double.NEGATIVE_INFINITY,
        )
        if (!tMin.isFinite() || !tMax.isFinite()) {
            return UniformGrid(DoubleArray(0), dtS, emptyMap(), emptyList())
        }

        // Guard against clock jumps / outlier timestamps allocating massive dense grids
        val maxSpanS = (maxSteps - 1).toDouble() * dtS
        if ((tMax - tMin) > maxSpanS) {
            val allTimes = buildList(sorted.size + cleanGps.size) {
                sorted.forEach { add(it.tSec) }
                cleanGps.forEach { add(it.tSec) }
            }
            val tMed = median(allTimes)
            val halfSpan = maxSpanS / 2.0
            sorted = sorted.filter { it.tSec in (tMed - halfSpan)..(tMed + halfSpan) }
            cleanGps = cleanGps.filter { it.tSec in (tMed - halfSpan)..(tMed + halfSpan) }
            if (sorted.isEmpty() && cleanGps.isEmpty()) {
                return UniformGrid(DoubleArray(0), dtS, emptyMap(), emptyList())
            }
            tMin = minOf(
                sorted.firstOrNull()?.tSec ?: Double.POSITIVE_INFINITY,
                cleanGps.firstOrNull()?.tSec ?: Double.POSITIVE_INFINITY,
            )
            tMax = maxOf(
                sorted.lastOrNull()?.tSec ?: Double.NEGATIVE_INFINITY,
                cleanGps.lastOrNull()?.tSec ?: Double.NEGATIVE_INFINITY,
            )
        }

        val nSteps = (floor((tMax - tMin) / dtS).toInt() + 1).coerceIn(1, maxSteps)
        val gridT = DoubleArray(nSteps) { idx -> tMin + idx * dtS }

        // Detect active driving legs separated by parked gaps > SESSION_GAP_THRESHOLD_S
        val mergedTimes = DoubleArray(sorted.size + cleanGps.size)
        var writeIdx = 0
        for (s in sorted) mergedTimes[writeIdx++] = s.tSec
        for (g in cleanGps) mergedTimes[writeIdx++] = g.tSec
        mergedTimes.sort()

        val legs = mutableListOf<ActiveLeg>()
        var legStartT = mergedTimes[0]
        var legEndT = mergedTimes[0]
        for (k in 1 until mergedTimes.size) {
            val tk = mergedTimes[k]
            if (tk - legEndT > SESSION_GAP_THRESHOLD_S) {
                legs.add(ActiveLeg(legStartT, legEndT))
                legStartT = tk
            }
            legEndT = tk
        }
        legs.add(ActiveLeg(legStartT, legEndT))

        val legCount = legs.size
        var pausedS = 0.0
        for (i in 1 until legs.size) {
            pausedS += (legs[i].startT - legs[i - 1].endT).coerceAtLeast(0.0)
        }

        val activeMask = BooleanArray(nSteps)
        val halfDt = dtS * 0.5
        var legIdx = 0
        for (i in 0 until nSteps) {
            val ti = gridT[i]
            while (legIdx < legs.size && ti > legs[legIdx].endT + halfDt) {
                legIdx++
            }
            if (legIdx < legs.size && ti >= legs[legIdx].startT - halfDt) {
                activeMask[i] = true
            }
        }

        val byPid = sorted.groupBy { it.pid }
        val cols = linkedMapOf<String, DoubleArray>()

        val maxFastGap = maxOf(1, (4.0 / dtS).roundToInt())
        for ((pid, pts) in byPid) {
            val sums = DoubleArray(nSteps)
            val counts = IntArray(nSteps)
            for (p in pts) {
                val idx = ((p.tSec - tMin) / dtS).roundToInt().coerceIn(0, nSteps - 1)
                sums[idx] += p.value
                counts[idx] += 1
            }
            val raw = DoubleArray(nSteps) { i -> if (counts[i] > 0) sums[i] / counts[i] else Double.NaN }
            if (pid in FAST_INTERP_METRICS) {
                fillFastMetricPerLegInPlace(raw, activeMask, maxGapSteps = maxFastGap, maxEdgeSteps = maxFastGap)
            } else {
                forwardBackFillPerLegInPlace(raw, activeMask)
                fillEdgesInPlace(raw)
            }
            cols[pid] = raw
        }

        // Fuse 1 Hz GPS speed & altitude if present
        if (cleanGps.isNotEmpty()) {
            val gpsSpeed = DoubleArray(nSteps) { Double.NaN }
            val gpsAlt = DoubleArray(nSteps) { Double.NaN }
            for (g in cleanGps) {
                val idx = ((g.tSec - tMin) / dtS).roundToInt().coerceIn(0, nSteps - 1)
                g.speedMps?.takeIf { it.isFinite() }?.let { gpsSpeed[idx] = it * 3.6 }
                g.altitudeM?.takeIf { it.isFinite() }?.let { gpsAlt[idx] = it }
            }
            val maxGpsGap = maxOf(4, (5.0 / dtS).roundToInt())
            if (gpsSpeed.any { !it.isNaN() }) {
                fillFastMetricPerLegInPlace(gpsSpeed, activeMask, maxGapSteps = maxGpsGap, maxEdgeSteps = maxGpsGap)
                cols["gps_speed_kmh"] = gpsSpeed
            }
            if (gpsAlt.any { !it.isNaN() }) {
                forwardBackFillPerLegInPlace(gpsAlt, activeMask)
                fillEdgesInPlace(gpsAlt)
                cols["gps_alt_m"] = gpsAlt
            }
        }

        // Fuse 3D gravity-aligned IMU longitudinal & lateral acceleration if present
        if (imuSamples.isNotEmpty()) {
            val refSpeed = cols["gps_speed_kmh"]?.takeIf { arr -> arr.count { !it.isNaN() } > nSteps / 2 }
                ?: cols["speed_kmh"]
            if (refSpeed != null) {
                val aligned = ImuOrientationAligner.alignToGrid(imuSamples, gridT, refSpeed, dtS)
                if (aligned != null) {
                    cols["imu_long_ms2"] = aligned.first
                    cols["imu_lat_ms2"] = aligned.second
                }
            }
        }

        return UniformGrid(gridT, dtS, cols, cleanGps, activeMask, legCount, pausedS)
    }

    private fun fillFastMetricPerLegInPlace(
        arr: DoubleArray,
        activeMask: BooleanArray,
        maxGapSteps: Int,
        maxEdgeSteps: Int,
    ) {
        var i = 0
        val n = arr.size
        while (i < n) {
            if (!activeMask[i]) {
                arr[i] = 0.0
                i++
                continue
            }
            val legStart = i
            while (i < n && activeMask[i]) i++
            val legEnd = i - 1

            interpolateLinearInPlace(arr, legStart, legEnd, maxGapSteps)

            var firstValid = -1
            var lastValid = -1
            for (k in legStart..legEnd) {
                if (!arr[k].isNaN()) {
                    if (firstValid < 0) firstValid = k
                    lastValid = k
                }
            }
            if (firstValid >= 0) {
                if (firstValid - legStart <= maxEdgeSteps) {
                    val v = arr[firstValid]
                    for (k in legStart until firstValid) arr[k] = v
                }
                if (legEnd - lastValid <= maxEdgeSteps) {
                    val v = arr[lastValid]
                    for (k in (lastValid + 1)..legEnd) arr[k] = v
                }
            }
            for (k in legStart..legEnd) {
                if (arr[k].isNaN()) arr[k] = 0.0
            }
        }
    }

    private fun forwardBackFillPerLegInPlace(arr: DoubleArray, activeMask: BooleanArray) {
        var i = 0
        val n = arr.size
        while (i < n) {
            if (!activeMask[i]) {
                i++
                continue
            }
            val legStart = i
            while (i < n && activeMask[i]) i++
            val legEnd = i - 1

            var firstValid = -1
            for (k in legStart..legEnd) {
                if (!arr[k].isNaN()) {
                    firstValid = k
                    break
                }
            }
            if (firstValid < 0) continue
            val firstVal = arr[firstValid]
            for (k in legStart until firstValid) arr[k] = firstVal
            var last = firstVal
            for (k in firstValid..legEnd) {
                if (arr[k].isNaN()) arr[k] = last else last = arr[k]
            }
        }
    }

    private fun interpolateLinearInPlace(arr: DoubleArray, startIdx: Int, endIdx: Int, maxGapSteps: Int) {
        var prevValid = -1
        for (i in startIdx..endIdx) {
            if (!arr[i].isNaN()) {
                if (prevValid >= 0 && (i - prevValid) > 1 && (i - prevValid - 1) <= maxGapSteps) {
                    val v0 = arr[prevValid]
                    val v1 = arr[i]
                    val span = (i - prevValid).toDouble()
                    for (k in (prevValid + 1) until i) {
                        arr[k] = v0 + (v1 - v0) * ((k - prevValid) / span)
                    }
                }
                prevValid = i
            }
        }
    }

    private fun fillEdgesInPlace(arr: DoubleArray) {
        val firstValid = arr.indexOfFirst { !it.isNaN() }
        if (firstValid < 0) return
        for (i in 0 until firstValid) arr[i] = arr[firstValid]
        var last = arr[firstValid]
        for (i in firstValid until arr.size) {
            if (arr[i].isNaN()) arr[i] = last else last = arr[i]
        }
    }

    fun contiguousRuns(
        mask: BooleanArray,
        t: DoubleArray,
        minDurationS: Double,
        dtS: Double = 0.25,
    ): List<Pair<Double, Double>> {
        if (mask.isEmpty()) return emptyList()
        val out = mutableListOf<Pair<Double, Double>>()
        var inRun = false
        var startIdx = 0
        for (i in mask.indices) {
            if (mask[i] && !inRun) {
                inRun = true
                startIdx = i
            } else if (!mask[i] && inRun) {
                inRun = false
                val t0 = t[startIdx]
                val t1 = t[i - 1] + dtS
                if ((t1 - t0) + 1e-9 >= minDurationS) out.add(t0 to t1)
            }
        }
        if (inRun) {
            val t0 = t[startIdx]
            val t1 = t[mask.size - 1] + dtS
            if ((t1 - t0) + 1e-9 >= minDurationS) out.add(t0 to t1)
        }
        return out
    }

    fun rollingMean(arr: DoubleArray, windowSteps: Int): DoubleArray {
        if (arr.isEmpty() || windowSteps <= 1) return arr.copyOf()
        val out = DoubleArray(arr.size)
        var sum = 0.0
        var count = 0
        for (i in arr.indices) {
            val v = arr[i]
            if (!v.isNaN()) {
                sum += v
                count++
            }
            if (i >= windowSteps) {
                val old = arr[i - windowSteps]
                if (!old.isNaN()) {
                    sum -= old
                    count--
                }
            }
            out[i] = if (count > 0) sum / count else 0.0
        }
        return out
    }

    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }

    fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val pos = (q.coerceIn(0.0, 1.0) * (sorted.size - 1))
        val lo = floor(pos).toInt()
        val hi = minOf(sorted.size - 1, lo + 1)
        val frac = pos - lo
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    fun stdDev(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(variance)
    }

    fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rKm = 6371.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val rawA = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) * sin(dLon / 2) * sin(dLon / 2)
        val a = rawA.coerceIn(0.0, 1.0)
        return 2.0 * rKm * atan2(sqrt(a), sqrt(1.0 - a))
    }

    fun round1(v: Double): Double = round(v * 10.0) / 10.0
    fun round2(v: Double): Double = round(v * 100.0) / 100.0
    fun round3(v: Double): Double = round(v * 1000.0) / 1000.0
}
