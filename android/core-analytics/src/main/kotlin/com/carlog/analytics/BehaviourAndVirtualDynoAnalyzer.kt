package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.model.BehaviourSkillSummary
import com.carlog.model.BehaviourThresholds
import com.carlog.model.BrezzaConfig
import com.carlog.model.DrivingEventRecord
import com.carlog.model.VirtualDynoSummary
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Driving behaviour events (harsh accel/brake/cornering, lugging, over-rev, cold abuse,
 * hot-turbo shutdown), 1.3 DDiS torque-band discipline, transparent Eco Score, and
 * 3rd/4th-gear elasticity + virtual wheel BHP/Nm benchmark.
 */
object BehaviourAndVirtualDynoAnalyzer {
    fun analyzeBehaviour(
        grid: UniformGrid,
        cfg: BehaviourThresholds,
        normPedal: DoubleArray,
        extraEvents: List<DrivingEventRecord>,
        distanceKm: Double,
        durationS: Double,
        idleS: Double,
    ): Pair<List<DrivingEventRecord>, BehaviourSkillSummary> {
        val n = grid.size
        if (n == 0) {
            return emptyList<DrivingEventRecord>() to BehaviourSkillSummary(
                eventCounts = emptyMap(), luggingS = 0.0, overRevS = 0.0, coldAbuseS = 0.0,
                coastingPct = 0.0, hotTurboShutdown = false, torqueBandSweetSpotPct = 0.0,
                turboLagZonePct = 0.0, highRpmZonePct = 0.0, pedalSteadinessIndex = null,
                ecoScore = 100.0, ecoPenalties = emptyMap(),
            )
        }

        val dtS = grid.dtS
        val activeMask = grid.activeMask
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val rpm = grid.colOrZeros("rpm")
        val load = grid.colOrZeros("engine_load_pct")
        val coolant = grid.col("coolant_c") ?: DoubleArray(n) { 85.0 }

        val events = mutableListOf<DrivingEventRecord>()
        events.addAll(extraEvents)

        // 1. Harsh acceleration & harsh braking (prefer gravity-aligned IMU, fallback to speed dv/dt)
        val imuLong = grid.col("imu_long_ms2")
        val (aLong, accelSrc) = if (imuLong != null) {
            val smImu = rollingMeanPerLeg(imuLong, maxOf(1, (0.5 / dtS).roundToInt()), activeMask)
            DoubleArray(n) { i -> if (activeMask[i]) smImu[i] else 0.0 } to "phone_imu"
        } else {
            val smV = rollingMeanPerLeg(speed, maxOf(1, (1.0 / dtS).roundToInt()), activeMask)
            DoubleArray(n) { i ->
                if (i == 0 || !activeMask[i] || !activeMask[i - 1]) 0.0 else ((smV[i] - smV[i - 1]) / 3.6) / dtS
            } to "obd_speed"
        }

        val harshAccelMask = BooleanArray(n) { activeMask[it] && aLong[it] > cfg.harshAccelMs2 }
        for ((t0, t1) in SeriesMath.contiguousRuns(harshAccelMask, grid.t, 1.0, dtS)) {
            val peak = sliceMaxAbs(aLong, grid.t, t0, t1)
            events.add(
                DrivingEventRecord(
                    "harsh_accel", round2(t0), round2(t1), round2(peak),
                    mapOf("peak_ms2" to "${round2(peak)}", "source" to accelSrc),
                )
            )
        }

        val harshBrakeMask = BooleanArray(n) { activeMask[it] && aLong[it] < -cfg.harshBrakeMs2 }
        for ((t0, t1) in SeriesMath.contiguousRuns(harshBrakeMask, grid.t, 1.0, dtS)) {
            val peak = sliceMaxAbs(aLong, grid.t, t0, t1)
            events.add(
                DrivingEventRecord(
                    "harsh_brake", round2(t0), round2(t1), round2(peak),
                    mapOf("peak_ms2" to "${round2(peak)}", "source" to accelSrc),
                )
            )
        }

        // Lateral harsh cornering when phone IMU is available
        grid.col("imu_lat_ms2")?.let { imuLat ->
            val smLat = rollingMeanPerLeg(imuLat, maxOf(1, (0.5 / dtS).roundToInt()), activeMask)
            val cornerMask = BooleanArray(n) { activeMask[it] && speed[it] >= 20.0 && abs(smLat[it]) > cfg.harshCornerMs2 }
            for ((t0, t1) in SeriesMath.contiguousRuns(cornerMask, grid.t, 1.0, dtS)) {
                val peak = sliceMaxAbs(smLat, grid.t, t0, t1)
                events.add(
                    DrivingEventRecord(
                        "harsh_corner", round2(t0), round2(t1), round2(peak),
                        mapOf("peak_lat_ms2" to "${round2(peak)}"),
                    )
                )
            }
        }

        // 2. Over-revving (> 4000 RPM)
        val overRevMask = BooleanArray(n) { activeMask[it] && rpm[it] > cfg.overRevRpm }
        val overRevS = overRevMask.count { it } * dtS
        for ((t0, t1) in SeriesMath.contiguousRuns(overRevMask, grid.t, 1.0, dtS)) {
            val peak = sliceMaxAbs(rpm, grid.t, t0, t1)
            events.add(DrivingEventRecord("over_rev", round2(t0), round2(t1), round1(peak), mapOf("peak_rpm" to "${peak.roundToInt()}")))
        }

        // 3. Diesel Lugging (RPM < 1400 with load > 70% while moving >= 8 km/h)
        val lugMask = BooleanArray(n) {
            activeMask[it] && speed[it] >= 8.0 && rpm[it] > 400.0 && rpm[it] < cfg.lugRpm && load[it] > cfg.lugLoadPct
        }
        val luggingS = lugMask.count { it } * dtS
        for ((t0, t1) in SeriesMath.contiguousRuns(lugMask, grid.t, 1.5, dtS)) {
            val peakLoad = sliceMaxAbs(load, grid.t, t0, t1)
            events.add(
                DrivingEventRecord(
                    "lugging", round2(t0), round2(t1), round1(peakLoad),
                    mapOf("peak_load_pct" to "${round1(peakLoad)}%", "duration_s" to "${round1(t1 - t0)}s"),
                )
            )
        }

        // 4. Long stationary idling (> 120 s)
        val idleMask = BooleanArray(n) { activeMask[it] && speed[it] < 1.0 && rpm[it] > 300.0 }
        for ((t0, t1) in SeriesMath.contiguousRuns(idleMask, grid.t, cfg.longIdleS, dtS)) {
            events.add(
                DrivingEventRecord(
                    "long_idle", round2(t0), round2(t1), round1(t1 - t0),
                    mapOf("duration_s" to "${round1(t1 - t0)}s"),
                )
            )
        }

        // 5. Cold-engine abuse (coolant < 60 C + high RPM or high load)
        val coldMask = BooleanArray(n) {
            activeMask[it] && coolant[it] < cfg.coldCoolantC && (rpm[it] > cfg.coldRpm || load[it] > cfg.coldLoadPct)
        }
        val coldAbuseS = coldMask.count { it } * dtS
        for ((t0, t1) in SeriesMath.contiguousRuns(coldMask, grid.t, 1.5, dtS)) {
            val peakRpm = sliceMaxAbs(rpm, grid.t, t0, t1)
            events.add(
                DrivingEventRecord(
                    "cold_engine_abuse", round2(t0), round2(t1), round1(peakRpm),
                    mapOf("peak_rpm" to "${peakRpm.roundToInt()}"),
                )
            )
        }

        // 6. Hot-turbo shutdown (sustained load > 70% in final 60 s without >= 15 s idle cooldown)
        var hotTurbo = false
        val lastRunIdx = (n - 1 downTo 0).firstOrNull { activeMask[it] && rpm[it] > 300.0 }
        if (lastRunIdx != null) {
            val tEndRun = grid.t[lastRunIdx]
            val tailStart = tEndRun - cfg.turboHotWindowS
            val tailHot = BooleanArray(n) { i ->
                activeMask[i] && grid.t[i] in tailStart..tEndRun && load[i] > cfg.turboHotLoadPct
            }
            val hotRuns = SeriesMath.contiguousRuns(tailHot, grid.t, 5.0, dtS)
            if (hotRuns.isNotEmpty()) {
                val cooldownS = (tEndRun - hotRuns.last().second).coerceAtLeast(0.0)
                if (cooldownS < 15.0) {
                    hotTurbo = true
                    var peakTailLoad = 0.0
                    for (i in 0 until n) {
                        if (activeMask[i] && grid.t[i] in tailStart..tEndRun && load[i] > peakTailLoad) {
                            peakTailLoad = load[i]
                        }
                    }
                    events.add(
                        DrivingEventRecord(
                            "hot_turbo_shutdown",
                            round2(hotRuns.last().first),
                            round2(tEndRun),
                            round1(peakTailLoad),
                            mapOf(
                                "peak_load_pct" to "${round1(peakTailLoad)}%",
                                "cooldown_s" to "${round1(cooldownS)}s",
                            ),
                        )
                    )
                }
            }
        }

        // 7. DFCO coasting % & 1.3 DDiS Torque-Band Sweet-Spot discipline (1750..2600 RPM under demand)
        var movingSteps = 0
        var coastSteps = 0
        var accelDemandSteps = 0
        var sweetSpotSteps = 0
        var lagSteps = 0
        var highRpmSteps = 0
        val hwyPedalDiffs = mutableListOf<Double>()

        for (i in 0 until n) {
            if (!activeMask[i]) continue
            if (speed[i] >= 1.0) movingSteps++
            if (speed[i] > 15.0 && rpm[i] > 1000.0 && load[i] < 5.0) coastSteps++
            if (speed[i] >= 10.0 && load[i] >= 45.0) {
                accelDemandSteps++
                when {
                    rpm[i] < 1500.0 -> lagSteps++
                    rpm[i] in 1750.0..2650.0 -> sweetSpotSteps++
                    rpm[i] > 3000.0 -> highRpmSteps++
                }
            }
            if (i > 0 && activeMask[i - 1] && speed[i] >= 55.0 && normPedal.isNotEmpty() && normPedal[i] > 2.5) {
                hwyPedalDiffs.add(abs(normPedal[i] - normPedal[i - 1]) / dtS)
            }
        }

        val coastingPct = if (movingSteps > 0) round1(coastSteps * 100.0 / movingSteps) else 0.0
        val sweetPct = if (accelDemandSteps > 0) round1(sweetSpotSteps * 100.0 / accelDemandSteps) else 0.0
        val lagPct = if (accelDemandSteps > 0) round1(lagSteps * 100.0 / accelDemandSteps) else 0.0
        val highPct = if (accelDemandSteps > 0) round1(highRpmSteps * 100.0 / accelDemandSteps) else 0.0
        val pedalSteadiness = if (hwyPedalDiffs.size >= 16) {
            val jitter = SeriesMath.stdDev(hwyPedalDiffs)
            round1((100.0 - jitter * 2.5).coerceIn(0.0, 100.0))
        } else {
            null
        }

        events.sortBy { it.tStart }
        val counts = events.groupingBy { it.type }.eachCount()

        val normKm = maxOf(2.0, distanceKm)
        val scale100 = 100.0 / normKm
        val idlePct = if (durationS > 0) (idleS * 100.0 / durationS) else 0.0
        val excessIdle = (idlePct - 10.0).coerceAtLeast(0.0)

        val penalties = linkedMapOf(
            "harsh_brake" to round1(minOf(25.0, (counts["harsh_brake"] ?: 0) * scale100 * 2.5)),
            "harsh_accel" to round1(minOf(20.0, (counts["harsh_accel"] ?: 0) * scale100 * 2.0)),
            "harsh_corner" to round1(minOf(15.0, (counts["harsh_corner"] ?: 0) * scale100 * 2.0)),
            "lugging" to round1(minOf(25.0, (luggingS / 60.0) * scale100 * 3.0)),
            "over_rev" to round1(minOf(15.0, (overRevS / 60.0) * scale100 * 3.0)),
            "cold_engine_abuse" to round1(minOf(20.0, (coldAbuseS / 60.0) * scale100 * 4.0)),
            "excess_idling" to round1(minOf(15.0, excessIdle * 0.6)),
            "hot_turbo_shutdown" to if (hotTurbo) 5.0 else 0.0,
        ).filterValues { it > 0.0 }

        val ecoScore = round1((100.0 - penalties.values.sum()).coerceIn(0.0, 100.0))

        return events to BehaviourSkillSummary(
            eventCounts = counts,
            luggingS = round1(luggingS),
            overRevS = round1(overRevS),
            coldAbuseS = round1(coldAbuseS),
            coastingPct = coastingPct,
            hotTurboShutdown = hotTurbo,
            torqueBandSweetSpotPct = sweetPct,
            turboLagZonePct = lagPct,
            highRpmZonePct = highPct,
            pedalSteadinessIndex = pedalSteadiness,
            ecoScore = ecoScore,
            ecoPenalties = penalties,
        )
    }

