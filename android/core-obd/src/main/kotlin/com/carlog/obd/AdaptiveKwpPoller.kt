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

data class TripMergeCandidate(
    val id: String,
    val vehicleId: String,
    val startedAtSec: Double,
    val endedAtSec: Double,
    val status: String,
    val isGpsOnly: Boolean = false,
)

data class TripMergeGroup(
    val targetId: String,
    val sourceIds: List<String>,
    val mergedEndedAtSec: Double,
    val mergedStatus: String,
)

/**
 * Policy deciding whether a newly started drive leg continues the previous trip
 * (e.g. stopping at 4:00 and restarting at 4:30 within a 1-hour continuation window).
 */
object TripContinuationPolicy {
    const val DEFAULT_CONTINUATION_WINDOW_SECONDS: Double = 3600.0

    fun shouldContinueTrip(
        previousEndedAtSec: Double,
        newStartedAtSec: Double,
        continuationWindowSeconds: Double = DEFAULT_CONTINUATION_WINDOW_SECONDS,
        previousWasGpsOnly: Boolean = false,
        newIsGpsOnly: Boolean = false,
    ): Boolean {
        if (!continuationWindowSeconds.isFinite() || continuationWindowSeconds <= 0.0) return false
        if (!previousEndedAtSec.isFinite() || !newStartedAtSec.isFinite()) return false
        if (previousWasGpsOnly != newIsGpsOnly) return false
        val gapSeconds = newStartedAtSec - previousEndedAtSec
        return gapSeconds >= 0.0 && gapSeconds <= continuationWindowSeconds
    }

    fun planMerges(
        candidates: List<TripMergeCandidate>,
        continuationWindowSeconds: Double = DEFAULT_CONTINUATION_WINDOW_SECONDS,
    ): List<TripMergeGroup> {
        if (!continuationWindowSeconds.isFinite() || continuationWindowSeconds <= 0.0) {
            return emptyList()
        }
        val byVehicle = linkedMapOf<String, MutableList<TripMergeCandidate>>()
        for (cand in candidates) {
            byVehicle.getOrPut(cand.vehicleId) { mutableListOf() }.add(cand)
        }
        val groups = mutableListOf<TripMergeGroup>()
        for (vehicleCandidates in byVehicle.values) {
            val sorted = vehicleCandidates.sortedBy { it.startedAtSec }
            var anchor: TripMergeCandidate? = null
            var chainEndSec = 0.0
            var chainStatus = ""
            val sources = mutableListOf<String>()

            fun flush() {
                val target = anchor
                if (target != null && sources.isNotEmpty()) {
                    groups.add(
                        TripMergeGroup(
                            targetId = target.id,
                            sourceIds = sources.toList(),
                            mergedEndedAtSec = chainEndSec,
                            mergedStatus = chainStatus,
                        )
                    )
                }
                anchor = null
                sources.clear()
            }

            for (cand in sorted) {
                if (!cand.startedAtSec.isFinite() || !cand.endedAtSec.isFinite() || cand.status == "active") {
                    flush()
                    continue
                }
                val currentAnchor = anchor
                if (currentAnchor == null) {
                    anchor = cand
                    chainEndSec = maxOf(cand.startedAtSec, cand.endedAtSec)
                    chainStatus = cand.status
                } else if (
                    shouldContinueTrip(
                        previousEndedAtSec = chainEndSec,
                        newStartedAtSec = cand.startedAtSec,
                        continuationWindowSeconds = continuationWindowSeconds,
                        previousWasGpsOnly = currentAnchor.isGpsOnly,
                        newIsGpsOnly = cand.isGpsOnly,
                    )
                ) {
                    sources.add(cand.id)
                    chainEndSec = maxOf(chainEndSec, cand.endedAtSec, cand.startedAtSec)
                    chainStatus = cand.status
                } else {
                    flush()
                    anchor = cand
                    chainEndSec = maxOf(cand.startedAtSec, cand.endedAtSec)
                    chainStatus = cand.status
                }
            }
            flush()
        }
        return groups
    }
}

