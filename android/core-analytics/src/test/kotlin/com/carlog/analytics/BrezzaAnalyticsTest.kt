package com.carlog.analytics

import com.carlog.model.BrezzaConfig
import com.carlog.model.ImuSample
import com.carlog.model.SamplePoint
import com.carlog.obd.BrezzaPidRegistry
import com.carlog.obd.JsonlReplayTransport
import com.carlog.obd.ObdFrameParser
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

class BrezzaAnalyticsTest {
    @Test
    fun detectsEgrFlowEfficiencyVgtSpoolRailRippleDualPedalAndLowAfr() {
        val samples = mutableListOf<SamplePoint>()
        // 120 s synthetic Brezza drive covering cold closed-EGR calibration, warm open-EGR flow,
        // VGT spool step-in, warm idle rail ripple, dual-pedal mismatch, and rich smoke excursion
        for (step in 0 until 240) { // 0.25 s steps = 60 s
            val t = step * 0.25
            val coolant = if (t < 15.0) 35.0 else 84.0
            var rpm = 780.0
            var speed = 0.0
            var load = 20.0
            var mapKpa = 98.0
            var mafGps = 9.15
            var egrCmd = 2.0
            var railKpa = 29000.0
            var pedalD = 14.9
            var pedalE = 7.45

            when {
                // 0..10 s: cold idle, EGR closed (2%), MAF = 9.15 g/s -> learns eta_v ~= 0.98
                t < 10.0 -> Unit
                // 10..25 s: warm idle with EGR commanded 58%, actual MAF drops to 5.2 g/s (~48% exhaust!)
                // + AC ON (load = 30%) + intentional rail pressure hunting (+-25 bar!)
                t < 25.0 -> {
                    rpm = 820.0
                    load = 30.0
                    egrCmd = 58.0
                    mafGps = 5.20
                    railKpa = 29000.0 + if (step % 2 == 0) 2500.0 else -2500.0 // std = 25 bar
                }
                // 25..40 s: VGT spool test in 3rd gear (light cruise t=25..26, step-in at t=26 s, boost crosses +50 kPa at t=27.85 s)
                t < 40.0 -> {
                    rpm = 1600.0 + (t - 25.0) * 80.0
                    speed = 23.8 * (rpm / 1000.0)
                    egrCmd = 0.0
                    if (t < 26.0) {
                        load = 30.0
                        pedalD = 25.0
                        pedalE = 12.5
                        mapKpa = 110.0
                        railKpa = 45000.0
                        mafGps = 30.0
                    } else {
                        load = 85.0
                        pedalD = 68.0
                        pedalE = 34.0
                        mapKpa = if (t < 28.0) {
                            110.0 + (t - 26.0) * 20.0 // reaches 147 (+50 over 97 baro) at t=27.85 s -> 1.85 s spool!
                        } else {
                            215.0 // +118 kPa gauge boost
                        }
                        railKpa = 148000.0 // 1480 bar peak
                        // Simulate smoke-limit low AFR at t=32..36 s (MAF drops to 18 g/s while load=85% @ 2400 RPM)
                        mafGps = if (t in 32.0..36.0) 18.0 else 48.0
                    }
                }
                // 40..60 s: slow creep (< 2 km/h) with dual-track pedal mismatch (D=22%, E=7.45% -> |22 - 14.9| = 7.1%!)
                else -> {
                    speed = 1.5
                    rpm = 1050.0
                    mafGps = 12.3 // Physically consistent with 1050 RPM, 98 kPa, EGR closed
                    pedalD = 22.0
                    pedalE = 7.45
                }
            }

            samples.add(SamplePoint(t, "rpm", rpm))
            samples.add(SamplePoint(t, "speed_kmh", speed))
            samples.add(SamplePoint(t, "engine_load_pct", load))
            samples.add(SamplePoint(t, "coolant_c", coolant))
            samples.add(SamplePoint(t, "iat_c", 22.0))
            samples.add(SamplePoint(t, "map_kpa", mapKpa))
            samples.add(SamplePoint(t, "baro_kpa", 97.0))
            samples.add(SamplePoint(t, "maf_gps", mafGps))
            samples.add(SamplePoint(t, "egr_cmd_pct", egrCmd))
            samples.add(SamplePoint(t, "rail_pressure_kpa", railKpa))
            samples.add(SamplePoint(t, "pedal_pct", pedalD))
            samples.add(SamplePoint(t, "pedal_e_pct", pedalE))
            samples.add(SamplePoint(t, "battery_v", 14.2))
            samples.add(SamplePoint(t, "ecu_voltage_v", 14.5))
        }

        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples)
        val h = res.stats.engineHealth

