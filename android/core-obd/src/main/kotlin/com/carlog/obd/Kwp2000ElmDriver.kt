package com.carlog.obd

import com.carlog.model.DtcEntry
import com.carlog.model.MonitorStatus
import com.carlog.model.ReadinessReport

data class ElmInitInfo(
    val adapterId: String,
    val protocol: String,
    val protocolNum: String,
)

object ObdFrameParser {
    private val ERROR_TOKENS = listOf(
        "NO DATA", "STOPPED", "UNABLE TO CONNECT", "CAN ERROR",
        "BUS INIT: ...ERROR", "BUS INIT: ERROR", "BUS ERROR",
        "DATA ERROR", "BUFFER FULL", "FB ERROR", "ACT ALERT", "?",
    )
    private val HEX_RE = Regex("^[0-9A-F]+$")
    private val ISOTP_SEQ_RE = Regex("^([0-9A-F]):\\s*([0-9A-F ]+)$")

    /**
     * Extracts ECU response payloads from ELM327 text, supporting:
     * - KWP2000 ATH0 frames ('410C0DC0') and ATH1 frames ('BUS INIT: OK\n84 F1 11 41 0C 10 C8 AB')
     * - KWP2000 / UDS 0x7F negative responses (filtered out cleanly as unsupported)
     * - CAN single frames (with or without 7E8..7EF header) and ISO-TP multi-frames ('014\n0: ...')
     */
    fun parsePayloads(rawResponse: String): List<ByteArray> {
        if (rawResponse.isBlank()) return emptyList()

        val filtered = rawResponse.lines()
            .map { it.trim().uppercase() }
            .filter { ln ->
                ln.isNotEmpty() &&
                    !ln.startsWith("SEARCHING") &&
                    !ln.startsWith("BUS INIT: OK") &&
                    ERROR_TOKENS.none { tok -> ln == tok || ln.startsWith(tok) }
            }

        if (filtered.isEmpty()) return emptyList()

        var expectedLen: Int? = null
        val seqChunks = mutableListOf<Pair<Int, ByteArray>>()
        val singleFrames = mutableListOf<ByteArray>()

        for (ln in filtered) {
            val seqMatch = ISOTP_SEQ_RE.matchEntire(ln)
            if (seqMatch != null) {
                val idx = seqMatch.groupValues[1].toInt(16)
                val hexPart = seqMatch.groupValues[2].replace(" ", "")
                if (hexPart.length % 2 == 0 && HEX_RE.matches(hexPart)) {
                    seqChunks.add(idx to hexToBytes(hexPart))
                }
                continue
            }

            val compact = ln.replace(" ", "")
            if (compact.length == 3 && HEX_RE.matches(compact)) {
                expectedLen = compact.toInt(16)
                continue
            }
            if (!HEX_RE.matches(compact)) continue

            // Optional 11-bit CAN header (7E8..7EF)
            if (compact.length >= 7 && compact.substring(0, 3) in CAN_RX_HEADERS) {
                val rest = compact.substring(3)
                if (rest.length % 2 == 0) {
                    val rawB = hexToBytes(rest)
                    if (rawB.isNotEmpty()) {
                        val b0 = rawB[0].toInt() and 0xFF
                        when (b0 ushr 4) {
                            0 -> {
                                val sfLen = b0 and 0x0F
                                val end = minOf(rawB.size, 1 + sfLen)
                                val slice = rawB.copyOfRange(1, end)
                                if (!isNegativeResponse(slice)) singleFrames.add(slice)
                                continue
                            }
                            1 -> if (rawB.size >= 2) {
                                expectedLen = ((b0 and 0x0F) shl 8) or (rawB[1].toInt() and 0xFF)
                                seqChunks.add(0 to rawB.copyOfRange(2, rawB.size))
                                continue
                            }
                            2 -> {
                                seqChunks.add((b0 and 0x0F) to rawB.copyOfRange(1, rawB.size))
                                continue
                            }
                        }
                    }
                }
            }

            if (compact.length % 2 == 0) {
                val rawBytes = hexToBytes(compact)
                val unwrapped = unwrapKwpHeaderIfPresent(rawBytes)
                if (unwrapped.isNotEmpty() && !isNegativeResponse(unwrapped)) {
                    singleFrames.add(unwrapped)
                }
            }
        }

        if (seqChunks.isNotEmpty()) {
            val orderedChunks = orderAndVerifyIsoTpChunks(seqChunks) ?: return emptyList()
            val total = orderedChunks.sumOf { it.second.size }
            val buf = ByteArray(total)
            var pos = 0
            for ((_, chunk) in orderedChunks) {
                chunk.copyInto(buf, destinationOffset = pos)
                pos += chunk.size
            }
            val trimmed = if (expectedLen != null && buf.size > expectedLen) {
                buf.copyOfRange(0, expectedLen)
            } else {
                buf
            }
            return if (isNegativeResponse(trimmed)) emptyList() else listOf(trimmed)
        }

        return singleFrames
    }

