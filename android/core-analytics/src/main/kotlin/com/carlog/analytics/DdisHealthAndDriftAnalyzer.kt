package com.carlog.analytics

import com.carlog.analytics.SeriesMath.round1
import com.carlog.analytics.SeriesMath.round2
import com.carlog.model.BrezzaConfig
import com.carlog.model.DdisEngineSnapshot
import com.carlog.model.DrivingEventRecord
import com.carlog.model.HealthAlert
import com.carlog.model.HealthMetricTrend
import com.carlog.model.HealthThresholds
import com.carlog.model.MaintenanceStatusItem
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

/**
 * 1.3 DDiS cross-sensor mechanical diagnostics:
 * - Actual EGR flow efficiency % (ideal-gas intake mass vs measured MAF when 012C EGR is open)
 * - VGT turbo spool time to +50 kPa, peak boost, & overboost events
 * - Common-rail (0123) warm-idle pressure ripple (bar) & full-load bar attainment
 * - Dual-track pedal correlation (|0149 - 2 * 014A|) & ECU-vs-OBD voltage offset (0142 - ATRV)
 * - Thermostat warm-up time to 80 C, battery/crank/alternator, and 30-trip robust MAD z-score alerts
 */
object DdisHealthAndDriftAnalyzer {
    private data class MetricMeta(val label: String, val unit: String, val alertDir: String)

    private val METRIC_META = mapOf(
        "resting_battery_v" to MetricMeta("Resting battery voltage", "V", "low"),
        "crank_min_v" to MetricMeta("Starter cranking voltage dip", "V", "low"),
        "charging_voltage_v" to MetricMeta("Alternator charging voltage", "V", "both"),
        "voltage_bus_offset_v" to MetricMeta("ECU vs OBD bus voltage offset", "V", "both"),
        "warmup_to_80c_s" to MetricMeta("Coolant warm-up time to 80 C (thermostat)", "s", "high"),
        "max_coolant_c" to MetricMeta("Peak coolant temperature", "C", "high"),
        "egr_flow_ratio" to MetricMeta("Actual EGR flow efficiency ratio", "ratio", "low"),
        "actual_egr_pct" to MetricMeta("Measured EGR exhaust displacement", "%", "low"),
        "vgt_spool_to_50kpa_s" to MetricMeta("VGT turbo spool latency to +0.5 bar", "s", "high"),
        "boost_at_load_kpa" to MetricMeta("Turbo boost @ 1800-2600 RPM load", "kPa", "low"),
        "max_boost_kpa" to MetricMeta("Peak turbo boost pressure", "kPa", "high"),
        "warm_idle_rail_std_bar" to MetricMeta("Warm-idle rail pressure ripple", "bar", "high"),
        "peak_rail_bar" to MetricMeta("High-load common-rail pressure", "bar", "low"),
        "warm_idle_rpm_std" to MetricMeta("Warm-idle RPM stability (std dev)", "rpm", "high"),
        "warm_idle_maf_gps" to MetricMeta("Warm-idle fresh MAF airflow", "g/s", "both"),
        "pedal_track_max_err_pct" to MetricMeta("Dual-track pedal D/2E mismatch", "%", "high"),
    )

