package com.carlog.app.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.carlog.analytics.LiveTelemetryAccumulator
import com.carlog.analytics.LiveTelemetrySnapshot
import com.carlog.analytics.SeriesMath
import com.carlog.app.CarLogApp
import com.carlog.model.RoutePreviewPoint
import com.carlog.model.SamplePoint
import com.carlog.obd.AdaptiveKwpPoller
import com.carlog.obd.Kwp2000ElmDriver
import com.carlog.obd.ObdTransportException
import com.carlog.obd.RawLoggingObdTransport
import com.carlog.obd.TripLifecycleMachine
import com.carlog.obd.TripLifecycleState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.util.Locale

enum class RecordingMode {
    OBD_AND_GPS,
    GPS_ONLY,
}

data class RecorderStatus(
    val running: Boolean = false,
    val mode: RecordingMode = RecordingMode.OBD_AND_GPS,
    val state: TripLifecycleState = TripLifecycleState.DISCONNECTED,
    val statusText: String = "Idle",
    val activeTripId: String? = null,
    val samplesLogged: Int = 0,
    val gpsFix: GpsFixStatus = GpsFixStatus(),
)

class DriveSessionForegroundService : Service() {
    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("CarLogFGS", "Unhandled recorder coroutine error", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)
    private var loopJob: Job? = null
    private var activeMode: RecordingMode? = null
    private lateinit var sensorCollector: PhoneSensorCollector

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        sensorCollector = PhoneSensorCollector(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecordingAndSelf()
            return START_NOT_STICKY
        }

        val requestedMode = if (intent?.action == ACTION_START_GPS_ONLY) {
            RecordingMode.GPS_ONLY
        } else {
            RecordingMode.OBD_AND_GPS
        }

