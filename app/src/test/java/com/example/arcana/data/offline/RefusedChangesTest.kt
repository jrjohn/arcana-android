package com.example.arcana.data.offline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.arcana.data.local.AppDatabase
import com.example.arcana.data.local.UserDao
import com.example.arcana.data.remote.ApiService
import com.example.arcana.data.remote.createApiService
import com.example.arcana.di.NetworkModule
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.User
import com.example.arcana.domain.model.UserChange
import com.example.arcana.domain.service.UserService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import dagger.hilt.components.SingletonComponent
import de.jensklingenberg.ktorfit.Ktorfit
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What happens to a change the server refuses for good, through the production graph. */
@HiltAndroidTest
@UninstallModules(NetworkModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HiltTestApplication::class)
class RefusedChangesTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var users: UserService
    @Inject lateinit var userDao: UserDao
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var server: FakeUserServer

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = runBlocking {
        hiltRule.inject()
        FakeUserServer.setOnline(context, true)
        assertTrue(users.syncUsers())
        server.writeStatus = HttpStatusCode.UnprocessableEntity
    }

    @After
    fun tearDown() = database.close()

    private suspend fun ada(): User = userDao.getUserById(1)!!
    private suspend fun unsent(): List<UserChange> = users.getUnsentChanges().first()

    @Test
    fun `the user is told about the refusal and finds the change again`() = runBlocking {
        assertFalse(users.updateUser(ada().copy(email = "bad@new.test")))

        val refused = unsent().single()
        assertEquals(422, refused.refusedCode)
        assertEquals(ChangeType.UPDATE, refused.type)
        assertEquals("bad@new.test", refused.email)
    }

    @Test
    fun `retry sends the same change again`() = runBlocking {
        users.updateUser(ada().copy(email = "bad@new.test"))
        server.writeStatus = null
        users.retryRefusedChanges()

        assertEquals("bad@new.test", server.field(1, "email"))
        assertTrue(unsent().isEmpty())
    }

    @Test
    fun `a corrected edit replaces the refused one and is sent`() = runBlocking {
        users.updateUser(ada().copy(email = "bad@new.test", avatar = "new.png"))
        server.writeStatus = null
        assertTrue(users.updateUser(ada().copy(email = "good@new.test")))

        assertEquals("good@new.test", server.field(1, "email"))
        assertEquals("new.png", server.field(1, "avatar"))
        assertTrue(unsent().isEmpty())
    }

    @Test
    fun `a refused creation can be corrected and is then created`() = runBlocking {
        assertFalse(users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "bad@new.test")))
        val local = userDao.getUserById(unsent().single().userId)!!
        server.writeStatus = null
        assertTrue(users.updateUser(local.copy(email = "grace@new.test")))

        assertEquals("grace@new.test", server.field(2, "email"))
        assertEquals(listOf("POST", "POST"), server.writes.map { it.method })
    }

    @Test
    fun `discard brings the server's version back`() = runBlocking {
        users.updateUser(ada().copy(email = "bad@new.test"))
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "bad@new.test"))
        users.discardRefusedChanges()

        assertTrue(unsent().isEmpty())
        assertEquals(listOf("ada@server.test"), userDao.getUsers().first().map { it.email })
    }

    @Test
    fun `discard of a refused deletion brings the user back`() = runBlocking {
        assertFalse(users.deleteUser(1))
        assertNull(userDao.getUserById(1))
        assertEquals("Ada Lovelace", unsent().single().name)
        users.discardRefusedChanges()

        assertNotNull(userDao.getUserById(1))
        assertTrue(1 in server.users)
    }

    @Test
    fun `rate limits, timeouts and server errors are not refusals`() = runBlocking {
        listOf(408, 425, 429, 500, 503).forEach { code ->
            server.writeStatus = HttpStatusCode.fromValue(code)
            assertTrue(users.updateUser(ada().copy(email = "try$code@new.test")), "HTTP $code")
            assertNull(unsent().single().refusedCode, "HTTP $code")
        }
        server.writeStatus = null
        users.syncUsers()
        assertEquals("try503@new.test", server.field(1, "email"))
    }

    @Module
    @InstallIn(SingletonComponent::class)
    object FakeNetworkModule {
        @Provides
        @Singleton
        fun provideKtorfit(server: FakeUserServer): Ktorfit = server.ktorfit()

        @Provides
        fun provideApiService(ktorfit: Ktorfit): ApiService = ktorfit.createApiService()

        @Provides
        fun provideJson(): Json = Json { ignoreUnknownKeys = true }
    }
}
