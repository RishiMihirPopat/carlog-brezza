package com.carlog.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.carlog.analytics.SeriesMath
import com.carlog.app.ui.theme.AccentAqua
import com.carlog.app.ui.theme.AccentLavender
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.BgSlot
import com.carlog.app.ui.theme.OnAccentLavender
import com.carlog.app.ui.theme.StatusAmber
import com.carlog.app.ui.theme.StatusGreen
import com.carlog.app.ui.theme.StatusRed
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import com.carlog.model.RouteEventPin
import com.carlog.model.RoutePoint
import com.carlog.model.RoutePreviewPoint
import com.carlog.model.TripRoutePreview
import com.carlog.model.TripRouteTrace
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

enum class RouteColorMetric(val label: String) {
    ROUTE("Route"),
    SPEED("Speed"),
    MILEAGE("Mileage"),
    RPM("RPM"),
    BOOST("Boost"),
}

internal fun routePointColor(point: RoutePoint, metric: RouteColorMetric): Color = when (metric) {
    RouteColorMetric.ROUTE -> AccentAqua
    RouteColorMetric.SPEED -> when {
        point.speedKmh < 30.0 -> AccentLavender
        point.speedKmh < 65.0 -> AccentAqua
        point.speedKmh < 95.0 -> StatusGreen
        else -> StatusAmber
    }
    RouteColorMetric.MILEAGE -> when {
        point.isDfco -> AccentAqua
        point.instantKmPerL == null -> BgCardAlt
        point.instantKmPerL!! >= 18.0 -> StatusGreen
        point.instantKmPerL!! >= 12.0 -> AccentLavender
        point.instantKmPerL!! >= 8.0 -> StatusAmber
        else -> StatusRed
    }
    RouteColorMetric.RPM -> {
        val r = point.rpm ?: 0.0
        when {
            r < 1500.0 -> AccentLavender
            r <= 2650.0 -> StatusGreen
            r <= 3400.0 -> StatusAmber
            else -> StatusRed
        }
    }
    RouteColorMetric.BOOST -> {
        val b = point.boostBar ?: 0.0
        when {
            b <= 0.10 -> AccentLavender
            b <= 0.65 -> AccentAqua
            b <= 1.15 -> StatusGreen
            else -> StatusAmber
        }
    }
}

/**
 * Interactive OpenStreetMap + Offline Vector GPS Route Explorer card for TripDetailScreen.
 * Supports metric-based polyline coloring (Route / Speed / Mileage / RPM / Boost),
 * event pins, tap-to-inspect on the map, and a precision route scrubber with per-point telemetry.
 */
