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
import android.os.Looper
import androidx.core.content.ContextCompat
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/**
 * Collects 1 Hz GPS (distance, speed, altitude) and 25 Hz gravity-compensated IMU (downsampled
 * to ~4 Hz) strictly while a trip is active (`TripLifecycleState.IN_TRIP`).
 */
class PhoneSensorCollector(private val context: Context) {
    private val locationManager = context.getSystemService(LocationManager::class.java)
    private val sensorManager = context.getSystemService(SensorManager::class.java)

    private val gpsBuffer = CopyOnWriteArrayList<GpsSample>()
    private val imuBuffer = CopyOnWriteArrayList<ImuSample>()

    @Volatile private var active = false
    @Volatile private var lastGrav = floatArrayOf(0f, 0f, 9.81f)
    @Volatile private var lastGyroNorm = 0f
    @Volatile private var lastImuEmitMs = 0L

    private val locationListener = LocationListener { loc: Location ->
        if (!active) return@LocationListener
        gpsBuffer.add(
            GpsSample(
                tSec = loc.time / 1000.0,
                lat = loc.latitude,
                lon = loc.longitude,
                speedMps = if (loc.hasSpeed()) loc.speed.toDouble() else null,
                altitudeM = if (loc.hasAltitude()) loc.altitude else null,
                accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
            )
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
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastImuEmitMs >= 200L) { // ~5 Hz storage rate
                        lastImuEmitMs = nowMs
                        val g = lastGrav
                        imuBuffer.add(
                            ImuSample(
                                tSec = nowMs / 1000.0,
                                linAx = event.values[0],
                                linAy = event.values[1],
                                linAz = event.values[2],
                                gravX = g[0],
                                gravY = g[1],
                                gravZ = g[2],
                                gyroNormRadS = lastGyroNorm,
                            )
                        )
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (active) return
        active = true
        if (hasLocationPermission() && locationManager != null) {
            val provider = when {
                Build.VERSION.SDK_INT >= 31 && locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER) ->
                    LocationManager.FUSED_PROVIDER
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                    LocationManager.GPS_PROVIDER
                else -> null
            }
            if (provider != null) {
                runCatching {
                    locationManager.requestLocationUpdates(provider, 1000L, 1.0f, locationListener, Looper.getMainLooper())
                }
            }
        }
        if (sensorManager != null) {
            sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
                sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let {
                sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    fun stop() {
        if (!active) return
        active = false
        runCatching { locationManager?.removeUpdates(locationListener) }
        runCatching { sensorManager?.unregisterListener(sensorListener) }
    }

    fun drainGps(): List<GpsSample> {
        val out = gpsBuffer.toList()
        gpsBuffer.clear()
        return out
    }

    fun drainImu(): List<ImuSample> {
        val out = imuBuffer.toList()
        imuBuffer.clear()
        return out
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
}
