package com.example.arcana.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Periodic background sync. Runs the same [Synchronizer] as an on-demand sync, so one failing
 * component never stops the others.
 *
 * A failed run is retried with WorkManager's exponential backoff (30s, 60s, 120s). After
 * [MAX_RETRIES] retries the run is given up with [Result.failure], which for periodic work does
 * not end the schedule: WorkManager resets the attempt count and runs again at the next interval.
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val synchronizer: Synchronizer
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        when {
            synchronizer.sync() -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> {
                Timber.w("SyncWorker: giving up after $MAX_RETRIES retries, waiting for the next interval")
                Result.failure()
            }
        }
    }

    companion object {
        const val MAX_RETRIES = 3
    }
}
