package com.carlog.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.R
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.OnAccentLavender
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.model.BrezzaConfig
import com.carlog.model.MaintenanceStatusItem

/**
 * Unified 3rd tab combining compact Car Vitals header + 2-way segmented switcher between
 * Mileage & Fill-Ups and 1.3 DDiS Health & Service.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthAndMileageScreen(
    mileageState: MileageUiState,
    healthState: HealthUiState,
    config: BrezzaConfig,
    selectedSubTab: Int,
    onSelectSubTab: (Int) -> Unit,
    onAddFillup: (Double?, Double?, Double?, Double?, Boolean) -> Unit,
    onConfirmPending: (String, Boolean) -> Unit,
    onDeleteFillup: (String) -> Unit,
    onUpdateOdo: (Double) -> Unit,
    onLogService: (String, Double?) -> Unit,
) {
    var showFillupDialog by remember { mutableStateOf(false) }
    var showOdoDialog by remember { mutableStateOf(false) }
    var serviceToLog by remember { mutableStateOf<MaintenanceStatusItem?>(null) }

    val alertCount = healthState.alerts.size
    val overdueCount = healthState.maintenance.count { it.status == "overdue" }
    val healthStatusText = when {
        alertCount > 0 -> "$alertCount Alert${if (alertCount == 1) "" else "s"}"
        overdueCount > 0 -> "$overdueCount Due"
        else -> "All Clear"
    }
    val healthStatusColor = when {
        alertCount > 0 -> StatusRed
        overdueCount > 0 -> StatusAmber
        else -> StatusGreen
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "insights_header") {
            Spacer(Modifier.height(10.dp))
            ScreenHeader(
                title = stringResource(R.string.insights_title),
                subtitle = if (selectedSubTab == 0) "Diesel fill-ups & mileage" else "1.3 DDiS diagnostics & service",
            )
        }

        // Unified compact vitals header card
        item(key = "insights_vitals_strip") {
            ExpressiveCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricGridCell(
                        label = "True km/L",
                        value = (mileageState.trueKmPerL ?: mileageState.estOverallKmPerL)?.let { fmt("%.1f", it) } ?: "—",
                        valueColor = AccentAqua,
                        modifier = Modifier.weight(1f),
                    )
                    MetricGridCell(
                        label = "Est. Odometer",
                        value = (mileageState.estimatedOdoKm ?: healthState.estimatedOdoKm)?.let { fmt("%.0f km", it) } ?: "Set odo",
                        modifier = Modifier.weight(1.2f),
                    )
                    MetricGridCell(
                        label = "Health",
                        value = healthStatusText,
                        valueColor = healthStatusColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 2-way Material 3 Segmented Switcher
        item(key = "insights_switcher") {
            val options = listOf("Mileage & Fill-Ups", "Health & Service")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                options.forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = selectedSubTab == idx,
                        onClick = { onSelectSubTab(idx) },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = options.size),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = AccentLavender,
                            activeContentColor = OnAccentLavender,
                            inactiveContainerColor = BgCard,
                            inactiveContentColor = TextMuted,
                            activeBorderColor = AccentLavender,
                            inactiveBorderColor = BgCardAlt,
                        ),
                    ) {
                        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (selectedSubTab == 0) {
            mileageTabItems(
                state = mileageState,
                config = config,
                onRequestAddFillup = { showFillupDialog = true },
                onRequestOdo = { showOdoDialog = true },
                onConfirmPending = onConfirmPending,
                onDeleteFillup = onDeleteFillup,
            )
        } else {
            healthTabItems(
                state = healthState,
                onSelectServiceToLog = { serviceToLog = it },
            )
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
            currentOdo = mileageState.estimatedOdoKm ?: healthState.estimatedOdoKm,
            onDismiss = { showOdoDialog = false },
            onSave = { km ->
                onUpdateOdo(km)
                showOdoDialog = false
            },
        )
    }

    serviceToLog?.let { item ->
        LogServiceDialog(
            item = item.item,
            defaultKm = healthState.estimatedOdoKm ?: mileageState.estimatedOdoKm,
            onDismiss = { serviceToLog = null },
            onSave = { km ->
                onLogService(item.item, km)
                serviceToLog = null
            },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun HealthAndMileagePreview() {
    CarLogTheme {
        HealthAndMileageScreen(
            mileageState = MileageUiState(trueKmPerL = 19.4, estimatedOdoKm = 61240.0),
            healthState = HealthUiState(estimatedOdoKm = 61240.0),
            config = BrezzaConfig(),
            selectedSubTab = 0,
            onSelectSubTab = {},
            onAddFillup = { _, _, _, _, _ -> },
            onConfirmPending = { _, _ -> },
            onDeleteFillup = {},
            onUpdateOdo = {},
            onLogService = { _, _ -> },
        )
    }
}
