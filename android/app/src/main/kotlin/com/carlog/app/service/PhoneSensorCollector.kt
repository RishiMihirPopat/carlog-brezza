package com.carlog.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.carlog.analytics.SeriesMath
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.RoutePreviewPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.sqrt

data class GpsFixStatus(
    val active: Boolean = false,
    val hasFix: Boolean = false,
    val lat: Double? = null,
    val lon: Double? = null,
    val speedKmh: Double? = null,
    val altitudeM: Double? = null,
    val accuracyM: Float? = null,
    val pointsCollected: Int = 0,
)

/**
 * Collects 1 Hz GPS (route, distance, speed, altitude) and ~5 Hz gravity-compensated IMU
 * strictly on a dedicated background HandlerThread while a trip is active (`OBD_AND_GPS` or `GPS_ONLY`).
 */
class PhoneSensorCollector(private val context: Context) {
    private val locationManager = context.getSystemService(LocationManager::class.java)
    private val sensorManager = context.getSystemService(SensorManager::class.java)

    private val gpsLock = Any()
    private val imuLock = Any()
    private var gpsBuffer = ArrayList<GpsSample>(64)
    private var imuBuffer = ArrayList<ImuSample>(128)
    private val liveBreadcrumbsBuffer = ArrayDeque<RoutePreviewPoint>(MAX_LIVE_BREADCRUMBS + 4)

    private val lifecycleLock = Any()
    private var sensorThread: HandlerThread? = null

    private val _gpsStatus = MutableStateFlow(GpsFixStatus())
    val gpsStatus: StateFlow<GpsFixStatus> = _gpsStatus.asStateFlow()

    private val _liveBreadcrumbs = MutableStateFlow<List<RoutePreviewPoint>>(emptyList())
    val liveBreadcrumbs: StateFlow<List<RoutePreviewPoint>> = _liveBreadcrumbs.asStateFlow()

    @Volatile private var active = false
    @Volatile private var totalPointsCollected = 0
    @Volatile private var lastGrav = floatArrayOf(0f, 0f, 9.81f)
    @Volatile private var lastGyroNorm = 0f
    @Volatile private var lastImuEmitElapsedMs = 0L

    private val locationListener = LocationListener { loc: Location ->
        if (!active) return@LocationListener
        acceptLocation(loc)
    }