@Composable
fun TripRouteExplorerCard(
    trace: TripRouteTrace,
    mapTileMode: String,
    modifier: Modifier = Modifier,
) {
    if (trace.points.size < 2) return

    val availableMetrics = remember(trace.hasObdTelemetry) {
        if (trace.hasObdTelemetry) {
            listOf(
                RouteColorMetric.SPEED,
                RouteColorMetric.MILEAGE,
                RouteColorMetric.ROUTE,
                RouteColorMetric.RPM,
                RouteColorMetric.BOOST,
            )
        } else {
            listOf(RouteColorMetric.SPEED, RouteColorMetric.ROUTE)
        }
    }
    var selectedMetric by remember(trace.hasObdTelemetry) { mutableStateOf(RouteColorMetric.SPEED) }
    var selectedIdx by remember(trace.points.size) { mutableIntStateOf(0) }
    var useVectorFallback by remember(mapTileMode) { mutableStateOf(mapTileMode == "offline_vector") }
    var recenterNonce by remember { mutableIntStateOf(0) }

    val safeIdx = selectedIdx.coerceIn(0, trace.points.lastIndex)
    val pt = trace.points[safeIdx]
    val t0 = trace.points.first().tSec
    val relSec = (pt.tSec - t0).coerceAtLeast(0.0)
    val totalSec = (trace.points.last().tSec - t0).coerceAtLeast(1.0)
    val nearbyEvent = remember(safeIdx, trace.eventPins) {
        trace.eventPins.firstOrNull { abs(it.tStart - pt.tSec) <= 3.5 }
    }

    SectionCard(
        title = "GPS Route & Point Telemetry",
        modifier = modifier,
        trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (useVectorFallback) AccentLavender else BgCardAlt)
                        .clickable { useVectorFallback = !useVectorFallback }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (useVectorFallback) "Vector" else "OSM Map",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (useVectorFallback) OnAccentLavender else TextPrimary,
                    )
                }
            }
        },
    ) {
        // Metric color mode chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (metric in availableMetrics) {
                val active = metric == selectedMetric
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (active) AccentLavender else BgSlot)
                        .clickable { selectedMetric = metric }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = metric.label,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (active) OnAccentLavender else TextMuted,
                    )
                }
            }
        }

        // Interactive Map Surface (osmdroid street map or offline vector canvas)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(BgCanvas),
        ) {
            if (useVectorFallback) {
                OfflineVectorRouteCanvas(
                    trace = trace,
                    selectedIndex = safeIdx,
                    metric = selectedMetric,
                    recenterNonce = recenterNonce,
                    onSelectIndex = { selectedIdx = it },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                OsmdroidRouteMapView(
                    trace = trace,
                    selectedIndex = safeIdx,
                    metric = selectedMetric,
                    darkTiles = mapTileMode != "osm_light",
                    recenterNonce = recenterNonce,
                    onSelectIndex = { selectedIdx = it },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Top-left floating route badge
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(BgCard.copy(alpha = 0.88f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${trace.points.size} pts",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = AccentAqua,
                )
                if (trace.eventPins.isNotEmpty()) {
                    Text(
                        text = "· ${trace.eventPins.size} events",
                        fontSize = 11.sp,
                        color = StatusAmber,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Top-right re-center button
            IconButton(
                onClick = { recenterNonce++ },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(BgCard.copy(alpha = 0.88f)),
            ) {
                Icon(
                    imageVector = Icons.Default.MyLocation,
                    contentDescription = "Re-center route",
                    tint = TextPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Compact color legend for active metric
        RouteMetricLegend(metric = selectedMetric)

        // Route scrubber slider
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${formatClockDur(relSec)} / ${formatClockDur(totalSec)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AccentAqua,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = fmt("%.2f km · Tap map or scrub", pt.cumDistanceKm),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                )
            }
            Slider(
                value = safeIdx.toFloat(),
                onValueChange = { selectedIdx = it.roundToInt().coerceIn(0, trace.points.lastIndex) },
                valueRange = 0f..trace.points.lastIndex.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = AccentAqua,
                    activeTrackColor = AccentLavender,
                    inactiveTrackColor = BgCardAlt,
                ),
            )
        }

        // Selected-point telemetry readout panel
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BgSlot)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (nearbyEvent != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TagPill(text = nearbyEvent.label.uppercase(java.util.Locale.US), color = StatusAmber)
                    Text(
                        text = fmt("at %s (sev %.1f)", formatClockDur(nearbyEvent.tStart - t0), nearbyEvent.severity),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted,
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricGridCell(
                    label = "Speed",
                    value = fmt("%.0f km/h", pt.speedKmh),
                    valueColor = AccentAqua,
                    modifier = Modifier.weight(1f),
                )
                MetricGridCell(
                    label = "Instant km/L",
                    value = when {
                        pt.isDfco -> "∞ DFCO"
                        pt.instantKmPerL != null -> fmt("%.1f", pt.instantKmPerL)
                        else -> "—"
                    },
                    valueColor = if (pt.isDfco) StatusGreen else TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                MetricGridCell(
                    label = "Trip Avg",
                    value = pt.runningAvgKmPerL?.let { fmt("%.1f", it) } ?: "—",
                    modifier = Modifier.weight(1f),
                )
            }

            if (trace.hasObdTelemetry) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricGridCell(
                        label = "Gear · RPM",
                        value = "${pt.gear?.takeIf { it > 0 }?.let { "G$it" } ?: "N"} · ${pt.rpm?.roundToInt() ?: 0}",
                        modifier = Modifier.weight(1f),
                    )
                    MetricGridCell(
                        label = "Load · Boost",
                        value = "${pt.engineLoadPct?.roundToInt() ?: 0}% · ${pt.boostBar?.let { fmt("%.2f", it) } ?: "—"}b",
                        modifier = Modifier.weight(1f),
                    )
                    MetricGridCell(
                        label = "Fuel · Alt",
                        value = "${pt.fuelRateLph?.let { fmt("%.1f", it) } ?: "—"}L/h · ${pt.altitudeM?.roundToInt() ?: 0}m",
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricGridCell(
                        label = "Elevation",
                        value = pt.altitudeM?.let { fmt("%.0f m", it) } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    MetricGridCell(
                        label = "Coordinates",
                        value = fmt("%.4f, %.4f", pt.lat, pt.lon),
                        modifier = Modifier.weight(1.6f),
                    )
                }
            }
        }
    }
}

@Composable
private fun RouteMetricLegend(metric: RouteColorMetric) {
    val stops: List<Pair<Color, String>> = when (metric) {
        RouteColorMetric.ROUTE -> listOf(AccentAqua to "GPS Track", StatusGreen to "Start", StatusRed to "End")
        RouteColorMetric.SPEED -> listOf(AccentLavender to "<30", AccentAqua to "30–65", StatusGreen to "65–95", StatusAmber to "95+ km/h")
        RouteColorMetric.MILEAGE -> listOf(StatusRed to "<8", StatusAmber to "8–12", AccentLavender to "12–18", StatusGreen to "18+", AccentAqua to "DFCO ∞")
        RouteColorMetric.RPM -> listOf(AccentLavender to "<1.5k", StatusGreen to "1.5–2.6k", StatusAmber to "2.6–3.4k", StatusRed to "3.4k+")
        RouteColorMetric.BOOST -> listOf(AccentLavender to "≤0.1", AccentAqua to "0.1–0.6", StatusGreen to "0.6–1.1", StatusAmber to "1.1+ bar")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((color, text) in stops) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(color),
                )
                Text(text, style = MaterialTheme.typography.labelSmall, color = TextMuted)
            }
        }
    }
}

@Composable
private fun OsmdroidRouteMapView(
    trace: TripRouteTrace,
    selectedIndex: Int,
    metric: RouteColorMetric,
    darkTiles: Boolean,
    recenterNonce: Int,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val startIcon = remember(context) { createCircleMarkerDrawable(context, StatusGreen.toArgb(), BgCanvas.toArgb(), 14) }
    val endIcon = remember(context) { createCircleMarkerDrawable(context, StatusRed.toArgb(), BgCanvas.toArgb(), 14) }
    val eventIcon = remember(context) { createCircleMarkerDrawable(context, StatusAmber.toArgb(), BgCanvas.toArgb(), 11) }
    val activeIcon = remember(context) { createCircleMarkerDrawable(context, AccentAqua.toArgb(), AccentLavender.toArgb(), 20) }
    val darkFilter = remember { buildDarkMonochromeTileFilter() }

    val mapView = remember(context) {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            isTilesScaledToDpi = true
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            minZoomLevel = 4.0
            maxZoomLevel = 19.5
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        mapView.onResume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onDetach()
        }
    }

    val routeIdentity = remember(trace.points) {
        (trace.points.firstOrNull()?.tSec ?: 0.0) to trace.points.size
    }
    var lastFittedKey by remember { mutableStateOf<Pair<Pair<Double, Int>, Int>?>(null) }
    var lastOverlayKey by remember { mutableStateOf<Triple<Pair<Double, Int>, RouteColorMetric, Int>?>(null) }
    val activeMarkerHolder = remember { mutableStateOf<Marker?>(null) }

    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = { mv ->
            mv.overlayManager.tilesOverlay.setColorFilter(if (darkTiles) darkFilter else null)

            val overlayKey = Triple(routeIdentity, metric, trace.eventPins.size)
            if (lastOverlayKey != overlayKey) {
                lastOverlayKey = overlayKey
                mv.overlays.clear()

                // Tap-to-snap listener
                mv.overlays.add(
                    MapEventsOverlay(
                        object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                                val nearest = findNearestRouteIndex(trace.points, p.latitude, p.longitude)
                                if (nearest >= 0) onSelectIndex(nearest)
                                return true
                            }

                            override fun longPressHelper(p: GeoPoint): Boolean = false
                        }
                    )
                )

                // Group consecutive points by color bucket for high-FPS rendering,
                // breaking segments across parked leg jumps (> 30 s and > 150 m).
                val pts = trace.points
                var segStart = 0
                while (segStart < pts.lastIndex) {
                    val gapAtStart = (pts[segStart + 1].tSec - pts[segStart].tSec) > 30.0 &&
                        SeriesMath.haversineKm(pts[segStart].lat, pts[segStart].lon, pts[segStart + 1].lat, pts[segStart + 1].lon) > 0.15
                    if (gapAtStart) {
                        segStart++
                        continue
                    }
                    val c = routePointColor(pts[segStart], metric)
                    val geoChunk = ArrayList<GeoPoint>()
                    geoChunk.add(GeoPoint(pts[segStart].lat, pts[segStart].lon))
                    var segEnd = segStart + 1
                    while (segEnd < pts.size) {
                        geoChunk.add(GeoPoint(pts[segEnd].lat, pts[segEnd].lon))
                        if (segEnd < pts.lastIndex) {
                            val nextGap = (pts[segEnd + 1].tSec - pts[segEnd].tSec) > 30.0 &&
                                SeriesMath.haversineKm(pts[segEnd].lat, pts[segEnd].lon, pts[segEnd + 1].lat, pts[segEnd + 1].lon) > 0.15
                            if (nextGap || routePointColor(pts[segEnd], metric) != c) {
                                break
                            }
                        }
                        segEnd++
                    }
                    val poly = Polyline(mv).apply {
                        setPoints(geoChunk)
                        outlinePaint.color = c.toArgb()
                        outlinePaint.strokeWidth = 11f
                        outlinePaint.strokeCap = Paint.Cap.ROUND
                        outlinePaint.strokeJoin = Paint.Join.ROUND
                    }
                    mv.overlays.add(poly)
                    segStart = segEnd
                }

                // Event markers
                for (pin in trace.eventPins.take(40)) {
                    mv.overlays.add(
                        Marker(mv).apply {
                            position = GeoPoint(pin.lat, pin.lon)
                            icon = eventIcon
                            title = pin.label
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        }
                    )
                }

                // Start & End markers
                mv.overlays.add(
                    Marker(mv).apply {
                        position = GeoPoint(pts.first().lat, pts.first().lon)
                        icon = startIcon
                        title = "Start"
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    }
                )
                mv.overlays.add(
                    Marker(mv).apply {
                        position = GeoPoint(pts.last().lat, pts.last().lon)
                        icon = endIcon
                        title = "Finish"
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    }
                )

                // Active scrubbed point marker
                val activeMarker = Marker(mv).apply {
                    position = GeoPoint(pts[selectedIndex].lat, pts[selectedIndex].lon)
                    icon = activeIcon
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    setInfoWindow(null)
                }
                mv.overlays.add(activeMarker)
                activeMarkerHolder.value = activeMarker
            }

            // Update scrubbed point position without rebuilding overlays
            val curPt = trace.points[selectedIndex.coerceIn(0, trace.points.lastIndex)]
            activeMarkerHolder.value?.position = GeoPoint(curPt.lat, curPt.lon)

            val fitKey = routeIdentity to recenterNonce
            if (lastFittedKey != fitKey) {
                lastFittedKey = fitKey
                val padLat = maxOf(0.0025, (trace.maxLat - trace.minLat) * 0.16)
                val padLon = maxOf(0.0025, (trace.maxLon - trace.minLon) * 0.16)
                val box = BoundingBox(
                    (trace.maxLat + padLat).coerceAtMost(85.0),
                    (trace.maxLon + padLon).coerceAtMost(180.0),
                    (trace.minLat - padLat).coerceAtLeast(-85.0),
                    (trace.minLon - padLon).coerceAtLeast(-180.0),
                )
                mv.post {
                    runCatching { mv.zoomToBoundingBox(box, false, 48) }
                }
            }
            mv.invalidate()
        },
    )
}

