package com.carlog.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.carlog.analytics.DdisHealthAndDriftAnalyzer
import com.carlog.app.CarLogApp

/**
 * Runs the full Brezza ZDi+ post-trip analytics pipeline off the OBD loop and posts
 * post-drive summary and health drift notifications.
 */
class TripAnalyticsWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val tripId = inputData.getString(KEY_TRIP_ID) ?: return Result.failure()
        val app = applicationContext as CarLogApp
        val analysis = app.repository.analyzeAndPersistTrip(tripId) ?: return Result.success()

        // Notify user with trip summary (only for real drives > 30 s)
        if (analysis.stats.trip.durationS >= 30.0) {
            NotificationHelper.postTripSummary(applicationContext, tripId, analysis.stats)
        }

        // Evaluate 30-trip robust z-score drift & safety alerts across all stored snapshots
        val snapshots = app.database.dao().getHealthSnapshotsAsc().map { it.metric to it.value }
        val (_, alerts) = DdisHealthAndDriftAnalyzer.evaluateHealthTrends(
            chronologicalSnapshots = snapshots,
            cfg = app.configStore.current().health,
        )
        for (alert in alerts.take(2)) {
            NotificationHelper.postHealthAlert(applicationContext, alert)
        }
        return Result.success()
    }

    companion object {
        private const val KEY_TRIP_ID = "trip_id"

        fun enqueue(context: Context, tripId: String) {
            val req = OneTimeWorkRequestBuilder<TripAnalyticsWorker>()
                .setInputData(Data.Builder().putString(KEY_TRIP_ID, tripId).build())
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }
    }
}