    fun extractSnapshot(
        grid: UniformGrid,
        gears: IntArray,
        normPedal: DoubleArray,
        brezzaCfg: BrezzaConfig,
        preCrankRestingV: Double? = null,
        preCrankMinV: Double? = null,
    ): Pair<DdisEngineSnapshot, List<DrivingEventRecord>> {
        val n = grid.size
        if (n == 0) return DdisEngineSnapshot(restingBatteryV = preCrankRestingV, crankMinV = preCrankMinV) to emptyList()

        val dtS = grid.dtS
        val activeMask = grid.activeMask
        val cfg = brezzaCfg.health
        val rpm = grid.colOrZeros("rpm")
        val speed = grid.col("speed_kmh") ?: grid.colOrZeros("gps_speed_kmh")
        val load = grid.colOrZeros("engine_load_pct")
        val coolant = grid.col("coolant_c")
        val iat = grid.col("iat_c")
        val map = grid.col("map_kpa")
        val baro = grid.col("baro_kpa")
        val maf = grid.col("maf_gps")
        val egrCmd = grid.col("egr_cmd_pct")
        val railKpa = grid.col("rail_pressure_kpa")
        val battV = grid.col("battery_v")
        val ecuV = grid.col("ecu_voltage_v")
        val pedalD = grid.col("pedal_pct")
        val pedalE = grid.col("pedal_e_pct")

        val events = mutableListOf<DrivingEventRecord>()

        // 1. Electrical: charging voltage, crank dip fallback, & ECU-to-OBD wiring offset
        val voltSeries = battV ?: ecuV
        var chargingV: Double? = null
        var crankMin = preCrankMinV
        if (voltSeries != null) {
            val runningV = (0 until n).filter { activeMask[it] && rpm[it] > 700.0 }.map { voltSeries[it] }
            // Brezza uses a smart-charging alternator (14.2-14.7 V during recovery/overrun,
            // ~12.3-12.8 V float once charged); use p90 so float mode doesn't trigger false alerts
            // while dead (< 13.0 V) or overcharging (> 14.7 V) alternators still alert reliably.
            if (runningV.size >= 4) chargingV = round2(SeriesMath.percentile(runningV, 0.90))
            if (crankMin == null) {
                val headSteps = minOf(n, maxOf(1, (5.0 / dtS).toInt()))
                val minHead = (0 until headSteps).filter { activeMask[it] }.minOfOrNull { voltSeries[it] }
                if (minHead != null && minHead < 11.2) crankMin = round2(minHead)
            }
        }
        var busOffset: Double? = null
        if (battV != null && ecuV != null) {
            val diffs = (0 until n).filter { activeMask[it] && rpm[it] > 700.0 }.map { ecuV[it] - battV[it] }
            if (diffs.size >= 4) busOffset = round2(SeriesMath.median(diffs))
        }

        // 2. Cooling & Thermostat warm-up time to 80 C (only on cold starts <= 40 C, within first continuous leg)
        var maxCoolant: Double? = null
        var warmupS: Double? = null
        if (coolant != null) {
            val activeCoolantMax = (0 until n).filter { activeMask[it] }.maxOfOrNull { coolant[it] }
            if (activeCoolantMax != null) maxCoolant = round1(activeCoolantMax)
            val firstLegEnd = (0 until n).firstOrNull { !activeMask[it] } ?: n
            if (firstLegEnd > 0 && coolant[0] <= 40.0) {
                val hitIdx = (0 until firstLegEnd).firstOrNull { coolant[it] >= cfg.warmupTargetC }
                if (hitIdx != null) warmupS = round1(grid.t[hitIdx] - grid.t.first())
            }
        }

        // 3. Actual EGR Flow Efficiency % (1.248 L ideal-gas cylinder intake vs measured MAF)
        var egrRatio: Double? = null
        var actualEgrMed: Double? = null
        if (maf != null && egrCmd != null) {
            val vdM3 = brezzaCfg.engineCc / 1_000_000.0
            val closedRatios = mutableListOf<Double>()
            for (i in 0 until n) {
                if (!activeMask[i]) continue
                if (rpm[i] >= 700.0 && egrCmd[i] < 3.5) {
                    val pPa = (map?.get(i) ?: 98.0) * 1000.0
                    val tK = (iat?.get(i) ?: 28.0) + 273.15
                    val mGeomGps = (vdM3 / 2.0) * (rpm[i] / 60.0) * (pPa / (287.05 * tK)) * 1000.0
                    if (mGeomGps > 2.0) {
                        val eta = maf[i] / mGeomGps
                        if (eta in 0.65..1.15) closedRatios.add(eta)
                    }
                }
            }
            val etaV = if (closedRatios.size >= 3) SeriesMath.median(closedRatios) else 0.96

            val flowRatios = mutableListOf<Double>()
            val actualPcts = mutableListOf<Double>()
            for (i in 0 until n) {
                if (!activeMask[i]) continue
                if (rpm[i] in 700.0..2200.0 && egrCmd[i] >= 25.0) {
                    val pPa = (map?.get(i) ?: 98.0) * 1000.0
                    val tK = (iat?.get(i) ?: 28.0) + 273.15
                    val mIdealGps = etaV * (vdM3 / 2.0) * (rpm[i] / 60.0) * (pPa / (287.05 * tK)) * 1000.0
                    if (mIdealGps > 2.0) {
                        val disp = (1.0 - (maf[i] / mIdealGps)).coerceIn(0.0, 0.85)
                        actualPcts.add(disp * 100.0)
                        flowRatios.add(disp / (egrCmd[i] / 100.0))
                    }
                }
            }
            if (flowRatios.size >= 4) {
                egrRatio = round2(SeriesMath.median(flowRatios))
                actualEgrMed = round1(SeriesMath.median(actualPcts))
            }
        }

        // 4. VGT Turbo Spool Time, Boost at Load, & Overboost Check
        var boostAtLoad: Double? = null
        var maxBoost: Double? = null
        var spoolTimeS: Double? = null
        if (map != null) {
            val boostArr = DoubleArray(n) { i -> map[i] - (baro?.get(i) ?: 97.0) }
            val activeMaxBoost = (0 until n).filter { activeMask[it] }.maxOfOrNull { boostArr[it] }
            if (activeMaxBoost != null) maxBoost = round1(activeMaxBoost)
            val loadBoost = (0 until n)
                .filter { activeMask[it] && rpm[it] in 1800.0..2600.0 && load[it] >= 65.0 }
                .map { boostArr[it] }
            if (loadBoost.size >= 4) boostAtLoad = round1(SeriesMath.median(loadBoost))

            // Overboost check (> 140 kPa gauge for >= 1.0 s)
            val overboostMask = BooleanArray(n) { activeMask[it] && boostArr[it] > 140.0 }
            for ((t0, t1) in SeriesMath.contiguousRuns(overboostMask, grid.t, 1.0, dtS)) {
                var localPeakBoost = Double.NEGATIVE_INFINITY
                for (i in 0 until n) {
                    if (activeMask[i] && grid.t[i] >= t0 && grid.t[i] < t1 && boostArr[i] > localPeakBoost) {
                        localPeakBoost = boostArr[i]
                    }
                }
                val eventPeak = round1(if (localPeakBoost.isFinite()) localPeakBoost else (maxBoost ?: 0.0))
                events.add(
                    DrivingEventRecord(
                        "turbo_overboost", round2(t0), round2(t1), eventPeak,
                        mapOf("peak_boost_kpa" to "$eventPeak kPa"),
                    )
                )
            }

            // VGT Spool latency: step-in from boost < 20 kPa & RPM < 1850 with high demand -> time to reach +50 kPa
            val spools = mutableListOf<Double>()
            var stepStartT: Double? = null
            for (i in 0 until n) {
                if (!activeMask[i]) {
                    stepStartT = null
                    continue
                }
                val highDemand = load[i] >= 75.0 || (normPedal.isNotEmpty() && normPedal[i] >= 55.0)
                val inGear = gears.isEmpty() || gears[i] >= 2
                if (stepStartT == null) {
                    if (highDemand && inGear && rpm[i] in 1350.0..1850.0 && boostArr[i] < 25.0) {
                        stepStartT = grid.t[i]
                    }
                } else {
                    val elapsed = grid.t[i] - stepStartT
                    if (!highDemand || !inGear || elapsed > 8.0) {
                        stepStartT = null
                    } else if (boostArr[i] >= 50.0) {
                        if (elapsed >= 0.4) spools.add(elapsed)
                        stepStartT = null
                    }
                }
            }
            if (spools.isNotEmpty()) spoolTimeS = round2(SeriesMath.median(spools))
        }

        // 5. Common-Rail Pressure (0123): warm-idle ripple (bar) & high-load bar attainment
        val warmIdleIndices = (0 until n).filter { i ->
            activeMask[i] && (coolant == null || coolant[i] >= 75.0) && speed[i] < 1.0 && rpm[i] in 650.0..1000.0
        }
        val minIdleSteps = maxOf(8, (8.0 / dtS).toInt())

        var warmIdleRailStdBar: Double? = null
        var peakRailBar: Double? = null
        if (railKpa != null) {
            if (warmIdleIndices.size >= minIdleSteps) {
                val idleBars = warmIdleIndices.map { railKpa[it] / 100.0 }
                warmIdleRailStdBar = round2(SeriesMath.stdDev(idleBars))
            }
            val loadedBars = (0 until n).filter { activeMask[it] && load[it] >= 75.0 }.map { railKpa[it] / 100.0 }
            if (loadedBars.size >= 4) {
                peakRailBar = round1(SeriesMath.percentile(loadedBars, 0.95))
            }
        }

        // 6. Warm-idle RPM stability & fresh MAF
        var warmIdleRpmStd: Double? = null
        var warmIdleMaf: Double? = null
        if (warmIdleIndices.size >= minIdleSteps) {
            warmIdleRpmStd = round2(SeriesMath.stdDev(warmIdleIndices.map { rpm[it] }))
            if (maf != null) {
                // Only baseline warm-idle MAF on consistent EGR state or median across warm idle
                warmIdleMaf = round2(SeriesMath.median(warmIdleIndices.map { maf[it] }))
            }
        }

        // 7. Dual-track pedal potentiometer correlation (0149 vs 2 * 014A)
        var pedalErrMax: Double? = null
        if (pedalD != null && pedalE != null) {
            // Only compare near moments where both tracks were freshly sampled
            val errs = (0 until n).filter { activeMask[it] && speed[it] < 2.0 }.map { abs(pedalD[it] - 2.0 * pedalE[it]) }
            if (errs.isNotEmpty()) pedalErrMax = round2(SeriesMath.percentile(errs, 0.90))
        }

        return DdisEngineSnapshot(
            restingBatteryV = preCrankRestingV,
            crankMinV = crankMin,
            chargingVoltageV = chargingV,
            voltageBusOffsetV = busOffset,
            warmupTo80cS = warmupS,
            maxCoolantC = maxCoolant,
            egrFlowRatio = egrRatio,
            actualEgrPctMedian = actualEgrMed,
            vgtSpoolTo50kpaS = spoolTimeS,
            boostAtLoadKpa = boostAtLoad,
            maxBoostKpa = maxBoost,
            warmIdleRailStdBar = warmIdleRailStdBar,
            peakRailBar = peakRailBar,
            warmIdleRpmStd = warmIdleRpmStd,
            warmIdleMafGps = warmIdleMaf,
            pedalTrackMaxErrPct = pedalErrMax,
        ) to events
    }