        assertThat(h.actualEgrPctMedian).isWithin(6.0).of(46.0)
        assertThat(h.egrFlowRatio).isGreaterThan(0.65)
        assertThat(h.vgtSpoolTo50kpaS).isWithin(0.6).of(1.85)
        assertThat(h.peakRailBar).isWithin(20.0).of(1480.0)
        assertThat(h.warmIdleRailStdBar).isGreaterThan(18.0)
        assertThat(h.pedalTrackMaxErrPct).isGreaterThan(5.0)
        assertThat(h.voltageBusOffsetV).isWithin(0.05).of(0.30)
        assertThat(res.stats.fuel.acOnIdleS).isAtLeast(10.0)
        assertThat(res.stats.fuel.smokeRiskSeconds).isGreaterThan(2.0)
        assertThat(res.events.map { it.type }).contains("rich_smoke_limit")
    }

    @Test
    fun detectsClutchSlipZdiCruiseControlAndVirtualDynoPull() {
        val samples = mutableListOf<SamplePoint>()
        // 1. 0..20 s: 4th-gear drive (ratio 33.2) with Clutch Slip at t=8..11 s (RPM flares +12% while speed barely rises)
        // 2. 20..40 s: ZDi+ Cruise Control at 85 km/h in 5th gear (load=40%, pedal resting at 14.9%!)
        // 3. 40..55 s: Manual highway at 85 km/h in 5th gear (pedal = 42%)
        // 4. 55..70 s: Clean 3rd-gear full-throttle elasticity pull from 38 km/h -> 84 km/h
        for (step in 0 until 280) {
            val t = step * 0.25
            var rpm: Double
            var speed: Double
            var load: Double
            var pedalD: Double

            when {
                t < 20.0 -> {
                    val baseSpeed = 66.4
                    if (t in 8.0..11.0) {
                        val dtSlip = t - 8.0
                        speed = baseSpeed + dtSlip * 0.5
                        rpm = 2150.0 + dtSlip * 120.0 // Ratio drops from 33.2 to ~27.5 (~17% slip) while RPM climbs!
                    } else {
                        speed = baseSpeed
                        rpm = baseSpeed / 33.2 * 1000.0
                    }
                    load = 85.0
                    pedalD = 62.0
                }
                t < 40.0 -> {
                    speed = 85.0
                    rpm = 85.0 / 42.5 * 1000.0
                    load = 38.0
                    pedalD = 14.9 // Foot off pedal -> Cruise Control active!
                }
                t < 55.0 -> {
                    speed = 85.0
                    rpm = 85.0 / 42.5 * 1000.0
                    load = 46.0
                    pedalD = 42.0 // Right foot active
                }
                else -> {
                    // 3rd gear (ratio 23.8) pull: 38 km/h -> 84 km/h in 9.2 s (~5 km/h/s = 1.39 m/s^2)
                    val dtPull = t - 55.0
                    speed = (38.0 + dtPull * 5.0).coerceAtMost(84.0)
                    rpm = speed / 23.8 * 1000.0
                    load = 96.0
                    pedalD = 82.0
                }
            }
            samples.add(SamplePoint(t, "rpm", rpm))
            samples.add(SamplePoint(t, "speed_kmh", speed))
            samples.add(SamplePoint(t, "engine_load_pct", load))
            samples.add(SamplePoint(t, "pedal_pct", pedalD))
            samples.add(SamplePoint(t, "baro_kpa", 97.0))
            samples.add(SamplePoint(t, "iat_c", 28.0))
        }

        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples)
        val dt = res.stats.drivetrain
        val dyno = res.stats.virtualDyno

        assertThat(dt.clutchSlipEvents).isAtLeast(1)
        assertThat(dt.maxClutchSlipPct).isGreaterThan(5.0)
        assertThat(dt.cruiseDistanceKm).isGreaterThan(0.35)
        assertThat(dt.cruiseKmPerL).isNotNull()
        assertThat(dt.manualHighwayKmPerL).isNotNull()
        // Cruise used lower load (38% vs 46%) -> strictly higher km/L than manual!
        assertThat(dt.cruiseKmPerL!!).isGreaterThan(dt.manualHighwayKmPerL!!)

        assertThat(dyno.pull3rd40To80S).isWithin(0.8).of(8.0)
        assertThat(dyno.estimatedPeakWheelBhp).isWithin(25.0).of(68.0)
    }

    @Test
    fun calibratesDieselConstantsAndAlignsTiltedPhoneImu() {
        val trueCLoad = 0.0048
        val trueCIdle = 0.22
        val windows = listOf(
            CalibrationWindow(trueCLoad * 5200.0 + trueCIdle * 14.0, 5200.0, 14.0),
            CalibrationWindow(trueCLoad * 7100.0 + trueCIdle * 9.0, 7100.0, 9.0),
            CalibrationWindow(trueCLoad * 4400.0 + trueCIdle * 16.0, 4400.0, 16.0),
        )
        val fitted = DieselFuelAndAirAnalyzer.calibrateCoefficients(windows, BrezzaConfig().fuelSettings)
        assertThat(fitted.calibrated).isTrue()
        assertThat(fitted.cLoad).isWithin(0.0001).of(trueCLoad)
        assertThat(fitted.cIdle).isWithin(0.01).of(trueCIdle)

        // Tilted phone at 45 deg yaw in cupholder: vehicle accelerates +3.0 m/s^2 for 4 s, then brakes -4.2 m/s^2 for 3 s
        val samples = mutableListOf<SamplePoint>()
        val imu = mutableListOf<ImuSample>()
        val theta = Math.PI / 4.0
        for (i in 0 until 80) {
            val t = i * 0.25
            val aTrue = when {
                t in 2.0..6.0 -> 3.0
                t in 10.0..13.0 -> -4.2
                else -> 0.0
            }
            val speedKmh = when {
                t < 2.0 -> 10.0
                t <= 6.0 -> 10.0 + 3.0 * (t - 2.0) * 3.6
                t < 10.0 -> 53.2
                t <= 13.0 -> (53.2 - 4.2 * (t - 10.0) * 3.6).coerceAtLeast(5.0)
                else -> 5.0
            }
            samples.add(SamplePoint(t, "speed_kmh", speedKmh))
            samples.add(SamplePoint(t, "rpm", 1800.0))
            imu.add(
                ImuSample(
                    tSec = t,
                    linAx = (aTrue * cos(theta)).toFloat(),
                    linAy = (aTrue * sin(theta)).toFloat(),
                    linAz = 0f,
                    gravX = 0f,
                    gravY = 0f,
                    gravZ = 9.81f,
                    gyroNormRadS = 0.05f,
                )
            )
        }
        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples, imuSamples = imu)
        val evTypes = res.events.map { it.type }
        assertThat(evTypes).contains("harsh_accel")
        assertThat(evTypes).contains("harsh_brake")
        assertThat(res.events.first { it.type == "harsh_brake" }.details["source"]).isEqualTo("phone_imu")
    }

    @Test
    fun replaysPythonCityAndHighwayFixturesWithGoldenCrossPlatformParity() {
        // Use Python's default fuel seed constants so both stacks are compared apples-to-apples
        val pythonFuelCoeffs = CalibratedFuelCoeffs(cLoad = 0.0044, cIdle = 0.60, calibrated = false, windowsUsed = 0)

        fun decodeFixtureSamples(fixtureName: String): List<SamplePoint> {
            val file = listOf(
                File("../../tests/fixtures/$fixtureName"),
                File("../tests/fixtures/$fixtureName"),
                File("tests/fixtures/$fixtureName"),
            ).firstOrNull { it.isFile }
            assertThat(file).isNotNull()
            val replay = JsonlReplayTransport(file!!.readLines())
            val pts = mutableListOf<SamplePoint>()
            var started = false
            for (rec in replay.allRecords) {
                val cmd = rec.cmd.trim().uppercase(java.util.Locale.US)
                if (cmd == "ATRV") {
                    BrezzaPidRegistry.parseAtrvVoltage(rec.resp)?.let {
                        if (started) pts.add(SamplePoint(rec.t, "battery_v", it))
                    }
                } else if (cmd.startsWith("01") && cmd !in setOf("0100", "0120", "0140", "0101")) {
                    for (p in ObdFrameParser.parsePayloads(rec.resp)) {
                        val decoded = ObdFrameParser.decodeMode01Payload(p)
                        if (!started && (decoded["rpm"] ?: 0.0) > 0.0) started = true
                        if (started) {
                            for ((k, v) in decoded) pts.add(SamplePoint(rec.t, k, v))
                        }
                    }
                }
            }
            return pts
        }

        // Golden Python city_drive.jsonl: dist=1.137 km, dur=109.5 s, fuel=0.139 L, eco=46.5, city, harsh_brake
        val cityRes = BrezzaTripAnalyticsPipeline.analyzeTrip(
            samples = decodeFixtureSamples("city_drive.jsonl"),
            fuelCoeffs = pythonFuelCoeffs,
        )
        assertThat(cityRes.stats.trip.distanceKm).isWithin(0.05).of(1.137)
        assertThat(cityRes.stats.trip.durationS).isWithin(2.0).of(109.5)
        assertThat(cityRes.stats.trip.driveType).isEqualTo("city")
        assertThat(cityRes.stats.fuel.fuelLitres).isWithin(0.015).of(0.139)
        assertThat(cityRes.stats.behaviour.ecoScore).isWithin(3.0).of(46.5)
        assertThat(cityRes.events.map { it.type }).contains("harsh_brake")

        // Golden Python highway_drive.jsonl: dist=2.972 km, dur=157.0 s, fuel=0.183 L, eco=74.1, highway
        val hwyRes = BrezzaTripAnalyticsPipeline.analyzeTrip(
            samples = decodeFixtureSamples("highway_drive.jsonl"),
            fuelCoeffs = pythonFuelCoeffs,
        )
        assertThat(hwyRes.stats.trip.distanceKm).isWithin(0.08).of(2.972)
        assertThat(hwyRes.stats.trip.durationS).isWithin(2.0).of(157.0)
        assertThat(hwyRes.stats.trip.driveType).isEqualTo("highway")
        assertThat(hwyRes.stats.fuel.fuelLitres).isWithin(0.02).of(0.183)
        assertThat(hwyRes.stats.behaviour.ecoScore).isWithin(3.0).of(74.1)
    }

    @Test
    fun handlesSmartAlternatorFloatVoltageAndExcludesNeutralCoastingFromCruise() {
        val samples = mutableListOf<SamplePoint>()
        for (step in 0 until 120) { // 30 s
            val t = step * 0.25
            // First 6 s: smart alternator charges at 14.4 V; remaining 24 s: floats at 12.6 V
            val battV = if (t < 6.0) 14.4 else 12.6
            // Neutral coasting from 62 km/h down to 47 km/h at idle RPM (870) and idle load (21%), foot off pedal (14.5%)
            val speed = 62.0 - (t / 30.0) * 15.0
            samples.add(SamplePoint(t, "rpm", 870.0))
            samples.add(SamplePoint(t, "speed_kmh", speed))
            samples.add(SamplePoint(t, "engine_load_pct", 21.0))
            samples.add(SamplePoint(t, "pedal_pct", 14.5))
            samples.add(SamplePoint(t, "battery_v", battV))
        }
        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples)
        assertThat(res.stats.engineHealth.chargingVoltageV).isWithin(0.05).of(14.4)
        val (_, alerts) = DdisHealthAndDriftAnalyzer.evaluateHealthTrends(
            res.stats.engineHealth.toMetricMap().toList(),
            BrezzaConfig().health,
        )
        assertThat(alerts.map { it.metric }).doesNotContain("charging_voltage_v")
        assertThat(res.stats.drivetrain.cruiseActiveS).isEqualTo(0.0)
        assertThat(res.stats.drivetrain.cruiseDistanceKm).isEqualTo(0.0)
    }

    @Test
    fun gpsOnlyFallbackWithoutObdSpeedProducesFiniteTripAndFuelStats() {
        // OBD samples omit speed_kmh; GPS samples start late and end early (leaving edges that used to be NaN)
        val obd = (0..40).map { i -> SamplePoint(1000.0 + i * 0.25, "rpm", 1600.0) }
        val gps = listOf(
            com.carlog.model.GpsSample(tSec = 1002.0, lat = 17.4000, lon = 78.4000, altitudeM = 540.0, speedMps = 10.0, accuracyM = 5f),
            com.carlog.model.GpsSample(tSec = 1005.0, lat = 17.4003, lon = 78.4000, altitudeM = 541.0, speedMps = 10.0, accuracyM = 5f),
            com.carlog.model.GpsSample(tSec = 1008.0, lat = 17.4006, lon = 78.4000, altitudeM = 542.0, speedMps = 10.0, accuracyM = 5f),
        )

        val grid = SeriesMath.resampleToGrid(obd, gpsSamples = gps)
        val gpsSpeed = grid.col("gps_speed_kmh")!!
        assertThat(gpsSpeed.all { it.isFinite() }).isTrue()

        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(obd, gpsSamples = gps)
        assertThat(res.stats.trip.distanceKm.isFinite()).isTrue()
        assertThat(res.stats.trip.distanceKm).isGreaterThan(0.0)
        assertThat(res.stats.fuel.fuelLitres.isFinite()).isTrue()
    }

    @Test
    fun resamplerCapsClockJumpOutliersAndClampsAntipodalHaversine() {
        val samples = mutableListOf(
            SamplePoint(0.0, "speed_kmh", 20.0), // corrupt 1970 clock-jump outlier
            SamplePoint(1_700_000_000.0, "speed_kmh", Double.NaN),
        )
        for (i in 0..40) {
            samples.add(SamplePoint(1_700_000_000.0 + i * 0.25, "speed_kmh", 40.0))
        }
        val grid = SeriesMath.resampleToGrid(samples, dtS = 0.25, maxSteps = 500)
        assertThat(grid.size).isAtMost(500)
        assertThat(grid.size).isGreaterThan(0)

        val antipodalKm = SeriesMath.haversineKm(0.0, 0.0, 0.0, 180.0)
        assertThat(antipodalKm.isFinite()).isTrue()
        assertThat(antipodalKm).isGreaterThan(20_000.0)
    }

    @Test
    fun reportsPerEventLocalMinAfrLocalPeakBoostAndHotTurboPeakLoadSeverity() {
        val samples = mutableListOf<SamplePoint>()
        // 30 s drive with two distinct smoke/overboost episodes of different magnitudes + hot shutdown
        for (step in 0 until 120) {
            val t = step * 0.25
            val rpm = 2600.0
            val speed = 62.0
            val baro = 97.0
            val load = when {
                t in 2.0..5.0 -> 88.0
                t in 12.0..15.0 -> 88.0
                t in 22.0..28.5 -> 92.0 // sustained peak load in final seconds -> hot turbo shutdown
                else -> 35.0
            }
            val mapKpa = when {
                t in 2.0..5.0 -> baro + 150.0 // overboost event 1: +150 kPa
                t in 12.0..15.0 -> baro + 175.0 // overboost event 2: +175 kPa
                else -> baro + 60.0
            }
            val mafGps = when {
                t in 2.0..5.0 -> 19.0 // milder rich AFR (~14.x:1)
                t in 12.0..15.0 -> 13.0 // much richer AFR (~9.x:1)
                else -> 45.0
            }
            samples.add(SamplePoint(t, "rpm", rpm))
            samples.add(SamplePoint(t, "speed_kmh", speed))
            samples.add(SamplePoint(t, "engine_load_pct", load))
            samples.add(SamplePoint(t, "map_kpa", mapKpa))
            samples.add(SamplePoint(t, "baro_kpa", baro))
            samples.add(SamplePoint(t, "maf_gps", mafGps))
        }
        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples)

        val overboosts = res.events.filter { it.type == "turbo_overboost" }
        assertThat(overboosts).hasSize(2)
        assertThat(overboosts[0].severity).isWithin(2.0).of(150.0)
        assertThat(overboosts[1].severity).isWithin(2.0).of(175.0)

        val smokes = res.events.filter { it.type == "rich_smoke_limit" }
        assertThat(smokes).hasSize(2)
        assertThat(smokes[0].severity).isGreaterThan(smokes[1].severity + 2.0)

        val hot = res.events.first { it.type == "hot_turbo_shutdown" }
        assertThat(hot.severity).isWithin(1.0).of(92.0)
        assertThat(hot.details).containsKey("peak_load_pct")
        assertThat(hot.details).containsKey("cooldown_s")
    }

    @Test
    fun calibrationWindowsEnforceOdometerCoverageGuardAndPartialFillIndexSafety() {
        val fillups = listOf(
            com.carlog.model.FillupRecord("f0", "v1", "2026-12-01T08:00:00Z", 60000.0, "entered", 40.0, 4160.0, 104.0, true, "confirmed", "manual"),
            // Window 1: true delta 500 km, only 100 km logged (20% coverage < 50%) -> must be rejected!
            com.carlog.model.FillupRecord("f1", "v1", "2026-12-05T08:00:00Z", 60500.0, "entered", 28.0, 2912.0, 104.0, true, "confirmed", "manual"),
            // Window 2: true delta 500 km, 400 km logged (80% coverage in [50%, 98%)) -> must be scaled by 1.25x!
            com.carlog.model.FillupRecord("f2", "v1", "2026-12-10T08:00:00Z", 61000.0, "entered", 26.0, 2704.0, 104.0, true, "confirmed", "manual"),
        )
        val trips = listOf(
            DieselFuelAndAirAnalyzer.TripCalibrationInput("2026-12-03T10:00:00Z", 100.0, 1000.0, 2.0),
            DieselFuelAndAirAnalyzer.TripCalibrationInput("2026-12-07T10:00:00Z", 400.0, 4000.0, 8.0),
        )
        val windows = DieselFuelAndAirAnalyzer.buildCalibrationWindows(trips, fillups, tankLitres = 48.0)
        assertThat(windows).hasSize(1)
        assertThat(windows[0].litres).isWithin(0.01).of(26.0)
        assertThat(windows[0].loadRpmHours).isWithin(0.1).of(5000.0) // 4000 * (500/400)
        assertThat(windows[0].runningHours).isWithin(0.01).of(10.0) // 8 * (500/400)

        // Identical duplicate partial fillups with odometer readings should still index cleanly without error
        val dupPartials = listOf(
            com.carlog.model.FillupRecord("p1", "v1", "2026-12-01T08:00:00Z", 60000.0, "entered", 15.0, 1560.0, 104.0, false, "confirmed", "manual"),
            com.carlog.model.FillupRecord("p2", "v1", "2026-12-04T08:00:00Z", 60300.0, "entered", 15.0, 1560.0, 104.0, false, "confirmed", "manual"),
        )
        val (kml, cpk) = DieselFuelAndAirAnalyzer.summarizeFillupMileage(dupPartials)
        assertThat(kml).isWithin(0.01).of(20.0)
        assertThat(cpk).isWithin(0.01).of(5.2)
    }

    @Test
    fun imuAlignerKeepsLateralAxisNormalizedUnderMidTripPhoneTilt() {
        val gridT = DoubleArray(80) { it * 0.25 }
        val speed = DoubleArray(80) { i ->
            val t = gridT[i]
            when {
                t < 2.0 -> 10.0
                t <= 6.0 -> 10.0 + 3.0 * (t - 2.0) * 3.6
                else -> 53.2
            }
        }
        // Phone starts flat (g = (0,0,9.81)), then tilts 30 deg around Y at t >= 10 s while car turns laterally at +4.0 m/s^2
        val imu = mutableListOf<ImuSample>()
        val tilt = Math.PI / 6.0
        for (i in gridT.indices) {
            val t = gridT[i]
            if (t < 10.0) {
                val aLong = if (t in 2.0..6.0) 3.0 else 0.0
                imu.add(ImuSample(t, aLong.toFloat(), 0f, 0f, 0f, 0f, 9.81f, 0.05f))
            } else {
                // Gravity tilted in X-Z plane: g_hat = (sin(tilt), 0, cos(tilt)); pure lateral accel along Y = 4.0 m/s^2
                imu.add(
                    ImuSample(
                        tSec = t,
                        linAx = 0f,
                        linAy = 4.0f,
                        linAz = 0f,
                        gravX = (9.81 * sin(tilt)).toFloat(),
                        gravY = 0f,
                        gravZ = (9.81 * cos(tilt)).toFloat(),
                        gyroNormRadS = 0.05f,
                    )
                )
            }
        }
        val aligned = ImuOrientationAligner.alignToGrid(imu, gridT, speed, 0.25)
        assertThat(aligned).isNotNull()
        val (_, aLat) = aligned!!
        // After t=10 s (idx >= 40), lateral acceleration should remain unit-scaled at ~4.0 m/s^2 (not cos(30)=3.46)
        assertThat(kotlin.math.abs(aLat[50])).isWithin(0.15).of(4.0)
    }

    @Test
    fun continuedTripWithThirtyMinuteBreakExcludesParkedGapFromDurationFuelAndHealth() {
        val samples = mutableListOf<SamplePoint>()
        val gps = mutableListOf<com.carlog.model.GpsSample>()
        val continuousSamples = mutableListOf<SamplePoint>()
        val continuousGps = mutableListOf<com.carlog.model.GpsSample>()
        val tBase = 1_765_880_000.0
        val degPerSec = 40.0 / 3.6 / 111_320.0

        // Leg 1: 0..300 s at steady 40 km/h, coolant warming 35 -> 62 C (never reaches 80 C in Leg 1)
        for (sec in 0..300) {
            val t = tBase + sec
            val coolant = 35.0 + (sec / 300.0) * 27.0
            samples.add(SamplePoint(t, "rpm", 1680.0))
            samples.add(SamplePoint(t, "speed_kmh", 40.0))
            samples.add(SamplePoint(t, "engine_load_pct", 38.0))
            samples.add(SamplePoint(t, "coolant_c", coolant))
            gps.add(
                com.carlog.model.GpsSample(
                    tSec = t,
                    lat = 17.4000 + sec * degPerSec,
                    lon = 78.4000,
                    speedMps = 40.0 / 3.6,
                    accuracyM = 5f,
                )
            )

            continuousSamples.add(SamplePoint(t, "rpm", 1680.0))
            continuousSamples.add(SamplePoint(t, "speed_kmh", 40.0))
            continuousSamples.add(SamplePoint(t, "engine_load_pct", 38.0))
            continuousSamples.add(SamplePoint(t, "coolant_c", coolant))
            continuousGps.add(
                com.carlog.model.GpsSample(
                    tSec = t,
                    lat = 17.4000 + sec * degPerSec,
                    lon = 78.4000,
                    speedMps = 40.0 / 3.6,
                    accuracyM = 5f,
                )
            )
        }

        // 30-minute engine-off break (300..2100 s), then Leg 2: 2100..2400 s at steady 40 km/h, coolant 55 -> 84 C
        for (sec in 0..300) {
            val tGap = tBase + 2100.0 + sec
            val tCont = tBase + 301.0 + sec
            val coolant = 55.0 + (sec / 300.0) * 29.0
            val lat = 17.4000 + (301 + sec) * degPerSec

            samples.add(SamplePoint(tGap, "rpm", 1680.0))
            samples.add(SamplePoint(tGap, "speed_kmh", 40.0))
            samples.add(SamplePoint(tGap, "engine_load_pct", 38.0))
            samples.add(SamplePoint(tGap, "coolant_c", coolant))
            gps.add(
                com.carlog.model.GpsSample(
                    tSec = tGap,
                    lat = lat,
                    lon = 78.4000,
                    speedMps = 40.0 / 3.6,
                    accuracyM = 5f,
                )
            )

            continuousSamples.add(SamplePoint(tCont, "rpm", 1680.0))
            continuousSamples.add(SamplePoint(tCont, "speed_kmh", 40.0))
            continuousSamples.add(SamplePoint(tCont, "engine_load_pct", 38.0))
            continuousSamples.add(SamplePoint(tCont, "coolant_c", coolant))
            continuousGps.add(
                com.carlog.model.GpsSample(
                    tSec = tCont,
                    lat = lat,
                    lon = 78.4000,
                    speedMps = 40.0 / 3.6,
                    accuracyM = 5f,
                )
            )
        }

        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(samples, gpsSamples = gps)
        val baseline = BrezzaTripAnalyticsPipeline.analyzeTrip(continuousSamples, gpsSamples = continuousGps)

        assertThat(res.stats.trip.legCount).isEqualTo(2)
        assertThat(res.stats.trip.pausedS).isWithin(2.0).of(1800.0)
        assertThat(res.stats.trip.durationS).isWithin(2.0).of(600.0)
        assertThat(res.stats.trip.avgSpeedKmh).isWithin(1.0).of(40.0)
        assertThat(res.stats.fuel.runningHours).isWithin(0.01).of(600.0 / 3600.0)
        assertThat(res.stats.fuel.fuelLitres).isWithin(0.01).of(baseline.stats.fuel.fuelLitres)

        val eventTypes = res.events.map { it.type }
        assertThat(eventTypes).doesNotContain("long_idle")
        assertThat(eventTypes).doesNotContain("harsh_brake")
        assertThat(eventTypes).doesNotContain("harsh_accel")
        assertThat(res.stats.engineHealth.warmupTo80cS).isNull()
    }
}