/**
 * Pure JVM TripStateMachine managing pre-crank voltage capture, RPM > 0 trip start,
 * 90 s engine-off grace window, and adapter disconnect handling.
 */
class TripLifecycleMachine(
    private val endGraceSeconds: Double = 90.0,
    private val onTripStarted: suspend (startedAtSec: Double, restingBatteryV: Double?, crankMinV: Double?) -> String,
    private val onSamplesBuffered: suspend (tripId: String, samples: List<SamplePoint>) -> Unit,
    private val onTripFinalized: suspend (tripId: String, endedAtSec: Double, status: String) -> Unit,
) {
    var state: TripLifecycleState = TripLifecycleState.DISCONNECTED
        private set
    var currentTripId: String? = null
        private set

    private var endingSinceSec: Double? = null
    private var lastRunningSec: Double? = null
    private var sawZeroRpmWhileEnding: Boolean = false
    private val endingSamplesBuffer = mutableListOf<SamplePoint>()
    private val preStartVoltages = mutableListOf<Pair<Double, Double>>()
    var restingVoltageV: Double? = null
        private set
    var crankMinVoltageV: Double? = null
        private set

    fun onConnected() {
        state = TripLifecycleState.CONNECTED
    }

    suspend fun onDisconnected(nowSec: Double) {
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

    suspend fun step(nowSec: Double, samples: List<SamplePoint>) {
        val byName = LinkedHashMap<String, Double>(samples.size)
        for (s in samples) {
            if (s.value.isFinite()) {
                byName[s.pid] = s.value
            }
        }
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
                if (running) {
                    onSamplesBuffered(tid, samples)
                    lastRunningSec = nowSec
                } else {
                    state = TripLifecycleState.ENDING
                    endingSinceSec = nowSec
                    sawZeroRpmWhileEnding = (rpm != null && rpm == 0.0)
                    endingSamplesBuffer.addAll(samples)
                }
            }
            TripLifecycleState.ENDING -> {
                val tid = currentTripId ?: return
                if (running) {
                    state = TripLifecycleState.IN_TRIP
                    endingSinceSec = null
                    sawZeroRpmWhileEnding = false
                    lastRunningSec = nowSec
                    if (endingSamplesBuffer.isNotEmpty()) {
                        val merged = ArrayList<SamplePoint>(endingSamplesBuffer.size + samples.size)
                        merged.addAll(endingSamplesBuffer)
                        merged.addAll(samples)
                        endingSamplesBuffer.clear()
                        onSamplesBuffered(tid, merged)
                    } else {
                        onSamplesBuffered(tid, samples)
                    }
                } else {
                    endingSamplesBuffer.addAll(samples)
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
        restingVoltageV = if (resting.isNotEmpty()) resting[resting.size / 2] else null
        val minV = preStartVoltages.minOf { it.second }
        crankMinVoltageV = if (minV < 11.5) minV else null
    }

    private suspend fun beginTrip(t: Double, initialSamples: List<SamplePoint>) {
        val tid = onTripStarted(t, restingVoltageV, crankMinVoltageV)
        currentTripId = tid
        state = TripLifecycleState.IN_TRIP
        endingSinceSec = null
        sawZeroRpmWhileEnding = false
        endingSamplesBuffer.clear()
        lastRunningSec = t
        preStartVoltages.clear()
        restingVoltageV = null
        crankMinVoltageV = null
        if (initialSamples.isNotEmpty()) onSamplesBuffered(tid, initialSamples)
    }

    private suspend fun finalizeTrip(endSec: Double, status: String) {
        val tid = currentTripId ?: return
        currentTripId = null
        endingSinceSec = null
        sawZeroRpmWhileEnding = false
        endingSamplesBuffer.clear()
        lastRunningSec = null
        onTripFinalized(tid, endSec, status)
    }
}
