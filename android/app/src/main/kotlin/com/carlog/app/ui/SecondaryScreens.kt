package com.carlog.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.carlog.app.service.RecorderStatus
import com.carlog.app.ui.theme.AccentSky
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.model.BrezzaConfig
import com.carlog.model.HealthMetricTrend
import com.carlog.model.MaintenanceStatusItem

@Composable
fun MileageScreen(
    state: MileageUiState,
    config: BrezzaConfig,
    onAddFillup: (Double?, Double?, Double?, Double?, Boolean) -> Unit,
    onConfirmPending: (String, Boolean) -> Unit,
    onDeleteFillup: (String) -> Unit,
    onUpdateOdo: (Double) -> Unit,
) {
    var showFillupDialog by remember { mutableStateOf(false) }
    var showOdoDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Mileage & Fill-Ups", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showOdoDialog = true }) { Text("Odo") }
                    Button(onClick = { showFillupDialog = true }) { Text("+ Fill-Up") }
                }
            }
        }

        // Pending UPI fill-ups awaiting 1-tap confirmation
        if (state.pendingFillups.isNotEmpty()) {
            items(state.pendingFillups, key = { "pending_${it.id}" }) { p ->
                Card(colors = CardDefaults.cardColors(containerColor = StatusAmber.copy(alpha = 0.16f))) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Pending UPI Fill-Up: ₹%.0f (~%.2f L)".format(p.amountInr, p.litres),
                            style = MaterialTheme.typography.titleMedium,
                            color = StatusAmber,
                            fontWeight = FontWeight.Bold,
                        )
                        Text("${p.merchant ?: "Fuel pump"} · ${p.t.take(16).replace("T", " ")}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onConfirmPending(p.id, true) }) { Text("Full Tank") }
                            OutlinedButton(onClick = { onConfirmPending(p.id, false) }) { Text("Partial") }
                            TextButton(onClick = { onDeleteFillup(p.id) }) { Text("Ignore") }
                        }
                    }
                }
            }
        }

        item {
            SectionCard("Fuel Economy Breakdown") {
                MetricRow("True Fill-Up Mileage", state.trueKmPerL?.let { "%.2f km/L (₹%.2f/km)".format(it, state.trueCostPerKm ?: 0.0) } ?: "Log 2+ fill-ups")
                MetricRow("Calibrated Trip Average", state.estOverallKmPerL?.let { "%.2f km/L".format(it) } ?: "—")
                MetricRow("City vs Highway", "${state.cityKmPerL?.let { "%.1f".format(it) } ?: "—"} vs ${state.highwayKmPerL?.let { "%.1f".format(it) } ?: "—"} km/L")
                MetricRow("Estimated Odometer", state.estimatedOdoKm?.let { "%.1f km".format(it) } ?: "Tap 'Odo' once to anchor")
                MetricRow("Default Hyderabad Diesel", "₹%.2f / L".format(config.fuelSettings.pricePerLitre))
            }
        }

        items(state.fillups.filter { it.status == "confirmed" }, key = { it.id }) { f ->
            Card(colors = CardDefaults.cardColors(containerColor = BgCard)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("₹%.0f · %.2f L".format(f.amountInr, f.litres), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        TagPill(if (f.fullTank) "FULL TANK" else "PARTIAL", if (f.fullTank) StatusGreen else AccentSky)
                    }
                    Text(
                        "${f.t.take(10)} · ₹%.2f/L · Odo %s · %s".format(
                            f.pricePerLitre,
                            f.odometerKm?.let { "%.0f km".format(it) } ?: "—",
                            f.merchant ?: f.source,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                    )
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showFillupDialog) {
        AddFillupDialog(
            defaultPrice = config.fuelSettings.pricePerLitre,
            onDismiss = { showFillupDialog = false },
            onSave = { amt, litres, price, odo, full ->
                onAddFillup(amt, litres, price, odo, full)
                showFillupDialog = false
            },
        )
    }

    if (showOdoDialog) {
        OdometerDialog(
            currentOdo = state.estimatedOdoKm,
            onDismiss = { showOdoDialog = false },
            onSave = { km ->
                onUpdateOdo(km)
                showOdoDialog = false
            },
        )
    }
}

@Composable
fun HealthScreen(
    state: HealthUiState,
    onLogService: (String, Double?) -> Unit,
) {
    var serviceToLog by remember { mutableStateOf<MaintenanceStatusItem?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("1.3 DDiS Health & Service", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }

        // Alerts Banner
        item {
            if (state.alerts.isEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = StatusGreen.copy(alpha = 0.14f))) {
                    Text(
                        "All monitored 1.3 DDiS systems within your Brezza's baseline.",
                        color = StatusGreen,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                Card(colors = CardDefaults.cardColors(containerColor = StatusRed.copy(alpha = 0.16f))) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Health Drift & Safety Alerts (${state.alerts.size})", color = StatusRed, fontWeight = FontWeight.Bold)
                        for (a in state.alerts) {
                            Text("• [${a.severity.uppercase()}] ${a.message}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // 30-trip baseline trend cards with sparklines
        items(state.trends, key = { it.metric }) { trend ->
            HealthTrendCard(trend)
        }

        // DTCs
        item {
            SectionCard("Diagnostic Trouble Codes (${state.dtcs.size})") {
                if (state.dtcs.isEmpty()) {
                    Text("No active or historical DTCs recorded.", style = MaterialTheme.typography.bodySmall, color = StatusGreen)
                } else {
                    for (d in state.dtcs) {
                        MetricRow("${d.code} (${d.kind})", d.description)
                    }
                }
            }
        }

        // Maintenance Reminders
        item {
            SectionCard("Maintenance Reminders (Odo: ${state.estimatedOdoKm?.let { "%.0f km".format(it) } ?: "set once"})") {
                for (m in state.maintenance) {
                    val col = when (m.status) {
                        "overdue" -> StatusRed
                        "due_soon" -> StatusAmber
                        "ok" -> StatusGreen
                        else -> TextMuted
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(m.item, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            val rem = listOfNotNull(
                                m.kmRemaining?.let { "%+.0f km".format(it) },
                                m.daysRemaining?.let { "%+d d".format(it) },
                            ).joinToString(" · ").ifEmpty { "Not logged yet" }
                            Text(rem, style = MaterialTheme.typography.bodySmall, color = col)
                        }
                        TextButton(onClick = { serviceToLog = m }) { Text("Log Done") }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    serviceToLog?.let { item ->
        LogServiceDialog(
            item = item.item,
            defaultKm = state.estimatedOdoKm,
            onDismiss = { serviceToLog = null },
            onSave = { km ->
                onLogService(item.item, km)
                serviceToLog = null
            },
        )
    }
}

@Composable
private fun HealthTrendCard(trend: HealthMetricTrend) {
    Card(colors = CardDefaults.cardColors(containerColor = BgCard), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(trend.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                val baseTxt = trend.baselineMedian?.let { "Baseline: %.2f %s (z=%+.1f)".format(it, trend.unit, trend.robustZ ?: 0.0) }
                    ?: "Building 30-trip baseline (${trend.count}/5)"
                Text(baseTxt, style = MaterialTheme.typography.bodySmall, color = TextMuted)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("%.2f %s".format(trend.latest, trend.unit), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = AccentSky)
                if (trend.recentHistory.size >= 2) {
                    Sparkline(values = trend.recentHistory, modifier = Modifier.padding(top = 4.dp).height(24.dp).fillMaxWidth(0.28f))
                }
            }
        }
    }
}

@Composable
private fun Sparkline(values: List<Double>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val minV = values.min()
        val maxV = values.max()
        val span = (maxV - minV).takeIf { it > 1e-6 } ?: 1.0
        val path = Path()
        values.forEachIndexed { idx, v ->
            val x = size.width * (idx.toFloat() / (values.size - 1).coerceAtLeast(1))
            val y = size.height * (1f - ((v - minV) / span).toFloat())
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = AccentSky, style = Stroke(width = 3f))
        drawCircle(color = StatusGreen, radius = 4f, center = Offset(size.width, size.height * (1f - ((values.last() - minV) / span).toFloat())))
    }
}

@Composable
fun SettingsScreen(
    config: BrezzaConfig,
    recorderStatus: RecorderStatus,
    onToggleAutoConnect: (Boolean) -> Unit,
    onToggleUpiFillups: (Boolean) -> Unit,
    onUpdatePriceAndMass: (Double, Double) -> Unit,
    onStartStopManual: () -> Unit,
    onPairCompanion: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenUpiNotificationAccess: () -> Unit,
    onExportZip: () -> Unit,
    onImportJsonl: () -> Unit,
    onImportPythonDb: () -> Unit,
    onRecomputeAll: () -> Unit,
) {
    var priceText by remember(config.fuelSettings.pricePerLitre) { mutableStateOf(config.fuelSettings.pricePerLitre.toString()) }
    var massText by remember(config.roadMassKg) { mutableStateOf(config.roadMassKg.toInt().toString()) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("Settings & Backup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }

        item {
            SectionCard("OBD-II Adapter (${config.adapterName} · ${config.adapterMac})") {
                MetricRow("Protocol", "ISO 14230-4 KWP FAST (ATSP${config.kwpProtocol}) · ECU 0x11")
                MetricRow("Recorder Status", recorderStatus.statusText)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-connect on drive start", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = config.autoConnectEnabled, onCheckedChange = onToggleAutoConnect)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onStartStopManual) {
                        Text(if (recorderStatus.running) "Stop Logger" else "Connect Now")
                    }
                    OutlinedButton(onClick = onPairCompanion) { Text("Link OBDII") }
                }
            }
        }

        item {
            SectionCard("Zero-Touch Permissions & Privacy") {
                Text(
                    "Zero INTERNET permission: all OBD telemetry, GPS routes, and fuel notifications stay 100% on your phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusGreen,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-detect UPI fuel fill-ups", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = config.upiAutoFillupEnabled, onCheckedChange = onToggleUpiFillups)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenUpiNotificationAccess) { Text("UPI Access") }
                    OutlinedButton(onClick = onOpenBatterySettings) { Text("Battery Exempt") }
                }
            }
        }

        item {
            SectionCard("Brezza ZDi+ Calibration") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = priceText,
                        onValueChange = { priceText = it },
                        label = { Text("Diesel ₹/L") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = massText,
                        onValueChange = { massText = it },
                        label = { Text("Road Mass (kg)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                }
                Button(onClick = {
                    val p = priceText.toDoubleOrNull() ?: config.fuelSettings.pricePerLitre
                    val m = massText.toDoubleOrNull() ?: config.roadMassKg
                    onUpdatePriceAndMass(p, m)
                }) { Text("Save Calibration") }
            }
        }

        item {
            SectionCard("Export, Import & Recompute") {
                Button(onClick = onExportZip, modifier = Modifier.fillMaxWidth()) {
                    Text("One-Tap Export ZIP (SQLite + CSV + JSON)")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onImportJsonl, modifier = Modifier.weight(1f)) { Text("Import .jsonl") }
                    OutlinedButton(onClick = onImportPythonDb, modifier = Modifier.weight(1f)) { Text("Import .db") }
                }
                TextButton(onClick = onRecomputeAll) { Text("Recompute All Trips") }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AddFillupDialog(
    defaultPrice: Double,
    onDismiss: () -> Unit,
    onSave: (Double?, Double?, Double?, Double?, Boolean) -> Unit,
) {
    var amt by remember { mutableStateOf("") }
    var litres by remember { mutableStateOf("") }
    var price by remember { mutableStateOf(defaultPrice.toString()) }
    var odo by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log Diesel Fill-Up") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = amt, onValueChange = { amt = it }, label = { Text("Amount paid (₹, e.g. 2000)") }, singleLine = true)
                OutlinedTextField(value = litres, onValueChange = { litres = it }, label = { Text("Litres (optional)") }, singleLine = true)
                OutlinedTextField(value = price, onValueChange = { price = it }, label = { Text("Price per Litre (₹)") }, singleLine = true)
                OutlinedTextField(value = odo, onValueChange = { odo = it }, label = { Text("Odometer km (optional)") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = full, onCheckedChange = { full = it })
                    Text("Full tank (auto-cutoff)")
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(amt.toDoubleOrNull(), litres.toDoubleOrNull(), price.toDoubleOrNull(), odo.toDoubleOrNull(), full)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun OdometerDialog(
    currentOdo: Double?,
    onDismiss: () -> Unit,
    onSave: (Double) -> Unit,
) {
    var text by remember { mutableStateOf(currentOdo?.toInt()?.toString() ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Anchor Dashboard Odometer") },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("Current Odometer (km)") }, singleLine = true)
        },
        confirmButton = {
            Button(onClick = { text.toDoubleOrNull()?.let(onSave) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LogServiceDialog(
    item: String,
    defaultKm: Double?,
    onDismiss: () -> Unit,
    onSave: (Double?) -> Unit,
) {
    var kmText by remember { mutableStateOf(defaultKm?.toInt()?.toString() ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log Service Done") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = kmText, onValueChange = { kmText = it }, label = { Text("Odometer km when serviced") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(onClick = { onSave(kmText.toDoubleOrNull()) }) { Text("Mark Done") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
