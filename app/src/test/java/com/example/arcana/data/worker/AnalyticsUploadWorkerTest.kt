package com.example.arcana.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorkerFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.arcana.core.analytics.AnalyticsTracker
import com.example.arcana.data.local.dao.AnalyticsEventDao
import com.example.arcana.data.local.entity.AnalyticsEventEntity
import com.example.arcana.data.network.BatchUploadRequest
import com.example.arcana.data.remote.ApiService
import com.example.arcana.data.remote.createApiService
import com.example.arcana.di.NetworkModule
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import dagger.hilt.components.SingletonComponent
import de.jensklingenberg.ktorfit.Ktorfit
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Runs [AnalyticsUploadWorker] as WorkManager does: built by the Hilt worker factory with the
 * production analytics and Room modules. Only the HTTP engine is replaced; nothing leaves the test.
 */
@HiltAndroidTest
@UninstallModules(NetworkModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HiltTestApplication::class)
class AnalyticsUploadWorkerTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var dao: AnalyticsEventDao
    @Inject lateinit var tracker: AnalyticsTracker
    @Inject lateinit var server: FakeAnalyticsServer

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = hiltRule.inject()

    @Test
    fun `a tracked event is posted to the batch endpoint and marked as uploaded`() = runBlocking {
        tracker.trackEvent("button_clicked", mapOf("button" to "save"))
        awaitStoredEvent()

        assertEquals(Result.success(), runWorker())

        assertEquals("POST /api/analytics/events/batch", server.paths.single())
        val event = server.batches.single().events.single()
        assertEquals("button_clicked", event.eventName)
        assertEquals("save", event.params["button"])
        assertEquals(0, dao.getPendingEventCount())
        assertEquals(1, dao.getTotalEventCount())
    }

    @Test
    fun `nothing pending means no request`() = runBlocking {
        assertEquals(Result.success(), runWorker())
        assertTrue(server.paths.isEmpty())
    }

    @Test
    fun `events the server refuses stay pending with one attempt counted`() = runBlocking {
        store(event("ok"), event("refused"))
        server.refusedIds = setOf("refused")

        assertEquals(Result.success(), runWorker())

        assertEquals(mapOf("refused" to 1), pendingAttempts())
        assertEquals(1, server.batches.size)
    }

    @Test
    fun `temporary HTTP errors are retried without counting an attempt`() = runBlocking {
        store(event("a"))
        for (code in listOf(408, 429, 500, 503)) {
            server.status = HttpStatusCode.fromValue(code)
            assertEquals(Result.retry(), runWorker(), "HTTP $code")
        }
        assertEquals(mapOf("a" to 0), pendingAttempts())

        server.status = HttpStatusCode.OK
        assertEquals(Result.success(), runWorker(attempt = 1))
        assertEquals(0, dao.getPendingEventCount())
    }

    @Test
    fun `offline is retried, then left for the next interval, and keeps the events`() = runBlocking {
        store(event("a"))
        for (offline in listOf(IOException("connection reset"), UnresolvedAddressException())) {
            server.failure = offline
            assertEquals(Result.retry(), runWorker())
        }
        assertEquals(Result.failure(), runWorker(attempt = AnalyticsUploadWorker.MAX_RUN_RETRIES))
        assertEquals(mapOf("a" to 0), pendingAttempts())
    }

    @Test
    fun `an endpoint that always rejects cannot make the table grow`() = runBlocking {
        server.status = HttpStatusCode.Unauthorized // what the demo host answers
        store(event("a"))

        repeat(AnalyticsUploadWorker.MAX_RETRY_ATTEMPTS - 1) { previous ->
            assertEquals(Result.failure(), runWorker())
            assertEquals(mapOf("a" to previous + 1), pendingAttempts())
        }
        assertEquals(Result.failure(), runWorker())
        assertEquals(0, dao.getTotalEventCount())
    }

    @Test
    fun `a refused batch and an unreadable answer count as attempts`() = runBlocking {
        store(event("a"))

        server.answer = """{"success":false,"processedCount":0,"message":"no"}"""
        assertEquals(Result.failure(), runWorker())
        server.answer = """{"unexpected":true}"""
        assertEquals(Result.failure(), runWorker())

        assertEquals(mapOf("a" to 2), pendingAttempts())
    }

    @Test
    fun `an undecodable event does not block the others and is dropped in the end`() = runBlocking {
        store(
            event("bad-json", timestamp = 1).copy(deviceInfo = "{not json"),
            event("bad-type", timestamp = 2).copy(eventType = "REMOVED_TYPE"),
            event("good", timestamp = 3)
        )

        assertEquals(Result.success(), runWorker())
        assertEquals(listOf("good"), server.batches.single().events.map { it.eventId })
        assertEquals(mapOf("bad-json" to 1, "bad-type" to 1), pendingAttempts())

        repeat(AnalyticsUploadWorker.MAX_RETRY_ATTEMPTS - 1) { runWorker() }
        assertEquals(0, dao.getPendingEventCount())
    }

    @Test
    fun `one run uploads every waiting batch, oldest first, even after a bad batch`() = runBlocking {
        val size = AnalyticsUploadWorker.BATCH_SIZE
        val undecodable = List(size) { event("bad$it", timestamp = it.toLong()).copy(appInfo = "") }
        val good = List(size + 50) { event("good$it", timestamp = 1_000L + it) }
        store(*(good + undecodable).toTypedArray())

        assertEquals(Result.success(), runWorker())

        assertEquals(listOf(size, 50), server.batches.map { it.events.size })
        assertEquals(good.map { it.eventId }, server.batches.flatMap { b -> b.events.map { it.eventId } })
        assertEquals(undecodable.size, dao.getPendingEventCount())
    }

    @Test
    fun `a run stops after the maximum number of batches`() = runBlocking {
        val limit = AnalyticsUploadWorker.MAX_BATCHES_PER_RUN
        dao.insertAll(List((limit + 1) * AnalyticsUploadWorker.BATCH_SIZE) { event("e$it", timestamp = it.toLong()) })

        assertEquals(Result.success(), runWorker())

        assertEquals(limit, server.batches.size)
        assertEquals(AnalyticsUploadWorker.BATCH_SIZE, dao.getPendingEventCount())
    }

    @Test
    fun `storage is limited to the newest events while uploads are impossible`() = runBlocking {
        val max = AnalyticsEventDao.MAX_STORED_EVENTS
        dao.insertAll(List(max + 3) { event("e$it", timestamp = it.toLong()) })
        server.failure = IOException("offline")

        runWorker()

        assertEquals(max, dao.getTotalEventCount())
        assertEquals("e3", dao.getPendingEvents(limit = 1, run = 0).single().eventId)
    }

    @Test
    fun `the tracker enforces the storage limit without the worker, uploaded events first`() = runBlocking {
        val max = AnalyticsEventDao.MAX_STORED_EVENTS
        dao.insertAll(List(max) { event("e$it", timestamp = it.toLong()) })
        dao.markAsUploaded(listOf("e${max - 1}"))

        tracker.trackEvent("newest", emptyMap())

        val deadline = System.currentTimeMillis() + 10_000
        while (dao.getPendingEventCount() != max || dao.getTotalEventCount() != max) {
            check(System.currentTimeMillis() < deadline) { "limit not enforced: ${dao.getTotalEventCount()}" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `being stopped is not a failed upload`() = runBlocking {
        store(event("a"))
        server.failure = CancellationException("stopped")

        assertFailsWith<CancellationException> { runWorker() }

        assertEquals(mapOf("a" to 0), pendingAttempts())
    }

    private suspend fun runWorker(attempt: Int = 0): Result {
        Thread.sleep(2) // a run is identified by its start time in milliseconds
        return TestListenableWorkerBuilder<AnalyticsUploadWorker>(context, runAttemptCount = attempt)
            .setWorkerFactory(workerFactory)
            .build()
            .doWork()
    }

    private suspend fun store(vararg events: AnalyticsEventEntity) = dao.insertAll(events.toList())

    private suspend fun pendingAttempts(): Map<String, Int> =
        dao.getPendingEvents(limit = 1_000, run = 0).associate { it.eventId to it.uploadAttempts }

    private suspend fun awaitStoredEvent() {
        val deadline = System.currentTimeMillis() + 10_000
        while (dao.getPendingEventCount() == 0) {
            check(System.currentTimeMillis() < deadline) { "event was not stored" }
            Thread.sleep(20)
        }
    }

    private fun event(id: String, timestamp: Long = 1) = AnalyticsEventEntity(
        eventId = id,
        eventType = "USER_ACTION",
        eventName = "test",
        timestamp = timestamp,
        sessionId = "session",
        params = "{}",
        deviceInfo = """{"deviceId":"test-device","manufacturer":"m","model":"m","osVersion":"o",
            "appVersion":"1","locale":"en","timezone":"UTC"}""",
        appInfo = """{"appVersion":"1","buildNumber":"1","isDebug":true}"""
    )

    @Singleton
    class FakeAnalyticsServer @Inject constructor() {
        @Volatile var status = HttpStatusCode.OK
        @Volatile var failure: Exception? = null
        @Volatile var refusedIds = emptySet<String>()
        @Volatile var answer: String? = null
        val paths = CopyOnWriteArrayList<String>()
        val batches = CopyOnWriteArrayList<BatchUploadRequest>()

        val engine = MockEngine { request ->
            failure?.let { throw it }
            paths += "${request.method.value} ${request.url.encodedPath}"
            val batch = Json.decodeFromString<BatchUploadRequest>(request.body.toByteArray().decodeToString())
            batches += batch
            val refused = refusedIds.joinToString(",", "[", "]") { "\"$it\"" }
            respond(
                answer ?: """{"success":true,"processedCount":${batch.events.size},"failedEventIds":$refused}""",
                status,
                headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
    }

    @Module
    @InstallIn(SingletonComponent::class)
    object FakeNetworkModule {
        @Provides
        @Singleton
        fun provideKtorfit(server: FakeAnalyticsServer): Ktorfit = Ktorfit.Builder()
            .baseUrl("https://server.test/api/")
            .httpClient(
                HttpClient(server.engine) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                    defaultRequest { contentType(ContentType.Application.Json) }
                    expectSuccess = true
                }
            )
            .build()

        @Provides
        fun provideApiService(ktorfit: Ktorfit): ApiService = ktorfit.createApiService()

        @Provides
        fun provideJson(): Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