    fun evaluateHealthTrends(
        chronologicalSnapshots: List<Pair<String, Double>>, // (metric, value) ordered oldest -> newest
        cfg: HealthThresholds,
    ): Pair<List<HealthMetricTrend>, List<HealthAlert>> {
        val byMetric = linkedMapOf<String, MutableList<Double>>()
        for ((m, v) in chronologicalSnapshots) {
            byMetric.getOrPut(m) { mutableListOf() }.add(v)
        }

        val trends = mutableListOf<HealthMetricTrend>()
        val alerts = mutableListOf<HealthAlert>()
        val baselineWindow = maxOf(1, cfg.baselineWindow)

        for ((metric, values) in byMetric) {
            if (values.isEmpty()) continue
            val meta = METRIC_META[metric] ?: MetricMeta(metric, "", "both")
            val latest = values.last()
            val prior = if (values.size > 1) {
                val from = maxOf(0, values.size - 1 - baselineWindow)
                values.subList(from, values.size - 1)
            } else {
                emptyList()
            }

            var med: Double? = null
            var zVal: Double? = null
            if (prior.size >= 5) {
                val m = SeriesMath.median(prior)
                med = round2(m)
                val mad = SeriesMath.median(prior.map { abs(it - m) })
                val sigma = maxOf(1e-3, abs(m) * 0.02, 1.4826 * mad)
                zVal = round2((latest - m) / sigma)
            }

            trends.add(
                HealthMetricTrend(
                    metric = metric,
                    label = meta.label,
                    unit = meta.unit,
                    count = values.size,
                    latest = round2(latest),
                    baselineMedian = med,
                    robustZ = zVal,
                    recentHistory = values.takeLast(15).map { round2(it) },
                )
            )

            // Hard safety thresholds
            val hardAlert = checkHardThreshold(metric, meta, latest, med, zVal, cfg)
            if (hardAlert != null) {
                alerts.add(hardAlert)
                continue
            }

            // Robust z-score baseline drift check
            if (zVal != null && med != null) {
                val high = zVal >= cfg.driftZThreshold && meta.alertDir in setOf("high", "both")
                val low = zVal <= -cfg.driftZThreshold && meta.alertDir in setOf("low", "both")
                if (high || low) {
                    val dir = if (zVal > 0) "higher" else "lower"
                    val sev = if (abs(zVal) >= cfg.driftZThreshold + 1.5) "critical" else "warning"
                    alerts.add(
                        HealthAlert(
                            metric = metric,
                            label = meta.label,
                            severity = sev,
                            latest = round2(latest),
                            baselineMedian = med,
                            robustZ = zVal,
                            message = "${meta.label} (${round2(latest)} ${meta.unit}) drifted $dir than your Brezza's baseline ($med ${meta.unit}, z=$zVal).",
                        )
                    )
                }
            }
        }

        return trends to alerts
    }

