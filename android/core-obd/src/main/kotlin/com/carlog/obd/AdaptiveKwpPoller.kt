package com.carlog.obd

import com.carlog.model.SamplePoint

/**
 * Adaptive KWP2000 poller tuned for the 2016 Brezza ZDi+ 4.73 values/s budget:
 * - FAST (010C RPM, 010D Speed, 0104 Load) every cycle
 * - MEDIUM (0149 Pedal D, 010B MAP, 0110 MAF, 0123 Rail bar, 012C EGR) interleaved 1 per cycle (~2.5 s)
 * - SLOW (0105 Coolant, 010F IAT, 0133 Baro, 0142 ECU V, 014A Pedal E, ATRV) interleaved every ~10 s
 */
class AdaptiveKwpPoller(
    private val driver: Kwp2000ElmDriver,
    supportedMode01: Set<Int> = BrezzaPidRegistry.BREZZA_VERIFIED_MODE01,
    private val multiPidEnabled: Boolean = false,
    private val mediumIntervalS: Double = 2.0,
    private val slowIntervalS: Double = 10.0,
) {
    private val activeSpecs = BrezzaPidRegistry.ALL_SPECS.filter { spec ->
        spec.mode == null || (spec.pid != null && spec.pid in supportedMode01)
    }

    val fastSpecs: List<PidSpec> = activeSpecs.filter { it.tier == PollTier.FAST }
    val mediumSpecs: List<PidSpec> = activeSpecs.filter { it.tier == PollTier.MEDIUM }
    val slowSpecs: List<PidSpec> = activeSpecs.filter { it.tier == PollTier.SLOW }
    val perTripSpecs: List<PidSpec> = activeSpecs.filter { it.tier == PollTier.PER_TRIP }

    private val lastPolled = mutableMapOf<String, Double>()
    private var medCursor = 0
    private var slowCursor = 0
    private var multiPidFailed = false

    suspend fun pollCycle(): List<SamplePoint> {
        val out = mutableListOf<SamplePoint>()
        val fastM01 = fastSpecs.filter { it.mode == 1 && it.pid != null }

        if (multiPidEnabled && !multiPidFailed && fastM01.size > 1) {
            for (chunk in fastM01.chunked(6)) {
                val pids = chunk.mapNotNull { it.pid }
                val decoded = driver.queryMode01Pids(pids)
                val ts = driver.transport.nowSeconds()
                if (decoded.isEmpty() && pids.size > 1) {
                    multiPidFailed = true
                    for (s in chunk) out.addAll(pollSingle(s))
                } else {
                    for ((k, v) in decoded) out.add(SamplePoint(ts, k, v))
                }
            }
        } else {
            for (s in fastM01) out.addAll(pollSingle(s))
        }

        nextDue(mediumSpecs, driver.transport.nowSeconds(), mediumIntervalS, isMedium = true)?.let {
            out.addAll(pollSingle(it))
        }
        nextDue(slowSpecs, driver.transport.nowSeconds(), slowIntervalS, isMedium = false)?.let {
            out.addAll(pollSingle(it))
        }

        return out
    }

    suspend fun pollPreStartWatch(): List<SamplePoint> {
        val out = mutableListOf<SamplePoint>()
        driver.readVoltage()?.let { v ->
            out.add(SamplePoint(driver.transport.nowSeconds(), "battery_v", v))
        }
        val rpmMap = driver.queryMode01Pids(listOf(0x0C))
        rpmMap["rpm"]?.let { r ->
            out.add(SamplePoint(driver.transport.nowSeconds(), "rpm", r))
        }
        return out
    }

    private suspend fun pollSingle(spec: PidSpec): List<SamplePoint> {
        val decoded = driver.queryCode(spec.code)
        val ts = driver.transport.nowSeconds()
        lastPolled[spec.code] = ts
        return decoded.map { (k, v) -> SamplePoint(ts, k, v) }
    }

    private fun nextDue(specs: List<PidSpec>, now: Double, intervalS: Double, isMedium: Boolean): PidSpec? {
        if (specs.isEmpty()) return null
        val n = specs.size
        val start = if (isMedium) medCursor else slowCursor
        for (offset in 0 until n) {
            val idx = (start + offset) % n
            val spec = specs[idx]
            val last = lastPolled[spec.code]
            if (last == null || (now - last) >= intervalS) {
                if (isMedium) medCursor = (idx + 1) % n else slowCursor = (idx + 1) % n
                return spec
            }
        }
        return null
    }
}

enum class TripLifecycleState {
    DISCONNECTED,
    CONNECTED,
    WAITING,
    IN_TRIP,
    ENDING,
}

/**
 * Pure JVM TripStateMachine managing pre-crank voltage capture, RPM > 0 trip start,
 * 90 s engine-off grace window, and adapter disconnect handling.
 */
