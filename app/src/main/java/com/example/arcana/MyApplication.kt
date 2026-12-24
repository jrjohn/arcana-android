package com.example.arcana

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.example.arcana.core.analytics.AnalyticsManager
import com.example.arcana.sync.SyncManager
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class MyApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var analyticsManager: AnalyticsManager

    @Inject
    lateinit var syncManager: SyncManager

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        // Initialize analytics and schedule periodic uploads
        analyticsManager.initialize()

        // Push queued offline changes and refresh local data in the background.
        // Unique work with KEEP: every later launch finds the existing schedule and leaves it alone.
        syncManager.schedulePeriodicSync()
    }
}
