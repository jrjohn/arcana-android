package com.example.arcana

import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.arcana.sync.SyncWorker
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Starts the production [MyApplication] with its real Hilt graph and checks that starting it is
 * enough to get the periodic sync scheduled (README claim "Periodic Background Sync").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MyApplication::class)
class PeriodicSyncOnAppStartTest {

    private lateinit var app: MyApplication

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    private fun scheduledSyncs(): List<WorkInfo> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork(PERIODIC_SYNC).get()

    @Test
    fun `app start schedules one periodic sync that needs network`() {
        val work = scheduledSyncs().single()

        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(TimeUnit.MINUTES.toMillis(15), work.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        assertTrue(work.constraints.requiresBatteryNotLow())
    }

    @Test
    fun `relaunch keeps the existing schedule`() {
        val first = scheduledSyncs().single()

        app.onCreate()

        assertEquals(first.id, scheduledSyncs().single().id)
    }

    @Test
    fun `the application's worker factory constructs SyncWorker through Hilt`() {
        val worker: ListenableWorker = TestListenableWorkerBuilder
            .from(app, SyncWorker::class.java)
            .setWorkerFactory(app.workManagerConfiguration.workerFactory)
            .build()

        assertIs<SyncWorker>(worker)
    }

    @Test
    fun `the scheduled work runs SyncWorker and stays scheduled for a retry when offline`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, app.workManagerConfiguration)
        app.onCreate()
        val id = scheduledSyncs().single().id
        assertEquals(0, scheduledSyncs().single().runAttemptCount)

        // Robolectric's default network has no internet capability, so the real sync reports offline
        requireNotNull(WorkManagerTestInitHelper.getTestDriver(app)).setAllConstraintsMet(id)

        // The attempt only counts if Hilt built the worker and it returned retry: a worker that
        // cannot be constructed fails, which resets periodic work to attempt 0.
        val deadline = System.currentTimeMillis() + 10_000
        while (scheduledSyncs().single().let { it.runAttemptCount != 1 || it.state != WorkInfo.State.ENQUEUED }) {
            check(System.currentTimeMillis() < deadline) { "sync did not run: ${scheduledSyncs()}" }
            Thread.sleep(20)
        }
        assertEquals(id, scheduledSyncs().single().id)
    }

    private companion object {
        const val PERIODIC_SYNC = "periodic_sync_work"
    }
}
