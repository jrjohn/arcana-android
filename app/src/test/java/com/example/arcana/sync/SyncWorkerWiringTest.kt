package com.example.arcana.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.hilt.work.HiltWorkerFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.arcana.data.local.UserChangeDao
import com.example.arcana.data.local.UserDao
import com.example.arcana.data.remote.ApiService
import com.example.arcana.data.remote.createApiService
import com.example.arcana.di.NetworkModule
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.UserChange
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
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs [SyncWorker] as WorkManager does: built by the Hilt worker factory with the production sync,
 * repository and Room modules. Only the HTTP engine is replaced.
 */
@HiltAndroidTest
@UninstallModules(NetworkModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HiltTestApplication::class)
class SyncWorkerWiringTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var userDao: UserDao
    @Inject lateinit var userChangeDao: UserChangeDao
    @Inject lateinit var server: FakeServer

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        hiltRule.inject()
        goOnline()
        runBlocking {
            userChangeDao.insert(
                UserChange(userId = -5, type = ChangeType.CREATE, name = "Offline User", job = "Developer")
            )
        }
    }

    @Test
    fun `worker pushes queued changes and stores the server's users`() = runBlocking {
        assertEquals(Result.success(), runWorker())

        assertEquals(1, server.requests.count { it == "POST /api/users" })
        assertTrue(userChangeDao.getAll().isEmpty())
        assertEquals("ada@example.com", userDao.getUsers().first().single { it.id == 1 }.email)
    }

    @Test
    fun `server failure asks for a retry, keeps the queue, and the retry delivers it`() = runBlocking {
        server.failing = true
        assertEquals(Result.retry(), runWorker())
        assertEquals(1, userChangeDao.getAll().size)

        server.failing = false
        assertEquals(Result.success(), runWorker(attempt = 1))
        assertTrue(userChangeDao.getAll().isEmpty())
    }

    @Test
    fun `gives up until the next interval once the retries are used`() = runBlocking {
        server.failing = true

        assertEquals(Result.retry(), runWorker(attempt = SyncWorker.MAX_RETRIES - 1))
        assertEquals(Result.failure(), runWorker(attempt = SyncWorker.MAX_RETRIES))
        assertEquals(1, userChangeDao.getAll().size)
    }

    private suspend fun runWorker(attempt: Int = 0): Result =
        TestListenableWorkerBuilder<SyncWorker>(context, runAttemptCount = attempt)
            .setWorkerFactory(workerFactory)
            .build()
            .doWork()

    private fun goOnline() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
    }

    @Singleton
    class FakeServer @Inject constructor() {
        @Volatile var failing = false
        val requests = CopyOnWriteArrayList<String>()

        val engine = MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            val body = if (request.method == HttpMethod.Post) CREATED else USERS
            if (failing) respond("", HttpStatusCode.InternalServerError)
            else respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    }

    @Module
    @InstallIn(SingletonComponent::class)
    object FakeNetworkModule {
        @Provides
        @Singleton
        fun provideKtorfit(server: FakeServer): Ktorfit = Ktorfit.Builder()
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
        fun provideJson(): Json = Json { ignoreUnknownKeys = true }
    }

    private companion object {
        const val CREATED = """{"name":"Offline User","job":"Developer","id":"9"}"""
        const val USERS = """{"page":1,"per_page":6,"total":1,"total_pages":1,"data":[
            {"id":1,"email":"ada@example.com","first_name":"Ada","last_name":"L","avatar":""}]}"""
    }
}
