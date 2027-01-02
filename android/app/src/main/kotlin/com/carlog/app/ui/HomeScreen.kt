package com.carlog.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.R
import com.carlog.app.data.TripEntity
import com.carlog.app.service.RecorderStatus
import com.carlog.app.service.RecordingMode
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.BgSlot
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import java.util.Locale

@Composable
fun HomeScreen(
    state: HomeUiState,
    recorderStatus: RecorderStatus,
    onTripClick: (String) -> Unit,
    onStartStopObd: () -> Unit,
    onStartStopGpsDrive: () -> Unit,
    onOpenMileageTab: () -> Unit,
    onOpenHealthTab: () -> Unit,
    onConfirmPendingFillup: (String, Boolean) -> Unit,
    onDeleteFillup: (String) -> Unit,
    onCreateSampleGpsTrip: () -> Unit,
) {
    val barItems = state.dailyBars
    var selectedBarIdx by remember(barItems.size) {
        mutableIntStateOf((barItems.size - 1).coerceAtLeast(0))
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Expressive "Vehicle Stats" Header matching Main.dc.html
        item {
            Spacer(Modifier.height(10.dp))
            val statusSubtitle = when {
                recorderStatus.running && recorderStatus.mode == RecordingMode.GPS_ONLY ->
                    "GPS DRIVE · ${recorderStatus.statusText}"
                recorderStatus.running ->
                    "LIVE OBDII · ${recorderStatus.statusText}"
                else ->
                    "BREZZA ZDi+ · 1.3 DDiS 5MT"
            }
            ScreenHeader(
                title = stringResource(R.string.home_title),
                subtitle = statusSubtitle,
                trailing = {
                    val issueCount = state.healthAlertCount + state.overdueServiceCount
                    val statusColor = when {
                        recorderStatus.running -> StatusGreen
                        issueCount > 0 -> StatusAmber
                        else -> StatusGreen
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(BgCard)
                            .clickable(onClick = onOpenHealthTab)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                        Text(
                            text = when {
                                recorderStatus.running -> "Live"
                                issueCount > 0 -> "$issueCount Alert${if (issueCount == 1) "" else "s"}"
                                else -> "Good"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary,
                        )
                    }
                },
            )
        }

        // 2. Front-view Brezza ZDi+ Studio Showcase Slot (180 dp, 28 dp rounded, #292A2F)
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .clip(ExpressiveCardShape)
                    .background(BgSlot),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(id = R.drawable.brezza_hero_front),
                    contentDescription = stringResource(R.string.cd_brezza_hero),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.Transparent,
                                    BgCanvas.copy(alpha = 0.32f),
                                ),
                            ),
                        ),
                )
            }
        }

        // 3. 4-Column Inline Vitals Row matching Main.dc.html
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                VehicleInlineStat(label = "Car", value = "Brezza")
                VehicleInlineStat(
                    label = "Mileage",
                    value = state.avgMileageKmPerL?.let { fmt("%.1f", it) } ?: "—",
                    unit = "km/L",
                )
                VehicleInlineStat(
                    label = "Odometer",
                    value = state.estimatedOdoKm?.let {
                        if (it >= 1000.0) fmt("%.1fk", it / 1000.0) else fmt("%.0f", it)
                    } ?: "—",
                    unit = "km",
                )
                VehicleInlineStat(
                    label = if (state.latestCoolantC != null) "Temp" else "Battery",
                    value = when {
                        state.latestCoolantC != null -> fmt("%.0f", state.latestCoolantC)
                        state.latestBatteryV != null -> fmt("%.1f", state.latestBatteryV)
                        else -> "—"
                    },
                    unit = if (state.latestCoolantC != null) "°C" else "V",
                )
            }
        }

        // 4. Asymmetric 2-Column Bento Grid: Avg Mileage Sparkline (1f) + Previous Trip GPS Route (1.2f)
        item {
            val latest = state.latestTrip
            val latestStats = state.latestStats
            val preview = latestStats?.routePreview

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Left Bento Tile: Avg Mileage + Lavender/Aqua Area Sparkline
                Card(
                    onClick = onOpenMileageTab,
                    shape = ExpressiveCardShape,
                    colors = CardDefaults.cardColors(containerColor = BgCard),
                    modifier = Modifier
                        .weight(1f)
                        .height(206.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("Avg mileage", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                            Text(
                                text = state.avgMileageKmPerL?.let { fmt("%.1f km/L", it) } ?: "— km/L",
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (state.trueFillupKmPerL != null) "True fill-up avg" else "OBD trip est.",
                                style = MaterialTheme.typography.labelSmall,
                                color = AccentAqua,
                            )
                        }
                        MileageAreaSparkline(
                            values = state.mileageSparkline,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(94.dp),
                        )
                    }
                }

                // Right Bento Tile: Previous Trip Hero + Dark Glowing GPS Route Preview
                Card(
                    onClick = {
                        if (latest != null) {
                            onTripClick(latest.id)
                        } else {
                            onCreateSampleGpsTrip()
                        }
                    },
                    shape = ExpressiveCardShape,
                    colors = CardDefaults.cardColors(containerColor = BgCard),
                    modifier = Modifier
                        .weight(1.22f)
                        .height(206.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 12.dp, top = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text("Previous trip", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                                Text(
                                    text = if (latest != null) {
                                        val tag = latest.driveType?.replaceFirstChar { it.uppercaseChar() } ?: "Drive"
                                        val dur = latestStats?.trip?.durationS?.let { " · ${formatDur(it)}" } ?: ""
                                        "$tag$dur"
                                    } else {
                                        "Tap for sample GPS"
                                    },
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (latest != null) {
                                        fmt("%.1f km", latest.distanceKm ?: 0.0)
                                    } else {
                                        "8.4 km demo"
                                    },
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AccentAqua,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(BgCardAlt),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "Inspect route",
                                    tint = TextPrimary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        RoutePreviewThumbnail(
                            preview = preview,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(104.dp)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        // 5. Expressive Quick Drive Controls (Start OBD / GPS Drive)
        item {
            val isObdRunning = recorderStatus.running && recorderStatus.mode == RecordingMode.OBD_AND_GPS
            val isGpsRunning = recorderStatus.running && recorderStatus.mode == RecordingMode.GPS_ONLY
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrimaryPillButton(
                    text = if (isObdRunning) "Stop OBD" else "Connect OBD",
                    onClick = onStartStopObd,
                    containerColor = if (isObdRunning) StatusRed else AccentLavender,
                    contentColor = if (isObdRunning) BgCanvas else com.carlog.app.ui.theme.OnAccentLavender,
                    modifier = Modifier.weight(1f),
                )
                SecondarySquircleButton(
                    text = if (isGpsRunning) "Stop GPS" else stringResource(R.string.action_gps_drive),
                    onClick = onStartStopGpsDrive,
                    containerColor = if (isGpsRunning) AccentAqua else BgCardAlt,
                    contentColor = if (isGpsRunning) BgCanvas else TextPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 6. Conditional Pending UPI Fill-Up Callout
        if (state.pendingFillups.isNotEmpty()) {
            val p = state.pendingFillups.first()
            item(key = "home_pending_upi_${p.id}") {
                SectionCard(title = "Pending UPI fill-up", titleColor = StatusAmber) {
                    Text(
                        text = fmt("₹%.0f · ≈%.1f L", p.amountInr, p.litres),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                    )
                    Text(
                        text = "${p.merchant ?: "Fuel pump"} · ${p.t.take(16).replace("T", " ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = stringResource(R.string.action_full_tank),
                            onClick = { onConfirmPendingFillup(p.id, true) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondarySquircleButton(
                            text = stringResource(R.string.action_partial),
                            onClick = { onConfirmPendingFillup(p.id, false) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondarySquircleButton(
                            text = stringResource(R.string.action_ignore),
                            onClick = { onDeleteFillup(p.id) },
                            modifier = Modifier.weight(0.8f),
                        )
                    }
                }
            }
        }

        // 7. "Daily distance (km)" Capsule Bar Graph Card matching Main.dc.html
        if (barItems.isNotEmpty()) {
            item {
                val safeBarIdx = selectedBarIdx.coerceIn(0, barItems.lastIndex)
                val activeBar = barItems[safeBarIdx]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Recent drives (km)",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary,
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(BgCardAlt)
                            .clickable(enabled = activeBar.tripId != null) {
                                activeBar.tripId?.let(onTripClick)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = activeBar.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = AccentAqua,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (activeBar.tripId != null) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = "Open selected trip",
                                tint = AccentAqua,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                ExpressiveCard(contentPadding = PaddingValues(16.dp)) {
                    DailyDistanceCapsuleChart(
                        items = barItems,
                        selectedIndex = safeBarIdx,
                        onSelect = { idx -> selectedBarIdx = idx },
                        onSelectedClick = { idx -> barItems.getOrNull(idx)?.tripId?.let(onTripClick) },
                    )
                }
            }
        }

        // 8. All-Time Summary Card matching Trips.dc.html
        item {
            SectionCard("All-time summary") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell("Distance", fmt("%.1f km", state.totalDistanceKm), Modifier.weight(1f))
                    MetricGridCell(
                        "Est. km/L",
                        if (state.totalFuelLitres >= 0.05) fmt("%.1f", state.totalDistanceKm / state.totalFuelLitres) else "—",
                        Modifier.weight(1f),
                    )
                    MetricGridCell(
                        "Avg eco",
                        state.avgEcoScore?.let { fmt("%.0f/100", it) } ?: "—",
                        Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell(
                        "True fill-up",
                        state.trueFillupKmPerL?.let { fmt("%.1f", it) } ?: "Add 2 fills",
                        Modifier.weight(1f),
                    )
                    MetricGridCell("Cruise", fmt("%.1f km", state.totalCruiseKm), Modifier.weight(1f))
                    MetricGridCell("Trips", "${state.tripCount}", Modifier.weight(1f))
                }
            }
        }

        // 9. Recent Trips Feed (Trips.dc.html) or Empty State with Sample GPS CTA
        if (state.recentTrips.isEmpty()) {
            item {
                SectionCard(stringResource(R.string.trips_empty_title)) {
                    Text(
                        text = stringResource(R.string.trips_empty_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextMuted,
                    )
                    PrimaryPillButton(
                        text = stringResource(R.string.action_sample_gps_trip),
                        onClick = onCreateSampleGpsTrip,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            item {
                Text(
                    text = "Your drives",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(state.recentTrips, key = { it.id }) { trip ->
                val meta = state.tripMetaById[trip.id]
                ExpressiveTripCard(
                    trip = trip,
                    onClick = { onTripClick(trip.id) },
                    legCount = meta?.legCount ?: 1,
                    pausedS = meta?.pausedS ?: 0.0,
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun VehicleInlineStat(
    label: String,
    value: String,
    unit: String = "",
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = TextMuted)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = value,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
            )
            if (unit.isNotEmpty() && value != "—") {
                Text(
                    text = unit,
                    fontSize = 12.sp,
                    color = TextMuted,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}

@Composable
internal fun ExpressiveTripCard(
    trip: TripEntity,
    onClick: () -> Unit,
    legCount: Int = 1,
    pausedS: Double = 0.0,
) {
    val isGpsOnly = trip.fuelMethod == "gps_only_no_obd"
    val kml = if (!isGpsOnly && (trip.fuelLEst ?: 0.0) >= 0.02 && (trip.distanceKm ?: 0.0) >= 0.1) {
        trip.distanceKm!! / trip.fuelLEst!!
    } else {
        null
    }
    val ecoColor = when {
        (trip.ecoScore ?: 100.0) >= 85.0 -> StatusGreen
        (trip.ecoScore ?: 100.0) >= 65.0 -> StatusAmber
        else -> StatusRed
    }

    ExpressiveCard(onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = trip.startedAt.take(16).replace("T", " · "),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(BgCardAlt),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "Open trip report",
                    tint = TextPrimary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (trip.status == "active") TagPill("LIVE", color = StatusGreen)
            if (trip.status == "interrupted") TagPill("PARTIAL", color = StatusAmber)
            if (legCount > 1) TagPill("$legCount LEGS", color = AccentLavender)
            trip.driveType?.let { TagPill(it.uppercase(Locale.US)) }
            if (isGpsOnly) TagPill("GPS ONLY", color = AccentAqua)
            if ((trip.cruiseDistanceKm ?: 0.0) >= 0.5) TagPill("CRUISE", color = StatusGreen)
            if (!isGpsOnly) {
                trip.ecoScore?.let { TagPill(fmt("ECO %.0f", it), color = ecoColor) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricGridCell("Distance", fmt("%.1f km", trip.distanceKm ?: 0.0), Modifier.weight(1f))
            MetricGridCell("Mileage", kml?.let { fmt("%.1f", it) } ?: "—", Modifier.weight(1f))
            MetricGridCell(
                "Fuel",
                if (isGpsOnly) "GPS" else fmt("%.2f L", trip.fuelLEst ?: 0.0),
                Modifier.weight(1f),
            )
            MetricGridCell(
                label = if (pausedS >= 60.0) "Break" else "Terrain",
                value = if (pausedS >= 60.0) formatDur(pausedS) else (trip.terrainTag ?: "flat"),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    CarLogTheme {
        HomeScreen(
            state = HomeUiState(
                avgMileageKmPerL = 19.4,
                trueFillupKmPerL = 19.4,
                estimatedOdoKm = 61240.0,
                latestCoolantC = 86.0,
                totalDistanceKm = 412.5,
                totalFuelLitres = 21.3,
                totalCruiseKm = 128.0,
                avgEcoScore = 88.0,
                tripCount = 14,
                dailyBars = listOf(
                    CapsuleBarItem("15", 18.0, "18.0 km"),
                    CapsuleBarItem("16", 12.4, "12.4 km"),
                    CapsuleBarItem("17", 24.5, "24.5 km"),
                    CapsuleBarItem("18", 32.0, "32.0 km"),
                    CapsuleBarItem("19", 21.2, "21.2 km"),
                ),
            ),
            recorderStatus = RecorderStatus(),
            onTripClick = {},
            onStartStopObd = {},
            onStartStopGpsDrive = {},
            onOpenMileageTab = {},
            onOpenHealthTab = {},
            onConfirmPendingFillup = { _, _ -> },
            onDeleteFillup = {},
            onCreateSampleGpsTrip = {},
        )
    }
}
