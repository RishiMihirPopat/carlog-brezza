package com.carlog.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.R
import com.carlog.app.data.EventEntity
import com.carlog.app.data.TripEntity
import com.carlog.app.service.RecorderStatus
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.FullTripStats

private data class TripsRollup(
    val totalKm: Double,
    val totalFuel: Double,
    val avgEco: Double?,
    val cruiseKm: Double,
)

@Composable
fun TripsScreen(
    trips: List<TripEntity>,
    recorderStatus: RecorderStatus,
    mileageState: MileageUiState,
    onTripClick: (String) -> Unit,
) {
    val rollup = remember(trips) {
        TripsRollup(
            totalKm = trips.sumOf { it.distanceKm ?: 0.0 },
            totalFuel = trips.filter { it.fuelMethod != "gps_only_no_obd" }.sumOf { it.fuelLEst ?: 0.0 },
            avgEco = trips.mapNotNull { it.ecoScore }.takeIf { it.isNotEmpty() }?.average(),
            cruiseKm = trips.sumOf { it.cruiseDistanceKm ?: 0.0 },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(10.dp))
            ScreenHeader(title = stringResource(R.string.trips_title), subtitle = "Your drives")
        }

        if (recorderStatus.running) {
            item {
                ExpressiveCard {
                    Text(
                        text = "● ${recorderStatus.statusText} · ${recorderStatus.samplesLogged} samples",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusGreen,
                    )
                }
            }
        }

        item {
            SectionCard("All-time summary") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell("Distance", fmt("%.1f km", rollup.totalKm), Modifier.weight(1f))
                    MetricGridCell(
                        "Est. km/L",
                        if (rollup.totalFuel > 0.05) fmt("%.1f", rollup.totalKm / rollup.totalFuel) else "—",
                        Modifier.weight(1f),
                    )
                    MetricGridCell("Avg eco", rollup.avgEco?.let { fmt("%.0f/100", it) } ?: "—", Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell("True fill-up", mileageState.trueKmPerL?.let { fmt("%.1f", it) } ?: "Add 2 fills", Modifier.weight(1f))
                    MetricGridCell("Cruise", fmt("%.1f km", rollup.cruiseKm), Modifier.weight(1f))
                    MetricGridCell("Trips", "${trips.size}", Modifier.weight(1f))
                }
            }
        }

        if (trips.isEmpty()) {
            item {
                SectionCard(stringResource(R.string.trips_empty_title)) {
                    Text(stringResource(R.string.trips_empty_body), style = MaterialTheme.typography.bodyMedium, color = TextMuted)
                }
            }
        } else {
            items(trips, key = { it.id }) { trip ->
                ExpressiveTripCard(trip = trip, onClick = { onTripClick(trip.id) })
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
fun TripDetailScreen(
    tripId: String,
    state: TripDetailUiState,
    mapTileMode: String,
    onBack: () -> Unit,
) {
    val st = state.stats
    val isGpsOnly = st?.fuel?.fuelMethod == "gps_only_no_obd"

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header matching Trip.dc.html ("‹ Trip Report" + short ID / date)
        item(key = "trip_header") {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onBack),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "‹ Trip Report",
                    style = MaterialTheme.typography.headlineLarge,
                    color = TextPrimary,
                )
                val datePart = state.trip?.startedAt?.take(16)?.replace("T", " · ") ?: ""
                Text(
                    text = listOfNotNull(tripId.take(8), datePart.takeIf { it.isNotBlank() }).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
            }
        }

        if (state.trip == null || st == null) {
            item(key = "trip_loading") {
                if (state.statsLoading || state.trip == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(R.string.trip_analyzing), color = TextMuted)
                    }
                } else {
                    ExpressiveCard {
                        Text(
                            text = "Trip status: ${state.trip.status.replaceFirstChar { it.uppercaseChar() }}",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary,
                        )
                        Text(
                            text = "No telemetry samples recorded for this trip yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted,
                        )
                    }
                }
            }
            return@LazyColumn
        }

        // Interactive GPS Route Map + Scrubber Explorer at top
        item(key = "trip_route_map") {
            val trace = state.routeTrace
            when {
                state.routeLoading && trace == null -> {
                    ExpressiveCard {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.dp, color = AccentAqua)
                            Text("Loading GPS route telemetry…", style = MaterialTheme.typography.bodyMedium, color = TextMuted)
                        }
                    }
                }
                trace != null && trace.points.size >= 2 -> {
                    TripRouteExplorerCard(trace = trace, mapTileMode = mapTileMode)
                }
                else -> {
                    ExpressiveCard {
                        Text("GPS Route", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                        Text(
                            "No GPS coordinates recorded for this trip. Enable GPS logging in Settings or start a GPS Drive for interactive route maps.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted,
                        )
                    }
                }
            }
        }

        item(key = "trip_overview") { OverviewSection(st) }
        if (!isGpsOnly) {
            item(key = "trip_eco") { EcoAndSkillSection(st) }
        }
        item(key = "trip_drivetrain") { ManualGearAndCruiseSection(st, isGpsOnly) }
        item(key = "trip_fuel") { DieselFuelAndAirSection(st, isGpsOnly) }
        if (!isGpsOnly && st.engineHealth.toMetricMap().isNotEmpty()) {
            item(key = "trip_engine") { EngineHealthSnapshotSection(st) }
        }
        if (!isGpsOnly && st.virtualDyno.pullsDetected > 0) {
            item(key = "trip_dyno") { VirtualDynoSection(st) }
        }
        if (state.events.isNotEmpty()) {
            item(key = "trip_events") { EventsSection(state.events) }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun OverviewSection(st: FullTripStats) {
    SectionCard("Overview") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("Distance · ${st.trip.distanceSource}", fmt("%.2f km", st.trip.distanceKm), Modifier.weight(1f))
            MetricGridCell(
                "Total / moving / idle",
                "${formatDur(st.trip.durationS)} / ${formatDur(st.trip.movingS)} / ${formatDur(st.trip.idleS)}",
                Modifier.weight(1f),
            )
        }
        if (st.trip.legCount > 1) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricGridCell("Combined legs", "${st.trip.legCount} legs", Modifier.weight(1f))
                MetricGridCell("Stop break", formatDur(st.trip.pausedS), Modifier.weight(1f))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell(
                "Avg / moving / max",
                fmt("%.0f / %.0f / %.0f km/h", st.trip.avgSpeedKmh, st.trip.avgMovingSpeedKmh, st.trip.maxSpeedKmh),
                Modifier.weight(1f),
            )
            MetricGridCell(
                "Stops · per km",
                fmt("%d · %.2f", st.trip.stopCount, st.trip.stopsPerKm),
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("Terrain", st.trip.terrainTag, Modifier.weight(1f))
            MetricGridCell("Gain / loss", fmt("+%.0f / -%.0f m", st.trip.elevationGainM, st.trip.elevationLossM), Modifier.weight(1f))
        }
        Spacer(Modifier.height(2.dp))
        for ((band, pct) in st.trip.speedBandsPct) {
            WavyProgressRow("$band km/h", fmt("%.0f%%", pct), (pct / 100.0).toFloat(), AccentLavender)
        }
    }
}