    private fun checkHardThreshold(
        metric: String,
        meta: MetricMeta,
        latest: Double,
        med: Double?,
        zVal: Double?,
        cfg: HealthThresholds,
    ): HealthAlert? = when {
        metric == "crank_min_v" && latest < cfg.crankDipWarnV -> HealthAlert(
            metric, meta.label, "warning", round2(latest), med, zVal,
            "Cranking voltage dipped to ${round2(latest)} V (< ${cfg.crankDipWarnV} V): battery weakening.",
        )
        metric == "charging_voltage_v" && (latest < cfg.chargeMinV || latest > cfg.chargeMaxV) -> HealthAlert(
            metric, meta.label, if (latest < 13.0 || latest > 15.1) "critical" else "warning",
            round2(latest), med, zVal,
            "Charging voltage ${round2(latest)} V outside ${cfg.chargeMinV}-${cfg.chargeMaxV} V: inspect alternator/belt.",
        )
        metric == "max_coolant_c" && latest >= cfg.overheatCoolantC -> HealthAlert(
            metric, meta.label, "critical", round1(latest), med, zVal,
            "Coolant reached ${round1(latest)} C (>= ${cfg.overheatCoolantC} C): cooling system alert!",
        )
        metric == "egr_flow_ratio" && latest < 0.45 -> HealthAlert(
            metric, meta.label, "warning", round2(latest), med, zVal,
            "Actual EGR displacement ratio is ${round2(latest)} (< 0.45): EGR valve or intake manifold likely choked with soot.",
        )
        metric == "warm_idle_rail_std_bar" && latest > 20.0 -> HealthAlert(
            metric, meta.label, "warning", round2(latest), med, zVal,
            "Warm-idle common-rail pressure ripple is ${round2(latest)} bar (> 20 bar): inspect fuel filter or rail regulator.",
        )
        metric == "pedal_track_max_err_pct" && latest > 3.5 -> HealthAlert(
            metric, meta.label, "warning", round2(latest), med, zVal,
            "Dual-track pedal D/2E mismatch of ${round2(latest)}% (> 3.5%): monitor accelerator pedal sensor.",
        )
        else -> null
    }