    /**
     * Detects full-demand single-gear pulls in 3rd or 4th gear, measures 40-80 km/h (3rd) and
     * 60-100 km/h (4th) elasticity times, and estimates air-density-compensated wheel BHP & Nm.
     */
    fun analyzeVirtualDyno(
        grid: UniformGrid,
        gears: IntArray,
        normPedal: DoubleArray,
        brezzaCfg: BrezzaConfig,
    ): VirtualDynoSummary {
        val n = grid.size
        if (n < 16) return VirtualDynoSummary()
        val dtS = grid.dtS
        val activeMask = grid.activeMask
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val rpm = grid.colOrZeros("rpm")
        val load = grid.colOrZeros("engine_load_pct")
        val baro = grid.col("baro_kpa")
        val iat = grid.col("iat_c")

        val smV = rollingMeanPerLeg(speed, maxOf(1, (0.75 / dtS).roundToInt()), activeMask)
        val pullMask3 = BooleanArray(n) { i ->
            activeMask[i] && gears[i] == 3 && (load[i] >= 85.0 || (normPedal.isNotEmpty() && normPedal[i] >= 75.0))
        }
        val pullMask4 = BooleanArray(n) { i ->
            activeMask[i] && gears[i] == 4 && (load[i] >= 85.0 || (normPedal.isNotEmpty() && normPedal[i] >= 75.0))
        }

        val runs3 = SeriesMath.contiguousRuns(pullMask3, grid.t, minDurationS = 3.0, dtS = dtS)
        val runs4 = SeriesMath.contiguousRuns(pullMask4, grid.t, minDurationS = 3.5, dtS = dtS)

        val t3rd40To80 = bestSpeedBracketTime(smV, grid.t, runs3, 40.0, 80.0)
        val t4th60To100 = bestSpeedBracketTime(smV, grid.t, runs4, 60.0, 100.0)

        var peakBhp = 0.0
        var peakNm = 0.0
        val allPulls = runs3 + runs4
        val m = brezzaCfg.roadMassKg
        val mEff = 1.05 * m

        for ((t0, t1) in allPulls) {
            for (i in 1 until n) {
                if (!activeMask[i] || !activeMask[i - 1]) continue
                if (grid.t[i] < t0 || grid.t[i] >= t1) continue
                val vMs = smV[i] / 3.6
                val aMs2 = ((smV[i] - smV[i - 1]) / 3.6) / dtS
                if (vMs < 8.0 || aMs2 <= 0.15 || aMs2 > 4.5) continue

                val pPa = (baro?.get(i) ?: 97.0) * 1000.0
                val tK = (iat?.get(i) ?: 30.0) + 273.15
                val rhoAir = pPa / (287.05 * tK)

                val fInertial = mEff * aMs2
                val fRoll = m * 9.80665 * brezzaCfg.rollingResistanceCrr
                val fAero = 0.5 * rhoAir * brezzaCfg.dragAreaCdA * vMs * vMs
                val pWheelKw = ((fInertial + fRoll + fAero) * vMs) / 1000.0
                val bhp = pWheelKw * 1.34102
                // Equivalent engine-speed torque estimate (before ~12% drivetrain loss): P = T * omega
                if (rpm[i] >= 1400.0) {
                    val omega = (rpm[i] * 2.0 * Math.PI) / 60.0
                    val nm = (pWheelKw * 1000.0) / omega
                    if (nm in 60.0..260.0 && nm > peakNm) peakNm = nm
                }
                if (bhp in 20.0..115.0 && bhp > peakBhp) peakBhp = bhp
            }
        }

        return VirtualDynoSummary(
            pull3rd40To80S = t3rd40To80?.let { round2(it) },
            pull4th60To100S = t4th60To100?.let { round2(it) },
            estimatedPeakWheelBhp = if (peakBhp > 0.0) round1(peakBhp) else null,
            estimatedPeakWheelNm = if (peakNm > 0.0) round1(peakNm) else null,
            pullsDetected = allPulls.size,
        )
    }