        val initialMsg = if (requestedMode == RecordingMode.GPS_ONLY) {
            "Starting GPS route drive..."
        } else {
            "Connecting to OBDII..."
        }
        val notification = NotificationHelper.buildRecordingNotification(this, initialMsg)
        if (!promoteToForegroundSafely(notification, requestedMode)) {
            _status.value = RecorderStatus(
                running = false,
                mode = requestedMode,
                state = TripLifecycleState.DISCONNECTED,
                statusText = if (requestedMode == RecordingMode.GPS_ONLY) {
                    "Grant Location permission to start GPS Drive"
                } else {
                    "Grant Bluetooth/Location permission to start OBD recording"
                },
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (loopJob?.isActive == true && activeMode == requestedMode) {
            return START_STICKY
        }
        loopJob?.cancel()
        activeMode = requestedMode
        loopJob = if (requestedMode == RecordingMode.GPS_ONLY) {
            serviceScope.launch { runGpsOnlyLoop() }
        } else {
            serviceScope.launch { runObdLoop() }
        }
        return START_STICKY
    }

    private fun promoteToForegroundSafely(
        notification: android.app.Notification,
        mode: RecordingMode,
    ): Boolean {
        if (Build.VERSION.SDK_INT < 34) {
            ServiceCompat.startForeground(this, NotificationHelper.NOTIF_ID_RECORDING, notification, 0)
            return true
        }
        val hasBtConnect = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
        val hasLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        if (mode == RecordingMode.GPS_ONLY) {
            if (!hasLocation) return false
            return try {
                ServiceCompat.startForeground(
                    this,
                    NotificationHelper.NOTIF_ID_RECORDING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                )
                true
            } catch (_: SecurityException) {
                false
            }
        }

        var fgsType = 0
        if (hasBtConnect) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (hasLocation) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (fgsType == 0) return false

        return try {
            ServiceCompat.startForeground(this, NotificationHelper.NOTIF_ID_RECORDING, notification, fgsType)
            true
        } catch (_: SecurityException) {
            // Background launches without ACCESS_BACKGROUND_LOCATION may reject the location FGS type;
            // fall back to CONNECTED_DEVICE alone when Bluetooth permission is granted.
            if (hasBtConnect && (fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0) {
                try {
                    ServiceCompat.startForeground(
                        this,
                        NotificationHelper.NOTIF_ID_RECORDING,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                    true
                } catch (_: SecurityException) {
                    false
                }
            } else {
                false
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        sensorCollector.stop()
        serviceScope.cancel()
        _liveTelemetry.value = LiveTelemetrySnapshot()
        _liveRoutePoints.value = emptyList()
        _status.value = RecorderStatus(running = false, state = TripLifecycleState.DISCONNECTED, statusText = "Stopped")
        super.onDestroy()
    }

    private fun stopRecordingAndSelf() {
        loopJob?.cancel()
        sensorCollector.stop()
        _liveTelemetry.value = LiveTelemetrySnapshot()
        _liveRoutePoints.value = emptyList()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun runGpsOnlyLoop() {
        val app = applicationContext as CarLogApp
        val repo = app.repository
        if (!sensorCollector.hasLocationPermission()) {
            _status.value = RecorderStatus(
                running = false,
                mode = RecordingMode.GPS_ONLY,
                state = TripLifecycleState.DISCONNECTED,
                statusText = "Location permission required for GPS Drive",
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val startSec = System.currentTimeMillis() / 1000.0
        val startRes = repo.startOrContinueTrip(
            startedAtSec = startSec,
            restingBatteryV = null,
            crankMinV = null,
            isGpsOnly = true,
        )
        val tripId = startRes.tripId
        val priorDurationS = startRes.priorDurationS
        sensorCollector.start(enableGps = true)
        var lastFlushMs = System.currentTimeMillis()
        var loggedPoints = startRes.priorGpsPoints
        var distKm = startRes.priorDistanceKm
        var prevLat: Double? = null
        var prevLon: Double? = null

        updateStatus(
            mode = RecordingMode.GPS_ONLY,
            state = TripLifecycleState.IN_TRIP,
            text = if (startRes.resumed) {
                "Continuing GPS Drive (${tripId.take(6)})..."
            } else {
                "GPS Drive (${tripId.take(6)}) · acquiring fix..."
            },
            tripId = tripId,
            samples = loggedPoints,
            gpsFix = sensorCollector.gpsStatus.value,
        )

        try {
            while (serviceScope.isActive) {
                delay(1000L)
                val nowMs = System.currentTimeMillis()
                val nowSec = nowMs / 1000.0
                val fix = sensorCollector.gpsStatus.value
                _liveRoutePoints.value = sensorCollector.liveBreadcrumbs.value

                if (nowMs - lastFlushMs >= 2000L) {
                    val gpsBatch = sensorCollector.drainGps()
                    val imuBatch = sensorCollector.drainImu()
                    for (g in gpsBatch) {
                        val pLat = prevLat
                        val pLon = prevLon
                        if (pLat != null && pLon != null) {
                            val seg = SeriesMath.haversineKm(pLat, pLon, g.lat, g.lon)
                            if (seg in 0.002..1.5) distKm += seg
                        }
                        prevLat = g.lat
                        prevLon = g.lon
                    }
                    if (gpsBatch.isNotEmpty()) {
                        repo.appendGps(tripId, gpsBatch)
                        loggedPoints += gpsBatch.size
                    }
                    if (imuBatch.isNotEmpty()) {
                        repo.appendImu(tripId, imuBatch)
                    }
                    lastFlushMs = nowMs
                }

                val elapsed = priorDurationS + (nowSec - startSec).coerceAtLeast(0.0)
                val spdKmh = fix.speedKmh ?: 0.0
                _liveTelemetry.value = LiveTelemetrySnapshot(
                    updatedAtSec = nowSec,
                    isLiveObd = false,
                    isDemoMode = false,
                    isLiveGpsOnly = true,
                    speedKmh = SeriesMath.round1(spdKmh),
                    altitudeM = fix.altitudeM,
                    tripDurationS = SeriesMath.round1(elapsed),
                    tripDistanceKm = SeriesMath.round2(distKm),
                    gpsHasFix = fix.hasFix,
                    gpsAccuracyM = fix.accuracyM,
                    gpsPointsCount = fix.pointsCollected,
                    gpsLat = fix.lat,
                    gpsLon = fix.lon,
                )
                val fixSummary = if (fix.hasFix) {
                    String.format(Locale.US, "GPS Drive · %.2f km · %d pts", distKm, fix.pointsCollected)
                } else {
                    "GPS Drive · searching satellites..."
                }
                updateStatus(
                    mode = RecordingMode.GPS_ONLY,
                    state = TripLifecycleState.IN_TRIP,
                    text = fixSummary,
                    tripId = tripId,
                    samples = loggedPoints,
                    gpsFix = fix,
                )
            }
        } finally {
            withContext(NonCancellable) {
                sensorCollector.stop()
                val gpsTail = sensorCollector.drainGps()
                val imuTail = sensorCollector.drainImu()
                runCatching { repo.appendGps(tripId, gpsTail) }
                runCatching { repo.appendImu(tripId, imuTail) }
                runCatching { repo.markTripFinished(tripId, System.currentTimeMillis() / 1000.0, "complete") }
                TripAnalyticsWorker.enqueue(applicationContext, tripId)
            }
            _liveTelemetry.value = LiveTelemetrySnapshot()
            _liveRoutePoints.value = emptyList()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runObdLoop() {
        val app = applicationContext as CarLogApp
        val cfg = app.configStore.current()
        val repo = app.repository
        val fuelCoeffs = runCatching { repo.getCalibratedFuelCoeffs() }.getOrNull()
        val learnedRatios = runCatching { repo.getLatestLearnedGearRatios() }.getOrNull()
        val liveAcc = LiveTelemetryAccumulator(
            config = cfg,
            gearRatios = learnedRatios ?: com.carlog.analytics.ManualDrivetrainAndCruiseAnalyzer.BREZZA_SEED_RATIOS,
            cLoad = fuelCoeffs?.cLoad ?: cfg.fuelSettings.cLoadSeed,
            cIdle = fuelCoeffs?.cIdle ?: cfg.fuelSettings.cIdleSeed,
        )

        val pendingSamples = mutableListOf<SamplePoint>()
        var lastFlushMs = System.currentTimeMillis()
        var totalSamples = 0
        var activeTripId: String? = null

        val sm = TripLifecycleMachine(
            endGraceSeconds = cfg.endGraceSeconds,
            onTripStarted = { startedAtSec, restingV, crankV ->
                val startRes = repo.startOrContinueTrip(
                    startedAtSec = startedAtSec,
                    restingBatteryV = restingV,
                    crankMinV = crankV,
                    isGpsOnly = false,
                )
                val tid = startRes.tripId
                activeTripId = tid
                if (startRes.resumed) {
                    liveAcc.seedTripTotals(
                        priorDistanceKm = startRes.priorDistanceKm,
                        priorFuelLitres = startRes.priorFuelLitres,
                        priorDurationS = startRes.priorDurationS,
                    )
                } else {
                    liveAcc.resetTrip()
                }
                sensorCollector.start(enableGps = cfg.gpsLoggingEnabled)
                updateStatus(
                    mode = RecordingMode.OBD_AND_GPS,
                    state = TripLifecycleState.IN_TRIP,
                    text = if (startRes.resumed) {
                        "Continuing trip (${tid.take(6)})"
                    } else {
                        "Recording trip (${tid.take(6)})"
                    },
                    tripId = tid,
                    samples = totalSamples,
                    gpsFix = sensorCollector.gpsStatus.value,
                )
                tid
            },
            onSamplesBuffered = { tid, pts ->
                pendingSamples.addAll(pts)
                totalSamples += pts.size
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastFlushMs >= 2000L) {
                    val obdBatch = pendingSamples.toList()
                    pendingSamples.clear()
                    val gpsBatch = sensorCollector.drainGps()
                    val imuBatch = sensorCollector.drainImu()
                    repo.appendSamples(tid, obdBatch)
                    repo.appendGps(tid, gpsBatch)
                    repo.appendImu(tid, imuBatch)
                    lastFlushMs = nowMs
                }
            },
            onTripFinalized = { tid, endSec, status ->
                sensorCollector.stop()
                val obdTail = pendingSamples.toList()
                pendingSamples.clear()
                val gpsTail = sensorCollector.drainGps()
                val imuTail = sensorCollector.drainImu()
                repo.appendSamples(tid, obdTail)
                repo.appendGps(tid, gpsTail)
                repo.appendImu(tid, imuTail)
                repo.markTripFinished(tid, endSec, status)
                activeTripId = null
                _liveRoutePoints.value = emptyList()
                TripAnalyticsWorker.enqueue(applicationContext, tid)
                updateStatus(
                    mode = RecordingMode.OBD_AND_GPS,
                    state = TripLifecycleState.WAITING,
                    text = "Trip saved — waiting for engine start",
                    tripId = null,
                    samples = totalSamples,
                    gpsFix = GpsFixStatus(),
                )
            },
        )

        var backoffMs = 2000L
        var consecutiveConnectFailures = 0

        try {
            while (serviceScope.isActive) {
                var rawFile: File? = null
                var writer: BufferedWriter? = null
                val rfcomm = BluetoothRfcommTransport(this, cfg.adapterMac)
                val transport = RawLoggingObdTransport(rfcomm) { line ->
                    runCatching {
                        val w = writer ?: run {
                            val rawDir = File(filesDir, "raw").apply { mkdirs() }
                            val stamp = Instant.now().toString().replace(":", "-").substringBefore(".")
                            val file = File(rawDir, "session_$stamp.jsonl")
                            rawFile = file
                            BufferedWriter(FileWriter(file, true)).also { writer = it }
                        }
                        w.write(line)
                        w.newLine()
                        w.flush()
                    }
                }

                try {
                    updateStatus(
                        mode = RecordingMode.OBD_AND_GPS,
                        state = TripLifecycleState.DISCONNECTED,
                        text = "Connecting to ${cfg.adapterName}...",
                        tripId = activeTripId,
                        samples = totalSamples,
                        gpsFix = sensorCollector.gpsStatus.value,
                    )
                    transport.open()
                    val driver = Kwp2000ElmDriver(transport)
                    val info = driver.initialize(protocol = cfg.kwpProtocol, adaptiveTiming = true)
                    consecutiveConnectFailures = 0
                    backoffMs = 2000L

                    driver.readCalibrationId()?.let { calId -> repo.ensureDefaultVehicle(calId) }
                    for (dtc in driver.readAllDtcs()) {
                        repo.upsertDtc(dtc.code, dtc.kind, dtc.description)
                    }

                    val poller = AdaptiveKwpPoller(driver = driver, multiPidEnabled = false)
                    sm.onConnected()
                    updateStatus(
                        mode = RecordingMode.OBD_AND_GPS,
                        state = TripLifecycleState.CONNECTED,
                        text = "Connected (${info.protocol})",
                        tripId = activeTripId,
                        samples = totalSamples,
                        gpsFix = sensorCollector.gpsStatus.value,
                    )

                    while (serviceScope.isActive) {
                        val pts = if (sm.state == TripLifecycleState.CONNECTED || sm.state == TripLifecycleState.WAITING) {
                            poller.pollPreStartWatch()
                        } else {
                            poller.pollCycle()
                        }
                        val nowSec = transport.nowSeconds()
                        sm.step(nowSec, pts)
                        val fix = sensorCollector.gpsStatus.value
                        _liveRoutePoints.value = sensorCollector.liveBreadcrumbs.value
                        if (pts.isNotEmpty()) {
                            val snap = liveAcc.update(pts, nowSec, isLiveObd = true, isDemoMode = false)
                            _liveTelemetry.value = snap.copy(
                                isLiveGpsOnly = false,
                                gpsHasFix = fix.hasFix,
                                gpsAccuracyM = fix.accuracyM,
                                gpsPointsCount = fix.pointsCollected,
                                gpsLat = fix.lat,
                                gpsLon = fix.lon,
                                altitudeM = fix.altitudeM ?: snap.altitudeM,
                            )
                        }
                        if (sm.state == TripLifecycleState.WAITING) {
                            updateStatus(
                                mode = RecordingMode.OBD_AND_GPS,
                                state = TripLifecycleState.WAITING,
                                text = "Adapter ready — waiting for engine",
                                tripId = null,
                                samples = totalSamples,
                                gpsFix = fix,
                            )
                            delay(350L)
                        } else {
                            delay(10L)
                        }
                    }
                } catch (e: ObdTransportException) {
                    sm.onDisconnected(System.currentTimeMillis() / 1000.0)
                    _liveTelemetry.value = LiveTelemetrySnapshot()
                    _liveRoutePoints.value = emptyList()
                    consecutiveConnectFailures++
                    updateStatus(
                        mode = RecordingMode.OBD_AND_GPS,
                        state = TripLifecycleState.DISCONNECTED,
                        text = "OBD disconnected (${e.message?.take(40)})",
                        tripId = null,
                        samples = totalSamples,
                        gpsFix = GpsFixStatus(),
                    )
                    if (consecutiveConnectFailures >= 8) {
                        // Adapter out of range / car parked -> stop service cleanly to save phone battery
                        break
                    }
                    delay(backoffMs)
                    backoffMs = minOf(15_000L, backoffMs * 2)
                } finally {
                    withContext(NonCancellable) {
                        runCatching { transport.close() }
                    }
                    runCatching { writer?.close() }
                    runCatching {
                        val f = rawFile
                        if (f != null && f.exists() && f.length() == 0L) {
                            f.delete()
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (sm.state != TripLifecycleState.DISCONNECTED) {
                    runCatching { sm.onDisconnected(System.currentTimeMillis() / 1000.0) }
                }
            }
            _liveTelemetry.value = LiveTelemetrySnapshot()
            _liveRoutePoints.value = emptyList()
            sensorCollector.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateStatus(
        mode: RecordingMode,
        state: TripLifecycleState,
        text: String,
        tripId: String?,
        samples: Int,
        gpsFix: GpsFixStatus,
    ) {
        _status.value = RecorderStatus(
            running = true,
            mode = mode,
            state = state,
            statusText = text,
            activeTripId = tripId,
            samplesLogged = samples,
            gpsFix = gpsFix,
        )
        val notif = NotificationHelper.buildRecordingNotification(this, text)
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(NotificationHelper.NOTIF_ID_RECORDING, notif)
    }

    companion object {
        const val ACTION_START = "com.carlog.app.action.START_RECORDING"
        const val ACTION_START_GPS_ONLY = "com.carlog.app.action.START_GPS_ONLY"
        const val ACTION_STOP = "com.carlog.app.action.STOP_RECORDING"

        private val _status = MutableStateFlow(RecorderStatus())
        val status: StateFlow<RecorderStatus> = _status.asStateFlow()

        private val _liveTelemetry = MutableStateFlow(LiveTelemetrySnapshot())
        val liveTelemetry: StateFlow<LiveTelemetrySnapshot> = _liveTelemetry.asStateFlow()

        private val _liveRoutePoints = MutableStateFlow<List<RoutePreviewPoint>>(emptyList())
        val liveRoutePoints: StateFlow<List<RoutePreviewPoint>> = _liveRoutePoints.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, DriveSessionForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun startGpsOnly(context: Context) {
            val intent = Intent(context, DriveSessionForegroundService::class.java).setAction(ACTION_START_GPS_ONLY)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DriveSessionForegroundService::class.java))
        }
    }
}
