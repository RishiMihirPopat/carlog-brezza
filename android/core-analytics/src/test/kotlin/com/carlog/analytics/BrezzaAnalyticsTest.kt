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
    fun replaysPythonCityFixtureWithMatchingResults() {
        val cityFile = File("../tests/fixtures/city_drive.jsonl")
        if (!cityFile.isFile) return
        val replay = JsonlReplayTransport(cityFile.readLines())
        val pts = mutableListOf<SamplePoint>()
        for (rec in replay.allRecords) {
            val cmd = rec.cmd.trim().uppercase()
            if (cmd == "ATRV") {
                BrezzaPidRegistry.parseAtrvVoltage(rec.resp)?.let { pts.add(SamplePoint(rec.t, "battery_v", it)) }
            } else if (cmd.startsWith("01") && cmd !in setOf("0100", "0120", "0140", "0101")) {
                for (p in ObdFrameParser.parsePayloads(rec.resp)) {
                    for ((k, v) in ObdFrameParser.decodeMode01Payload(p)) pts.add(SamplePoint(rec.t, k, v))
                }
            }
        }
        val res = BrezzaTripAnalyticsPipeline.analyzeTrip(pts)
        assertThat(res.stats.trip.distanceKm).isGreaterThan(0.5)
        assertThat(res.events.map { it.type }).contains("harsh_brake")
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
}