    private fun acceptLocation(loc: Location) {
        val lat = loc.latitude
        val lon = loc.longitude
        if (!lat.isFinite() || !lon.isFinite()) return
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        if (abs(lat) < 1e-6 && abs(lon) < 1e-6) return
        val acc = if (loc.hasAccuracy() && loc.accuracy.isFinite()) loc.accuracy else null
        if (acc != null && acc > MAX_LIVE_ACCURACY_M) return

        val speedMps = if (loc.hasSpeed() && loc.speed.isFinite() && loc.speed >= 0f) loc.speed.toDouble() else null
        val altM = if (loc.hasAltitude() && loc.altitude.isFinite()) loc.altitude else null
        val tSec = if (loc.time > 0L) loc.time / 1000.0 else System.currentTimeMillis() / 1000.0
        val sample = GpsSample(
            tSec = tSec,
            lat = lat,
            lon = lon,
            speedMps = speedMps,
            altitudeM = altM,
            accuracyM = acc,
        )
        val speedKmh = (speedMps ?: 0.0) * 3.6
        val breadcrumbSnapshot: List<RoutePreviewPoint>
        synchronized(gpsLock) {
            gpsBuffer.add(sample)
            totalPointsCollected++
            val prev = liveBreadcrumbsBuffer.lastOrNull()
            val movedEnough = prev == null || SeriesMath.haversineKm(prev.lat, prev.lon, lat, lon) >= 0.005
            if (movedEnough) {
                if (liveBreadcrumbsBuffer.size >= MAX_LIVE_BREADCRUMBS) {
                    liveBreadcrumbsBuffer.removeFirst()
                }
                liveBreadcrumbsBuffer.addLast(
                    RoutePreviewPoint(lat = lat, lon = lon, speedKmh = SeriesMath.round1(speedKmh))
                )
            }
            breadcrumbSnapshot = liveBreadcrumbsBuffer.toList()
        }
        _liveBreadcrumbs.value = breadcrumbSnapshot
        _gpsStatus.value = GpsFixStatus(
            active = true,
            hasFix = true,
            lat = lat,
            lon = lon,
            speedKmh = SeriesMath.round1(speedKmh),
            altitudeM = altM?.let { SeriesMath.round1(it) },
            accuracyM = acc,
            pointsCollected = totalPointsCollected,
        )
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!active) return
            when (event.sensor.type) {
                Sensor.TYPE_GRAVITY -> {
                    lastGrav = floatArrayOf(event.values[0], event.values[1], event.values[2])
                }
                Sensor.TYPE_GYROSCOPE -> {
                    val x = event.values[0]
                    val y = event.values[1]
                    val z = event.values[2]
                    lastGyroNorm = sqrt(x * x + y * y + z * z)
                }
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    val elapsedMs = SystemClock.elapsedRealtime()
                    if (elapsedMs - lastImuEmitElapsedMs >= IMU_EMIT_INTERVAL_MS) {
                        lastImuEmitElapsedMs = elapsedMs
                        val g = lastGrav
                        val sample = ImuSample(
                            tSec = System.currentTimeMillis() / 1000.0,
                            linAx = event.values[0],
                            linAy = event.values[1],
                            linAz = event.values[2],
                            gravX = g[0],
                            gravY = g[1],
                            gravZ = g[2],
                            gyroNormRadS = lastGyroNorm,
                        )
                        synchronized(imuLock) {
                            imuBuffer.add(sample)
                        }
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start(enableGps: Boolean = true) = synchronized(lifecycleLock) {
        if (active) return
        val thread = HandlerThread("CarLogSensors").apply { start() }
        val handler = Handler(thread.looper)
        sensorThread = thread
        lastImuEmitElapsedMs = 0L
        totalPointsCollected = 0
        synchronized(gpsLock) {
            liveBreadcrumbsBuffer.clear()
        }
        _liveBreadcrumbs.value = emptyList()
        active = true
        _gpsStatus.value = GpsFixStatus(active = enableGps && hasLocationPermission())

        if (enableGps && hasLocationPermission() && locationManager != null) {
            startLocationUpdatesInternal(locationManager, thread)
        }
        if (sensorManager != null) {
            sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
                sensorManager.registerListener(sensorListener, it, IMU_SAMPLING_PERIOD_US, handler)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let {
                sensorManager.registerListener(sensorListener, it, IMU_SAMPLING_PERIOD_US, handler)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                sensorManager.registerListener(sensorListener, it, IMU_SAMPLING_PERIOD_US, handler)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdatesInternal(lm: LocationManager, thread: HandlerThread) {
        val provider = when {
            Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                LocationManager.NETWORK_PROVIDER
            else -> null
        } ?: return

        // Seed immediate start coordinate from fresh cached fix (< 30 s, <= 40 m accuracy)
        runCatching {
            val cached = lm.getLastKnownLocation(provider)
            if (cached != null) {
                val ageMs = System.currentTimeMillis() - cached.time
                val accOk = !cached.hasAccuracy() || cached.accuracy <= INITIAL_FIX_MAX_ACCURACY_M
                if (ageMs in 0..INITIAL_FIX_MAX_AGE_MS && accOk) {
                    acceptLocation(cached)
                }
            }
        }

        runCatching {
            lm.requestLocationUpdates(provider, 1000L, 1.0f, locationListener, thread.looper)
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        if (!active && sensorThread == null) return
        active = false
        runCatching { locationManager?.removeUpdates(locationListener) }
        runCatching { sensorManager?.unregisterListener(sensorListener) }
        runCatching { sensorThread?.quitSafely() }
        sensorThread = null
        _gpsStatus.value = GpsFixStatus()
        _liveBreadcrumbs.value = emptyList()
    }

    fun drainGps(): List<GpsSample> = synchronized(gpsLock) {
        if (gpsBuffer.isEmpty()) return emptyList()
        val out = gpsBuffer
        gpsBuffer = ArrayList(64)
        out
    }

    fun drainImu(): List<ImuSample> = synchronized(imuLock) {
        if (imuBuffer.isEmpty()) return emptyList()
        val out = imuBuffer
        imuBuffer = ArrayList(128)
        out
    }

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val IMU_EMIT_INTERVAL_MS = 200L
        private const val IMU_SAMPLING_PERIOD_US = 100_000 // 10 Hz delivery, throttled to ~5 Hz storage
        private const val MAX_LIVE_BREADCRUMBS = 300
        private const val MAX_LIVE_ACCURACY_M = 50f
        private const val INITIAL_FIX_MAX_ACCURACY_M = 40f
        private const val INITIAL_FIX_MAX_AGE_MS = 30_000L
    }
}
