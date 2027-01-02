package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.analytics.SeriesMath.round3
import com.carlog.model.DrivingEventRecord
import com.carlog.model.GpsSample
import com.carlog.model.RouteEventPin
import com.carlog.model.RoutePoint
import com.carlog.model.RoutePreviewPoint
import com.carlog.model.TripRoutePreview
import com.carlog.model.TripRouteTrace
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure JVM engine fusing 1 Hz GPS coordinates with the 4 Hz OBD-II analytics grid
 * to produce per-point speed, instant/running mileage, gear, RPM, boost, event pins,
 * and compact route preview thumbnails.
 */
object TripRouteBuilder {
    const val MAX_ACCURACY_M: Float = 40f
    const val MAX_IMPLIED_SPEED_KMH: Double = 250.0
    const val EVENT_MATCH_WINDOW_S: Double = 5.0

    fun buildRouteTrace(
        grid: UniformGrid,
        gpsSamples: List<GpsSample>,
        fuelRateLph: DoubleArray,
        gearAtStep: IntArray,
        events: List<DrivingEventRecord>,
        hasObdTelemetry: Boolean,
        maxPoints: Int = 800,
    ): TripRouteTrace {
        val cleanGps = filterGpsSamples(gpsSamples)
        if (cleanGps.isEmpty()) {
            return TripRouteTrace(points = emptyList(), hasObdTelemetry = hasObdTelemetry)
        }

        val nGrid = grid.size
        val obdSpeed = grid.col("speed_kmh")
        val rpmCol = grid.col("rpm")
        val loadCol = grid.col("engine_load_pct")
        val mapCol = grid.col("map_kpa")
        val baroCol = grid.col("baro_kpa")
        val gpsAltCol = grid.col("gps_alt_m")

        // Prefix cumulative fuel on the uniform grid so GPS gaps still preserve true fuel totals
        val cumFuelGrid = DoubleArray(nGrid)
        if (hasObdTelemetry && nGrid > 0 && fuelRateLph.isNotEmpty()) {
            val dtH = grid.dtS / 3600.0
            var acc = 0.0
            for (i in 0 until nGrid) {
                val r = fuelRateLph.getOrNull(i)?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                acc += r * dtH
                cumFuelGrid[i] = acc
            }
        }

        val tStartGrid = if (nGrid > 0) grid.t.first() else cleanGps.first().tSec
        val rawPoints = ArrayList<RoutePoint>(cleanGps.size)
        var cumDistKm = 0.0
        var prevKept: GpsSample? = null

        for (g in cleanGps) {
            val isGapJump = prevKept != null && (g.tSec - prevKept.tSec) > SeriesMath.SESSION_GAP_THRESHOLD_S
            val segDistKm = if (prevKept != null && !isGapJump) {
                SeriesMath.haversineKm(prevKept.lat, prevKept.lon, g.lat, g.lon)
            } else {
                0.0
            }
            val segDtS = if (prevKept != null && !isGapJump) maxOf(0.25, g.tSec - prevKept.tSec) else 1.0
            val impliedKmh = if (isGapJump) 0.0 else (segDistKm / segDtS) * 3600.0

            val idx = if (nGrid > 0) {
                ((g.tSec - tStartGrid) / grid.dtS).roundToInt().coerceIn(0, nGrid - 1)
            } else {
                -1
            }

            val gpsSpeedKmh = g.speedMps?.takeIf { it.isFinite() && it >= 0.0 }?.times(3.6)
            val obdSpeedKmh = if (hasObdTelemetry && idx >= 0) {
                obdSpeed?.get(idx)?.takeIf { it.isFinite() && it >= 0.0 }
            } else {
                null
            }
            val speedKmh = (obdSpeedKmh ?: gpsSpeedKmh ?: impliedKmh).coerceIn(0.0, MAX_IMPLIED_SPEED_KMH)

            // Ignore tiny stationary jitter < 2 m when essentially stopped and parked leg jumps
            if (prevKept != null && !isGapJump && (segDistKm >= 0.002 || speedKmh >= 2.0)) {
                cumDistKm += segDistKm
            }
            prevKept = g

            val altM = g.altitudeM?.takeIf { it.isFinite() }
                ?: (if (idx >= 0) gpsAltCol?.get(idx)?.takeIf { it.isFinite() } else null)
                ?: (if (idx >= 0) baroCol?.get(idx)?.takeIf { it.isFinite() }?.let { p ->
                    44330.0 * (1.0 - (p.coerceIn(60.0, 108.0) / 101.325).pow(0.1903))
                } else null)

            val rpm = if (hasObdTelemetry && idx >= 0) {
                rpmCol?.get(idx)?.takeIf { it.isFinite() }?.coerceAtLeast(0.0)
            } else {
                null
            }
            val load = if (hasObdTelemetry && idx >= 0) {
                loadCol?.get(idx)?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)
            } else {
                null
            }
            val gear = if (hasObdTelemetry && idx >= 0 && idx < gearAtStep.size) {
                gearAtStep[idx]
            } else {
                null
            }
            val boostBar = if (hasObdTelemetry && idx >= 0 && mapCol != null) {
                val m = mapCol[idx]
                val b = baroCol?.get(idx)?.takeIf { it.isFinite() } ?: 97.0
                if (m.isFinite()) ((m - b) / 100.0).coerceAtLeast(-0.2) else null
            } else {
                null
            }
            val fuelRate = if (hasObdTelemetry && idx >= 0 && idx < fuelRateLph.size) {
                fuelRateLph[idx].takeIf { it.isFinite() }?.coerceAtLeast(0.0)
            } else {
                null
            }
            val isDfco = hasObdTelemetry &&
                speedKmh > 15.0 &&
                (rpm ?: 0.0) > 1000.0 &&
                (load ?: 100.0) < 2.0

            val instantKml = if (hasObdTelemetry && !isDfco && speedKmh >= 3.0 && fuelRate != null && fuelRate >= 0.15) {
                round1((speedKmh / fuelRate).coerceAtMost(99.9))
            } else {
                null
            }
            val cumFuel = if (hasObdTelemetry && idx >= 0) cumFuelGrid[idx] else 0.0
            val runningAvg = if (hasObdTelemetry && cumDistKm >= 0.1 && cumFuel >= 0.01) {
                round1((cumDistKm / cumFuel).coerceAtMost(99.9))
            } else {
                null
            }

            rawPoints.add(
                RoutePoint(
                    tSec = round2(g.tSec),
                    lat = g.lat,
                    lon = g.lon,
                    altitudeM = altM?.let { round1(it) },
                    speedKmh = round1(speedKmh),
                    instantKmPerL = instantKml,
                    isDfco = isDfco,
                    fuelRateLph = fuelRate?.let { round2(it) },
                    rpm = rpm?.let { round1(it) },
                    gear = gear,
                    engineLoadPct = load?.let { round1(it) },
                    boostBar = boostBar?.let { round2(it) },
                    cumDistanceKm = round3(cumDistKm),
                    cumFuelLitres = round3(cumFuel),
                    runningAvgKmPerL = runningAvg,
                )
            )
        }

