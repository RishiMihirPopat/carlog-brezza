package com.carlog.obd

import com.carlog.model.SamplePoint
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

class Kwp2000AndReplayTest {
    @Test
    fun decodesRealBrezzaKwp2000FramesAndCalibrationId() {
        // Exact ATH1 frame captured live from user's 2016 Brezza ZDi+ ECU 0x11
        val hdr0100 = ObdFrameParser.parsePayloads("BUS INIT: OK\n86 F1 11 41 00 98 3B 00 11 AD")
        assertThat(hdr0100).hasSize(1)
        val bmp = BrezzaPidRegistry.parseSupportedBitmap(0x00, hdr0100[0].copyOfRange(2, 6))
        assertThat(bmp).containsAtLeast(0x01, 0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x1C, 0x20)

        // Exact ATH1 RPM frame: 0x10C8 = 4296 / 4 = 1074.0 RPM
        val hdr010c = ObdFrameParser.parsePayloads("84 F1 11 41 0C 10 C8 AB")
        val decodedRpm = ObdFrameParser.decodeMode01Payload(hdr010c[0], listOf(0x0C))
        assertThat(decodedRpm["rpm"]).isWithin(0.01).of(1074.0)

        // Negative response 7F 01 12 filtered out cleanly
        assertThat(ObdFrameParser.parsePayloads("7F0112")).isEmpty()
        assertThat(ObdFrameParser.parsePayloads("83F1117F211136")).isEmpty()

        // Exact Mode 0904 calibration ID captured live from Brezza
        val raw0904 = "49040133333932\n490402302D3832\n49040350302A30\n49040430303030"
        assertThat(ObdFrameParser.parseCalibrationId0904(raw0904)).isEqualTo("33920-82P0*0")

        // Real rail pressure (0x0B2C = 2860 -> 28600 kPa = 286 bar) & EGR (0x93 = 57.65%)
        val rail = ObdFrameParser.decodeMode01Payload(ObdFrameParser.hexToBytes("41230B2C"))
        assertThat(rail["rail_pressure_kpa"]).isWithin(0.1).of(28600.0)
        val egr = ObdFrameParser.decodeMode01Payload(ObdFrameParser.hexToBytes("412C93"))
        assertThat(egr["egr_cmd_pct"]).isWithin(0.1).of(57.65)
    }

    @Test
    fun parsesDtcPayloadsAndTripLifecycleMachine() {
        val dtcs = ObdFrameParser.parseDtcPayload(ObdFrameParser.hexToBytes("430204010299"), 0x43)
        assertThat(dtcs).containsExactly("P0401", "P0299").inOrder()

        var startedCount = 0
        var capturedResting: Double? = null
        var capturedCrank: Double? = null
        val finalized = mutableListOf<Pair<String, String>>()

        val sm = TripLifecycleMachine(
            endGraceSeconds = 90.0,
            onTripStarted = { _, restV, crankV ->
                startedCount++
                capturedResting = restV
                capturedCrank = crankV
                "trip-$startedCount"
            },
            onSamplesBuffered = { _, _ -> },
            onTripFinalized = { tid, _, status -> finalized.add(tid to status) },
        )
        sm.onConnected()
        sm.step(1000.0, listOf(SamplePoint(1000.0, "battery_v", 12.6), SamplePoint(1000.0, "rpm", 0.0)))
        sm.step(1001.0, listOf(SamplePoint(1001.0, "battery_v", 9.8), SamplePoint(1001.0, "rpm", 0.0)))
        sm.step(1002.0, listOf(SamplePoint(1002.0, "rpm", 800.0)))
        assertThat(sm.state).isEqualTo(TripLifecycleState.IN_TRIP)
        assertThat(capturedResting).isWithin(0.01).of(12.6)
        assertThat(capturedCrank).isWithin(0.01).of(9.8)

        // Short 40 s stop stays same trip
        sm.step(1050.0, listOf(SamplePoint(1050.0, "rpm", 0.0)))
        sm.step(1090.0, listOf(SamplePoint(1090.0, "rpm", 820.0)))
        assertThat(sm.currentTripId).isEqualTo("trip-1")
        assertThat(finalized).isEmpty()

        // >= 90 s engine-off finalizes as complete
        sm.step(1100.0, listOf(SamplePoint(1100.0, "rpm", 0.0)))
        sm.step(1191.0, listOf(SamplePoint(1191.0, "rpm", 0.0)))
        assertThat(finalized).containsExactly("trip-1" to "complete")

        // Normal shutdown: engine reports RPM=0 then BT disconnects 16 s later -> complete (not interrupted)
        sm.step(2000.0, listOf(SamplePoint(2000.0, "rpm", 850.0)))
        sm.step(2060.0, listOf(SamplePoint(2060.0, "rpm", 0.0)))
        sm.onDisconnected(2076.0)
        assertThat(finalized).containsExactly("trip-1" to "complete", "trip-2" to "complete").inOrder()

        // Mid-drive BT dropout while engine is still running -> interrupted
        sm.onConnected()
        sm.step(3000.0, listOf(SamplePoint(3000.0, "rpm", 1650.0)))
        sm.onDisconnected(3002.0)
        assertThat(finalized).containsExactly(
            "trip-1" to "complete",
            "trip-2" to "complete",
            "trip-3" to "interrupted",
        ).inOrder()
    }

    @Test
    fun replaysRealLiveBrezzaProbeJsonlCapture() {
        val rawDir = File("../data/raw")
        val liveLog = rawDir.listFiles { f -> f.name.startsWith("brezza_deep_probe_") && f.extension == "jsonl" }
            ?.maxByOrNull { it.lastModified() }
        if (liveLog == null || !liveLog.isFile) return // Skip only if fixture not present

        val replay = JsonlReplayTransport(liveLog.readLines())
        val decodedMetrics = mutableSetOf<String>()
        for (rec in replay.allRecords) {
            val cmd = rec.cmd.trim().uppercase()
            if (cmd.startsWith("01") && cmd !in setOf("0100", "0120", "0140", "0101", "0141")) {
                for (p in ObdFrameParser.parsePayloads(rec.resp)) {
                    decodedMetrics.addAll(ObdFrameParser.decodeMode01Payload(p).keys)
                }
            }
        }
        assertThat(decodedMetrics).containsAtLeast(
            "rpm", "speed_kmh", "engine_load_pct", "coolant_c", "map_kpa",
            "maf_gps", "rail_pressure_kpa", "egr_cmd_pct", "baro_kpa", "ecu_voltage_v", "pedal_pct", "pedal_e_pct",
        )
    }
}
