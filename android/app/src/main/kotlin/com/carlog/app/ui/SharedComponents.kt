package com.carlog.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.OnAccentLavender
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import java.util.Locale

internal fun fmt(pattern: String, vararg args: Any?): String =
    String.format(Locale.getDefault(), pattern, *args)

val ExpressiveCardShape = RoundedCornerShape(28.dp)
val PrimaryPillShape = RoundedCornerShape(28.dp)
val SecondarySquircleShape = RoundedCornerShape(16.dp)

@Composable
fun ScreenHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineLarge,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    titleColor: Color = TextPrimary,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        shape = ExpressiveCardShape,
        colors = CardDefaults.cardColors(containerColor = BgCard),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = titleColor,
                )
                if (trailing != null) trailing()
            }
            content()
        }
    }
}

@Composable
fun ExpressiveCard(
    modifier: Modifier = Modifier,
    containerColor: Color = BgCard,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (onClick != null) {
        Card(
            onClick = onClick,
            shape = ExpressiveCardShape,
            colors = CardDefaults.cardColors(containerColor = containerColor),
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    } else {
        Card(
            shape = ExpressiveCardShape,
            colors = CardDefaults.cardColors(containerColor = containerColor),
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

@Composable
fun PrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = AccentLavender,
    contentColor: Color = OnAccentLavender,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = PrimaryPillShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = BgCardAlt.copy(alpha = 0.5f),
            disabledContentColor = TextMuted,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = modifier.heightIn(min = 52.dp),
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SecondarySquircleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = BgCardAlt,
    contentColor: Color = TextPrimary,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = SecondarySquircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = BgCardAlt.copy(alpha = 0.4f),
            disabledContentColor = TextMuted,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        modifier = modifier.heightIn(min = 52.dp),
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MetricGridCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = TextPrimary,
) {
    Column(
        modifier = modifier.padding(vertical = 4.dp, horizontal = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MetricRow(label: String, value: String, valueColor: Color = TextPrimary) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = TextMuted, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = valueColor)
    }
}

@Composable
fun KpiBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = TextPrimary,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun TagPill(
    text: String,
    color: Color = TextPrimary,
    containerColor: Color = BgCardAlt,
    borderColor: Color? = null,
) {
    val shape = RoundedCornerShape(20.dp)
    val base = Modifier
        .clip(shape)
        .background(containerColor)
    val mod = if (borderColor != null) {
        base.border(BorderStroke(1.5.dp, borderColor), shape)
    } else {
        base
    }
    Box(modifier = mod.padding(horizontal = 10.dp, vertical = 4.dp)) {
        Text(
            text = text,
            fontSize = 11.sp,
            color = color,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Material 3 Expressive wavy progress indicator matching the design mockups:
 * sinusoidal filled wave on the left, flat muted track on the right, and a terminal stop dot.
 */
@Composable
fun WavyProgressRow(
    label: String,
    trailing: String,
    fraction: Float,
    color: Color = AccentLavender,
    modifier: Modifier = Modifier,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = trailing,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp),
        ) {
            val cy = size.height / 2f
            val strokePx = 3.5.dp.toPx()
            val pad = strokePx
            val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
            val fillEndX = pad + usableW * clamped
            val gapPx = 6.dp.toPx()

            if (clamped > 0.015f) {
                val halfWave = 8.dp.toPx()
                val amp = 3.0.dp.toPx()
                val wavePath = Path()
                wavePath.moveTo(pad, cy)
                var x = pad
                var crestUp = true
                while (x < fillEndX) {
                    val nextX = minOf(x + halfWave, fillEndX)
                    val midX = (x + nextX) / 2f
                    val fracStep = (nextX - x) / halfWave
                    val ctrlY = if (crestUp) cy - amp * fracStep else cy + amp * fracStep
                    wavePath.quadraticTo(midX, ctrlY, nextX, cy)
                    x = nextX
                    crestUp = !crestUp
                }
                drawPath(
                    path = wavePath,
                    color = color,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }

            val trackStart = if (clamped > 0.015f) fillEndX + gapPx else pad
            if (trackStart < size.width - pad) {
                drawLine(
                    color = BgCardAlt,
                    start = Offset(trackStart, cy),
                    end = Offset(size.width - pad, cy),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }

            // Right-end stop dot matching the Expressive mockup bars
            drawCircle(
                color = color,
                radius = 2.2.dp.toPx(),
                center = Offset(size.width - pad, cy),
            )
        }
    }
}

@Composable
fun BarRow(label: String, fraction: Float, trailing: String, color: Color = AccentLavender) {
    WavyProgressRow(label = label, trailing = trailing, fraction = fraction, color = color)
}

/**
 * 270-degree open-bottom circular gauge matching Main.dc.html (RPM, BOOST bar, RAIL bar).
 */
@Composable
fun ArcGauge(
    value: Float,
    maxValue: Float,
    displayText: String,
    unitLabel: String,
    size: Dp = 154.dp,
    activeColor: Color = AccentAqua,
    contentDescriptionText: String = "$unitLabel $displayText",
) {
    val frac = if (maxValue > 0f) (value / maxValue).coerceIn(0f, 1f) else 0f
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .semantics { contentDescription = contentDescriptionText },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = (size.toPx() * 0.06f).coerceIn(7.dp.toPx(), 13.dp.toPx())
            val inset = stroke / 2f + 2.dp.toPx()
            val arcSize = Size(this.size.width - inset * 2f, this.size.height - inset * 2f)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = TextPrimary.copy(alpha = 0.14f),
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            if (frac > 0.005f) {
                drawArc(
                    color = activeColor,
                    startAngle = 135f,
                    sweepAngle = 270f * frac,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = displayText,
                fontSize = if (size >= 200.dp) 36.sp else 24.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
            )
        }
        Text(
            text = unitLabel,
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = if (size >= 200.dp) 22.dp else 12.dp),
        )
    }
}

/**
 * Smooth lavender cubic-Bezier area sparkline with glowing aqua highlight dot matching the
 * Avg mileage Bento tile on Home.
 */
@Composable
fun MileageAreaSparkline(
    values: List<Double>,
    modifier: Modifier = Modifier,
    strokeColor: Color = AccentLavender,
    highlightColor: Color = AccentAqua,
) {
    Canvas(modifier = modifier) {
        val pts = if (values.size >= 2) values else listOf(16.2, 17.5, 16.8, 19.4, 18.7, 19.1)
        val minV = pts.min()
        val maxV = pts.max()
        val span = (maxV - minV).coerceAtLeast(1.0)
        val topPad = 14.dp.toPx()
        val botPad = 10.dp.toPx()
        val usableH = (size.height - topPad - botPad).coerceAtLeast(4f)
        val stepX = size.width / (pts.size - 1).coerceAtLeast(1)

        val coords = pts.mapIndexed { idx, v ->
            val x = idx * stepX
            val norm = ((v - minV) / span).toFloat().coerceIn(0f, 1f)
            val y = topPad + usableH * (1f - norm)
            Offset(x, y)
        }

        val linePath = Path().apply {
            moveTo(coords.first().x, coords.first().y)
            for (i in 0 until coords.lastIndex) {
                val p0 = coords[i]
                val p1 = coords[i + 1]
                val midX = (p0.x + p1.x) / 2f
                cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
            }
        }
        val fillPath = Path().apply {
            addPath(linePath)
            lineTo(coords.last().x, size.height)
            lineTo(coords.first().x, size.height)
            close()
        }

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(strokeColor.copy(alpha = 0.36f), strokeColor.copy(alpha = 0.02f)),
                startY = topPad,
                endY = size.height,
            ),
        )
        drawPath(
            path = linePath,
            color = strokeColor,
            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        val peakIdx = pts.indices.maxByOrNull { pts[it] } ?: coords.lastIndex
        val dot = coords[peakIdx]
        drawCircle(color = highlightColor.copy(alpha = 0.28f), radius = 7.dp.toPx(), center = dot)
        drawCircle(color = highlightColor, radius = 3.5.dp.toPx(), center = dot)
    }
}

data class CapsuleBarItem(
    val label: String,
    val value: Double,
    val subtitle: String = "",
    val tripId: String? = null,
)

/**
 * Vertical rounded-capsule bar chart matching the Daily distance / Graph card from the mockups.
 */
@Composable
fun DailyDistanceCapsuleChart(
    items: List<CapsuleBarItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onSelectedClick: ((Int) -> Unit)? = null,
) {
    if (items.isEmpty()) return
    val maxVal = items.maxOf { it.value }.coerceAtLeast(1.0)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(150.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        items.forEachIndexed { idx, item ->
            val selected = idx == selectedIndex
            val frac = (item.value / maxVal).toFloat().coerceIn(0.08f, 1f)
            val barColor = if (selected) AccentAqua else AccentLavender
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        if (selected && onSelectedClick != null) {
                            onSelectedClick(idx)
                        } else {
                            onSelect(idx)
                        }
                    }
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .width(10.dp)
                            .fillMaxHeight(frac)
                            .clip(RoundedCornerShape(5.dp))
                            .background(barColor),
                    )
                }
                Text(
                    text = item.label,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    color = if (selected) AccentAqua else TextMuted,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

/**
 * Clean 15-trip Health trend polyline matching Health.dc.html.
 */
@Composable
fun HealthTrendPolyline(
    values: List<Double>,
    modifier: Modifier = Modifier,
    color: Color = AccentAqua,
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp),
    ) {
        if (values.size < 2) return@Canvas
        val minV = values.min()
        val maxV = values.max()
        val span = (maxV - minV).coerceAtLeast(1e-4)
        val pad = 4.dp.toPx()
        val usableH = (size.height - pad * 2f).coerceAtLeast(2f)
        val stepX = (size.width - pad * 2f) / (values.size - 1)
        val path = Path()
        values.forEachIndexed { idx, v ->
            val x = pad + idx * stepX
            val norm = ((v - minV) / span).toFloat().coerceIn(0f, 1f)
            val y = pad + usableH * (1f - norm)
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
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

fun formatClockDur(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) fmt("%d:%02d:%02d", h, m, s) else fmt("%02d:%02d", m, s)
}