    private fun orderAndVerifyIsoTpChunks(chunks: List<Pair<Int, ByteArray>>): List<Pair<Int, ByteArray>>? {
        if (chunks.size <= 1) return chunks
        val distinctIndices = chunks.map { it.first }.distinct()
        val ordered = if (distinctIndices.size == chunks.size) {
            // Single 0..15 sequence window: sort to tolerate out-of-order frames
            chunks.sortedBy { it.first }
        } else {
            // Wrapped >16 frame sequence: preserve arrival order
            chunks
        }
        for (i in 1 until ordered.size) {
            val expectedSeq = (ordered[i - 1].first + 1) and 0x0F
            if (ordered[i].first != expectedSeq) {
                return null
            }
        }
        return ordered
    }

    /**
     * Unwraps ISO 14230-4 KWP2000 ATH1 frame and verifies the additive checksum byte:
     * - 3-byte header: `<fmt=0x80|len> <tgt=0xF1> <src> <payload...> <csum>`
     * - 4-byte header: `<fmt=0x80> <tgt=0xF1> <src> <len> <payload...> <csum>`
     * Example verified on Brezza: `84 F1 11 41 0C 10 C8 AB` -> `41 0C 10 C8`.
     * Returns an empty array if the KWP2000 header matches structurally but the checksum fails.
     */
    private fun unwrapKwpHeaderIfPresent(raw: ByteArray): ByteArray {
        if (raw.size >= 5) {
            val fmt = raw[0].toInt() and 0xFF
            val tgt = raw[1].toInt() and 0xFF
            if ((fmt and 0xC0) == 0x80 && tgt == 0xF1) {
                val lenInFmt = fmt and 0x3F
                if (lenInFmt > 0 && raw.size == 3 + lenInFmt + 1) {
                    return if (hasValidKwpChecksum(raw)) raw.copyOfRange(3, 3 + lenInFmt) else ByteArray(0)
                }
                if (lenInFmt == 0 && raw.size >= 6) {
                    val extLen = raw[3].toInt() and 0xFF
                    if (extLen > 0 && raw.size == 4 + extLen + 1) {
                        return if (hasValidKwpChecksum(raw)) raw.copyOfRange(4, 4 + extLen) else ByteArray(0)
                    }
                }
            }
        }
        return raw
    }

    private fun hasValidKwpChecksum(frame: ByteArray): Boolean {
        if (frame.size < 2) return false
        var sum = 0
        for (i in 0 until frame.size - 1) {
            sum += frame[i].toInt() and 0xFF
        }
        return (sum and 0xFF) == (frame.last().toInt() and 0xFF)
    }

    private fun isNegativeResponse(payload: ByteArray): Boolean =
        payload.isNotEmpty() && (payload[0].toInt() and 0xFF) == 0x7F

    fun decodeMode01Payload(payload: ByteArray, requestedPids: Collection<Int>? = null): Map<String, Double> {
        if (payload.size < 2 || (payload[0].toInt() and 0xFF) != 0x41) return emptyMap()
        val wanted = requestedPids?.toSet()
        val out = linkedMapOf<String, Double>()
        var idx = 1
        while (idx < payload.size) {
            val pid = payload[idx].toInt() and 0xFF
            val spec = BrezzaPidRegistry.MODE01_BY_PID[pid] ?: break
            val end = idx + 1 + spec.bytesLen
            if (end > payload.size) break
            val slice = payload.copyOfRange(idx + 1, end)
            if (wanted == null || pid in wanted) {
                out[spec.name] = spec.decoder(slice)
            }
            idx = end
            if (wanted != null && wanted.size == 1 && out.isNotEmpty()) break
        }
        return out
    }

    fun decodeDtcPair(b1: Int, b2: Int): String? {
        if (b1 == 0 && b2 == 0) return null
        val prefix = when ((b1 ushr 6) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            else -> 'U'
        }
        val d1 = (b1 ushr 4) and 0x03
        val d2 = b1 and 0x0F
        return "%c%d%X%02X".format(java.util.Locale.US, prefix, d1, d2, b2 and 0xFF)
    }