class TripLifecycleMachine(
    private val endGraceSeconds: Double = 90.0,
    private val onTripStarted: (startedAtSec: Double, restingBatteryV: Double?, crankMinV: Double?) -> String,
    private val onSamplesBuffered: (tripId: String, samples: List<SamplePoint>) -> Unit,
    private val onTripFinalized: (tripId: String, endedAtSec: Double, status: String) -> Unit,
) {
    var state: TripLifecycleState = TripLifecycleState.DISCONNECTED
        private set
    var currentTripId: String? = null
        private set

    private var endingSinceSec: Double? = null
    private var lastRunningSec: Double? = null
    private var sawZeroRpmWhileEnding: Boolean = false
    private val preStartVoltages = mutableListOf<Pair<Double, Double>>()
    var restingVoltageV: Double? = null
        private set
    var crankMinVoltageV: Double? = null
        private set

    fun onConnected() {
        state = TripLifecycleState.CONNECTED
    }

    fun onDisconnected(nowSec: Double) {
        val tid = currentTripId
        if (tid != null && (state == TripLifecycleState.IN_TRIP || state == TripLifecycleState.ENDING)) {
            val engineAlreadyOff = state == TripLifecycleState.ENDING && (
                sawZeroRpmWhileEnding ||
                    (endingSinceSec != null && (nowSec - endingSinceSec!!) >= minOf(endGraceSeconds, 5.0))
                )
            val status = if (engineAlreadyOff) "complete" else "interrupted"
            finalizeTrip(lastRunningSec ?: nowSec, status)
        }
        state = TripLifecycleState.DISCONNECTED
    }

    fun step(nowSec: Double, samples: List<SamplePoint>) {
        val byName = samples.associate { it.pid to it.value }
        val rpm = byName["rpm"]
        val battV = byName["battery_v"]
        val running = rpm != null && rpm > 0.0

        if ((state == TripLifecycleState.CONNECTED || state == TripLifecycleState.WAITING) && !running) {
            if (battV != null) recordPreStartVoltage(nowSec, battV)
        }

        when (state) {
            TripLifecycleState.CONNECTED -> {
                if (running) {
                    if (battV != null) recordPreStartVoltage(nowSec, battV)
                    beginTrip(nowSec, samples)
                } else {
                    state = TripLifecycleState.WAITING
                }
            }
            TripLifecycleState.WAITING -> {
                if (running) {
                    if (battV != null) recordPreStartVoltage(nowSec, battV)
                    beginTrip(nowSec, samples)
                }
            }
            TripLifecycleState.IN_TRIP -> {
                val tid = currentTripId ?: return
                onSamplesBuffered(tid, samples)
                if (running) {
                    lastRunningSec = nowSec
                } else {
                    state = TripLifecycleState.ENDING
                    endingSinceSec = nowSec
                    sawZeroRpmWhileEnding = (rpm != null && rpm == 0.0)
                }
            }
            TripLifecycleState.ENDING -> {
                val tid = currentTripId ?: return
                onSamplesBuffered(tid, samples)
                if (running) {
                    state = TripLifecycleState.IN_TRIP
                    endingSinceSec = null
                    sawZeroRpmWhileEnding = false
                    lastRunningSec = nowSec
                } else {
                    if (rpm != null && rpm == 0.0) {
                        sawZeroRpmWhileEnding = true
                    }
                    val since = endingSinceSec ?: nowSec
                    if ((nowSec - since) >= endGraceSeconds) {
                        finalizeTrip(lastRunningSec ?: since, "complete")
                        state = TripLifecycleState.WAITING
                    }
                }
            }
            TripLifecycleState.DISCONNECTED -> Unit
        }
    }

    private fun recordPreStartVoltage(t: Double, v: Double) {
        preStartVoltages.removeAll { (ts, _) -> (t - ts) > 30.0 }
        preStartVoltages.add(t to v)
        val resting = preStartVoltages.map { it.second }.filter { it in 11.5..13.4 }.sorted()
        if (resting.isNotEmpty()) restingVoltageV = resting[resting.size / 2]
        val minV = preStartVoltages.minOf { it.second }
        if (minV < 11.5) crankMinVoltageV = minV
    }

    private fun beginTrip(t: Double, initialSamples: List<SamplePoint>) {
        val tid = onTripStarted(t, restingVoltageV, crankMinVoltageV)
        currentTripId = tid
        state = TripLifecycleState.IN_TRIP
        endingSinceSec = null
        sawZeroRpmWhileEnding = false
        lastRunningSec = t
        preStartVoltages.clear()
        restingVoltageV = null
        crankMinVoltageV = null
        if (initialSamples.isNotEmpty()) onSamplesBuffered(tid, initialSamples)
    }

    private fun finalizeTrip(endSec: Double, status: String) {
        val tid = currentTripId ?: return
        currentTripId = null
        endingSinceSec = null
        sawZeroRpmWhileEnding = false
        lastRunningSec = null
        onTripFinalized(tid, endSec, status)
    }
}
