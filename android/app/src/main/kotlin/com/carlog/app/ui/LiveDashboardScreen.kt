package com.carlog.app.ui

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.analytics.LiveTelemetrySnapshot
import com.carlog.app.R
import com.carlog.app.service.RecorderStatus
import com.carlog.app.service.RecordingMode
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.OnAccentLavender
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.RoutePreviewPoint
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveDashboardScreen(
    telemetry: LiveTelemetrySnapshot,
    liveRoutePoints: List<RoutePreviewPoint>,
    recorderStatus: RecorderStatus,
    isDemoRunning: Boolean,
    onToggleConnect: () -> Unit,
    onToggleGpsDrive: () -> Unit,
    onToggleDemo: () -> Unit,
) {
    // Keep screen awake only while actively viewing live telemetry or demo stream
    val context = LocalContext.current
    val keepAwake = recorderStatus.running || isDemoRunning
    DisposableEffect(keepAwake) {
        val window = (context as? Activity)?.window
        if (keepAwake) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val isObdRunning = recorderStatus.running && recorderStatus.mode == RecordingMode.OBD_AND_GPS
    val isGpsRunning = recorderStatus.running && recorderStatus.mode == RecordingMode.GPS_ONLY
    val gpsOnlyMode = telemetry.isLiveGpsOnly || isGpsRunning

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header matching Main.dc.html
        item {
            Spacer(Modifier.height(10.dp))
            val modeLabel = when {
                isObdRunning -> "LIVE OBDII · ${recorderStatus.statusText}"
                isGpsRunning -> "${stringResource(R.string.live_gps_only_mode)} · ${recorderStatus.statusText}"
                isDemoRunning -> stringResource(R.string.live_demo_mode)
                else -> stringResource(R.string.live_offline_hint)
            }
            ScreenHeader(
                title = stringResource(R.string.live_title),
                subtitle = modeLabel,
            )
        }

        // Expressive paired Pill + Squircle action buttons
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = if (isObdRunning) stringResource(R.string.action_stop) else stringResource(R.string.action_connect),
                    onClick = onToggleConnect,
                    containerColor = if (isObdRunning) StatusRed else AccentLavender,
                    contentColor = if (isObdRunning) BgCanvas else OnAccentLavender,
                    modifier = Modifier.weight(1.1f),
                )
                SecondarySquircleButton(
                    text = if (isGpsRunning) "Stop GPS" else stringResource(R.string.action_gps_drive),
                    onClick = onToggleGpsDrive,
                    containerColor = if (isGpsRunning) AccentAqua else BgCardAlt,
                    contentColor = if (isGpsRunning) BgCanvas else TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                SecondarySquircleButton(
                    text = stringResource(if (isDemoRunning) R.string.action_stop_demo else R.string.action_demo),
                    onClick = onToggleDemo,
                    containerColor = if (isDemoRunning) AccentAqua.copy(alpha = 0.25f) else BgCardAlt,
                    contentColor = if (isDemoRunning) AccentAqua else TextPrimary,
                    modifier = Modifier.weight(0.9f),
                )
            }
        }

        // Active Driving & GPS Status Pills
        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (telemetry.gpsHasFix) {
                    val accTxt = telemetry.gpsAccuracyM?.let { fmt("±%.0fm", it) } ?: "Lock"
                    TagPill("GPS $accTxt · ${telemetry.gpsPointsCount} pts", color = StatusGreen)
                } else if (recorderStatus.running) {
                    TagPill("SEARCHING GPS…", color = StatusAmber)
                }
                if (gpsOnlyMode) TagPill("GPS-ONLY MODE", color = AccentAqua)
                if (telemetry.isCruiseActive) TagPill("ZDi+ CRUISE", color = StatusGreen)
                if (telemetry.isInTorqueSweetSpot) TagPill("200Nm SWEET SPOT", color = StatusGreen)
                if (telemetry.isDfcoCoasting) TagPill("DFCO ZERO FUEL", color = AccentAqua)
                if (telemetry.isColdEngine) TagPill("COLD ENGINE (<60°C)", color = AccentAqua)
                if (telemetry.isLugging) TagPill("LUGGING — DOWNSHIFT", color = StatusRed)
                if (telemetry.isSmokeRisk) TagPill("RICH AFR SMOKE RISK", color = StatusAmber)
            }
        }

        // Primary 270° Circular Gauge Card matching Main.dc.html
        item {
            ExpressiveCard {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (gpsOnlyMode) {
                        ArcGauge(
                            value = telemetry.speedKmh.toFloat(),
                            maxValue = 160f,
                            displayText = fmt("%.0f", telemetry.speedKmh),
                            unitLabel = "GPS KM/H",
                            size = 240.dp,
                            activeColor = AccentAqua,
                            contentDescriptionText = "GPS Speed ${telemetry.speedKmh.roundToInt()} km/h",
                        )
                    } else {
                        val rpmColor = when {
                            telemetry.rpm >= 4000.0 -> StatusRed
                            telemetry.rpm in 1750.0..2650.0 -> StatusGreen
                            telemetry.rpm > 2650.0 -> StatusAmber
                            else -> AccentAqua
                        }
                        ArcGauge(
                            value = telemetry.rpm.toFloat(),
                            maxValue = 5000f,
                            displayText = fmt("%.0f", telemetry.rpm),
                            unitLabel = "RPM · 1.3 DDiS",
                            size = 246.dp,
                            activeColor = rpmColor,
                            contentDescriptionText = stringResource(
                                R.string.cd_tachometer,
                                telemetry.rpm.roundToInt().coerceIn(0, 5000),
                            ),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = fmt("%.0f km/h", telemetry.speedKmh),
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary,
                        )
                        if (gpsOnlyMode) {
                            TagPill(
                                text = telemetry.altitudeM?.let { fmt("Alt %.0f m", it) } ?: "GPS Track",
                                color = AccentAqua,
                                borderColor = AccentAqua,
                            )
                        } else {
                            val gearLabel = if (telemetry.estimatedGear in 1..5) "Gear ${telemetry.estimatedGear}" else "Gear N"
                            val gearAccent = when {
                                telemetry.isLugging -> StatusRed
                                telemetry.isCruiseActive -> StatusGreen
                                telemetry.estimatedGear in 1..5 -> StatusGreen
                                else -> TextMuted
                            }
                            TagPill(
                                text = gearLabel,
                                color = gearAccent,
                                borderColor = gearAccent,
                            )
                        }
                    }
                }
            }
        }

        // Live GPS Route Breadcrumb Card (shown when GPS fixes or Demo GPS are streaming)
        if (liveRoutePoints.size >= 2 || telemetry.gpsHasFix || gpsOnlyMode) {
            item {
                SectionCard(
                    title = "Live GPS route",
                    trailing = {
                        Text(
                            text = if (telemetry.gpsHasFix) {
                                telemetry.gpsAccuracyM?.let { fmt("±%.0f m", it) } ?: "Locked"
                            } else {
                                "Waiting for fix"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (telemetry.gpsHasFix) StatusGreen else StatusAmber,
                            fontWeight = FontWeight.Bold,
                        )
                    },
                ) {
                    RoutePreviewThumbnail(
                        points = liveRoutePoints,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(126.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MetricGridCell(
                            "Altitude",
                            telemetry.altitudeM?.let { fmt("%.0f m", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                        MetricGridCell(
                            "GPS Points",
                            "${telemetry.gpsPointsCount}",
                            Modifier.weight(1f),
                        )
                        MetricGridCell(
                            "Distance",
                            fmt("%.2f km", telemetry.tripDistanceKm),
                            Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Dual Circular Gauges: VGT Turbo Boost + Common-Rail Pressure (Main.dc.html)
        if (!gpsOnlyMode) {
            item {
                ExpressiveCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ArcGauge(
                            value = telemetry.boostBar.toFloat().coerceAtLeast(0f),
                            maxValue = 1.5f,
                            displayText = fmt("%.2f", telemetry.boostBar),
                            unitLabel = "BOOST bar",
                            size = 148.dp,
                            activeColor = when {
                                telemetry.boostBar >= 1.4 -> StatusRed
                                telemetry.boostBar >= 1.15 -> StatusAmber
                                else -> AccentAqua
                            },
                            contentDescriptionText = stringResource(R.string.cd_gauge, "Boost", fmt("%.2f", telemetry.boostBar), "bar"),
                        )
                        ArcGauge(
                            value = telemetry.railPressureBar.toFloat().coerceAtLeast(0f),
                            maxValue = 1600f,
                            displayText = fmt("%.0f", telemetry.railPressureBar),
                            unitLabel = "RAIL bar",
                            size = 148.dp,
                            activeColor = if (telemetry.railPressureBar >= 1450.0) StatusAmber else AccentAqua,
                            contentDescriptionText = stringResource(R.string.cd_gauge, "Rail", fmt("%.0f", telemetry.railPressureBar), "bar"),
                        )
                    }
                    Text(
                        text = fmt("%.0f kPa boost · MAP %.0f kPa", telemetry.boostKpa, telemetry.mapKpa),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextMuted,
                    )
                }
            }

            // Efficiency & breathing card with signature wavy progress bars (Main.dc.html)
            item {
                SectionCard("Efficiency & breathing") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MetricGridCell(
                            "Instant km/L",
                            when {
                                telemetry.isDfcoCoasting -> "∞ DFCO"
                                telemetry.instantKmPerL != null -> fmt("%.1f", telemetry.instantKmPerL)
                                else -> "0.0"
                            },
                            Modifier.weight(1f),
                            valueColor = if (telemetry.isDfcoCoasting) StatusGreen else TextPrimary,
                        )
                        MetricGridCell("Fuel L/h", fmt("%.2f", telemetry.instantFuelLph), Modifier.weight(1f))
                        MetricGridCell(
                            "Diesel AFR",
                            telemetry.liveDieselAfr?.let { fmt("%.1f:1", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                    }
                    WavyProgressRow(
                        label = "Engine load",
                        trailing = fmt("%.0f%%", telemetry.engineLoadPct),
                        fraction = (telemetry.engineLoadPct / 100.0).toFloat(),
                        color = if (telemetry.engineLoadPct > 85.0) StatusAmber else AccentLavender,
                    )
                    WavyProgressRow(
                        label = "Accelerator pedal",
                        trailing = fmt("%.0f%% · raw %.1f%%", telemetry.pedalNormPct, telemetry.pedalRawPct),
                        fraction = (telemetry.pedalNormPct / 100.0).toFloat(),
                        color = AccentLavender,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MetricGridCell("MAF g/s", fmt("%.1f", telemetry.mafGps), Modifier.weight(1f))
                        MetricGridCell("EGR cmd", fmt("%.0f%%", telemetry.egrCmdPct), Modifier.weight(1f))
                        MetricGridCell(
                            "EGR actual",
                            telemetry.actualEgrPct?.let { fmt("%.0f%%", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                    }
                }
            }

            // Thermal & alt card (Main.dc.html)
            item {
                SectionCard("Thermal & alt") {
                    val coolantColor = when {
                        (telemetry.coolantC ?: 80.0) >= 102.0 -> StatusRed
                        (telemetry.coolantC ?: 80.0) < 60.0 -> AccentAqua
                        else -> TextPrimary
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MetricGridCell(
                            "Coolant",
                            telemetry.coolantC?.let { fmt("%.0f °C", it) } ?: "—",
                            Modifier.weight(1f),
                            valueColor = coolantColor,
                        )
                        MetricGridCell(
                            "Intake air",
                            telemetry.iatC?.let { fmt("%.0f °C", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                        MetricGridCell(
                            "Baro / Alt",
                            fmt("%.0f kPa · %s", telemetry.baroKpa, telemetry.altitudeM?.let { fmt("%.0fm", it) } ?: "—"),
                            Modifier.weight(1.3f),
                        )
                    }
                }
            }

            // Electrical card (Main.dc.html)
            item {
                SectionCard("Electrical") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MetricGridCell(
                            "Battery",
                            telemetry.batteryV?.let { fmt("%.2f V", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                        MetricGridCell(
                            "ECU",
                            telemetry.ecuVoltageV?.let { fmt("%.2f V", it) } ?: "—",
                            Modifier.weight(1f),
                        )
                        MetricGridCell(
                            "Bus ΔV / Pedal Δ",
                            "${telemetry.busVoltageOffsetV?.let { fmt("%+.2fV", it) } ?: "—"} · ${telemetry.pedalTrackErrPct?.let { fmt("%.1f%%", it) } ?: "—"}",
                            Modifier.weight(1.3f),
                        )
                    }
                }
            }
        }

        // Current session card (Main.dc.html)
        item {
            SectionCard("Current session") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell("Distance", fmt("%.2f km", telemetry.tripDistanceKm), Modifier.weight(1f))
                    MetricGridCell("Elapsed", formatClockDur(telemetry.tripDurationS), Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell(
                        "Average",
                        if (gpsOnlyMode) "GPS only" else telemetry.tripAvgKmPerL?.let { fmt("%.1f km/L", it) } ?: "—",
                        Modifier.weight(1f),
                    )
                    MetricGridCell(
                        "Fuel used",
                        if (gpsOnlyMode) "OBD offline" else fmt("%.2f L", telemetry.tripFuelLitres),
                        Modifier.weight(1f),
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Preview(showBackground = true)
@Composable
private fun LiveDashboardPreview() {
    CarLogTheme {
        LiveDashboardScreen(
            telemetry = LiveTelemetrySnapshot(
                isDemoMode = true,
                rpm = 2070.0,
                speedKmh = 88.0,
                engineLoadPct = 39.0,
                pedalRawPct = 14.9,
                pedalNormPct = 0.0,
                estimatedGear = 5,
                isCruiseActive = true,
                isInTorqueSweetSpot = true,
                boostKpa = 55.0,
                boostBar = 0.55,
                railPressureBar = 760.0,
                mafGps = 31.0,
                egrCmdPct = 28.0,
                actualEgrPct = 24.0,
                instantFuelLph = 4.1,
                instantKmPerL = 21.5,
                liveDieselAfr = 32.4,
                coolantC = 86.0,
                iatC = 26.0,
                batteryV = 14.2,
                ecuVoltageV = 14.48,
                busVoltageOffsetV = 0.28,
                tripDurationS = 420.0,
                tripDistanceKm = 8.4,
                tripFuelLitres = 0.42,
                tripAvgKmPerL = 20.0,
                gpsHasFix = true,
                gpsAccuracyM = 4.5f,
                gpsPointsCount = 82,
            ),
            liveRoutePoints = emptyList(),
            recorderStatus = RecorderStatus(),
            isDemoRunning = true,
            onToggleConnect = {},
            onToggleGpsDrive = {},
            onToggleDemo = {},
        )
    }
}
