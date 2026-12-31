package com.oanda.litechart

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Coordinates WorkManager enrollment for alert polling.
 *
 * When alerts are active, a periodic worker is enqueued to poll prices and
 * fire notifications. When no alerts remain, the worker is cancelled.
 *
 * Replaces the foreground-service start/stop logic in PriceAlertService (P3).
 */
object AlertWorkerController {

    private const val WORKER_NAME = "AlertPollWorker"

    fun enqueueAlertPolling(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequest.Builder(
            AlertPollWorker::class.java,
            15, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(WORKER_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancelAlertPolling(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORKER_NAME)
    }
}
