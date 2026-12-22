package com.carlog.obd

import kotlin.math.round

enum class PollTier {
    FAST,
    MEDIUM,
    SLOW,
    PER_TRIP,
}

data class PidSpec(
    val code: String,
    val mode: Int?,
    val pid: Int?,
    val name: String,
    val unit: String,
    val bytesLen: Int,
    val tier: PollTier,
    val decoder: (ByteArray) -> Double,
)

object BrezzaPidRegistry {
    private fun u8(b: ByteArray, offset: Int = 0): Int = b[offset].toInt() and 0xFF
    private fun u16(b: ByteArray, offset: Int = 0): Int =
        ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray): Long =
        ((b[0].toLong() and 0xFF) shl 24) or
            ((b[1].toLong() and 0xFF) shl 16) or
            ((b[2].toLong() and 0xFF) shl 8) or
            (b[3].toLong() and 0xFF)

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
    private fun round3(v: Double): Double = round(v * 1000.0) / 1000.0

    /**
     * Exact 14 live channels verified on 2016 Vitara Brezza ZDi+ (33920-82P0*0, KWP2000 0x11)
     * plus standard optional PIDs for full .jsonl fixture compatibility.
     */
    val ALL_SPECS: List<PidSpec> = listOf(
        // --- Brezza KWP2000 FAST Tier (every cycle, ~1.15 Hz) ---
        PidSpec("010C", 1, 0x0C, "rpm", "rpm", 2, PollTier.FAST) { round2(u16(it) / 4.0) },
        PidSpec("010D", 1, 0x0D, "speed_kmh", "km/h", 1, PollTier.FAST) { u8(it).toDouble() },
        PidSpec("0104", 1, 0x04, "engine_load_pct", "%", 1, PollTier.FAST) { round2(u8(it) * 100.0 / 255.0) },

        // --- Brezza KWP2000 MEDIUM Tier (interleaved 1 per cycle, ~2.5 s) ---
        PidSpec("0149", 1, 0x49, "pedal_pct", "%", 1, PollTier.MEDIUM) { round2(u8(it) * 100.0 / 255.0) },
        PidSpec("010B", 1, 0x0B, "map_kpa", "kPa", 1, PollTier.MEDIUM) { u8(it).toDouble() },
        PidSpec("0110", 1, 0x10, "maf_gps", "g/s", 2, PollTier.MEDIUM) { round2(u16(it) / 100.0) },
        PidSpec("0123", 1, 0x23, "rail_pressure_kpa", "kPa", 2, PollTier.MEDIUM) { (u16(it) * 10).toDouble() },
        PidSpec("012C", 1, 0x2C, "egr_cmd_pct", "%", 1, PollTier.MEDIUM) { round2(u8(it) * 100.0 / 255.0) },

        // --- Brezza KWP2000 SLOW Tier (interleaved every ~10 s) ---
        PidSpec("0105", 1, 0x05, "coolant_c", "C", 1, PollTier.SLOW) { (u8(it) - 40).toDouble() },
        PidSpec("010F", 1, 0x0F, "iat_c", "C", 1, PollTier.SLOW) { (u8(it) - 40).toDouble() },
        PidSpec("0133", 1, 0x33, "baro_kpa", "kPa", 1, PollTier.SLOW) { u8(it).toDouble() },
        PidSpec("0142", 1, 0x42, "ecu_voltage_v", "V", 2, PollTier.SLOW) { round3(u16(it) / 1000.0) },
        PidSpec("014A", 1, 0x4A, "pedal_e_pct", "%", 1, PollTier.SLOW) { round2(u8(it) * 100.0 / 255.0) },
        PidSpec("ATRV", null, null, "battery_v", "V", 0, PollTier.SLOW) { 0.0 },

        // --- Brezza PER_TRIP & extra SAE compatibility PIDs ---
        PidSpec("0121", 1, 0x21, "mil_distance_km", "km", 2, PollTier.PER_TRIP) { u16(it).toDouble() },
        PidSpec("0111", 1, 0x11, "throttle_pct", "%", 1, PollTier.MEDIUM) { round2(u8(it) * 100.0 / 255.0) },
        PidSpec("011F", 1, 0x1F, "run_time_s", "s", 2, PollTier.SLOW) { u16(it).toDouble() },
        PidSpec("012F", 1, 0x2F, "fuel_level_pct", "%", 1, PollTier.SLOW) { round2(u8(it) * 100.0 / 255.0) },
        PidSpec("0131", 1, 0x31, "ecu_distance_km", "km", 2, PollTier.PER_TRIP) { u16(it).toDouble() },
        PidSpec("015E", 1, 0x5E, "fuel_rate_lph", "L/h", 2, PollTier.FAST) { round3(u16(it) * 0.05) },
        PidSpec("01A6", 1, 0xA6, "odometer_km", "km", 4, PollTier.PER_TRIP) { round2(u32(it) / 10.0) },
    )

    /** Confirmed supported Mode 01 PIDs on the 2016 Vitara Brezza ZDi+ (33920-82P0*0). */
    val BREZZA_VERIFIED_MODE01: Set<Int> = setOf(
        0x01, 0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x1C,
        0x20, 0x21, 0x23, 0x2C, 0x33, 0x40, 0x41, 0x42, 0x49, 0x4A,
    )

    val BY_CODE: Map<String, PidSpec> = ALL_SPECS.associateBy { it.code }
    val MODE01_BY_PID: Map<Int, PidSpec> = ALL_SPECS.filter { it.mode == 1 && it.pid != null }.associateBy { it.pid!! }

    private val VOLTAGE_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)\s*[vV]?""")

    fun parseAtrvVoltage(raw: String): Double? {
        for (line in raw.lines()) {
            val trimmed = line.trim().uppercase()
            if (trimmed.isEmpty() || trimmed in setOf("?", "NO DATA", "STOPPED", "ERROR")) continue
            val m = VOLTAGE_REGEX.matchEntire(trimmed) ?: continue
            val v = m.groupValues[1].toDoubleOrNull() ?: continue
            if (v in 3.0..30.0) return round2(v)
        }
        return null
    }

    fun parseSupportedBitmap(basePid: Int, fourBytes: ByteArray): Set<Int> {
        if (fourBytes.size < 4) return emptySet()
        val mask = u32(fourBytes)
        val out = mutableSetOf<Int>()
        for (bitOffset in 0 until 32) {
            if ((mask and (1L shl (31 - bitOffset))) != 0L) {
                out.add(basePid + bitOffset + 1)
            }
        }
        return out
    }
}
