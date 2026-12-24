package com.example.arcana.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider

class SyncManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val syncablesProvider: Provider<Set<@JvmSuppressWildcards Syncable>>
) : Synchronizer {

    // Looked up on use: this class is injected into the Application, whose WorkManager
    // configuration (the Hilt worker factory) is only complete once injection has finished.
    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    companion object {
        private const val SYNC_WORK_NAME = "sync_work"
        private const val PERIODIC_SYNC_WORK_NAME = "periodic_sync_work"
        private const val SYNC_INTERVAL_MINUTES = 15L
    }

    override suspend fun sync(): Boolean {
        Timber.d("SyncManager: Starting direct sync (bypassing WorkManager for manual sync)")

        // For manual sync requests, directly call all syncable components
        // This ensures synchronous execution and avoids race conditions
        val syncables = syncablesProvider.get()
        Timber.d("SyncManager: Syncing ${syncables.size} components")

        var allSuccessful = true
        syncables.forEach { syncable ->
            val success = try {
                syncable.sync()
            } catch (e: CancellationException) {
                // Not a sync failure: the caller (or WorkManager) stopped this run
                throw e
            } catch (e: Exception) {
                Timber.e(e, "SyncManager: Sync failed for ${syncable::class.simpleName}")
                false
            }

            if (!success) {
                allSuccessful = false
                Timber.w("SyncManager: Sync failed for ${syncable::class.simpleName}")
            } else {
                Timber.d("SyncManager: Sync succeeded for ${syncable::class.simpleName}")
            }
        }

        Timber.d("SyncManager: Direct sync completed, overall success: $allSuccessful")
        return allSuccessful
    }

    /**
     * Schedules periodic background sync. Called on every app start; the unique work name with
     * [ExistingPeriodicWorkPolicy.KEEP] means only the first call creates a schedule.
     *
     * Runs need a network connection and a battery that is not low. A failed run is retried by
     * [SyncWorker] with WorkManager's exponential backoff.
     *
     * @param intervalMinutes Interval between syncs in minutes (default: 15)
     */
    fun schedulePeriodicSync(intervalMinutes: Long = SYNC_INTERVAL_MINUTES) {
        Timber.d("SyncManager: Scheduling periodic sync every $intervalMinutes minutes")

        val workRequest = PeriodicWorkRequestBuilder<SyncWorker>(
            intervalMinutes,
            TimeUnit.MINUTES
        )
            .setConstraints(createSyncConstraints())
            .addTag(PERIODIC_SYNC_WORK_NAME)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_SYNC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )

        Timber.d("SyncManager: Periodic sync scheduled")
    }

    /**
     * Cancels periodic sync
     */
    fun cancelPeriodicSync() {
        Timber.d("SyncManager: Cancelling periodic sync")
        workManager.cancelUniqueWork(PERIODIC_SYNC_WORK_NAME)
    }

    /**
     * Observes the sync work status
     *
     * @return Flow of WorkInfo for monitoring sync status
     */
    fun observeSyncStatus(): Flow<List<WorkInfo>> {
        return workManager.getWorkInfosForUniqueWorkFlow(SYNC_WORK_NAME)
    }

    /**
     * Checks if sync is currently running
     *
     * @return Flow emitting true when sync is in progress
     */
    fun isSyncing(): Flow<Boolean> {
        return workManager.getWorkInfosForUniqueWorkFlow(SYNC_WORK_NAME)
            .map { workInfos ->
                workInfos.any { it.state == WorkInfo.State.RUNNING }
            }
    }

    private fun createSyncConstraints(): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true) // Don't sync when battery is low
            .build()
    }
}
