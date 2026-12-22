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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.carlog.app.data.EventEntity
import com.carlog.app.data.TripEntity
import com.carlog.app.service.RecorderStatus
import com.carlog.app.ui.theme.AccentSky
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.model.FullTripStats

@Composable
fun TripsScreen(
    trips: List<TripEntity>,
    recorderStatus: RecorderStatus,
    mileageState: MileageUiState,
    onTripClick: (String) -> Unit,
) {
    val totalKm = trips.sumOf { it.distanceKm ?: 0.0 }
    val totalFuel = trips.sumOf { it.fuelLEst ?: 0.0 }
    val avgEco = trips.mapNotNull { it.ecoScore }.takeIf { it.isNotEmpty() }?.average()
    val cruiseKm = trips.sumOf { it.cruiseDistanceKm ?: 0.0 }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("Brezza ZDi+ Log", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (recorderStatus.running) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = BgCardAlt,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Background Logger: ${recorderStatus.statusText} (${recorderStatus.samplesLogged} samples)",
                        style = MaterialTheme.typography.bodySmall,
                        color = AccentSky,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = BgCard)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("All-Time Driving Summary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        KpiBlock("Logged Distance", "%.1f km".format(totalKm))
                        KpiBlock("Est. Mileage", if (totalFuel > 0.05) "%.1f km/L".format(totalKm / totalFuel) else "—")
                        KpiBlock("Avg Eco", avgEco?.let { "%.0f / 100".format(it) } ?: "—")
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        KpiBlock("True Fill-Up", mileageState.trueKmPerL?.let { "%.2f km/L".format(it) } ?: "Add 2 fills")
                        KpiBlock("Cruise Km", "%.1f km".format(cruiseKm))
                        KpiBlock("Trips", "${trips.size}")
                    }
                }
            }
        }

        if (trips.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BgCard)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No trips logged yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Start your Brezza with OBDII paired (or import a .jsonl drive in Settings) to see full driving behaviour, gear, Cruise Control, and 1.3 DDiS health reports.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextMuted,
                        )
                    }
                }
            }
        } else {
            items(trips, key = { it.id }) { trip ->
                TripCard(trip = trip, onClick = { onTripClick(trip.id) })
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun TripCard(trip: TripEntity, onClick: () -> Unit) {
    val kml = if ((trip.fuelLEst ?: 0.0) >= 0.02 && (trip.distanceKm ?: 0.0) >= 0.1) {
        trip.distanceKm!! / trip.fuelLEst!!
    } else null
    val ecoColor = when {
        (trip.ecoScore ?: 100.0) >= 85.0 -> StatusGreen
        (trip.ecoScore ?: 100.0) >= 65.0 -> StatusAmber
        else -> StatusRed
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = BgCard),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = trip.startedAt.take(16).replace("T", " "),
                    style = MaterialTheme.typography.labelLarge,
                    color = TextMuted,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    trip.driveType?.let { TagPill(it.uppercase(), AccentSky) }
                    if ((trip.cruiseDistanceKm ?: 0.0) >= 0.5) TagPill("CRUISE", StatusGreen)
                    trip.ecoScore?.let { TagPill("ECO %.0f".format(it), ecoColor) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                KpiBlock("Distance", "%.2f km".format(trip.distanceKm ?: 0.0))
                KpiBlock("Mileage", kml?.let { "%.1f km/L".format(it) } ?: "—")
                KpiBlock("Fuel", "%.2f L".format(trip.fuelLEst ?: 0.0))
                KpiBlock("Terrain", trip.terrainTag ?: "flat")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripDetailScreen(
    tripId: String,
    viewModel: CarLogViewModel,
    onBack: () -> Unit,
) {
    val trip by viewModel.observeTrip(tripId).collectAsState(initial = null)
    val stats by viewModel.observeTripStats(tripId).collectAsState(initial = null)
    val events by viewModel.observeTripEvents(tripId).collectAsState(initial = emptyList())

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Trip Report (${tripId.take(6)})") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
        )
        val st = stats
        if (trip == null || st == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Analyzing trip...", color = TextMuted)
            }
            return
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { OverviewSection(st) }
            item { EcoAndSkillSection(st) }
            item { ManualGearAndCruiseSection(st) }
            item { DieselFuelAndAirSection(st) }
            item { EngineHealthSnapshotSection(st) }
            if (st.virtualDyno.pullsDetected > 0) {
                item { VirtualDynoSection(st) }
            }
            if (events.isNotEmpty()) {
                item { EventsSection(events) }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun OverviewSection(st: FullTripStats) {
    SectionCard("Overview & Speed Bands") {
        MetricRow("Distance", "%.2f km (%s)".format(st.trip.distanceKm, st.trip.distanceSource))
        MetricRow("Duration", "${formatDur(st.trip.durationS)} (moving ${formatDur(st.trip.movingS)}, idle ${formatDur(st.trip.idleS)})")
        MetricRow("Speed", "avg %.1f · moving %.1f · max %.0f km/h".format(st.trip.avgSpeedKmh, st.trip.avgMovingSpeedKmh, st.trip.maxSpeedKmh))
        MetricRow("Stops & Terrain", "${st.trip.stopCount} stops (%.2f/km) · %s (+%.0fm / -%.0fm)".format(st.trip.stopsPerKm, st.trip.terrainTag, st.trip.elevationGainM, st.trip.elevationLossM))
        Spacer(Modifier.height(6.dp))
        for ((band, pct) in st.trip.speedBandsPct) {
            BarRow("$band km/h", (pct / 100.0).toFloat(), "%.1f%%".format(pct), AccentSky)
        }
    }
}

@Composable
private fun EcoAndSkillSection(st: FullTripStats) {
    val b = st.behaviour
    SectionCard("Eco Score & Driving Discipline") {
        MetricRow("Eco Score", "%.1f / 100".format(b.ecoScore))
        MetricRow("1.3 DDiS Torque Sweet Spot (1750-2650 RPM)", "%.1f%%".format(b.torqueBandSweetSpotPct))
        MetricRow("Turbo-Lag (<1500) / High-RPM (>3000)", "%.1f%% / %.1f%%".format(b.turboLagZonePct, b.highRpmZonePct))
        MetricRow("DFCO Engine-Braking Coasting", "%.1f%%".format(b.coastingPct))
        b.pedalSteadinessIndex?.let { MetricRow("Highway Pedal Steadiness", "%.1f / 100".format(it)) }
        if (b.ecoPenalties.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Deductions: " + b.ecoPenalties.entries.joinToString(" · ") { "${it.key} -${it.value}" },
                style = MaterialTheme.typography.bodySmall,
                color = StatusAmber,
            )
        }
    }
}

@Composable
private fun ManualGearAndCruiseSection(st: FullTripStats) {
    val d = st.drivetrain
    SectionCard("5-Speed Manual, Clutch & ZDi+ Cruise") {
        for (g in listOf("1", "2", "3", "4", "5")) {
            val pct = d.timeInGearPct[g] ?: 0.0
            val ratio = d.gearRatiosKmhPer1000Rpm[g] ?: 0.0
            val lug = d.luggingByGearS[g]?.let { " · lug %.0fs".format(it) } ?: ""
            BarRow("Gear $g (%.1f)".format(ratio), (pct / 100.0).toFloat(), "%.1f%%%s".format(pct, lug), StatusGreen)
        }
        d.avgUpshiftRpm?.let { MetricRow("Average Upshift RPM", "%.0f RPM".format(it)) }
        d.shiftSmoothnessScore?.let { MetricRow("Shift Smoothness", "%.1f / 100".format(it)) }
        MetricRow(
            "Clutch Slip Check",
            if (d.clutchSlipEvents == 0) "Clean (0 slip events)" else "${d.clutchSlipEvents} event(s), peak %.1f%%".format(d.maxClutchSlipPct),
        )
        MetricRow("ZDi+ Cruise Control", "%.2f km (%.1f%% of highway)".format(d.cruiseDistanceKm, d.cruiseShareOfHighwayPct))
        if (d.cruiseKmPerL != null || d.manualHighwayKmPerL != null) {
            MetricRow(
                "Cruise vs Manual Highway",
                "${d.cruiseKmPerL?.let { "%.1f".format(it) } ?: "—"} vs ${d.manualHighwayKmPerL?.let { "%.1f".format(it) } ?: "—"} km/L",
            )
        }
    }
}

@Composable
private fun DieselFuelAndAirSection(st: FullTripStats) {
    val f = st.fuel
    SectionCard("Diesel Mileage, AC Load & AFR") {
        MetricRow("Fuel & Mileage", "%.3f L · %s (%s)".format(f.fuelLitres, f.kmPerL?.let { "%.2f km/L".format(it) } ?: "—", f.fuelMethod))
        MetricRow("Est. Cost", "₹%.1f (%s)".format(f.costInr, f.costPerKmInr?.let { "₹%.2f/km".format(it) } ?: "—"))
        MetricRow("Idle Fuel & AC Extra", "idle %.3f L · AC-on %.0fs (extra %.3f L)".format(f.idleFuelLitres, f.acOnIdleS, f.acExtraFuelLitres))
        f.minLoadedAfr?.let { MetricRow("Min Loaded Diesel AFR", "%.1f:1 (smoke risk %.1fs)".format(it, f.smokeRiskSeconds)) }
    }
}

@Composable
private fun EngineHealthSnapshotSection(st: FullTripStats) {
    val h = st.engineHealth
    SectionCard("1.3 DDiS Engine Snapshot") {
        h.egrFlowRatio?.let { MetricRow("Actual EGR Flow Efficiency", "%.2f ratio (%.1f%% exhaust)".format(it, h.actualEgrPctMedian ?: 0.0)) }
        h.boostAtLoadKpa?.let { MetricRow("Turbo Boost @ Load / Peak", "%.0f kPa / %.0f kPa".format(it, h.maxBoostKpa ?: it)) }
        h.vgtSpoolTo50kpaS?.let { MetricRow("VGT Spool to +0.5 bar", "%.2f s".format(it)) }
        h.peakRailBar?.let { MetricRow("Common-Rail Peak / Idle Ripple", "%.0f bar / %s bar".format(it, h.warmIdleRailStdBar?.let { s -> "%.1f".format(s) } ?: "—")) }
        h.warmupTo80cS?.let { MetricRow("Cold Warm-Up to 80 C", "${formatDur(it)} (max %.0f C)".format(h.maxCoolantC ?: 0.0)) }
        h.chargingVoltageV?.let { MetricRow("Battery / Crank / Alternator", "%s / %s / %.2f V".format(h.restingBatteryV?.let { r -> "%.2f".format(r) } ?: "—", h.crankMinV?.let { c -> "%.2f".format(c) } ?: "—", it)) }
        h.pedalTrackMaxErrPct?.let { MetricRow("Dual-Track Pedal D/2E Error", "%.2f%%".format(it)) }
    }
}

@Composable
private fun VirtualDynoSection(st: FullTripStats) {
    val v = st.virtualDyno
    SectionCard("In-Gear Elasticity & Virtual Dyno") {
        v.pull3rd40To80S?.let { MetricRow("3rd Gear 40-80 km/h", "%.2f s".format(it)) }
        v.pull4th60To100S?.let { MetricRow("4th Gear 60-100 km/h", "%.2f s".format(it)) }
        v.estimatedPeakWheelBhp?.let { MetricRow("Est. Peak Wheel Output", "%.1f BHP · %s Nm".format(it, v.estimatedPeakWheelNm?.let { n -> "%.0f".format(n) } ?: "—")) }
    }
}

@Composable
private fun EventsSection(events: List<EventEntity>) {
    SectionCard("Detected Events (${events.size})") {
        for (ev in events.take(25)) {
            MetricRow(ev.type.replace("_", " "), "%.1fs · sev %.1f".format(ev.tEnd - ev.tStart, ev.severity))
        }
    }
}

@Composable
fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = BgCard), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = AccentSky)
            content()
        }
    }
}

@Composable
fun MetricRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = TextMuted, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun KpiBlock(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TextMuted)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun TagPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.18f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun BarRow(label: String, fraction: Float, trailing: String, color: Color) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = TextMuted)
            Text(trailing, style = MaterialTheme.typography.labelSmall)
        }
        LinearProgressIndicator(
            progress = { fraction.coerceIn(0f, 1f) },
            color = color,
            trackColor = BgCardAlt,
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
        )
    }
}

fun formatDur(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "${h}h ${m}m" else "${m}m ${s}s"
}
