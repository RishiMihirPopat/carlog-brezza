package com.carlog.analytics

import com.carlog.model.SamplePoint
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LiveTelemetryAccumulatorTest {
    @Test
    fun computesLiveGearBoostRailAfrCruiseLuggingAndDfco() {
        val acc = LiveTelemetryAccumulator()

        // 1. Cold idle with EGR open (58%) & resting pedal 14.9%
        val s1 = acc.update(
            samples = listOf(
                SamplePoint(0.0, "rpm", 820.0),
                SamplePoint(0.0, "speed_kmh", 0.0),
                SamplePoint(0.0, "engine_load_pct", 28.0),
                SamplePoint(0.0, "pedal_pct", 14.9),
                SamplePoint(0.0, "pedal_e_pct", 7.45),
                SamplePoint(0.0, "map_kpa", 98.0),
                SamplePoint(0.0, "baro_kpa", 97.0),
                SamplePoint(0.0, "rail_pressure_kpa", 29200.0),
                SamplePoint(0.0, "maf_gps", 5.2),
                SamplePoint(0.0, "egr_cmd_pct", 58.0),
                SamplePoint(0.0, "coolant_c", 42.0),
                SamplePoint(0.0, "iat_c", 24.0),
                SamplePoint(0.0, "battery_v", 14.2),
                SamplePoint(0.0, "ecu_voltage_v", 14.5),
            ),
            nowSec = 0.0,
        )
        assertThat(s1.estimatedGear).isEqualTo(0)
        assertThat(s1.isColdEngine).isTrue()
        assertThat(s1.railPressureBar).isWithin(1.0).of(292.0)
        assertThat(s1.actualEgrPct).isGreaterThan(35.0)
        assertThat(s1.busVoltageOffsetV).isWithin(0.02).of(0.30)
        assertThat(s1.pedalTrackErrPct).isLessThan(0.1)

        // 2. Lugging in 3rd gear (1150 RPM, 27.4 km/h, 82% load)
        val sLug = acc.update(
            samples = listOf(
                SamplePoint(2.0, "rpm", 1150.0),
                SamplePoint(2.0, "speed_kmh", 27.4),
                SamplePoint(2.0, "engine_load_pct", 82.0),
                SamplePoint(2.0, "pedal_pct", 65.0),
                SamplePoint(2.0, "coolant_c", 84.0),
            ),
            nowSec = 2.0,
        )
        assertThat(sLug.estimatedGear).isEqualTo(3)
        assertThat(sLug.isLugging).isTrue()
        assertThat(sLug.isColdEngine).isFalse()

        // 3. ZDi+ Cruise Control in 5th gear @ 85 km/h (2000 RPM, 40% load, foot off pedal for >= 3 s)
        acc.update(
            samples = listOf(
                SamplePoint(10.0, "rpm", 2000.0),
                SamplePoint(10.0, "speed_kmh", 85.0),
                SamplePoint(10.0, "engine_load_pct", 40.0),
                SamplePoint(10.0, "pedal_pct", 14.9),
                SamplePoint(10.0, "map_kpa", 155.0),
                SamplePoint(10.0, "maf_gps", 32.0),
                SamplePoint(10.0, "rail_pressure_kpa", 82000.0),
            ),
            nowSec = 10.0,
        )
        val sCruise = acc.update(
            samples = listOf(
                SamplePoint(14.0, "rpm", 2000.0),
                SamplePoint(14.0, "speed_kmh", 85.0),
                SamplePoint(14.0, "engine_load_pct", 40.0),
                SamplePoint(14.0, "pedal_pct", 14.9),
            ),
            nowSec = 14.0,
        )
        assertThat(sCruise.estimatedGear).isEqualTo(5)
        assertThat(sCruise.isCruiseActive).isTrue()
        assertThat(sCruise.isInTorqueSweetSpot).isTrue()
        assertThat(sCruise.boostKpa).isWithin(0.5).of(58.0)
        assertThat(sCruise.boostBar).isWithin(0.02).of(0.58)
        assertThat(sCruise.instantKmPerL).isGreaterThan(20.0)
        assertThat(sCruise.liveDieselAfr).isGreaterThan(20.0)
        assertThat(sCruise.tripDistanceKm).isGreaterThan(0.08)

        // 4. DFCO engine-braking coasting in 4th gear (load = 0%, RPM = 1900, speed = 63 km/h)
        val sCoast = acc.update(
            samples = listOf(
                SamplePoint(16.0, "rpm", 1900.0),
                SamplePoint(16.0, "speed_kmh", 63.0),
                SamplePoint(16.0, "engine_load_pct", 0.0),
            ),
            nowSec = 16.0,
        )
        assertThat(sCoast.estimatedGear).isEqualTo(4)
        assertThat(sCoast.isDfcoCoasting).isTrue()
        assertThat(sCoast.instantFuelLph).isEqualTo(0.0)
        assertThat(sCoast.instantKmPerL).isNull()
    }

    @Test
    fun excludesNeutralCoastingFromLiveCruiseDetection() {
        val acc = LiveTelemetryAccumulator()
        // Coasting in neutral at 60 km/h, idle RPM 870, load 22%, foot off pedal (14.9%) for 5 s
        acc.update(
            samples = listOf(
                SamplePoint(0.0, "rpm", 870.0),
                SamplePoint(0.0, "speed_kmh", 60.0),
                SamplePoint(0.0, "engine_load_pct", 22.0),
                SamplePoint(0.0, "pedal_pct", 14.9),
            ),
            nowSec = 0.0,
        )
        val snap = acc.update(
            samples = listOf(
                SamplePoint(5.0, "rpm", 870.0),
                SamplePoint(5.0, "speed_kmh", 56.0),
                SamplePoint(5.0, "engine_load_pct", 22.0),
                SamplePoint(5.0, "pedal_pct", 14.9),
            ),
            nowSec = 5.0,
        )
        assertThat(snap.estimatedGear).isEqualTo(0)
        assertThat(snap.isCruiseActive).isFalse()
    }

    @Test
    fun seedTripTotalsPreservesPriorDistanceFuelAndDurationAcrossContinuation() {
        val acc = LiveTelemetryAccumulator()
        acc.seedTripTotals(priorDistanceKm = 12.5, priorFuelLitres = 0.75, priorDurationS = 900.0)

        val first = acc.update(
            samples = listOf(
                SamplePoint(3000.0, "rpm", 2000.0),
                SamplePoint(3000.0, "speed_kmh", 72.0),
                SamplePoint(3000.0, "engine_load_pct", 40.0),
            ),
            nowSec = 3000.0,
        )
        assertThat(first.tripDistanceKm).isWithin(0.01).of(12.5)
        assertThat(first.tripFuelLitres).isWithin(0.01).of(0.75)
        assertThat(first.tripDurationS).isWithin(0.5).of(900.0)

        val second = acc.update(
            samples = listOf(
                SamplePoint(3005.0, "rpm", 2000.0),
                SamplePoint(3005.0, "speed_kmh", 72.0),
                SamplePoint(3005.0, "engine_load_pct", 40.0),
            ),
            nowSec = 3005.0,
        )
        // 5 s at 72 km/h = 0.1 km added on top of seeded 12.5 km
        assertThat(second.tripDistanceKm).isWithin(0.02).of(12.6)
        assertThat(second.tripFuelLitres).isGreaterThan(0.75)
        assertThat(second.tripDurationS).isWithin(0.5).of(905.0)
    }
}