@Composable
private fun EcoAndSkillSection(st: FullTripStats) {
    val b = st.behaviour
    SectionCard(fmt("Eco score · %.0f/100", b.ecoScore)) {
        WavyProgressRow(
            label = "Torque band 1750–2650",
            trailing = fmt("%.0f%%", b.torqueBandSweetSpotPct),
            fraction = (b.torqueBandSweetSpotPct / 100.0).toFloat(),
            color = StatusGreen,
        )
        WavyProgressRow(
            label = "Turbo-lag / high RPM",
            trailing = fmt("%.0f%% / %.0f%%", b.turboLagZonePct, b.highRpmZonePct),
            fraction = ((b.turboLagZonePct + b.highRpmZonePct) / 100.0).toFloat(),
            color = StatusAmber,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("DFCO coasting", fmt("%.1f%%", b.coastingPct), Modifier.weight(1f))
            MetricGridCell("Pedal steadiness", b.pedalSteadinessIndex?.let { fmt("%.0f", it) } ?: "—", Modifier.weight(1f))
        }
        if (b.ecoPenalties.isNotEmpty()) {
            Text(
                text = "Deductions: " + b.ecoPenalties.entries.joinToString(" · ") { "−${it.value} ${it.key}" },
                style = MaterialTheme.typography.bodySmall,
                color = StatusAmber,
            )
        }
    }
}

