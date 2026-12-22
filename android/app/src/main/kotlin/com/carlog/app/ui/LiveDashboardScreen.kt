package com.carlog.app.ui

import android.app.Activity
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.analytics.LiveTelemetrySnapshot
import com.carlog.app.service.RecorderStatus
import com.carlog.app.ui.theme.AccentSky
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveDashboardScreen(
    telemetry: LiveTelemetrySnapshot,
    recorderStatus: RecorderStatus,
    isDemoRunning: Boolean,
    onToggleConnect: () -> Unit,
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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header + Connect / Demo Controls
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Live Cockpit", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    val modeLabel = when {
                        telemetry.isLiveObd && recorderStatus.running -> "LIVE OBDII · ${recorderStatus.statusText}"
                        isDemoRunning -> "SIMULATED DEMO (1.3 DDiS 5MT)"
                        else -> "Offline · Tap Connect in car or Preview Demo"
                    }
                    Text(
                        text = modeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            telemetry.isLiveObd && recorderStatus.running -> StatusGreen
                            isDemoRunning -> AccentSky
                            else -> TextMuted
                        },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onToggleDemo) {
                        Text(if (isDemoRunning) "Stop Demo" else "Demo")
                    }
                    Button(
                        onClick = onToggleConnect,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (recorderStatus.running) StatusRed else AccentSky,
                        ),
                    ) {
                        Text(if (recorderStatus.running) "Stop" else "Connect")
                    }
                }
            }
        }

        // Active Driving Status Badges
        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (telemetry.isCruiseActive) TagPill("ZDi+ CRUISE", StatusGreen)
                if (telemetry.isInTorqueSweetSpot) TagPill("200Nm SWEET SPOT", StatusGreen)
                if (telemetry.isDfcoCoasting) TagPill("DFCO ZERO FUEL", AccentSky)
                if (telemetry.isColdEngine) TagPill("COLD ENGINE (<60°C)", AccentSky)
                if (telemetry.isLugging) TagPill("LUGGING — DOWNSHIFT!", StatusRed)
                if (telemetry.isSmokeRisk) TagPill("RICH AFR SMOKE RISK", StatusAmber)
            }
        }

        // Primary Cluster: Tachometer Arc + Digital Speed & Gear Indicator
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BgCard), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Left: 1.3 DDiS Diesel Tachometer (0..5000 RPM)
                    Box(modifier = Modifier.weight(1.15f), contentAlignment = Alignment.Center) {
                        DieselTachometerGauge(rpm = telemetry.rpm.toFloat())
                    }

                    // Right: Speed + Big 5-Speed Manual Gear Indicator
                    Column(
                        modifier = Modifier.weight(0.85f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "%.0f".format(telemetry.speedKmh),
                                fontSize = 46.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = TextPrimary,
                            )
                            Text("km/h", style = MaterialTheme.typography.labelMedium, color = TextMuted)
                        }

                        // Big 5-speed Gear Pill
                        val gearLabel = if (telemetry.estimatedGear in 1..5) telemetry.estimatedGear.toString() else "N"
                        val gearBorder = when {
                            telemetry.isLugging -> StatusRed
                            telemetry.isCruiseActive -> StatusGreen
                            telemetry.estimatedGear in 1..5 -> AccentSky
                            else -> TextMuted
                        }
                        Box(
                            modifier = Modifier
                                .size(66.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(gearBorder.copy(alpha = 0.18f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("GEAR", style = MaterialTheme.typography.labelSmall, color = gearBorder)
                                Text(
                                    text = gearLabel,
                                    fontSize = 28.sp,
                                    fontWeight = FontWeight.Black,
                                    color = gearBorder,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Secondary Arc Gauges: VGT Turbo Boost + Common-Rail Pressure
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = BgCard),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("VGT TURBO BOOST", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                        Spacer(Modifier.height(4.dp))
                        MiniArcGauge(
                            value = telemetry.boostBar.toFloat().coerceAtLeast(0f),
                            maxValue = 1.5f,
                            displayValue = "%.2f".format(telemetry.boostBar),
                            unit = "bar (${telemetry.boostKpa.toInt()} kPa)",
                            color = when {
                                telemetry.boostBar >= 1.4 -> StatusRed
                                telemetry.boostBar >= 1.15 -> StatusAmber
                                else -> AccentSky
                            },
                        )
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = BgCard),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("COMMON-RAIL (0123)", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                        Spacer(Modifier.height(4.dp))
                        MiniArcGauge(
                            value = telemetry.railPressureBar.toFloat().coerceAtLeast(0f),
                            maxValue = 1600f,
                            displayValue = "%.0f".format(telemetry.railPressureBar),
                            unit = "bar",
                            color = if (telemetry.railPressureBar >= 1450.0) StatusAmber else StatusGreen,
                        )
                    }
                }
            }
        }

        // Live Efficiency, Load/Pedal & Diesel Breathing
        item {
            SectionCard("Live Efficiency & Diesel Breathing") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    KpiBlock(
                        "Instant km/L",
                        when {
                            telemetry.isDfcoCoasting -> "∞ (DFCO)"
                            telemetry.instantKmPerL != null -> "%.1f".format(telemetry.instantKmPerL)
                            else -> "0.0"
                        },
                    )
                    KpiBlock("Fuel Rate", "%.2f L/h".format(telemetry.instantFuelLph))
                    KpiBlock(
                        "Diesel AFR",
                        telemetry.liveDieselAfr?.let { "%.1f:1".format(it) } ?: "—",
                    )
                }
                Spacer(Modifier.height(6.dp))
                BarRow(
                    "Engine Load (0104)",
                    (telemetry.engineLoadPct / 100.0).toFloat(),
                    "%.0f%%".format(telemetry.engineLoadPct),
                    if (telemetry.engineLoadPct > 85.0) StatusAmber else AccentSky,
                )
                BarRow(
                    "Accelerator Pedal (0149)",
                    (telemetry.pedalNormPct / 100.0).toFloat(),
                    "%.0f%% (raw %.1f%%)".format(telemetry.pedalNormPct, telemetry.pedalRawPct),
                    StatusGreen,
                )
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    KpiBlock("MAF Airflow", "%.2f g/s".format(telemetry.mafGps))
                    KpiBlock("EGR Cmd", "%.0f%%".format(telemetry.egrCmdPct))
                    KpiBlock("Actual EGR", telemetry.actualEgrPct?.let { "%.0f%%".format(it) } ?: "—")
                }
            }
        }

        // Thermal, Electrical & Running Trip Strip
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = BgCard), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("THERMAL & ALT", style = MaterialTheme.typography.labelSmall, color = AccentSky)
                        val cColor = when {
                            (telemetry.coolantC ?: 80.0) >= 102.0 -> StatusRed
                            (telemetry.coolantC ?: 80.0) < 60.0 -> AccentSky
                            else -> StatusGreen
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Coolant", style = MaterialTheme.typography.bodySmall, color = TextMuted)
                            Text(
                                telemetry.coolantC?.let { "%.0f °C".format(it) } ?: "—",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = cColor,
                            )
                        }
                        MetricRow("Intake Air", telemetry.iatC?.let { "%.0f °C".format(it) } ?: "—")
                        MetricRow("Baro / Alt", "%.0f kPa · %s".format(telemetry.baroKpa, telemetry.altitudeM?.let { "%.0fm".format(it) } ?: "—"))
                    }
                }

                Card(colors = CardDefaults.cardColors(containerColor = BgCard), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("ELECTRICAL", style = MaterialTheme.typography.labelSmall, color = AccentSky)
                        MetricRow("Battery (ATRV)", telemetry.batteryV?.let { "%.2f V".format(it) } ?: "—")
                        MetricRow("ECU (0142)", telemetry.ecuVoltageV?.let { "%.2f V".format(it) } ?: "—")
                        MetricRow(
                            "Bus ΔV / Pedal Δ",
                            "${telemetry.busVoltageOffsetV?.let { "%+.2fV".format(it) } ?: "—"} · ${telemetry.pedalTrackErrPct?.let { "%.1f%%".format(it) } ?: "—"}",
                        )
                    }
                }
            }
        }

        // Active Trip Running Totals
        item {
            SectionCard("Current Session Totals") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    KpiBlock("Trip Dist", "%.2f km".format(telemetry.tripDistanceKm))
                    KpiBlock("Elapsed", formatDur(telemetry.tripDurationS))
                    KpiBlock("Trip Avg", telemetry.tripAvgKmPerL?.let { "%.1f km/L".format(it) } ?: "—")
                    KpiBlock("Fuel Used", "%.2f L".format(telemetry.tripFuelLitres))
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun DieselTachometerGauge(rpm: Float) {
    val maxRpm = 5000f
    val animRpm by animateFloatAsState(
        targetValue = rpm.coerceIn(0f, maxRpm),
        animationSpec = tween(durationMillis = 180),
        label = "rpmAnim",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1.1f),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            val strokeW = 16.dp.toPx()
            val arcSize = Size(size.width - strokeW, size.height - strokeW)
            val topLeft = Offset(strokeW / 2f, strokeW / 2f)
            val startAngle = 140f
            val totalSweep = 260f

            // Base track
            drawArc(
                color = BgCardAlt,
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )

            // 1.3 DDiS Torque Sweet-Spot highlight band (1750..2650 RPM)
            val sweetStart = startAngle + (1750f / maxRpm) * totalSweep
            val sweetSweep = ((2650f - 1750f) / maxRpm) * totalSweep
            drawArc(
                color = StatusGreen.copy(alpha = 0.25f),
                startAngle = sweetStart,
                sweepAngle = sweetSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Butt),
            )

            // Diesel Redline band (4000..5000 RPM)
            val redStart = startAngle + (4000f / maxRpm) * totalSweep
            val redSweep = ((5000f - 4000f) / maxRpm) * totalSweep
            drawArc(
                color = StatusRed.copy(alpha = 0.30f),
                startAngle = redStart,
                sweepAngle = redSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )

            // Active RPM sweep
            val activeSweep = (animRpm / maxRpm) * totalSweep
            val activeColor = when {
                animRpm >= 4000f -> StatusRed
                animRpm in 1750f..2650f -> StatusGreen
                animRpm > 2650f -> StatusAmber
                else -> AccentSky
            }
            if (activeSweep > 1f) {
                drawArc(
                    color = activeColor,
                    startAngle = startAngle,
                    sweepAngle = activeSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "%.0f".format(animRpm),
                fontSize = 30.sp,
                fontWeight = FontWeight.ExtraBold,
                color = TextPrimary,
            )
            Text("RPM", style = MaterialTheme.typography.labelSmall, color = TextMuted)
            Text("1.3 DDiS", style = MaterialTheme.typography.labelSmall, color = AccentSky)
        }
    }
}

@Composable
private fun MiniArcGauge(
    value: Float,
    maxValue: Float,
    displayValue: String,
    unit: String,
    color: Color,
) {
    val animVal by animateFloatAsState(
        targetValue = value.coerceIn(0f, maxValue),
        animationSpec = tween(durationMillis = 180),
        label = "miniGaugeAnim",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(106.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(106.dp).padding(6.dp)) {
            val strokeW = 11.dp.toPx()
            val arcSize = Size(size.width - strokeW, size.height - strokeW)
            val topLeft = Offset(strokeW / 2f, strokeW / 2f)
            val startAngle = 150f
            val totalSweep = 240f

            drawArc(
                color = BgCardAlt,
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
            val sweep = (animVal / maxValue) * totalSweep
            if (sweep > 1f) {
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(displayValue, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = color)
            Text(unit, style = MaterialTheme.typography.labelSmall, color = TextMuted)
        }
    }
}
