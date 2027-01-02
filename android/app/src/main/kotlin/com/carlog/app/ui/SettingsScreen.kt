package com.carlog.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.R
import com.carlog.app.service.RecorderStatus
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.BgSlot
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.OnAccentLavender
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.BrezzaConfig

@Composable
fun SettingsScreen(
    config: BrezzaConfig,
    recorderStatus: RecorderStatus,
    mapCacheSizeMb: Double,
    onToggleAutoConnect: (Boolean) -> Unit,
    onSelectContinuationWindowSeconds: (Double) -> Unit,
    onToggleGpsLogging: (Boolean) -> Unit,
    onSelectMapTileMode: (String) -> Unit,
    onClearMapCache: () -> Unit,
    onToggleUpiFillups: (Boolean) -> Unit,
    onUpdatePriceAndMass: (Double, Double) -> Unit,
    onStartStopManual: () -> Unit,
    onPairCompanion: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenUpiNotificationAccess: () -> Unit,
    onExportZip: () -> Unit,
    onImportJsonl: () -> Unit,
    onImportPythonDb: () -> Unit,
    onCreateSampleGpsTrip: () -> Unit,
    onRecomputeAll: () -> Unit,
) {
    var priceText by remember(config.fuelSettings.pricePerLitre) {
        mutableStateOf(config.fuelSettings.pricePerLitre.toString())
    }
    var massText by remember(config.roadMassKg) {
        mutableStateOf(config.roadMassKg.toInt().toString())
    }
    val parsedPrice = priceText.trim().toDoubleOrNull()
    val parsedMass = massText.trim().toDoubleOrNull()
    val isPriceValid = parsedPrice != null && parsedPrice > 0.0
    val isMassValid = parsedMass != null && parsedMass in 500.0..5000.0
    val decimalKeyboard = remember { KeyboardOptions(keyboardType = KeyboardType.Decimal) }

    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = OnAccentLavender,
        checkedTrackColor = AccentLavender,
        uncheckedThumbColor = TextMuted,
        uncheckedTrackColor = BgSlot,
    )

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
                title = stringResource(R.string.settings_title),
                subtitle = "Adapter, GPS map, privacy, data",
            )
        }

        // OBD-II Adapter Card (Settings.dc.html)
        item {
            SectionCard("OBD-II adapter") {
                Text(
                    text = "${config.adapterName} · ${config.adapterMac}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell("Protocol", "KWP FAST (ATSP${config.kwpProtocol})", Modifier.weight(1f))
                    MetricGridCell("Recorder", recorderStatus.statusText, Modifier.weight(1f))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Auto-connect on drive start: ${if (config.autoConnectEnabled) "On" else "Off"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (config.autoConnectEnabled) StatusGreen else TextMuted,
                    )
                    Switch(
                        checked = config.autoConnectEnabled,
                        onCheckedChange = onToggleAutoConnect,
                        colors = switchColors,
                    )
                }
                Text("Combine stops within", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                val continuationChoices = listOf(
                    0.0 to "Off",
                    1800.0 to "30 min",
                    3600.0 to "60 min",
                    5400.0 to "90 min",
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((seconds, label) in continuationChoices) {
                        val selected = kotlin.math.abs(config.tripContinuationWindowSeconds - seconds) < 1.0
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) AccentLavender else BgSlot)
                                .clickable { onSelectContinuationWindowSeconds(seconds) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) OnAccentLavender else TextMuted,
                            )
                        }
                    }
                }
                Text(
                    text = "Stopping and restarting within this window continues the same trip. Recompute All Trips also combines past trips within this window.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = stringResource(
                            if (recorderStatus.running) R.string.action_stop_logger else R.string.action_connect_now,
                        ),
                        onClick = onStartStopManual,
                        containerColor = if (recorderStatus.running) StatusRed else AccentLavender,
                        contentColor = if (recorderStatus.running) BgCanvas else OnAccentLavender,
                        modifier = Modifier.weight(1f),
                    )
                    SecondarySquircleButton(
                        text = stringResource(R.string.action_link_obdii),
                        onClick = onPairCompanion,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // GPS & Map Display Card
        item {
            SectionCard("GPS & Map Display") {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Log GPS routes on OBD trips: ${if (config.gpsLoggingEnabled) "On" else "Off"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (config.gpsLoggingEnabled) StatusGreen else TextMuted,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = config.gpsLoggingEnabled,
                        onCheckedChange = onToggleGpsLogging,
                        colors = switchColors,
                    )
                }
                Text("Map style", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                val mapModes = listOf(
                    "osm_dark" to "Dark OSM",
                    "osm_light" to "Light OSM",
                    "offline_vector" to "Offline Vector",
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((key, label) in mapModes) {
                        val selected = config.mapTileMode == key
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) AccentLavender else BgSlot)
                                .clickable { onSelectMapTileMode(key) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) OnAccentLavender else TextMuted,
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MetricGridCell(
                        label = "Cached OSM tiles",
                        value = fmt("%.1f MB (cap 150 MB)", mapCacheSizeMb),
                        valueColor = AccentAqua,
                        modifier = Modifier.weight(1f),
                    )
                    SecondarySquircleButton(
                        text = "Clear Cache",
                        onClick = onClearMapCache,
                    )
                }
            }
        }

        // Permissions & privacy Card (Settings.dc.html)
        item {
            SectionCard("Permissions & privacy") {
                Text(
                    text = stringResource(R.string.settings_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Auto-detect UPI fill-ups: ${if (config.upiAutoFillupEnabled) "On" else "Off"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (config.upiAutoFillupEnabled) StatusGreen else TextMuted,
                    )
                    Switch(
                        checked = config.upiAutoFillupEnabled,
                        onCheckedChange = onToggleUpiFillups,
                        colors = switchColors,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = stringResource(R.string.action_upi_access),
                        onClick = onOpenUpiNotificationAccess,
                        modifier = Modifier.weight(1f),
                    )
                    SecondarySquircleButton(
                        text = stringResource(R.string.action_battery_exempt),
                        onClick = onOpenBatterySettings,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Brezza ZDi+ Calibration Card (Settings.dc.html)
        item {
            SectionCard("Brezza ZDi+ calibration") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = priceText,
                        onValueChange = { priceText = it },
                        label = { Text("Diesel ₹/L") },
                        isError = !isPriceValid,
                        keyboardOptions = decimalKeyboard,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = massText,
                        onValueChange = { massText = it },
                        label = { Text("Road mass kg") },
                        isError = !isMassValid,
                        keyboardOptions = decimalKeyboard,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                }
                PrimaryPillButton(
                    text = stringResource(R.string.action_save_calibration),
                    enabled = isPriceValid && isMassValid,
                    onClick = {
                        if (parsedPrice != null && parsedMass != null) {
                            onUpdatePriceAndMass(parsedPrice, parsedMass)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Data Card (Settings.dc.html + Sample GPS Trip)
        item {
            SectionCard("Data") {
                PrimaryPillButton(
                    text = stringResource(R.string.action_export_zip),
                    onClick = onExportZip,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = stringResource(R.string.action_import_jsonl),
                        onClick = onImportJsonl,
                        modifier = Modifier.weight(1f),
                    )
                    SecondarySquircleButton(
                        text = stringResource(R.string.action_import_db),
                        onClick = onImportPythonDb,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondarySquircleButton(
                        text = stringResource(R.string.action_sample_gps_trip),
                        onClick = onCreateSampleGpsTrip,
                        containerColor = BgCardAlt,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryPillButton(
                        text = stringResource(R.string.action_recompute_all),
                        onClick = onRecomputeAll,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    CarLogTheme {
        SettingsScreen(
            config = BrezzaConfig(),
            recorderStatus = RecorderStatus(),
            mapCacheSizeMb = 4.2,
            onToggleAutoConnect = {},
            onSelectContinuationWindowSeconds = {},
            onToggleGpsLogging = {},
            onSelectMapTileMode = {},
            onClearMapCache = {},
            onToggleUpiFillups = {},
            onUpdatePriceAndMass = { _, _ -> },
            onStartStopManual = {},
            onPairCompanion = {},
            onOpenBatterySettings = {},
            onOpenUpiNotificationAccess = {},
            onExportZip = {},
            onImportJsonl = {},
            onImportPythonDb = {},
            onCreateSampleGpsTrip = {},
            onRecomputeAll = {},
        )
    }
}