@Composable
private fun ManualGearAndCruiseSection(st: FullTripStats, isGpsOnly: Boolean) {
    val d = st.drivetrain
    SectionCard("Manual, clutch & cruise") {
        if (isGpsOnly) {
            Text(
                text = "GPS-only trip — connect your OBDII adapter for 5-speed gear ratios, shift RPM, clutch slip, and Cruise Control telemetry.",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
            return@SectionCard
        }
        for (g in listOf("1", "2", "3", "4", "5")) {
            val pct = d.timeInGearPct[g] ?: 0.0
            val ratio = d.gearRatiosKmhPer1000Rpm[g] ?: 0.0
            val lug = d.luggingByGearS[g]?.let { fmt(" · lug %.0fs", it) } ?: ""
            WavyProgressRow(
                label = fmt("Gear %s · ratio %.1f%s", g, ratio, lug),
                trailing = fmt("%.0f%%", pct),
                fraction = (pct / 100.0).toFloat(),
                color = AccentLavender,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("Avg upshift", d.avgUpshiftRpm?.let { fmt("%.0f rpm", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell("Smoothness", d.shiftSmoothnessScore?.let { fmt("%.0f", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Clutch slip",
                if (d.clutchSlipEvents == 0) "Clean" else fmt("%d (%.0f%%)", d.clutchSlipEvents, d.maxClutchSlipPct),
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("Cruise · hwy", fmt("%.1f km · %.0f%%", d.cruiseDistanceKm, d.cruiseShareOfHighwayPct), Modifier.weight(1.2f))
            MetricGridCell("Cruise km/L", d.cruiseKmPerL?.let { fmt("%.1f", it) } ?: "—", Modifier.weight(0.9f))
            MetricGridCell("Manual km/L", d.manualHighwayKmPerL?.let { fmt("%.1f", it) } ?: "—", Modifier.weight(0.9f))
        }
    }
}

@Composable
private fun DieselFuelAndAirSection(st: FullTripStats, isGpsOnly: Boolean) {
    val f = st.fuel
    SectionCard("Mileage, AC & AFR") {
        if (isGpsOnly) {
            Text(
                text = "GPS-only trip — no diesel fuel consumption estimated (excluded from fill-up calibration).",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
            return@SectionCard
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell(
                "Fuel · mileage",
                fmt("%.2f L · %s", f.fuelLitres, f.kmPerL?.let { fmt("%.1f km/L", it) } ?: "—"),
                Modifier.weight(1f),
            )
            MetricGridCell(
                "Cost · per km",
                fmt("₹%.0f · %s", f.costInr, f.costPerKmInr?.let { fmt("₹%.1f", it) } ?: "—"),
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell(
                "Idle + AC extra",
                fmt("%.2f L (AC %.2f L)", f.idleFuelLitres, f.acExtraFuelLitres),
                Modifier.weight(1f),
            )
            MetricGridCell(
                "Min AFR · smoke",
                "${f.minLoadedAfr?.let { fmt("%.1f:1", it) } ?: "—"} · ${fmt("%.0fs", f.smokeRiskSeconds)}",
                Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun EngineHealthSnapshotSection(st: FullTripStats) {
    val h = st.engineHealth
    SectionCard("Engine snapshot") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("EGR efficiency", h.egrFlowRatio?.let { fmt("%.2f", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Boost load / peak",
                h.boostAtLoadKpa?.let { fmt("%.0f / %.0f kPa", it, h.maxBoostKpa ?: it) } ?: "—",
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("VGT spool", h.vgtSpoolTo50kpaS?.let { fmt("%.2f s", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Rail peak / ripple",
                h.peakRailBar?.let { fmt("%.0f / %s b", it, h.warmIdleRailStdBar?.let { s -> fmt("%.1f", s) } ?: "—") } ?: "—",
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("Warm-up 80 °C", h.warmupTo80cS?.let { formatDur(it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Batt / crank / alt",
                fmt(
                    "%s / %s / %s V",
                    h.restingBatteryV?.let { fmt("%.1f", it) } ?: "—",
                    h.crankMinV?.let { fmt("%.1f", it) } ?: "—",
                    h.chargingVoltageV?.let { fmt("%.1f", it) } ?: "—",
                ),
                Modifier.weight(1f),
            )
        }
        h.pedalTrackMaxErrPct?.let {
            MetricGridCell("Pedal D/2E error", fmt("%.2f%%", it))
        }
    }
}

@Composable
private fun VirtualDynoSection(st: FullTripStats) {
    val v = st.virtualDyno
    SectionCard("Elasticity & virtual dyno") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricGridCell("3rd 40–80", v.pull3rd40To80S?.let { fmt("%.1f s", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell("4th 60–100", v.pull4th60To100S?.let { fmt("%.1f s", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Peak wheel",
                v.estimatedPeakWheelBhp?.let { fmt("%.0f BHP · %.0f Nm", it, v.estimatedPeakWheelNm ?: 0.0) } ?: "—",
                Modifier.weight(1.3f),
            )
        }
    }
}

@Composable
private fun EventsSection(events: List<EventEntity>) {
    SectionCard("Events (${events.size})") {
        for (ev in events.take(25)) {
            val isWarn = ev.type in setOf("harsh_brake", "over_rev", "turbo_overboost", "rich_smoke_limit", "clutch_slip")
            Text(
                text = "${ev.type.replace("_", " ")} · ${fmt("%.1f s", ev.tEnd - ev.tStart)} · sev ${fmt("%.1f", ev.severity)}",
                style = MaterialTheme.typography.bodyMedium,
                color = if (isWarn) StatusAmber else TextMuted,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun TripsScreenPreview() {
    CarLogTheme {
        TripsScreen(
            trips = listOf(
                TripEntity(
                    id = "trip-demo-1",
                    vehicleId = "veh-1",
                    startedAt = "2026-12-23T09:15:00Z",
                    endedAt = "2026-12-23T09:50:00Z",
                    status = "complete",
                    distanceKm = 24.6,
                    fuelLEst = 1.28,
                    fuelMethod = "calibrated_load_rpm",
                    odoStartEst = 61215.4,
                    driveType = "highway",
                    terrainTag = "rolling",
                    ecoScore = 91.0,
                    cruiseDistanceKm = 11.2,
                    createdAt = "2026-12-23T09:15:00Z",
                    updatedAt = "2026-12-23T09:50:00Z",
                ),
            ),
            recorderStatus = RecorderStatus(),
            mileageState = MileageUiState(trueKmPerL = 19.4),
            onTripClick = {},
        )
    }
}