    fun evaluateMaintenance(
        rawItems: List<MaintenanceStatusItem>,
        currentOdoKm: Double?,
        nowInstant: Instant = Instant.now(),
    ): List<MaintenanceStatusItem> {
        return rawItems.map { item ->
            val ivKm = item.intervalKm
            val lastKm = item.lastDoneKm
            val ivDays = item.intervalDays
            val lastAt = item.lastDoneAtIso

            val kmRem = if (ivKm != null && lastKm != null && currentOdoKm != null) {
                round1((lastKm + ivKm) - currentOdoKm)
            } else {
                null
            }
            val daysRem = if (ivDays != null && !lastAt.isNullOrBlank()) {
                runCatching {
                    val doneInst = Instant.parse(lastAt)
                    ivDays - Duration.between(doneInst, nowInstant).toDays().toInt()
                }.getOrNull()
            } else {
                null
            }
            val status = when {
                kmRem == null && daysRem == null -> "unknown"
                (kmRem != null && kmRem <= 0.0) || (daysRem != null && daysRem <= 0) -> "overdue"
                (kmRem != null && kmRem <= 1000.0) || (daysRem != null && daysRem <= 30) -> "due_soon"
                else -> "ok"
            }
            item.copy(kmRemaining = kmRem, daysRemaining = daysRem, status = status)
        }.sortedWith(
            compareBy<MaintenanceStatusItem> {
                when (it.status) {
                    "overdue" -> 0
                    "due_soon" -> 1
                    "unknown" -> 2
                    else -> 3
                }
            }.thenBy { it.item }
        )
    }
}
