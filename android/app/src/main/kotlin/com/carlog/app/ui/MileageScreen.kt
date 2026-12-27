package com.carlog.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.R
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.BrezzaConfig

/**
 * Reusable LazyListScope items matching Mileage.dc.html so Mileage can render either inside
 * the combined Health & Fuel tab or standalone.
 */
fun LazyListScope.mileageTabItems(
    state: MileageUiState,
    config: BrezzaConfig,
    onRequestAddFillup: () -> Unit,
    onRequestOdo: () -> Unit,
    onConfirmPending: (String, Boolean) -> Unit,
    onDeleteFillup: (String) -> Unit,
) {
    // Expressive + Fill-Up (pill) / Odo (squircle) buttons
    item(key = "mileage_actions") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryPillButton(
                text = stringResource(R.string.action_add_fillup),
                onClick = onRequestAddFillup,
                modifier = Modifier.weight(1f),
            )
            SecondarySquircleButton(
                text = stringResource(R.string.action_odo),
                onClick = onRequestOdo,
                modifier = Modifier.weight(1f),
            )
        }
    }

    // Pending UPI fill-ups awaiting 1-tap confirmation
    if (state.pendingFillups.isNotEmpty()) {
        items(state.pendingFillups, key = { "pending_${it.id}" }) { p ->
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
                        onClick = { onConfirmPending(p.id, true) },
                        modifier = Modifier.weight(1f),
                    )
                    SecondarySquircleButton(
                        text = stringResource(R.string.action_partial),
                        onClick = { onConfirmPending(p.id, false) },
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

    // Fuel economy 2-column grid matching Mileage.dc.html
    item(key = "mileage_economy") {
        SectionCard("Fuel economy") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricGridCell(
                    label = "True fill-up",
                    value = state.trueKmPerL?.let { fmt("%.1f km/L · ₹%.1f/km", it, state.trueCostPerKm ?: 0.0) }
                        ?: "Log 2+ fills",
                    modifier = Modifier.weight(1f),
                )
                MetricGridCell(
                    label = "Trip average",
                    value = state.estOverallKmPerL?.let { fmt("%.1f km/L", it) } ?: "—",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricGridCell(
                    label = "City / highway",
                    value = "${state.cityKmPerL?.let { fmt("%.1f", it) } ?: "—"} / ${state.highwayKmPerL?.let { fmt("%.1f", it) } ?: "—"}",
                    modifier = Modifier.weight(1f),
                )
                MetricGridCell(
                    label = "Est. odometer",
                    value = state.estimatedOdoKm?.let { fmt("%.0f km", it) } ?: "Tap Odo",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricGridCell(
                    label = "Hyderabad diesel",
                    value = fmt("₹%.2f/L", config.fuelSettings.pricePerLitre),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.weight(1f))
            }
        }
    }

    val confirmedFillups = state.fillups.filter { it.status == "confirmed" }
    if (confirmedFillups.isEmpty()) {
        item(key = "mileage_empty") {
            ExpressiveCard {
                Text("No confirmed fill-ups yet", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    "Log 2 full-tank fill-ups (or confirm detected UPI fuel alerts) to calibrate your 1.3 DDiS diesel model and track true km/L.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
        }
    } else {
        items(confirmedFillups, key = { it.id }) { f ->
            ExpressiveCard {
                Text(
                    text = fmt("₹%.0f · %.1f L", f.amountInr, f.litres),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(
                        text = if (f.fullTank) "FULL TANK" else "PARTIAL",
                        color = if (f.fullTank) StatusGreen else AccentAqua,
                    )
                }
                Text(
                    text = fmt(
                        "%s · ₹%.2f/L · %s",
                        f.t.take(10),
                        f.pricePerLitre,
                        f.odometerKm?.let { fmt("%.0f km", it) } ?: "—",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                Text(
                    text = f.merchant ?: f.source,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
        }
    }
}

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
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(10.dp))
            ScreenHeader(
                title = stringResource(R.string.mileage_title),
                subtitle = "Diesel log",
            )
        }
        mileageTabItems(
            state = state,
            config = config,
            onRequestAddFillup = { showFillupDialog = true },
            onRequestOdo = { showOdoDialog = true },
            onConfirmPending = onConfirmPending,
            onDeleteFillup = onDeleteFillup,
        )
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
internal fun AddFillupDialog(
    defaultPrice: Double,
    onDismiss: () -> Unit,
    onSave: (Double?, Double?, Double?, Double?, Boolean) -> Unit,
) {
    var amt by remember { mutableStateOf("") }
    var litres by remember { mutableStateOf("") }
    var price by remember { mutableStateOf(defaultPrice.toString()) }
    var odo by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }

    val parsedAmt = amt.trim().toDoubleOrNull()
    val parsedLitres = litres.trim().toDoubleOrNull()
    val parsedPrice = price.trim().toDoubleOrNull()
    val parsedOdo = odo.trim().toDoubleOrNull()

    val hasValidQty = (parsedAmt != null && parsedAmt > 0.0) || (parsedLitres != null && parsedLitres > 0.0)
    val hasValidPrice = parsedPrice != null && parsedPrice > 0.0
    val hasValidOdo = odo.isBlank() || (parsedOdo != null && parsedOdo >= 0.0)
    val isValid = hasValidQty && hasValidPrice && hasValidOdo
    val decimalKeyboard = remember { KeyboardOptions(keyboardType = KeyboardType.Decimal) }

    AlertDialog(
        containerColor = BgCard,
        onDismissRequest = onDismiss,
        title = { Text("Log Diesel Fill-Up") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = amt,
                    onValueChange = { amt = it },
                    label = { Text("Amount paid (₹, e.g. 2000)") },
                    keyboardOptions = decimalKeyboard,
                    singleLine = true,
                )
                OutlinedTextField(
                    value = litres,
                    onValueChange = { litres = it },
                    label = { Text("Litres (optional)") },
                    keyboardOptions = decimalKeyboard,
                    singleLine = true,
                )
                OutlinedTextField(
                    value = price,
                    onValueChange = { price = it },
                    label = { Text("Price per Litre (₹)") },
                    isError = !hasValidPrice,
                    keyboardOptions = decimalKeyboard,
                    singleLine = true,
                )
                OutlinedTextField(
                    value = odo,
                    onValueChange = { odo = it },
                    label = { Text("Odometer km (optional)") },
                    isError = !hasValidOdo,
                    keyboardOptions = decimalKeyboard,
                    singleLine = true,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = full, onCheckedChange = { full = it })
                    Text("Full tank (auto-cutoff)")
                }
            }
        },
        confirmButton = {
            Button(
                enabled = isValid,
                onClick = {
                    onSave(
                        parsedAmt?.takeIf { it > 0.0 },
                        parsedLitres?.takeIf { it > 0.0 },
                        parsedPrice,
                        parsedOdo?.takeIf { it >= 0.0 },
                        full,
                    )
                },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
internal fun OdometerDialog(
    currentOdo: Double?,
    onDismiss: () -> Unit,
    onSave: (Double) -> Unit,
) {
    var text by remember { mutableStateOf(currentOdo?.toInt()?.toString() ?: "") }
    val parsed = text.trim().toDoubleOrNull()
    val isValid = parsed != null && parsed > 0.0
    AlertDialog(
        containerColor = BgCard,
        onDismissRequest = onDismiss,
        title = { Text("Anchor Dashboard Odometer") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Current Odometer (km)") },
                isError = text.isNotBlank() && !isValid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
            )
        },
        confirmButton = {
            Button(enabled = isValid, onClick = { parsed?.let(onSave) }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Preview(showBackground = true)
@Composable
private fun MileageScreenPreview() {
    CarLogTheme {
        MileageScreen(
            state = MileageUiState(
                trueKmPerL = 19.4,
                trueCostPerKm = 5.36,
                estOverallKmPerL = 18.8,
                cityKmPerL = 15.2,
                highwayKmPerL = 22.1,
                estimatedOdoKm = 61240.0,
            ),
            config = BrezzaConfig(),
            onAddFillup = { _, _, _, _, _ -> },
            onConfirmPending = { _, _ -> },
            onDeleteFillup = {},
            onUpdateOdo = {},
        )
    }
}