    fun parseDtcPayload(payload: ByteArray, expectedService: Int): List<String> {
        if (payload.size < 2 || (payload[0].toInt() and 0xFF) != expectedService) return emptyList()
        var start = 1
        val bodyLen = payload.size - 1
        if (bodyLen == 1 && (payload[1].toInt() and 0xFF) == 0) return emptyList()
        if (bodyLen % 2 == 1) start = 2 // CAN count byte
        val codes = mutableListOf<String>()
        var i = start
        while (i + 1 < payload.size) {
            val code = decodeDtcPair(payload[i].toInt() and 0xFF, payload[i + 1].toInt() and 0xFF)
            if (code != null && code !in codes) codes.add(code)
            i += 2
        }
        return codes
    }

    fun parseReadiness0101(fourBytes: ByteArray): ReadinessReport? {
        if (fourBytes.size < 4) return null
        val a = fourBytes[0].toInt() and 0xFF
        val b = fourBytes[1].toInt() and 0xFF
        val c = fourBytes[2].toInt() and 0xFF
        val d = fourBytes[3].toInt() and 0xFF
        val milOn = (a and 0x80) != 0
        val dtcCount = a and 0x7F
        val isDiesel = (b and 0x08) != 0

        val monitors = mutableListOf<MonitorStatus>()
        listOf(Triple("Misfire", 0, 4), Triple("Fuel System", 1, 5), Triple("Components", 2, 6))
            .forEach { (name, availBit, incBit) ->
                val avail = (b and (1 shl availBit)) != 0
                val inc = (b and (1 shl incBit)) != 0
                monitors.add(MonitorStatus(name, avail, avail && !inc))
            }

        val cycleDefs = if (isDiesel) {
            listOf(
                "NMHC Catalyst" to 0, "NOx / SCR Monitor" to 1, "Boost Pressure" to 3,
                "Exhaust Gas Sensor" to 5, "PM Filter" to 6, "EGR / VVT System" to 7,
            )
        } else {
            listOf(
                "Catalyst" to 0, "Heated Catalyst" to 1, "Evaporative System" to 2,
                "Secondary Air System" to 3, "O2 Sensor" to 5, "O2 Sensor Heater" to 6,
                "EGR / VVT System" to 7,
            )
        }
        for ((name, bit) in cycleDefs) {
            val avail = (c and (1 shl bit)) != 0
            val inc = (d and (1 shl bit)) != 0
            monitors.add(MonitorStatus(name, avail, avail && !inc))
        }
        return ReadinessReport(milOn, dtcCount, isDiesel, monitors)
    }

    /**
     * Decodes multi-line Mode 09 PID 04 Calibration ID (e.g. Brezza '33920-82P0*0').
     */
    fun parseCalibrationId0904(rawResponse: String): String? {
        val payloads = parsePayloads(rawResponse)
        if (payloads.isEmpty()) return null
        val sb = StringBuilder()
        for (p in payloads) {
            if (p.size >= 4 && (p[0].toInt() and 0xFF) == 0x49 && (p[1].toInt() and 0xFF) == 0x04) {
                for (i in 3 until p.size) {
                    val ch = p[i].toInt() and 0xFF
                    if (ch in 32..126) sb.append(ch.toChar())
                }
            }
        }
        // Trim trailing '0000' null-ascii padding if length > 12 (33920-82P0*00000 -> 33920-82P0*0)
        val rawStr = sb.toString().trim()
        if (rawStr.isEmpty()) return null
        return if (rawStr.endsWith("0000") && rawStr.length > 12) rawStr.removeSuffix("0000") else rawStr
    }

    fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            out[i / 2] = hex.substring(i, i + 2).toInt(16).toByte()
            i += 2
        }
        return out
    }

    private val CAN_RX_HEADERS = setOf("7E8", "7E9", "7EA", "7EB", "7EC", "7ED", "7EE", "7EF")
}

class Kwp2000ElmDriver(val transport: ObdTransport) {
    var initInfo: ElmInitInfo? = null
        private set

    private suspend inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    suspend fun initialize(protocol: String = "5", adaptiveTiming: Boolean = true): ElmInitInfo {
        if (!transport.isOpen) transport.open()
        val banner = transport.sendCommand("ATZ", timeoutMs = 4000L)
        val adapterId = banner.lines().firstOrNull { it.contains("ELM", ignoreCase = true) || it.isNotBlank() }?.trim() ?: "ELM327"
        for (cmd in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP$protocol")) {
            transport.sendCommand(cmd, timeoutMs = 2500L)
        }
        if (adaptiveTiming) {
            try {
                transport.sendCommand("ATAT2", timeoutMs = 1500L)
            } catch (_: ObdTransportException) {
                // Optional on replay logs recorded before ATAT2
            }
        }
        val protoDesc = runCatchingCancellable { transport.sendCommand("ATDP", 2000L).trim() }.getOrDefault("ISO 14230-4 (KWP FAST)")
        val protoNum = runCatchingCancellable { transport.sendCommand("ATDPN", 2000L).trim() }.getOrDefault(protocol)
        return ElmInitInfo(adapterId, protoDesc, protoNum).also { initInfo = it }
    }

