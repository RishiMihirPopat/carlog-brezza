package com.carlog.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.HealthMetricTrend
import com.carlog.model.MaintenanceStatusItem
import java.util.Locale

/**
 * Reusable LazyListScope items matching Health.dc.html (Alerts, 15-trip trend polylines,
 * Trouble codes, and wavy-bar Maintenance schedule).
 */
fun LazyListScope.healthTabItems(
    state: HealthUiState,
    onSelectServiceToLog: (MaintenanceStatusItem) -> Unit,
) {
    // Alerts Card matching Health.dc.html
    item(key = "health_alerts") {
        if (state.alerts.isEmpty()) {
            SectionCard(title = "Alerts", titleColor = StatusGreen) {
                Text(
                    text = "● ${stringResource(R.string.health_all_clear)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = StatusGreen,
                )
            }
        } else {
            SectionCard(title = "Alerts (${state.alerts.size})", titleColor = StatusRed) {
                for (a in state.alerts) {
                    Text(
                        text = "• [${a.severity.uppercase(Locale.US)}] ${a.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary,
                    )
                }
            }
        }
    }

    // 1.3 DDiS Health Metric Trend Cards with #7FD8DA polylines (Health.dc.html)
    if (state.trends.isEmpty()) {
        item(key = "health_trends_empty") {
            ExpressiveCard {
                Text("1.3 DDiS Baseline Trends", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    "Log 5+ OBD trips to build your Brezza's personal rolling baseline for boost, rail ripple, EGR flow, warm-up time, and battery cranking.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
        }
    } else {
        items(state.trends, key = { it.metric }) { trend ->
            HealthTrendCard(trend)
        }
    }

    // Trouble Codes Card matching Health.dc.html
    item(key = "health_dtcs") {
        val activeCount = state.dtcs.count { it.clearedAt == null }
        val histCount = state.dtcs.size - activeCount
        SectionCard("Trouble codes") {
            Text(
                text = "Active $activeCount · Historical $histCount",
                style = MaterialTheme.typography.bodyMedium,
                color = if (activeCount > 0) StatusRed else TextPrimary,
            )
            if (state.dtcs.isEmpty()) {
                Text(
                    text = stringResource(R.string.health_no_dtcs),
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusGreen,
                )
            } else {
                for (d in state.dtcs) {
                    Text(
                        text = "${d.code} · ${d.kind} · ${d.description}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                    )
                }
            }
        }
    }

    // Maintenance Card with wavy green/amber/red progress bars (Health.dc.html)
    item(key = "health_maintenance") {
        SectionCard("Maintenance") {
            Text(
                text = "Odometer ≈ ${state.estimatedOdoKm?.let { fmt("%.0f km", it) } ?: "set in Odo"}",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
            for (m in state.maintenance) {
                val col = when (m.status) {
                    "overdue" -> StatusRed
                    "due_soon" -> StatusAmber
                    "ok" -> StatusGreen
                    else -> AccentAqua
                }
                val trailing = listOfNotNull(
                    m.kmRemaining?.let { fmt("%+.0f km", it) },
                    m.daysRemaining?.let { fmt("%+d days", it) },
                ).joinToString(" · ").ifEmpty { "Tap to log" }

                val frac = when {
                    m.intervalKm != null && m.intervalKm!! > 0.0 && m.kmRemaining != null ->
                        (m.kmRemaining!! / m.intervalKm!!).toFloat().coerceIn(0.06f, 1f)
                    m.intervalDays != null && m.intervalDays!! > 0 && m.daysRemaining != null ->
                        (m.daysRemaining!!.toDouble() / m.intervalDays!!.toDouble()).toFloat().coerceIn(0.06f, 1f)
                    else -> 0.5f
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectServiceToLog(m) }
                        .padding(vertical = 4.dp),
                ) {
                    WavyProgressRow(
                        label = m.item,
                        trailing = trailing,
                        fraction = frac,
                        color = col,
                    )
                }
            }
            if (state.maintenance.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                val nextDue = state.maintenance.firstOrNull { it.status == "overdue" || it.status == "due_soon" }
                    ?: state.maintenance.first()
                PrimaryPillButton(
                    text = "${stringResource(R.string.action_log_done)}: ${nextDue.item.take(24)}",
                    onClick = { onSelectServiceToLog(nextDue) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun HealthTrendCard(trend: HealthMetricTrend) {
    val latestStr = fmt("%.2f", trend.latest)
    val sparkCd = stringResource(R.string.cd_sparkline, trend.label, latestStr, trend.unit)

    SectionCard(trend.label) {
        if (trend.baselineMedian != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricGridCell(
                    label = "Median · robust z",
                    value = fmt("%.2f · %+.1f", trend.baselineMedian, trend.robustZ ?: 0.0),
                    modifier = Modifier.weight(1.2f),
                )
                MetricGridCell(
                    label = "Latest",
                    value = "$latestStr ${trend.unit}",
                    valueColor = AccentAqua,
                    modifier = Modifier.weight(1f),
                )
            }
            if (trend.recentHistory.size >= 2) {
                HealthTrendPolyline(
                    values = trend.recentHistory,
                    color = AccentAqua,
                    modifier = Modifier.semantics { contentDescription = sparkCd },
                )
            }
        } else {
            Text(
                text = "Building baseline (${trend.count}/5) · Latest $latestStr ${trend.unit}",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
        }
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
            .background(BgCanvas)
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(10.dp))
            ScreenHeader(
                title = stringResource(R.string.health_title),
                subtitle = "Health & Service",
            )
        }
        healthTabItems(
            state = state,
            onSelectServiceToLog = { serviceToLog = it },
        )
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
internal fun LogServiceDialog(
    item: String,
    defaultKm: Double?,
    onDismiss: () -> Unit,
    onSave: (Double?) -> Unit,
) {
    var kmText by remember { mutableStateOf(defaultKm?.toInt()?.toString() ?: "") }
    val parsedKm = kmText.trim().toDoubleOrNull()
    val isValid = kmText.isBlank() || (parsedKm != null && parsedKm >= 0.0)

    AlertDialog(
        containerColor = BgCard,
        onDismissRequest = onDismiss,
        title = { Text("Log Service Done") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = kmText,
                    onValueChange = { kmText = it },
                    label = { Text("Odometer km when serviced") },
                    isError = !isValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(enabled = isValid, onClick = { onSave(parsedKm?.takeIf { it >= 0.0 }) }) {
                Text(stringResource(R.string.action_mark_done))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Preview(showBackground = true)
@Composable
private fun HealthScreenPreview() {
    CarLogTheme {
        HealthScreen(
            state = HealthUiState(
                trends = listOf(
                    HealthMetricTrend(
                        metric = "boost_at_load_kpa",
                        label = "Turbo boost @ 1800-2600 RPM load",
                        unit = "kPa",
                        count = 12,
                        latest = 102.0,
                        baselineMedian = 100.5,
                        robustZ = 0.4,
                        recentHistory = listOf(98.0, 100.0, 101.0, 99.5, 102.0),
                    ),
                ),
                maintenance = listOf(
                    MaintenanceStatusItem(
                        id = "1",
                        item = "Engine oil + oil filter",
                        intervalKm = 10000.0,
                        intervalDays = 365,
                        lastDoneKm = 55000.0,
                        lastDoneAtIso = "2026-06-01T00:00:00Z",
                        kmRemaining = 3760.0,
                        daysRemaining = 160,
                        status = "ok",
                    ),
                ),
                estimatedOdoKm = 61240.0,
            ),
            onLogService = { _, _ -> },
        )
    }
}