        val eventPins = matchEventPins(events, rawPoints)
        val finalPoints = downsampleRoutePoints(rawPoints, maxPoints.coerceAtLeast(2))

        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        for (p in finalPoints) {
            if (p.lat < minLat) minLat = p.lat
            if (p.lat > maxLat) maxLat = p.lat
            if (p.lon < minLon) minLon = p.lon
            if (p.lon > maxLon) maxLon = p.lon
        }

        return TripRouteTrace(
            points = finalPoints,
            eventPins = eventPins,
            minLat = if (minLat.isFinite()) minLat else 0.0,
            maxLat = if (maxLat.isFinite()) maxLat else 0.0,
            minLon = if (minLon.isFinite()) minLon else 0.0,
            maxLon = if (maxLon.isFinite()) maxLon else 0.0,
            hasObdTelemetry = hasObdTelemetry,
        )
    }

    fun buildRoutePreview(
        trace: TripRouteTrace,
        maxPreviewPoints: Int = 80,
    ): TripRoutePreview? {
        if (trace.points.size < 2) return null
        val sampled = downsampleEvenly(trace.points, maxPreviewPoints.coerceAtLeast(2))
        return TripRoutePreview(
            points = sampled.map {
                RoutePreviewPoint(
                    lat = it.lat,
                    lon = it.lon,
                    speedKmh = it.speedKmh,
                    instantKmPerL = it.instantKmPerL,
                )
            },
            minLat = trace.minLat,
            maxLat = trace.maxLat,
            minLon = trace.minLon,
            maxLon = trace.maxLon,
            pointCount = trace.points.size,
        )
    }

    internal fun filterGpsSamples(raw: List<GpsSample>): List<GpsSample> {
        if (raw.isEmpty()) return emptyList()
        val valid = raw
            .filter { g ->
                g.tSec.isFinite() &&
                    g.lat.isFinite() && g.lon.isFinite() &&
                    g.lat in -90.0..90.0 && g.lon in -180.0..180.0 &&
                    !(abs(g.lat) < 1e-6 && abs(g.lon) < 1e-6) &&
                    (g.accuracyM == null || (g.accuracyM!!.isFinite() && g.accuracyM!! in 0f..MAX_ACCURACY_M))
            }
            .sortedBy { it.tSec }

        if (valid.size <= 1) return valid
        val out = ArrayList<GpsSample>(valid.size)
        var last = valid.first()
        out.add(last)
        for (i in 1 until valid.size) {
            val cur = valid[i]
            val dt = cur.tSec - last.tSec
            if (dt < 0.05) continue
            val distKm = SeriesMath.haversineKm(last.lat, last.lon, cur.lat, cur.lon)
            val impliedKmh = (distKm / dt) * 3600.0
            if (impliedKmh > MAX_IMPLIED_SPEED_KMH) {
                // Teleportation spike; discard outlier fix
                continue
            }
            out.add(cur)
            last = cur
        }
        return out
    }

    private fun matchEventPins(
        events: List<DrivingEventRecord>,
        points: List<RoutePoint>,
    ): List<RouteEventPin> {
        if (events.isEmpty() || points.isEmpty()) return emptyList()
        val pins = mutableListOf<RouteEventPin>()
        for (ev in events) {
            val nearest = findNearestByTime(points, ev.tStart) ?: continue
            if (abs(nearest.tSec - ev.tStart) <= EVENT_MATCH_WINDOW_S) {
                pins.add(
                    RouteEventPin(
                        type = ev.type,
                        tStart = ev.tStart,
                        lat = nearest.lat,
                        lon = nearest.lon,
                        severity = ev.severity,
                        label = humanEventLabel(ev.type),
                    )
                )
            }
        }
        return pins
    }

    private fun findNearestByTime(points: List<RoutePoint>, tTarget: Double): RoutePoint? {
        if (points.isEmpty()) return null
        var lo = 0
        var hi = points.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (points[mid].tSec < tTarget) lo = mid + 1 else hi = mid
        }
        val cand = points[lo]
        val prev = points.getOrNull(lo - 1) ?: return cand
        return if (abs(prev.tSec - tTarget) <= abs(cand.tSec - tTarget)) prev else cand
    }

    private fun downsampleRoutePoints(points: List<RoutePoint>, maxPoints: Int): List<RoutePoint> {
        if (points.size <= maxPoints) return points
        val keep = sortedSetOf<Int>()
        keep.add(0)
        keep.add(points.lastIndex)

        // Preserve peak speed point
        var peakSpeedIdx = 0
        var maxSpd = -1.0
        for (i in points.indices) {
            if (points[i].speedKmh > maxSpd) {
                maxSpd = points[i].speedKmh
                peakSpeedIdx = i
            }
        }
        keep.add(peakSpeedIdx)

        val slots = (maxPoints - keep.size).coerceAtLeast(1)
        val stride = (points.lastIndex.toDouble()) / (slots + 1).toDouble()
        for (k in 1..slots) {
            val idx = (k * stride).roundToInt().coerceIn(1, points.lastIndex - 1)
            keep.add(idx)
        }
        return keep.map { points[it] }
    }

    private fun <T> downsampleEvenly(items: List<T>, maxCount: Int): List<T> {
        if (items.size <= maxCount) return items
        val out = ArrayList<T>(maxCount)
        val step = (items.size - 1).toDouble() / (maxCount - 1).toDouble()
        for (i in 0 until maxCount) {
            val idx = (i * step).roundToInt().coerceIn(0, items.lastIndex)
            out.add(items[idx])
        }
        return out
    }

    fun humanEventLabel(type: String): String = when (type) {
        "harsh_brake" -> "Harsh Brake"
        "harsh_accel" -> "Harsh Accel"
        "harsh_corner" -> "Harsh Corner"
        "lugging" -> "Engine Lug"
        "over_rev" -> "Over-Rev"
        "cold_abuse" -> "Cold Rev"
        "rich_smoke_limit" -> "Smoke Risk"
        "turbo_overboost" -> "Overboost"
        "clutch_slip" -> "Clutch Slip"
        "long_idle" -> "Long Idle"
        else -> type.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }
}