/**
 * Pure Compose zero-network dark vector route canvas with stylized dark street grid,
 * pinch-zoom/pan, and tap-to-inspect fallback.
 */
@Composable
fun OfflineVectorRouteCanvas(
    trace: TripRouteTrace,
    selectedIndex: Int,
    metric: RouteColorMetric,
    recenterNonce: Int,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var scale by remember(recenterNonce) { mutableFloatStateOf(1f) }
    var pan by remember(recenterNonce) { mutableStateOf(Offset.Zero) }
    var lastSize by remember { mutableStateOf(androidx.compose.ui.geometry.Size(1f, 1f)) }

    val minLat = trace.minLat
    val maxLat = trace.maxLat
    val minLon = trace.minLon
    val maxLon = trace.maxLon
    val latSpan = (maxLat - minLat).coerceAtLeast(0.001)
    val lonSpan = (maxLon - minLon).coerceAtLeast(0.001)

    fun project(lat: Double, lon: Double, w: Float, h: Float): Offset {
        val pad = 34f
        val availW = (w - pad * 2f).coerceAtLeast(1f)
        val availH = (h - pad * 2f).coerceAtLeast(1f)
        val nx = ((lon - minLon) / lonSpan).toFloat()
        val ny = 1f - ((lat - minLat) / latSpan).toFloat()
        val baseX = pad + nx * availW
        val baseY = pad + ny * availH
        val cx = w / 2f
        val cy = h / 2f
        return Offset(
            x = cx + (baseX - cx) * scale + pan.x,
            y = cy + (baseY - cy) * scale + pan.y,
        )
    }

    Canvas(
        modifier = modifier
            .background(Color(0xFF16171D))
            .pointerInput(recenterNonce) {
                detectTransformGestures { _, panChange, zoom, _ ->
                    scale = (scale * zoom).coerceIn(0.8f, 6f)
                    pan += panChange
                }
            }
            .pointerInput(trace.points, scale, pan) {
                detectTapGestures { tap ->
                    var bestIdx = -1
                    var bestDist = Float.MAX_VALUE
                    trace.points.forEachIndexed { idx, p ->
                        val o = project(p.lat, p.lon, lastSize.width, lastSize.height)
                        val d = hypot(o.x - tap.x, o.y - tap.y)
                        if (d < bestDist) {
                            bestDist = d
                            bestIdx = idx
                        }
                    }
                    if (bestIdx >= 0) onSelectIndex(bestIdx)
                }
            },
    ) {
        lastSize = size
        // Subtle stylized architectural grid matching the dark map reference
        val gridColor = BgCardAlt.copy(alpha = 0.28f)
        val step = 42.dp.toPx()
        var gx = 0f
        while (gx < size.width) {
            drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1.dp.toPx())
            gx += step
        }
        var gy = 0f
        while (gy < size.height) {
            drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1.dp.toPx())
            gy += step
        }

        val pts = trace.points
        if (pts.size < 2) return@Canvas

        // Soft outer glow pass (lift pen across parked leg jumps > 30 s and > 150 m)
        val glowPath = Path()
        pts.forEachIndexed { idx, p ->
            val o = project(p.lat, p.lon, size.width, size.height)
            val isGap = idx > 0 &&
                (p.tSec - pts[idx - 1].tSec) > 30.0 &&
                SeriesMath.haversineKm(pts[idx - 1].lat, pts[idx - 1].lon, p.lat, p.lon) > 0.15
            if (idx == 0 || isGap) glowPath.moveTo(o.x, o.y) else glowPath.lineTo(o.x, o.y)
        }
        drawPath(
            path = glowPath,
            color = AccentAqua.copy(alpha = 0.16f),
            style = Stroke(width = 11.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Color-coded route segments
        for (i in 0 until pts.lastIndex) {
            val isGap = (pts[i + 1].tSec - pts[i].tSec) > 30.0 &&
                SeriesMath.haversineKm(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon) > 0.15
            if (isGap) continue
            val a = project(pts[i].lat, pts[i].lon, size.width, size.height)
            val b = project(pts[i + 1].lat, pts[i + 1].lon, size.width, size.height)
            drawLine(
                color = routePointColor(pts[i], metric),
                start = a,
                end = b,
                strokeWidth = 4.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        // Event pins
        for (pin in trace.eventPins) {
            val o = project(pin.lat, pin.lon, size.width, size.height)
            drawCircle(StatusAmber, radius = 4.5.dp.toPx(), center = o)
        }

        // Start & End markers
        val startO = project(pts.first().lat, pts.first().lon, size.width, size.height)
        val endO = project(pts.last().lat, pts.last().lon, size.width, size.height)
        drawCircle(StatusGreen, radius = 6.dp.toPx(), center = startO)
        drawCircle(StatusRed, radius = 6.dp.toPx(), center = endO)

        // Active scrubbed point marker
        val cur = pts[selectedIndex.coerceIn(0, pts.lastIndex)]
        val curO = project(cur.lat, cur.lon, size.width, size.height)
        drawCircle(AccentLavender.copy(alpha = 0.35f), radius = 14.dp.toPx(), center = curO)
        drawCircle(AccentAqua, radius = 7.dp.toPx(), center = curO)
        drawCircle(BgCanvas, radius = 2.5.dp.toPx(), center = curO)
    }
}

/**
 * Lightweight Compose Canvas route thumbnail styled after the dark street-map Bento card in Main.dc.html:
 * dark charcoal street grid (#444559), glowing aqua GPS curve (#7FD8DA), and lavender directional chevron (#BEC2FF).
 */
@Composable
fun RoutePreviewThumbnail(
    points: List<RoutePreviewPoint>,
    modifier: Modifier = Modifier,
    minLat: Double? = null,
    maxLat: Double? = null,
    minLon: Double? = null,
    maxLon: Double? = null,
) {
    Canvas(modifier = modifier) {
        val roadColor = BgCardAlt.copy(alpha = 0.55f)
        val w = size.width
        val h = size.height

        // Stylized diagonal dark street backdrop matching Main.dc.html
        drawLine(roadColor, Offset(0f, h * 0.22f), Offset(w, h * 0.62f), strokeWidth = 2.5.dp.toPx())
        drawLine(roadColor, Offset(w * 0.14f, h), Offset(w * 0.62f, 0f), strokeWidth = 2.5.dp.toPx())
        drawLine(roadColor, Offset(0f, h * 0.78f), Offset(w, h * 0.18f), strokeWidth = 2.5.dp.toPx())
        drawLine(roadColor, Offset(w * 0.72f, h), Offset(w * 0.88f, 0f), strokeWidth = 2.5.dp.toPx())

        if (points.size < 2) {
            // Clean placeholder route curve when no GPS trip exists yet
            val demoPath = Path().apply {
                moveTo(w * 0.50f, h * 0.86f)
                quadraticTo(w * 0.56f, h * 0.48f, w * 0.34f, h * 0.12f)
            }
            drawPath(
                path = demoPath,
                color = AccentAqua.copy(alpha = 0.22f),
                style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
            )
            drawPath(
                path = demoPath,
                color = AccentAqua.copy(alpha = 0.65f),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
            )
            drawDirectionArrow(
                tip = Offset(w * 0.50f, h * 0.76f),
                angleRad = -1.52f,
                color = AccentLavender,
                sizePx = 11.dp.toPx(),
            )
            return@Canvas
        }

        val loLat = minLat ?: points.minOf { it.lat }
        val hiLat = maxLat ?: points.maxOf { it.lat }
        val loLon = minLon ?: points.minOf { it.lon }
        val hiLon = maxLon ?: points.maxOf { it.lon }
        val latSpan = (hiLat - loLat).coerceAtLeast(0.0005)
        val lonSpan = (hiLon - loLon).coerceAtLeast(0.0005)

        val padX = 14.dp.toPx()
        val padY = 12.dp.toPx()
        val availW = (w - padX * 2f).coerceAtLeast(1f)
        val availH = (h - padY * 2f).coerceAtLeast(1f)

        val projected = points.map { p ->
            val nx = ((p.lon - loLon) / lonSpan).toFloat()
            val ny = 1f - ((p.lat - loLat) / latSpan).toFloat()
            Offset(padX + nx * availW, padY + ny * availH)
        }

        val routePath = Path().apply {
            moveTo(projected.first().x, projected.first().y)
            for (i in 1 until projected.size) {
                lineTo(projected[i].x, projected[i].y)
            }
        }
        drawPath(
            path = routePath,
            color = AccentAqua.copy(alpha = 0.25f),
            style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawPath(
            path = routePath,
            color = AccentAqua,
            style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Start dot + directional lavender chevron at the end of the route
        drawCircle(StatusGreen, radius = 3.5.dp.toPx(), center = projected.first())
        val endPt = projected.last()
        val prevPt = projected[projected.lastIndex - 1]
        val heading = atan2(endPt.y - prevPt.y, endPt.x - prevPt.x)
        drawDirectionArrow(
            tip = endPt,
            angleRad = heading,
            color = AccentLavender,
            sizePx = 10.dp.toPx(),
        )
    }
}

@Composable
fun RoutePreviewThumbnail(
    preview: TripRoutePreview?,
    modifier: Modifier = Modifier,
) {
    RoutePreviewThumbnail(
        points = preview?.points.orEmpty(),
        modifier = modifier,
        minLat = preview?.minLat,
        maxLat = preview?.maxLat,
        minLon = preview?.minLon,
        maxLon = preview?.maxLon,
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDirectionArrow(
    tip: Offset,
    angleRad: Float,
    color: Color,
    sizePx: Float,
) {
    val cosA = cos(angleRad)
    val sinA = sin(angleRad)
    fun rot(dx: Float, dy: Float): Offset = Offset(
        tip.x + dx * cosA - dy * sinA,
        tip.y + dx * sinA + dy * cosA,
    )
    val pTip = rot(sizePx * 0.55f, 0f)
    val pLeft = rot(-sizePx * 0.55f, -sizePx * 0.48f)
    val pNotch = rot(-sizePx * 0.22f, 0f)
    val pRight = rot(-sizePx * 0.55f, sizePx * 0.48f)
    val arrow = Path().apply {
        moveTo(pTip.x, pTip.y)
        lineTo(pLeft.x, pLeft.y)
        lineTo(pNotch.x, pNotch.y)
        lineTo(pRight.x, pRight.y)
        close()
    }
    drawPath(arrow, color = color)
}

private fun findNearestRouteIndex(points: List<RoutePoint>, lat: Double, lon: Double): Int {
    if (points.isEmpty()) return -1
    var bestIdx = 0
    var bestD2 = Double.MAX_VALUE
    for (i in points.indices) {
        val dLat = points[i].lat - lat
        val dLon = points[i].lon - lon
        val d2 = dLat * dLat + dLon * dLon
        if (d2 < bestD2) {
            bestD2 = d2
            bestIdx = i
        }
    }
    return bestIdx
}

private fun buildDarkMonochromeTileFilter(): ColorMatrixColorFilter {
    // Invert & desaturate OSM tiles to deep charcoal (#16181F) so the aqua/lavender route pops cleanly
    val invert = ColorMatrix(
        floatArrayOf(
            -0.88f, 0f, 0f, 0f, 232f,
            0f, -0.88f, 0f, 0f, 234f,
            0f, 0f, -0.86f, 0f, 240f,
            0f, 0f, 0f, 1f, 0f,
        )
    )
    val desat = ColorMatrix().apply { setSaturation(0.15f) }
    invert.postConcat(desat)
    return ColorMatrixColorFilter(invert)
}

private fun createCircleMarkerDrawable(
    context: Context,
    fillArgb: Int,
    ringArgb: Int,
    diameterDp: Int,
): BitmapDrawable {
    val density = context.resources.displayMetrics.density
    val px = (diameterDp * density).roundToInt().coerceAtLeast(16)
    val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    val cx = px / 2f
    val cy = px / 2f
    val r = px * 0.44f
    val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ringArgb }
    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillArgb }
    canvas.drawCircle(cx, cy, r, ringPaint)
    canvas.drawCircle(cx, cy, r * 0.68f, fillPaint)
    return BitmapDrawable(context.resources, bmp)
}
