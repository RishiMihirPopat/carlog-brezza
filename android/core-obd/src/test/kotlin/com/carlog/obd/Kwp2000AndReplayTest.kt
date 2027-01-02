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
    fun parsesDtcPayloadsAndTripLifecycleMachine() = kotlinx.coroutines.test.runTest {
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
    fun validatesKwp2000ChecksumsFourByteHeadersAndIsoTpSequenceOrdering() {
        // Bad KWP2000 checksum (last byte AB -> AC) must be rejected
        assertThat(ObdFrameParser.parsePayloads("84 F1 11 41 0C 10 C8 AC")).isEmpty()

        // Valid 4-byte KWP2000 header (fmt=0x80, tgt=0xF1, src=0x11, len=0x04, payload=41 0C 10 C8)
        // Checksum = (0x80 + 0xF1 + 0x11 + 0x04 + 0x41 + 0x0C + 0x10 + 0xC8) & 0xFF = 0xAB
        val fourByte = ObdFrameParser.parsePayloads("80 F1 11 04 41 0C 10 C8 AB")
        assertThat(fourByte).hasSize(1)
        assertThat(ObdFrameParser.decodeMode01Payload(fourByte[0])["rpm"]).isWithin(0.01).of(1074.0)

        // Corrupt 4-byte KWP2000 header checksum rejected
        assertThat(ObdFrameParser.parsePayloads("80 F1 11 04 41 0C 10 C8 FF")).isEmpty()

        // Out-of-order ISO-TP multi-frame (0:, 2:, 1:) is sorted back into order before reassembly
        val outOfOrder = "00B\n0: 41 0C 10 C8 0D\n2: 00\n1: 32 04 80 05 78"
        val reassembled = ObdFrameParser.parsePayloads(outOfOrder)
        assertThat(reassembled).hasSize(1)
        val decoded = ObdFrameParser.decodeMode01Payload(reassembled[0])
        assertThat(decoded["rpm"]).isWithin(0.01).of(1074.0)
        assertThat(decoded["speed_kmh"]).isWithin(0.01).of(50.0)

        // ISO-TP multi-frame with missing sequence chunk (0:, 2: without 1:) must be rejected
        val missingChunk = "00B\n0: 41 0C 10 C8 0D\n2: 00"
        assertThat(ObdFrameParser.parsePayloads(missingChunk)).isEmpty()
    }

    @Test
    fun jsonlReplayTransportSkipsTruncatedTrailingLine() {
        val replay = JsonlReplayTransport(
            listOf(
                """{"t": 1000.0, "cmd": "ATRV", "resp": "12.6V"}""",
                """{"t": 1001.0, "cmd": "010C", "resp": "410C10C8"}""",
                """{"t": 1002.0, "cmd": "010D", "resp": "410D""", // truncated by sudden power loss
            )
        )
        assertThat(replay.allRecords).hasSize(2)
        assertThat(replay.skippedMalformedLines).isEqualTo(1)
    }

    @Test
    fun replaysRealLiveBrezzaProbeJsonlCapture() {
        val rawDir = listOf(File("../../data/raw"), File("../data/raw")).firstOrNull { it.isDirectory }
        val liveLog = rawDir?.listFiles { f -> f.name.startsWith("brezza_deep_probe_") && f.extension == "jsonl" }
            ?.maxByOrNull { it.lastModified() }
        org.junit.Assume.assumeTrue(
            "Optional local live capture not present in data/raw",
            liveLog != null && liveLog.isFile,
        )
        val logFile = liveLog!!

        val replay = JsonlReplayTransport(logFile.readLines())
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

    @Test
    fun driverPropagatesCancellationExceptionInsteadOfSwallowing() = kotlinx.coroutines.test.runTest {
        val cancellingTransport = object : ObdTransport {
            override val isOpen: Boolean = true
            override suspend fun open() {}
            override suspend fun close() {}
            override suspend fun sendCommand(cmd: String, timeoutMs: Long): String {
                throw kotlinx.coroutines.CancellationException("cancelled in test")
            }
        }
        val driver = Kwp2000ElmDriver(cancellingTransport)

        var calCancelled = false
        try {
            driver.readCalibrationId()
        } catch (_: kotlinx.coroutines.CancellationException) {
            calCancelled = true
        }
        assertThat(calCancelled).isTrue()

        var dtcCancelled = false
        try {
            driver.readAllDtcs()
        } catch (_: kotlinx.coroutines.CancellationException) {
            dtcCancelled = true
        }
        assertThat(dtcCancelled).isTrue()
    }

    @Test
    fun tripContinuationPolicyEnforcesWindowDirectionModeAndBounds() {
        val fourPm = 1_765_880_000.0
        val fourThirtyPm = fourPm + 1800.0

        // 4:00 PM -> 4:30 PM (30 min gap <= 60 min window)
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(
                previousEndedAtSec = fourPm,
                newStartedAtSec = fourThirtyPm,
                continuationWindowSeconds = 3600.0,
            )
        ).isTrue()

        // Exact boundary 3600 s continues; 3601 s splits
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, fourPm + 3600.0, 3600.0)
        ).isTrue()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, fourPm + 3601.0, 3600.0)
        ).isFalse()

        // Negative gap (out-of-order replay) must never merge
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourThirtyPm, fourPm, 3600.0)
        ).isFalse()

        // Disabled window (0.0) and negative/non-finite values must never merge
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, fourThirtyPm, 0.0)
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, fourThirtyPm, -60.0)
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(Double.NaN, fourThirtyPm, 3600.0)
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, Double.POSITIVE_INFINITY, 3600.0)
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(fourPm, fourThirtyPm, Double.NaN)
        ).isFalse()

        // Mode mismatch (OBD vs GPS-only) must split; matching GPS-only legs continue
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(
                previousEndedAtSec = fourPm,
                newStartedAtSec = fourThirtyPm,
                continuationWindowSeconds = 3600.0,
                previousWasGpsOnly = false,
                newIsGpsOnly = true,
            )
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(
                previousEndedAtSec = fourPm,
                newStartedAtSec = fourThirtyPm,
                continuationWindowSeconds = 3600.0,
                previousWasGpsOnly = true,
                newIsGpsOnly = false,
            )
        ).isFalse()
        assertThat(
            TripContinuationPolicy.shouldContinueTrip(
                previousEndedAtSec = fourPm,
                newStartedAtSec = fourThirtyPm,
                continuationWindowSeconds = 3600.0,
                previousWasGpsOnly = true,
                newIsGpsOnly = true,
            )
        ).isTrue()
    }

    @Test
    fun tripContinuationPolicyPlanMergesChainsLegsSkipsActiveAndRespectsModeAndWindow() {
        val base = 1_765_880_000.0
        val candidates = listOf(
            TripMergeCandidate("leg1", "v1", base, base + 300.0, "complete", isGpsOnly = false),
            TripMergeCandidate("leg2", "v1", base + 1800.0, base + 2100.0, "complete", isGpsOnly = false),
            TripMergeCandidate("leg3", "v1", base + 3900.0, base + 4500.0, "interrupted", isGpsOnly = false),
            // > 1 hour gap after leg3 -> starts new chain
            TripMergeCandidate("far", "v1", base + 9000.0, base + 9300.0, "complete", isGpsOnly = false),
            // Active trip breaks chain and must never be merged
            TripMergeCandidate("activeMid", "v1", base + 9900.0, base + 10000.0, "active", isGpsOnly = false),
            TripMergeCandidate("afterActive", "v1", base + 10200.0, base + 10500.0, "complete", isGpsOnly = false),
            // Mode mismatch (GPS-only after OBD) splits; consecutive GPS-only trips merge
            TripMergeCandidate("gps1", "v1", base + 11000.0, base + 11300.0, "complete", isGpsOnly = true),
            TripMergeCandidate("gps2", "v1", base + 12000.0, base + 12300.0, "complete", isGpsOnly = true),
            // Overlapping / same-epoch replay trips must never merge
            TripMergeCandidate("overlapA", "v1", base + 20000.0, base + 20300.0, "complete", isGpsOnly = false),
            TripMergeCandidate("overlapB", "v1", base + 20000.0, base + 20300.0, "complete", isGpsOnly = false),
        )

        val groups = TripContinuationPolicy.planMerges(candidates, continuationWindowSeconds = 3600.0)
        assertThat(groups).containsExactly(
            TripMergeGroup(
                targetId = "leg1",
                sourceIds = listOf("leg2", "leg3"),
                mergedEndedAtSec = base + 4500.0,
                mergedStatus = "interrupted",
            ),
            TripMergeGroup(
                targetId = "gps1",
                sourceIds = listOf("gps2"),
                mergedEndedAtSec = base + 12300.0,
                mergedStatus = "complete",
            ),
        ).inOrder()

        // Disabled window returns no merge groups
        assertThat(TripContinuationPolicy.planMerges(candidates, continuationWindowSeconds = 0.0)).isEmpty()
    }
}
