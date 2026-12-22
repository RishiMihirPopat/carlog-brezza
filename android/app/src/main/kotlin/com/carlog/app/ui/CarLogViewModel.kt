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
import com.carlog.model.SamplePoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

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

class CarLogViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as CarLogApp
    private val dao = app.database.dao()
    private val repo = app.repository

    val config: StateFlow<BrezzaConfig> = app.configStore.config
    val recorderStatus: StateFlow<RecorderStatus> = DriveSessionForegroundService.status

    private val _demoTelemetry = MutableStateFlow<LiveTelemetrySnapshot?>(null)
    private var demoJob: Job? = null

    val liveTelemetry: StateFlow<LiveTelemetrySnapshot> = combine(
        DriveSessionForegroundService.liveTelemetry,
        _demoTelemetry,
        recorderStatus,
    ) { real, demo, rec ->
        if (rec.running && real.isLiveObd) real else (demo ?: real)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LiveTelemetrySnapshot())

    val isDemoRunning: StateFlow<Boolean> = _demoTelemetry
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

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
            return
        }
        demoJob = viewModelScope.launch {
            val acc = LiveTelemetryAccumulator(config = config.value)
            val ratios = listOf(8.5, 15.5, 23.8, 33.2, 42.5)
            var t = 0.0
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
                _demoTelemetry.value = acc.update(pts, t, isLiveObd = false, isDemoMode = true)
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
        val totDist = tripsDesc.sumOf { it.distanceKm ?: 0.0 }
        val totFuel = tripsDesc.sumOf { it.fuelLEst ?: 0.0 }
        val cityDist = tripsDesc.filter { it.driveType == "city" }.sumOf { it.distanceKm ?: 0.0 }
        val cityFuel = tripsDesc.filter { it.driveType == "city" }.sumOf { it.fuelLEst ?: 0.0 }
        val hwyDist = tripsDesc.filter { it.driveType == "highway" }.sumOf { it.distanceKm ?: 0.0 }
        val hwyFuel = tripsDesc.filter { it.driveType == "highway" }.sumOf { it.fuelLEst ?: 0.0 }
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
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MileageUiState())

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
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HealthUiState())

    fun observeTrip(tripId: String): Flow<TripEntity?> = dao.observeTrip(tripId)

    fun observeTripStats(tripId: String): Flow<FullTripStats?> =
        dao.observeTripStats(tripId).map { repo.parseStats(it?.statsJson) }

    fun observeTripEvents(tripId: String): Flow<List<EventEntity>> = dao.observeEventsForTrip(tripId)

    fun addManualFillup(amountInr: Double?, litres: Double?, pricePerL: Double?, odoKm: Double?, fullTank: Boolean) {
        viewModelScope.launch {
            val f = repo.addFillup(amountInr, litres, pricePerL, odoKm, fullTank, status = "confirmed", source = "manual")
            _statusBanner.value = "Logged fill-up: %.2f L (₹%.0f) & recalibrated".format(f.litres, f.amountInr)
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
            _statusBanner.value = "Odometer anchored at %.1f km".format(km)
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

    fun recomputeAll() {
        viewModelScope.launch {
            val n = repo.recomputeAllTrips()
            _statusBanner.value = "Recomputed $n trip(s) with current thresholds"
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