    suspend fun readVoltage(): Double? =
        BrezzaPidRegistry.parseAtrvVoltage(transport.sendCommand("ATRV", timeoutMs = 2500L))

    suspend fun queryMode01Pids(pids: List<Int>): Map<String, Double> {
        if (pids.isEmpty()) return emptyMap()
        val cmd = "01" + pids.joinToString("") { "%02X".format(java.util.Locale.US, it) }
        val timeout = if (pids.size == 1 && pids.first() == 0x00) 6500L else 3000L
        val resp = transport.sendCommand(cmd, timeoutMs = timeout)
        val merged = linkedMapOf<String, Double>()
        for (payload in ObdFrameParser.parsePayloads(resp)) {
            for ((k, v) in ObdFrameParser.decodeMode01Payload(payload, pids)) {
                merged.putIfAbsent(k, v)
            }
        }
        return merged
    }

    suspend fun queryCode(code: String): Map<String, Double> {
        val upper = code.uppercase(java.util.Locale.US)
        if (upper == "ATRV") {
            val v = readVoltage()
            return if (v != null) mapOf("battery_v" to v) else emptyMap()
        }
        val spec = BrezzaPidRegistry.BY_CODE[upper] ?: return emptyMap()
        if (spec.mode == 1 && spec.pid != null) {
            return queryMode01Pids(listOf(spec.pid))
        }
        return emptyMap()
    }

    suspend fun readCalibrationId(): String? =
        runCatchingCancellable { ObdFrameParser.parseCalibrationId0904(transport.sendCommand("0904", 3500L)) }.getOrNull()

    suspend fun readReadiness(): ReadinessReport? {
        val resp = runCatchingCancellable { transport.sendCommand("0101", 3000L) }.getOrNull() ?: return null
        for (p in ObdFrameParser.parsePayloads(resp)) {
            if (p.size >= 6 && (p[0].toInt() and 0xFF) == 0x41 && (p[1].toInt() and 0xFF) == 0x01) {
                return ObdFrameParser.parseReadiness0101(p.copyOfRange(2, 6))
            }
        }
        return null
    }

    suspend fun readAllDtcs(): List<DtcEntry> {
        val out = mutableListOf<DtcEntry>()
        for ((cmd, sid, kind) in listOf(Triple("03", 0x43, "stored"), Triple("07", 0x47, "pending"))) {
            val resp = runCatchingCancellable { transport.sendCommand(cmd, 3000L) }.getOrNull() ?: continue
            val seen = mutableSetOf<String>()
            for (p in ObdFrameParser.parsePayloads(resp)) {
                for (code in ObdFrameParser.parseDtcPayload(p, sid)) {
                    if (seen.add(code)) {
                        out.add(DtcEntry(code, kind, DtcCatalog.describe(code)))
                    }
                }
            }
        }
        return out
    }

    suspend fun clearDtcs(): Boolean {
        val resp = transport.sendCommand("04", timeoutMs = 3500L)
        return ObdFrameParser.parsePayloads(resp).any { it.isNotEmpty() && (it[0].toInt() and 0xFF) == 0x44 } ||
            resp.uppercase(java.util.Locale.US).contains("OK")
    }
}

object DtcCatalog {
    private val DESCRIPTIONS = mapOf(
        "P0087" to "Fuel Rail/System Pressure - Too Low",
        "P0088" to "Fuel Rail/System Pressure - Too High",
        "P0101" to "Mass Air Flow (MAF) Circuit Range/Performance",
        "P0106" to "Manifold Absolute Pressure (MAP) Range/Performance",
        "P0115" to "Engine Coolant Temperature Circuit",
        "P0128" to "Coolant Thermostat Below Regulating Temperature",
        "P0191" to "Fuel Rail Pressure Sensor Range/Performance",
        "P0234" to "Turbocharger Overboost Condition",
        "P0299" to "Turbocharger Underboost Condition",
        "P0380" to "Glow Plug/Heater Circuit A",
        "P0400" to "Exhaust Gas Recirculation (EGR) Flow",
        "P0401" to "Exhaust Gas Recirculation (EGR) Flow Insufficient",
        "P0402" to "Exhaust Gas Recirculation (EGR) Flow Excessive",
        "P0500" to "Vehicle Speed Sensor A",
        "P0562" to "System Voltage Low",
        "P2135" to "Pedal Position Sensor D/E Voltage Correlation",
        "P2263" to "Turbocharger Boost System Performance",
    )

    fun describe(code: String): String =
        DESCRIPTIONS[code.uppercase()] ?: "Powertrain/Vehicle Diagnostic Trouble Code"
}
