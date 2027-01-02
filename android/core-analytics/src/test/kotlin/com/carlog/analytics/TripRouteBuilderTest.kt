package com.carlog.analytics

import com.carlog.model.DrivingEventRecord
import com.carlog.model.GpsSample
import com.carlog.model.SamplePoint
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TripRouteBuilderTest {

    @Test
    fun fusesObdAndGpsPerPointWithDfcoAndEventPins() {
        val t0 = 1_700_000_000.0
        val samples = mutableListOf<SamplePoint>()
        val gps = mutableListOf<GpsSample>()

        // 60 seconds drive: 0..39 cruising at 72 km/h in 4th/5th gear, 40..59 DFCO coasting
        for (i in 0 until 60) {
            val t = t0 + i
            val lat = 17.4300 + i * 0.00018 // ~20 m/s = 72 km/h northward
            val lon = 78.4000
            val isDfcoPhase = i >= 40
            val speed = if (isDfcoPhase) 60.0 else 72.0
            val rpm = if (isDfcoPhase) 1850.0 else 2100.0
            val load = if (isDfcoPhase) 0.5 else 45.0

            gps.add(GpsSample(tSec = t, lat = lat, lon = lon, speedMps = speed / 3.6, altitudeM = 540.0 + i * 0.2, accuracyM = 5f))
            samples.add(SamplePoint(t, "rpm", rpm))
            samples.add(SamplePoint(t, "speed_kmh", speed))
            samples.add(SamplePoint(t, "engine_load_pct", load))
            samples.add(SamplePoint(t, "map_kpa", if (isDfcoPhase) 99.0 else 155.0))
            samples.add(SamplePoint(t, "baro_kpa", 96.0))
        }

        val result = BrezzaTripAnalyticsPipeline.analyzeTrip(samples = samples, gpsSamples = gps)
        val trace = result.routeTrace

        assertThat(trace.hasObdTelemetry).isTrue()
        assertThat(trace.points).hasSize(60)
        assertThat(trace.minLat).isWithin(1e-6).of(17.4300)
        assertThat(trace.maxLat).isGreaterThan(17.4400)

        val cruisePt = trace.points[20]
        assertThat(cruisePt.speedKmh).isWithin(1.0).of(72.0)
        assertThat(cruisePt.isDfco).isFalse()
        assertThat(cruisePt.instantKmPerL).isNotNull()
        assertThat(cruisePt.instantKmPerL!!).isGreaterThan(10.0)
        assertThat(cruisePt.boostBar).isNotNull()
        assertThat(cruisePt.boostBar!!).isWithin(0.05).of(0.59)
        assertThat(cruisePt.cumDistanceKm).isGreaterThan(0.3)

        val dfcoPt = trace.points[50]
        assertThat(dfcoPt.isDfco).isTrue()
        assertThat(dfcoPt.instantKmPerL).isNull()
        assertThat(dfcoPt.fuelRateLph).isWithin(0.01).of(0.0)
        assertThat(dfcoPt.runningAvgKmPerL).isNotNull()

        // Route preview attached to FullTripStats
        val preview = result.stats.routePreview
        assertThat(preview).isNotNull()
        assertThat(preview!!.pointCount).isEqualTo(60)
        assertThat(preview.points.size).isAtMost(80)
        assertThat(result.stats.algoVersion).isEqualTo(4)
    }

    @Test
    fun filtersAccuracyNonFiniteAndTeleportationSpikes() {
        val t0 = 1_700_000_000.0
        val raw = listOf(
            GpsSample(t0, 17.4300, 78.4000, speedMps = 10.0, accuracyM = 6f),
            GpsSample(t0 + 1, Double.NaN, 78.4001, speedMps = 10.0, accuracyM = 5f), // non-finite
            GpsSample(t0 + 2, 0.0, 0.0, speedMps = 10.0, accuracyM = 5f), // null island
            GpsSample(t0 + 3, 17.4303, 78.4000, speedMps = 10.0, accuracyM = 75f), // noisy >40m
            GpsSample(t0 + 4, 18.4300, 78.4000, speedMps = 10.0, accuracyM = 5f), // >100 km teleport in 4s
            GpsSample(t0 + 5, 17.4305, 78.4000, speedMps = 11.0, accuracyM = 6f), // clean
        )
        val filtered = TripRouteBuilder.filterGpsSamples(raw)
        assertThat(filtered).hasSize(2)
        assertThat(filtered.first().tSec).isEqualTo(t0)
        assertThat(filtered.last().tSec).isEqualTo(t0 + 5)
    }

    @Test
    fun downsamplesLongRoutesPreservingEndpointsAndPeakSpeed() {
        val t0 = 1_700_000_000.0
        val gps = (0 until 400).map { i ->
            val spd = if (i == 237) 35.0 else 15.0 // 126 km/h peak at index 237
            GpsSample(
                tSec = t0 + i,
                lat = 17.4300 + i * 0.00013,
                lon = 78.4000 + i * 0.00002,
                speedMps = spd,
                accuracyM = 4f,
            )
        }
        val grid = SeriesMath.resampleToGrid(emptyList(), gps)
        val events = listOf(
            DrivingEventRecord("harsh_brake", t0 + 100.0, t0 + 102.0, 4.2),
            DrivingEventRecord("over_rev", t0 + 9999.0, t0 + 10001.0, 4200.0), // outside window
        )

        val trace = TripRouteBuilder.buildRouteTrace(
            grid = grid,
            gpsSamples = gps,
            fuelRateLph = DoubleArray(grid.size),
            gearAtStep = IntArray(grid.size),
            events = events,
            hasObdTelemetry = false,
            maxPoints = 50,
        )

        assertThat(trace.points.size).isAtMost(50)
        assertThat(trace.points.first().tSec).isWithin(0.01).of(t0)
        assertThat(trace.points.last().tSec).isWithin(0.01).of(t0 + 399.0)
        assertThat(trace.points.any { it.speedKmh >= 120.0 }).isTrue()
        assertThat(trace.eventPins).hasSize(1)
        assertThat(trace.eventPins.first().label).isEqualTo("Harsh Brake")
    }

    @Test
    fun gpsOnlyTripProducesZeroFakeRpmAndNoFuelConsumption() {
        val t0 = 1_700_000_000.0
        val gps = (0 until 90).map { i ->
            GpsSample(
                tSec = t0 + i,
                lat = 17.4300 + i * 0.00012,
                lon = 78.4000,
                speedMps = 13.0, // ~46.8 km/h
                altitudeM = 550.0,
                accuracyM = 5f,
            )
        }

        val result = BrezzaTripAnalyticsPipeline.analyzeTrip(
            samples = emptyList(),
            gpsSamples = gps,
        )

        assertThat(result.stats.trip.distanceSource).isEqualTo("gps_fused")
        assertThat(result.stats.trip.distanceKm).isGreaterThan(0.9)
        assertThat(result.stats.trip.avgRpm).isEqualTo(0.0)
        assertThat(result.stats.trip.maxRpm).isEqualTo(0.0)
        assertThat(result.stats.fuel.fuelMethod).isEqualTo("gps_only_no_obd")
        assertThat(result.stats.fuel.fuelLitres).isEqualTo(0.0)
        assertThat(result.stats.fuel.kmPerL).isNull()
        assertThat(result.stats.routePreview).isNotNull()
        assertThat(result.routeTrace.hasObdTelemetry).isFalse()
        assertThat(result.routeTrace.points.first().rpm).isNull()
        assertThat(result.routeTrace.points.first().instantKmPerL).isNull()
    }

    @Test
    fun routeTraceDoesNotAddParkedGapJumpToCumulativeDistance() {
        val t0 = 1_700_000_000.0
        val degPerSec = 10.0 / 111_320.0 // 10 m/s = 36 km/h northward
        val gps = mutableListOf<GpsSample>()

        // Leg 1: 60 points (~0.59 km)
        for (i in 0 until 60) {
            gps.add(
                GpsSample(
                    tSec = t0 + i,
                    lat = 17.4300 + i * degPerSec,
                    lon = 78.4000,
                    speedMps = 10.0,
                    accuracyM = 5f,
                )
            )
        }
        // 30-min parked break + ~200 m parking-lot offset, then Leg 2: 60 points (~0.59 km)
        val leg2StartLat = 17.4300 + 59 * degPerSec + (200.0 / 111_320.0)
        for (i in 0 until 60) {
            gps.add(
                GpsSample(
                    tSec = t0 + 1860.0 + i,
                    lat = leg2StartLat + i * degPerSec,
                    lon = 78.4000,
                    speedMps = 10.0,
                    accuracyM = 5f,
                )
            )
        }

        val result = BrezzaTripAnalyticsPipeline.analyzeTrip(samples = emptyList(), gpsSamples = gps)
        val totalCumKm = result.routeTrace.points.last().cumDistanceKm
        // Active driving distance is ~1.18 km; the 0.20 km jump across the 30-min break must be excluded
        assertThat(totalCumKm).isWithin(0.05).of(1.18)
        assertThat(totalCumKm).isLessThan(1.25)
        assertThat(result.stats.trip.legCount).isEqualTo(2)
        assertThat(result.stats.trip.pausedS).isWithin(2.0).of(1800.0)
    }
}
