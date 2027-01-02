package com.carlog.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carlog.analytics.DdisHealthAndDriftAnalyzer
import com.carlog.analytics.DieselFuelAndAirAnalyzer
import com.carlog.analytics.LiveTelemetryAccumulator
import com.carlog.analytics.LiveTelemetrySnapshot
import com.carlog.app.CarLogApp
import com.carlog.app.data.DtcLogEntity
import com.carlog.app.data.EventEntity
import com.carlog.app.data.FillupEntity
import com.carlog.app.data.TripEntity
import com.carlog.app.data.toModel
import com.carlog.app.service.DriveSessionForegroundService
import com.carlog.app.service.RecorderStatus
import com.carlog.model.BrezzaConfig
import com.carlog.model.FullTripStats
import com.carlog.model.HealthAlert
import com.carlog.model.HealthMetricTrend
import com.carlog.model.MaintenanceStatusItem
import com.carlog.model.RoutePreviewPoint
import com.carlog.model.SamplePoint
import com.carlog.model.TripRouteTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

data class TripListMeta(
    val legCount: Int = 1,
    val pausedS: Double = 0.0,
)

data class HomeUiState(
    val latestTrip: TripEntity? = null,
    val latestStats: FullTripStats? = null,
    val recentTrips: List<TripEntity> = emptyList(),
    val tripMetaById: Map<String, TripListMeta> = emptyMap(),
    val mileageSparkline: List<Double> = emptyList(),
    val dailyBars: List<CapsuleBarItem> = emptyList(),
    val avgMileageKmPerL: Double? = null,
    val trueFillupKmPerL: Double? = null,
    val estimatedOdoKm: Double? = null,
    val latestCoolantC: Double? = null,
    val latestBatteryV: Double? = null,
    val totalDistanceKm: Double = 0.0,
    val totalFuelLitres: Double = 0.0,
    val totalCruiseKm: Double = 0.0,
    val avgEcoScore: Double? = null,
    val tripCount: Int = 0,
    val pendingFillups: List<FillupEntity> = emptyList(),
    val healthAlertCount: Int = 0,
    val overdueServiceCount: Int = 0,
)

data class HealthUiState(
    val trends: List<HealthMetricTrend> = emptyList(),
    val alerts: List<HealthAlert> = emptyList(),
    val dtcs: List<DtcLogEntity> = emptyList(),
    val maintenance: List<MaintenanceStatusItem> = emptyList(),
    val estimatedOdoKm: Double? = null,
)

data class MileageUiState(
    val fillups: List<FillupEntity> = emptyList(),
    val pendingFillups: List<FillupEntity> = emptyList(),
    val trueKmPerL: Double? = null,
    val trueCostPerKm: Double? = null,
    val estOverallKmPerL: Double? = null,
    val cityKmPerL: Double? = null,
    val highwayKmPerL: Double? = null,
    val estimatedOdoKm: Double? = null,
)

data class TripDetailUiState(
    val trip: TripEntity? = null,
    val stats: FullTripStats? = null,
    val events: List<EventEntity> = emptyList(),
    val routeTrace: TripRouteTrace? = null,
    val routeLoading: Boolean = true,
    val statsLoading: Boolean = true,
)

class CarLogViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as CarLogApp
    private val dao = app.database.dao()
    private val repo = app.repository

    val config: StateFlow<BrezzaConfig> = app.configStore.config
    val recorderStatus: StateFlow<RecorderStatus> = DriveSessionForegroundService.status

    private val _demoTelemetry = MutableStateFlow<LiveTelemetrySnapshot?>(null)
    private val _demoRoutePoints = MutableStateFlow<List<RoutePreviewPoint>>(emptyList())
    private var demoJob: Job? = null

    val liveTelemetry: StateFlow<LiveTelemetrySnapshot> = combine(
        DriveSessionForegroundService.liveTelemetry,
        _demoTelemetry,
        recorderStatus,
    ) { real, demo, rec ->
        if (rec.running && (real.isLiveObd || real.isLiveGpsOnly)) real else (demo ?: real)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LiveTelemetrySnapshot())

    val liveRoutePoints: StateFlow<List<RoutePreviewPoint>> = combine(
        DriveSessionForegroundService.liveRoutePoints,
        _demoRoutePoints,
        recorderStatus,
    ) { realPts, demoPts, rec ->
        if (rec.running && realPts.isNotEmpty()) realPts else demoPts
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isDemoRunning: StateFlow<Boolean> = _demoTelemetry
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _mapCacheSizeMb = MutableStateFlow(0.0)
    val mapCacheSizeMb: StateFlow<Double> = _mapCacheSizeMb.asStateFlow()

    init {
        refreshMapCacheSize()
    }

    private data class DemoStep(
        val rpm: Double,
        val speed: Double,
        val load: Double,
        val pedalD: Double,
        val mapKpa: Double,
        val railKpa: Double,
        val maf: Double,
        val egr: Double,
        val coolant: Double,
    )

    fun toggleDemoMode() {
        if (demoJob?.isActive == true) {
            demoJob?.cancel()
            demoJob = null
            _demoTelemetry.value = null
            _demoRoutePoints.value = emptyList()
            return
        }
        demoJob = viewModelScope.launch(Dispatchers.Default) {
            val acc = LiveTelemetryAccumulator(config = config.value)
            val ratios = listOf(8.5, 15.5, 23.8, 33.2, 42.5)
            val trail = ArrayDeque<RoutePreviewPoint>(240)
            var t = 0.0
            var gpsCount = 0
            // Smooth Hyderabad Necklace Road / Jubilee Hills scenic loop center
            val centerLat = 17.4310
            val centerLon = 78.4120
            while (isActive) {
                val phase = t % 48.0
                val step = when {
                    phase < 4.0 -> DemoStep(780.0, 0.0, 22.0, 14.9, 98.0, 29200.0, 5.4, 55.0, 52.0)
                    phase < 10.0 -> {
                        val r = 1350.0 + (phase - 4.0) * 210.0
                        DemoStep(r, ratios[0] * r / 1000.0, 62.0, 48.0, 145.0, 78000.0, 28.0, 12.0, 68.0)
                    }
                    phase < 16.0 -> {
                        val r = 1450.0 + (phase - 10.0) * 200.0
                        DemoStep(r, ratios[1] * r / 1000.0, 74.0, 62.0, 185.0, 118000.0, 42.0, 4.0, 79.0)
                    }
                    phase < 24.0 -> {
                        val r = 1600.0 + (phase - 16.0) * 145.0
                        DemoStep(r, ratios[2] * r / 1000.0, 82.0, 70.0, 212.0, 146000.0, 54.0, 0.0, 84.0)
                    }
                    phase < 31.0 -> {
                        val r = 1850.0 + (phase - 24.0) * 100.0
                        DemoStep(r, ratios[3] * r / 1000.0, 68.0, 55.0, 195.0, 124000.0, 46.0, 2.0, 85.0)
                    }
                    phase < 42.0 -> {
                        // ZDi+ Cruise Control at 88 km/h in 5th gear (pedal resting at 14.9%!)
                        val r = 2070.0
                        DemoStep(r, ratios[4] * r / 1000.0, 39.0, 14.9, 152.0, 76000.0, 31.0, 28.0, 86.0)
                    }
                    else -> {
                        // DFCO Engine-Braking Coasting in 4th gear
                        val r = 1950.0 - (phase - 42.0) * 120.0
                        DemoStep(r, ratios[3] * r / 1000.0, 0.0, 14.9, 102.0, 31000.0, 18.0, 40.0, 85.0)
                    }
                }
                val pts = listOf(
                    SamplePoint(t, "rpm", step.rpm),
                    SamplePoint(t, "speed_kmh", step.speed),
                    SamplePoint(t, "engine_load_pct", step.load),
                    SamplePoint(t, "pedal_pct", step.pedalD),
                    SamplePoint(t, "pedal_e_pct", step.pedalD / 2.0),
                    SamplePoint(t, "map_kpa", step.mapKpa),
                    SamplePoint(t, "baro_kpa", 97.0),
                    SamplePoint(t, "rail_pressure_kpa", step.railKpa),
                    SamplePoint(t, "maf_gps", step.maf),
                    SamplePoint(t, "egr_cmd_pct", step.egr),
                    SamplePoint(t, "coolant_c", step.coolant),
                    SamplePoint(t, "iat_c", 26.0),
                    SamplePoint(t, "battery_v", 14.2),
                    SamplePoint(t, "ecu_voltage_v", 14.48),
                )
                val angle = t * 0.065
                val lat = centerLat + 0.014 * sin(angle) + 0.004 * sin(angle * 2.0)
                val lon = centerLon + 0.018 * cos(angle)
                val snap = acc.update(pts, t, isLiveObd = false, isDemoMode = true)
                if ((t * 4.0).toInt() % 4 == 0) {
                    gpsCount++
                    if (trail.size >= 240) trail.removeFirst()
                    trail.addLast(
                        RoutePreviewPoint(
                            lat = lat,
                            lon = lon,
                            speedKmh = snap.speedKmh,
                            instantKmPerL = snap.instantKmPerL,
                        )
                    )
                    _demoRoutePoints.value = trail.toList()
                }
                _demoTelemetry.value = snap.copy(
                    gpsHasFix = true,
                    gpsAccuracyM = 4.2f,
                    gpsPointsCount = gpsCount,
                    gpsLat = lat,
                    gpsLon = lon,
                    altitudeM = 548.0 + 14.0 * sin(angle),
                )
                delay(250L)
                t += 0.25
            }
        }
    }

    val trips: StateFlow<List<TripEntity>> = dao.observeTripsDesc()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    val mileageState: StateFlow<MileageUiState> = combine(
        dao.observeFillupsDesc(),
        dao.observeTripsDesc(),
        dao.observeOdometerReadingsDesc(),
    ) { fillupsDesc, tripsDesc, _ ->
        val confirmedAsc = fillupsDesc.filter { it.status == "confirmed" }.reversed().map { it.toModel() }
        val (trueKml, trueCpk) = DieselFuelAndAirAnalyzer.summarizeFillupMileage(confirmedAsc)
        val obdTrips = tripsDesc.filter { it.fuelMethod != "gps_only_no_obd" }
        val totDist = obdTrips.sumOf { it.distanceKm ?: 0.0 }
        val totFuel = obdTrips.sumOf { it.fuelLEst ?: 0.0 }
        val cityDist = obdTrips.filter { it.driveType == "city" }.sumOf { it.distanceKm ?: 0.0 }
        val cityFuel = obdTrips.filter { it.driveType == "city" }.sumOf { it.fuelLEst ?: 0.0 }
        val hwyDist = obdTrips.filter { it.driveType == "highway" }.sumOf { it.distanceKm ?: 0.0 }
        val hwyFuel = obdTrips.filter { it.driveType == "highway" }.sumOf { it.fuelLEst ?: 0.0 }
        val odo = repo.estimateCurrentOdometerKm()

        MileageUiState(
            fillups = fillupsDesc,
            pendingFillups = fillupsDesc.filter { it.status == "pending" },
            trueKmPerL = trueKml,
            trueCostPerKm = trueCpk,
            estOverallKmPerL = if (totFuel >= 0.05) totDist / totFuel else null,
            cityKmPerL = if (cityFuel >= 0.05) cityDist / cityFuel else null,
            highwayKmPerL = if (hwyFuel >= 0.05) hwyDist / hwyFuel else null,
            estimatedOdoKm = odo,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MileageUiState())

    val healthState: StateFlow<HealthUiState> = combine(
        dao.observeHealthSnapshotsAsc(),
        dao.observeDtcs(),
        dao.observeMaintenance(),
        dao.observeOdometerReadingsDesc(),
        config,
    ) { snaps, dtcs, maint, _, cfg ->
        val (trends, alerts) = DdisHealthAndDriftAnalyzer.evaluateHealthTrends(
            chronologicalSnapshots = snaps.map { it.metric to it.value },
            cfg = cfg.health,
        )
        val odo = repo.estimateCurrentOdometerKm()
        val evaluatedMaint = DdisHealthAndDriftAnalyzer.evaluateMaintenance(
            rawItems = maint.map { it.toModel() },
            currentOdoKm = odo,
        )
        HealthUiState(
            trends = trends,
            alerts = alerts,
            dtcs = dtcs,
            maintenance = evaluatedMaint,
            estimatedOdoKm = odo,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HealthUiState())

    val homeState: StateFlow<HomeUiState> = combine(
        dao.observeTripsDesc(),
        dao.observeAllTripStats(),
        mileageState,
        healthState,
    ) { tripsDesc, allStatsRows, mileage, health ->
        val latest = tripsDesc.firstOrNull()
        val statsById = allStatsRows.associateBy { it.tripId }
        val parsedStatsById = allStatsRows.associate { it.tripId to repo.parseStats(it.statsJson) }
        val latestStats = latest?.let { parsedStatsById[it.id] }
        val tripMetaById = parsedStatsById.mapValues { (_, st) ->
            TripListMeta(
                legCount = st?.trip?.legCount ?: 1,
                pausedS = st?.trip?.pausedS ?: 0.0,
            )
        }

        val sparkline = tripsDesc
            .asReversed()
            .mapNotNull { tr ->
                val f = tr.fuelLEst ?: 0.0
                val d = tr.distanceKm ?: 0.0
                if (tr.fuelMethod != "gps_only_no_obd" && f >= 0.02 && d >= 0.2) (d / f).coerceIn(4.0, 40.0) else null
            }
            .takeLast(12)

        // Build up to 7 recent drives / daily bars for the capsule bar chart
        val dailyBars = tripsDesc
            .take(7)
            .asReversed()
            .mapIndexed { idx, tr ->
                val dayLabel = if (tr.startedAt.length >= 10) tr.startedAt.substring(8, 10) else "T${idx + 1}"
                val dist = (tr.distanceKm ?: 0.0).coerceAtLeast(0.1)
                val kml = if (tr.fuelMethod != "gps_only_no_obd" && (tr.fuelLEst ?: 0.0) >= 0.02) {
                    fmt("%.1f km/L", dist / tr.fuelLEst!!)
                } else {
                    "GPS only"
                }
                CapsuleBarItem(
                    label = dayLabel,
                    value = dist,
                    subtitle = fmt("%.1f km · %s", dist, kml),
                    tripId = tr.id,
                )
            }

        val totalDist = tripsDesc.sumOf { it.distanceKm ?: 0.0 }
        val obdFuel = tripsDesc.filter { it.fuelMethod != "gps_only_no_obd" }.sumOf { it.fuelLEst ?: 0.0 }
        val totalCruise = tripsDesc.sumOf { it.cruiseDistanceKm ?: 0.0 }
        val avgEco = tripsDesc.mapNotNull { it.ecoScore }.takeIf { it.isNotEmpty() }?.average()
        val overdueCount = health.maintenance.count { it.status == "overdue" }

        HomeUiState(
            latestTrip = latest,
            latestStats = latestStats,
            recentTrips = tripsDesc,
            tripMetaById = tripMetaById,
            mileageSparkline = sparkline,
            dailyBars = dailyBars,
            avgMileageKmPerL = mileage.trueKmPerL ?: mileage.estOverallKmPerL,
            trueFillupKmPerL = mileage.trueKmPerL,
            estimatedOdoKm = mileage.estimatedOdoKm ?: health.estimatedOdoKm,
            latestCoolantC = latestStats?.engineHealth?.maxCoolantC,
            latestBatteryV = latestStats?.engineHealth?.chargingVoltageV ?: latestStats?.engineHealth?.restingBatteryV,
            totalDistanceKm = totalDist,
            totalFuelLitres = obdFuel,
            totalCruiseKm = totalCruise,
            avgEcoScore = avgEco,
            tripCount = tripsDesc.size,
            pendingFillups = mileage.pendingFillups,
            healthAlertCount = health.alerts.size,
            overdueServiceCount = overdueCount,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeUiState())

    fun observeTrip(tripId: String): Flow<TripEntity?> = dao.observeTrip(tripId)

    fun observeTripStats(tripId: String): Flow<FullTripStats?> =
        dao.observeTripStats(tripId)
            .map { repo.parseStats(it?.statsJson) }
            .flowOn(Dispatchers.Default)

    fun observeTripEvents(tripId: String): Flow<List<EventEntity>> = dao.observeEventsForTrip(tripId)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeTripDetail(tripId: String): Flow<TripDetailUiState> {
        val tripFlow = observeTrip(tripId)
        val persistedStatsFlow = observeTripStats(tripId)
        val eventsFlow = observeTripEvents(tripId)

        val fallbackFlow = combine(tripFlow, persistedStatsFlow) { trip, stats ->
            Triple(trip?.id, trip?.updatedAt, stats != null)
        }.distinctUntilChanged()
            .flatMapLatest { (tid, _, hasPersistedStats) ->
                flow {
                    if (tid == null) {
                        emit(null as FullTripStats? to (emptyList<EventEntity>() to false))
                        return@flow
                    }
                    if (hasPersistedStats) {
                        emit(null as FullTripStats? to (emptyList<EventEntity>() to false))
                        return@flow
                    }
                    emit(null as FullTripStats? to (emptyList<EventEntity>() to true))
                    val computed = runCatching { repo.ensureTripAnalyzed(tid) }.getOrNull()
                    val previewEvents = computed?.events?.mapIndexed { idx, ev ->
                        EventEntity(
                            id = "preview_${tid}_$idx",
                            tripId = tid,
                            tStart = ev.tStart,
                            tEnd = ev.tEnd,
                            type = ev.type,
                            severity = ev.severity,
                            detailsJson = "{}",
                            createdAt = "",
                            updatedAt = "",
                        )
                    }.orEmpty()
                    emit(computed?.stats to (previewEvents to false))
                }
            }
            .flowOn(Dispatchers.IO)

        val routeFlow = tripFlow
            .map { it?.updatedAt }
            .distinctUntilChanged()
            .flatMapLatest {
                flow {
                    emit(null as TripRouteTrace? to true)
                    val trace = runCatching { repo.buildTripRouteTrace(tripId) }
                        .getOrDefault(TripRouteTrace(emptyList()))
                    emit(trace to false)
                }
            }
            .flowOn(Dispatchers.Default)

        return combine(
            tripFlow,
            persistedStatsFlow,
            eventsFlow,
            fallbackFlow,
            routeFlow,
        ) { trip, persistedStats, persistedEvents, (fallbackStats, fallbackEventsAndLoading), (trace, routeLoading) ->
            val (fallbackEvents, statsLoading) = fallbackEventsAndLoading
            val activeStats = persistedStats ?: fallbackStats
            val activeEvents = if (persistedEvents.isNotEmpty()) persistedEvents else fallbackEvents
            TripDetailUiState(
                trip = trip,
                stats = activeStats,
                events = activeEvents,
                routeTrace = trace,
                routeLoading = routeLoading,
                statsLoading = if (activeStats != null) false else statsLoading,
            )
        }.flowOn(Dispatchers.Default)
    }

    fun addManualFillup(amountInr: Double?, litres: Double?, pricePerL: Double?, odoKm: Double?, fullTank: Boolean) {
        viewModelScope.launch {
            val f = repo.addFillup(amountInr, litres, pricePerL, odoKm, fullTank, status = "confirmed", source = "manual")
            _statusBanner.value = String.format(
                Locale.getDefault(),
                "Logged fill-up: %.2f L (₹%.0f) & recalibrated",
                f.litres,
                f.amountInr,
            )
        }
    }

    fun confirmPendingFillup(fillupId: String, fullTank: Boolean) {
        viewModelScope.launch {
            repo.confirmFillup(fillupId, fullTank)
            _statusBanner.value = "Fill-up confirmed & diesel model recalibrated"
        }
    }

    fun deleteFillup(fillupId: String) {
        viewModelScope.launch { repo.deleteFillup(fillupId) }
    }

    fun updateOdometer(km: Double) {
        viewModelScope.launch {
            repo.addOdometerReading(km)
            _statusBanner.value = String.format(Locale.getDefault(), "Odometer anchored at %.1f km", km)
        }
    }

    fun logServiceDone(item: String, doneKm: Double?) {
        viewModelScope.launch {
            repo.logServiceCompleted(item, doneKm)
            _statusBanner.value = "Logged service: $item"
        }
    }

    fun updateConfig(transform: (BrezzaConfig) -> BrezzaConfig) {
        app.configStore.update(transform)
    }

    fun recomputeAll(consolidate: Boolean = true) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.Default) {
                repo.recomputeAllTrips(consolidateByWindow = consolidate)
            }
            _statusBanner.value = if (res.mergedTripsCount > 0) {
                "Combined ${res.mergedTripsCount} trip(s) and recomputed ${res.recomputedCount} trip(s)"
            } else {
                "Recomputed ${res.recomputedCount} trip(s) with current thresholds"
            }
        }
    }

    fun createSampleGpsTrip(onCreated: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            val tid = withContext(Dispatchers.IO) { repo.saveDemoTripWithGps() }
            _statusBanner.value = "Created sample Brezza GPS + OBD drive (${tid.take(6)})"
            onCreated?.invoke(tid)
        }
    }

    fun refreshMapCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.cacheDir, "osmdroid")
            val bytes = if (dir.exists()) {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            } else {
                0L
            }
            _mapCacheSizeMb.value = bytes / (1024.0 * 1024.0)
        }
    }

    fun clearMapTileCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val tiles = File(app.cacheDir, "osmdroid/tiles")
            if (tiles.exists()) {
                runCatching { tiles.deleteRecursively() }
                tiles.mkdirs()
            }
            _mapCacheSizeMb.value = 0.0
            _statusBanner.value = "Cleared OpenStreetMap tile cache"
        }
    }

    fun exportZip(onReady: (File) -> Unit) {
        viewModelScope.launch {
            val file = app.backupManager.buildExportZip()
            _statusBanner.value = "Exported ${file.name}"
            onReady(file)
        }
    }

    fun importJsonl(uri: Uri) {
        viewModelScope.launch {
            val n = app.backupManager.importJsonlUri(uri)
            _statusBanner.value = "Imported $n trip(s) from .jsonl log"
        }
    }

    fun importPythonDb(uri: Uri) {
        viewModelScope.launch {
            val n = app.backupManager.importPythonSqliteUri(uri)
            _statusBanner.value = "Imported $n trip(s) from Python carlog.db"
        }
    }

    fun clearBanner() {
        _statusBanner.value = null
    }
}
