package com.example.arcana.data.offline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.arcana.data.local.AppDatabase
import com.example.arcana.data.local.UserChangeDao
import com.example.arcana.data.local.UserDao
import com.example.arcana.data.remote.ApiService
import com.example.arcana.data.remote.createApiService
import com.example.arcana.di.NetworkModule
import com.example.arcana.domain.model.User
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A change made on the device reaches the server and is not lost on the way. Everything between the
 * service and the HTTP engine is the production graph: repositories, Room, queue, mapping, client.
 */
@HiltAndroidTest
@UninstallModules(NetworkModule::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HiltTestApplication::class)
class OfflineChangesDeliveryTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var users: UserService
    @Inject lateinit var userDao: UserDao
    @Inject lateinit var queue: UserChangeDao
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var server: FakeUserServer

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = runBlocking {
        hiltRule.inject()
        online(true)
        assertTrue(users.syncUsers())
    }

    @After
    fun tearDown() = database.close()

    private fun online(value: Boolean) = FakeUserServer.setOnline(context, value)

    private suspend fun ada(): User = userDao.getUserById(1)!!

    private val editedAda: suspend () -> User = {
        ada().copy(firstName = "Augusta", lastName = "King", email = "augusta@new.test", avatar = "new.png")
    }

    @Test
    fun `every field edited offline reaches the server`() = runBlocking {
        online(false)
        users.updateUser(editedAda())
        online(true)
        users.syncUsers()

        assertEquals("Augusta", server.field(1, "first_name"))
        assertEquals("King", server.field(1, "last_name"))
        assertEquals("augusta@new.test", server.field(1, "email"))
        assertEquals("new.png", server.field(1, "avatar"))
        assertEquals("augusta@new.test", ada().email)
        assertTrue(queue.getAll().isEmpty())
    }

    @Test
    fun `a user created offline arrives with every field and is listed once`() = runBlocking {
        online(false)
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "grace@new.test", avatar = "g.png"))
        online(true)
        users.syncUsers()

        assertEquals("grace@new.test", server.field(2, "email"))
        assertEquals("g.png", server.field(2, "avatar"))
        assertEquals(listOf(1, 2), userDao.getUsers().first().map { it.id }.sorted())
    }

    @Test
    fun `a sync that cannot send an edit does not overwrite it`() = runBlocking {
        online(false)
        users.updateUser(editedAda())
        online(true)
        server.writeStatus = HttpStatusCode.InternalServerError
        users.syncUsers()

        assertEquals("augusta@new.test", ada().email)

        server.writeStatus = null
        users.syncUsers()
        assertEquals("augusta@new.test", server.field(1, "email"))
    }

    @Test
    fun `a sync that cannot send a deletion does not bring the user back`() = runBlocking {
        server.dropWrites = true
        users.deleteUser(1)

        assertNull(userDao.getUserById(1))
    }

    @Test
    fun `an edit made while a sync is under way is kept and sent by the next one`() = runBlocking {
        online(false)
        users.updateUser(ada().copy(email = "first@new.test"))
        online(true)
        server.duringWrite = {
            online(false)
            users.updateUser(ada().copy(email = "second@new.test"))
            online(true)
        }
        users.syncUsers()
        assertEquals("second@new.test", ada().email)

        users.syncUsers()
        assertEquals("second@new.test", server.field(1, "email"))
    }

    @Test
    fun `an edit whose connection breaks is kept and sent later`() = runBlocking {
        server.dropWrites = true
        assertTrue(users.updateUser(editedAda()))
        assertEquals("augusta@new.test", ada().email)

        server.dropWrites = false
        users.syncUsers()
        assertEquals("augusta@new.test", server.field(1, "email"))
    }

    @Test
    fun `the online list shows the edit that is not sent yet`() = runBlocking {
        server.dropWrites = true
        users.updateUser(editedAda())
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "grace@new.test"))

        val (page, _) = users.getUsersPage(1).getOrThrow()
        assertEquals(listOf("grace@new.test", "augusta@new.test"), page.map { it.email })
    }

    @Test
    fun `online writes are sent exactly once`() = runBlocking {
        users.updateUser(editedAda())
        assertEquals(listOf("PUT /api/users/1"), server.writes.map { "${it.method} ${it.path}" })
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "grace@new.test"))
        users.deleteUser(1)
        assertEquals(listOf("PUT", "POST", "DELETE"), server.writes.map { it.method })
    }

    @Test
    fun `editing a user created offline changes what is created`() = runBlocking {
        online(false)
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "typo@new.test"))
        val local = userDao.getUsers().first().single { it.email == "typo@new.test" }
        users.updateUser(local.copy(email = "grace@new.test"))
        online(true)
        users.syncUsers()

        assertEquals(listOf("POST"), server.writes.map { it.method })
        assertEquals("grace@new.test", server.field(2, "email"))
        assertTrue(queue.getAll().isEmpty())
    }

    @Test
    fun `an edit made while the creation is under way follows the user to the server's id`() = runBlocking {
        online(false)
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "typo@new.test"))
        val local = userDao.getUsers().first().single { it.email == "typo@new.test" }
        online(true)
        server.duringWrite = {
            online(false)
            users.updateUser(local.copy(email = "grace@new.test"))
            online(true)
        }
        users.syncUsers()
        assertEquals("grace@new.test", userDao.getUserById(2)?.email)

        users.syncUsers()
        assertEquals(listOf("POST /api/users", "PUT /api/users/2"), server.writes.map { "${it.method} ${it.path}" })
        assertEquals("grace@new.test", server.field(2, "email"))
    }

    @Test
    fun `a user created and deleted offline is never sent`() = runBlocking {
        online(false)
        users.createUser(User(id = 0, firstName = "Grace", lastName = "Hopper", email = "grace@new.test"))
        users.deleteUser(userDao.getUsers().first().single { it.id != 1 }.id)
        online(true)
        users.syncUsers()

        assertTrue(server.writes.isEmpty())
        assertTrue(queue.getAll().isEmpty())
    }

    @Test
    fun `a change refused with 4xx is not sent again by later syncs and not lost`() = runBlocking {
        online(false)
        users.updateUser(editedAda())
        online(true)
        server.writeStatus = HttpStatusCode.UnprocessableEntity
        repeat(3) { users.syncUsers() }

        assertEquals(1, server.writes.size)
        assertEquals(1, queue.getAll().size)
        assertEquals("augusta@new.test", ada().email)
    }

    @Test
    fun `a deletion of a user the server no longer has is done`() = runBlocking {
        online(false)
        users.deleteUser(1)
        server.users.clear()
        online(true)
        users.syncUsers()

        assertTrue(queue.getAll().isEmpty())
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
