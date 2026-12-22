package com.carlog.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.carlog.analytics.LiveTelemetryAccumulator
import com.carlog.analytics.LiveTelemetrySnapshot
import com.carlog.app.CarLogApp
import com.carlog.model.SamplePoint
import com.carlog.obd.AdaptiveKwpPoller
import com.carlog.obd.Kwp2000ElmDriver
import com.carlog.obd.ObdTransportException
import com.carlog.obd.RawLoggingObdTransport
import com.carlog.obd.TripLifecycleMachine
import com.carlog.obd.TripLifecycleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant

data class RecorderStatus(
    val running: Boolean = false,
    val state: TripLifecycleState = TripLifecycleState.DISCONNECTED,
    val statusText: String = "Idle",
    val activeTripId: String? = null,
    val samplesLogged: Int = 0,
)

class DriveSessionForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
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

        val notification = NotificationHelper.buildRecordingNotification(this, "Connecting to OBDII...")
        val fgsType = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NotificationHelper.NOTIF_ID_RECORDING, notification, fgsType)

        if (loopJob?.isActive != true) {
            loopJob = serviceScope.launch { runObdLoop() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        sensorCollector.stop()
        serviceScope.cancel()
        _status.value = RecorderStatus(running = false, state = TripLifecycleState.DISCONNECTED, statusText = "Stopped")
        super.onDestroy()
    }

    private fun stopRecordingAndSelf() {
        loopJob?.cancel()
        sensorCollector.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun runObdLoop() {
        val app = applicationContext as CarLogApp
        val cfg = app.configStore.current()
        val repo = app.repository
        val liveAcc = LiveTelemetryAccumulator(config = cfg)

        val pendingSamples = mutableListOf<SamplePoint>()
        var lastFlushMs = System.currentTimeMillis()
        var totalSamples = 0
        var activeTripId: String? = null

        val sm = TripLifecycleMachine(
            endGraceSeconds = cfg.endGraceSeconds,
            onTripStarted = { startedAtSec, restingV, crankV ->
                val tid = runBlocking { repo.startTrip(startedAtSec, restingV, crankV) }
                activeTripId = tid
                liveAcc.resetTrip()
                sensorCollector.start()
                updateStatus(TripLifecycleState.IN_TRIP, "Recording trip (${tid.take(6)})", tid, totalSamples)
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
                    runBlocking {
                        repo.appendSamples(tid, obdBatch)
                        repo.appendGps(tid, gpsBatch)
                        repo.appendImu(tid, imuBatch)
                    }
                    lastFlushMs = nowMs
                }
            },
            onTripFinalized = { tid, endSec, status ->
                sensorCollector.stop()
                val obdTail = pendingSamples.toList()
                pendingSamples.clear()
                val gpsTail = sensorCollector.drainGps()
                val imuTail = sensorCollector.drainImu()
                runBlocking {
                    repo.appendSamples(tid, obdTail)
                    repo.appendGps(tid, gpsTail)
                    repo.appendImu(tid, imuTail)
                    repo.markTripFinished(tid, endSec, status)
                }
                activeTripId = null
                TripAnalyticsWorker.enqueue(applicationContext, tid)
                updateStatus(TripLifecycleState.WAITING, "Trip saved — waiting for engine start", null, totalSamples)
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
                    updateStatus(TripLifecycleState.DISCONNECTED, "Connecting to ${cfg.adapterName}...", activeTripId, totalSamples)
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
                    updateStatus(TripLifecycleState.CONNECTED, "Connected (${info.protocol})", activeTripId, totalSamples)

                    while (serviceScope.isActive) {
                        val pts = if (sm.state == TripLifecycleState.CONNECTED || sm.state == TripLifecycleState.WAITING) {
                            poller.pollPreStartWatch()
                        } else {
                            poller.pollCycle()
                        }
                        val nowSec = transport.nowSeconds()
                        sm.step(nowSec, pts)
                        if (pts.isNotEmpty()) {
                            _liveTelemetry.value = liveAcc.update(pts, nowSec, isLiveObd = true, isDemoMode = false)
                        }
                        if (sm.state == TripLifecycleState.WAITING) {
                            updateStatus(TripLifecycleState.WAITING, "Adapter ready — waiting for engine", null, totalSamples)
                            delay(350L)
                        } else {
                            delay(10L)
                        }
                    }
                } catch (e: ObdTransportException) {
                    sm.onDisconnected(System.currentTimeMillis() / 1000.0)
                    consecutiveConnectFailures++
                    updateStatus(TripLifecycleState.DISCONNECTED, "OBD disconnected (${e.message?.take(40)})", null, totalSamples)
                    if (consecutiveConnectFailures >= 8) {
                        // Adapter out of range / car parked -> stop service cleanly to save phone battery
                        break
                    }
                    delay(backoffMs)
                    backoffMs = minOf(15_000L, backoffMs * 2)
                } finally {
                    runCatching { transport.close() }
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
            if (sm.state != TripLifecycleState.DISCONNECTED) {
                sm.onDisconnected(System.currentTimeMillis() / 1000.0)
            }
            sensorCollector.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateStatus(state: TripLifecycleState, text: String, tripId: String?, samples: Int) {
        _status.value = RecorderStatus(running = true, state = state, statusText = text, activeTripId = tripId, samplesLogged = samples)
        val notif = NotificationHelper.buildRecordingNotification(this, text)
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(NotificationHelper.NOTIF_ID_RECORDING, notif)
    }

    companion object {
        const val ACTION_START = "com.carlog.app.action.START_RECORDING"
        const val ACTION_STOP = "com.carlog.app.action.STOP_RECORDING"

        private val _status = MutableStateFlow(RecorderStatus())
        val status: StateFlow<RecorderStatus> = _status.asStateFlow()

        private val _liveTelemetry = MutableStateFlow(LiveTelemetrySnapshot())
        val liveTelemetry: StateFlow<LiveTelemetrySnapshot> = _liveTelemetry.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, DriveSessionForegroundService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, DriveSessionForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
