package com.example.arcana

import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.arcana.data.worker.AnalyticsUploadWorker
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Starts the production [MyApplication] and checks that this schedules the analytics upload. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MyApplication::class)
class AnalyticsUploadOnAppStartTest {

    @Test
    fun `app start schedules one upload every 6 hours and a relaunch keeps it`() {
        val app = ApplicationProvider.getApplicationContext<MyApplication>()
        val scheduled = {
            WorkManager.getInstance(app).getWorkInfosForUniqueWork(AnalyticsUploadWorker.WORK_NAME).get().single()
        }
        val work = scheduled()

        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertTrue(AnalyticsUploadWorker::class.java.name in work.tags)
        assertEquals(TimeUnit.HOURS.toMillis(6), work.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)

        app.onCreate()
        assertEquals(work.id, scheduled().id)
    }
}