    private fun bestSpeedBracketTime(
        speed: DoubleArray,
        t: DoubleArray,
        runs: List<Pair<Double, Double>>,
        vStart: Double,
        vEnd: Double,
    ): Double? {
        var best: Double? = null
        for ((t0, t1) in runs) {
            var crossStart: Double? = null
            var crossEnd: Double? = null
            for (i in t.indices) {
                if (t[i] < t0 || t[i] > t1) continue
                if (crossStart == null && speed[i] <= vStart + 1.5) {
                    crossStart = t[i]
                } else if (crossStart != null && speed[i] < vStart) {
                    crossStart = t[i] // tighten to last moment below vStart
                }
                if (crossStart != null && speed[i] >= vEnd) {
                    crossEnd = t[i]
                    break
                }
            }
            if (crossStart != null && crossEnd != null && crossEnd > crossStart) {
                val dur = crossEnd - crossStart
                if (dur in 2.5..35.0 && (best == null || dur < best)) best = dur
            }
        }
        return best
    }

    private fun sliceMaxAbs(arr: DoubleArray, t: DoubleArray, t0: Double, t1: Double): Double {
        var peak = 0.0
        for (i in t.indices) {
            if (t[i] >= t0 && t[i] < t1) {
                val a = abs(arr[i])
                if (a > peak) peak = a
            }
        }
        return peak
    }

    private fun rollingMeanPerLeg(arr: DoubleArray, windowSteps: Int, activeMask: BooleanArray): DoubleArray {
        if (arr.isEmpty() || windowSteps <= 1) return arr.copyOf()
        val out = DoubleArray(arr.size)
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
            var sum = 0.0
            var count = 0
            for (k in legStart..legEnd) {
                val v = arr[k]
                if (!v.isNaN()) {
                    sum += v
                    count++
                }
                if (k - legStart >= windowSteps) {
                    val old = arr[k - windowSteps]
                    if (!old.isNaN()) {
                        sum -= old
                        count--
                    }
                }
                out[k] = if (count > 0) sum / count else 0.0
            }
        }
        return out
    }
}
