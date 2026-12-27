package com.carlog.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.carlog.app.MainActivity
import com.carlog.app.R
import com.carlog.model.FullTripStats
import com.carlog.model.HealthAlert

object NotificationHelper {
    const val CHANNEL_RECORDING = "carlog_recording"
    const val CHANNEL_SUMMARY = "carlog_summary"
    const val CHANNEL_ALERTS = "carlog_alerts"

    const val NOTIF_ID_RECORDING = 1001
    const val NOTIF_ID_TRIP_BASE = 2000
    const val NOTIF_ID_FILLUP_BASE = 3000
    const val NOTIF_ID_ALERT_BASE = 4000

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECORDING, "Drive Recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Persistent status while CarLog is connected to your Brezza OBD-II adapter."
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SUMMARY, "Post-Drive Summaries", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Distance, mileage, and Eco Score after each drive."
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Fill-Up & Health Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "1-tap UPI fill-up confirmation, new DTCs, and 1.3 DDiS health drift warnings."
            }
        )
    }

    fun buildRecordingNotification(context: Context, statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            context, 1,
            Intent(context, DriveSessionForegroundService::class.java).setAction(DriveSessionForegroundService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_carlog_launcher)
            .setContentTitle("CarLog Brezza")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    fun postTripSummary(context: Context, tripId: String, stats: FullTripStats) {
        if (!canPost(context)) return
        val locale = java.util.Locale.getDefault()
        val kml = stats.fuel.kmPerL?.let { String.format(locale, "%.1f km/L", it) } ?: "idle"
        val cruise = if (stats.drivetrain.cruiseDistanceKm >= 0.5) {
            String.format(locale, " · Cruise %.1f km", stats.drivetrain.cruiseDistanceKm)
        } else {
            ""
        }
        val text = String.format(
            locale,
            "%.2f km · %s · ₹%.0f · Eco %.0f%s",
            stats.trip.distanceKm, kml, stats.fuel.costInr, stats.behaviour.ecoScore, cruise,
        )
        val openIntent = PendingIntent.getActivity(
            context, tripId.hashCode(),
            Intent(context, MainActivity::class.java).putExtra("open_trip_id", tripId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_SUMMARY)
            .setSmallIcon(R.drawable.ic_carlog_launcher)
            .setContentTitle("Trip Complete (${stats.trip.driveType.replaceFirstChar { it.uppercase(locale) }})")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        notifySafely(context, NOTIF_ID_TRIP_BASE + (tripId.hashCode() and 0x3FF), notif)
    }

    fun postPendingUpiFillup(
        context: Context,
        fillupId: String,
        amountInr: Double,
        litres: Double,
        merchant: String?,
    ) {
        if (!canPost(context)) return
        val locale = java.util.Locale.getDefault()
        val notifId = NOTIF_ID_FILLUP_BASE + (fillupId.hashCode() and 0x3FF)
        val label = merchant ?: "Fuel station"
        val fullPi = actionIntent(context, NotificationActionReceiver.ACTION_CONFIRM_FULL, fillupId, notifId, 11)
        val partialPi = actionIntent(context, NotificationActionReceiver.ACTION_CONFIRM_PARTIAL, fillupId, notifId, 12)
        val ignorePi = actionIntent(context, NotificationActionReceiver.ACTION_IGNORE_FILLUP, fillupId, notifId, 13)

        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_carlog_launcher)
            .setContentTitle("Fuel Fill-Up Detected")
            .setContentText("Unlock device to confirm fill-up")
            .build()

        val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_carlog_launcher)
            .setContentTitle(String.format(locale, "Diesel Fill-Up Detected (₹%.0f)", amountInr))
            .setContentText(String.format(locale, "%s · %.2f L estimated — tap to confirm", label, litres))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .addAction(0, "Full Tank", fullPi)
            .addAction(0, "Partial", partialPi)
            .addAction(0, "Ignore", ignorePi)
            .build()
        notifySafely(context, notifId, notif)
    }

    fun postHealthAlert(context: Context, alert: HealthAlert) {
        if (!canPost(context)) return
        val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_carlog_launcher)
            .setContentTitle("Brezza Health ${alert.severity.uppercase(java.util.Locale.US)}: ${alert.label}")
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.message))
            .setContentText(alert.message)
            .setAutoCancel(true)
            .build()
        notifySafely(context, NOTIF_ID_ALERT_BASE + (alert.metric.hashCode() and 0x3FF), notif)
    }

    private fun actionIntent(
        context: Context,
        action: String,
        fillupId: String,
        notifId: Int,
        reqSalt: Int,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        (fillupId.hashCode() xor reqSalt),
        Intent(context, NotificationActionReceiver::class.java)
            .setAction(action)
            .putExtra(NotificationActionReceiver.EXTRA_FILLUP_ID, fillupId)
            .putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notifySafely(context: Context, notificationId: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently; ignore cleanly
        }
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }
}
