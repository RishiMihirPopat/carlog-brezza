package com.carlog.app.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.carlog.analytics.DdisHealthAndDriftAnalyzer
import com.carlog.app.CarLogApp
import kotlinx.coroutines.CancellationException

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
        val app = applicationContext as? CarLogApp ?: return Result.failure()

        return try {
            val analysis = app.repository.analyzeAndPersistTrip(tripId) ?: return Result.success()

            // Notify user with trip summary (only for real drives >= 30 s)
            if (analysis.stats.trip.durationS >= 30.0) {
                NotificationHelper.postTripSummary(applicationContext, tripId, analysis.stats)
            }

            // Evaluate 30-trip robust z-score drift & safety alerts across all stored snapshots,
            // notifying only for metrics actually observed in this newly completed trip.
            val tripMetricKeys = analysis.stats.engineHealth.toMetricMap().keys
            if (tripMetricKeys.isNotEmpty()) {
                val snapshots = app.database.dao().getHealthSnapshotsAsc().map { it.metric to it.value }
                val (_, alerts) = DdisHealthAndDriftAnalyzer.evaluateHealthTrends(
                    chronologicalSnapshots = snapshots,
                    cfg = app.configStore.current().health,
                )
                for (alert in alerts.filter { it.metric in tripMetricKeys }.take(2)) {
                    NotificationHelper.postHealthAlert(applicationContext, alert)
                }
            }
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (exc: Exception) {
            Log.e(TAG, "Post-trip analytics failed for trip $tripId (attempt $runAttemptCount)", exc)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "TripAnalyticsWorker"
        private const val KEY_TRIP_ID = "trip_id"
        private const val MAX_RETRIES = 3

        fun enqueue(context: Context, tripId: String) {
            val req = OneTimeWorkRequestBuilder<TripAnalyticsWorker>()
                .setInputData(Data.Builder().putString(KEY_TRIP_ID, tripId).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "trip_analytics_$tripId",
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }
    }
}
