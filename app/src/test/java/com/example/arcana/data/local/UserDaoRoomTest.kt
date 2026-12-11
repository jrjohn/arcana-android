package com.example.arcana.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.arcana.domain.model.User
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Exercises the real Room-generated [UserDao] against an in-memory [AppDatabase]
 * (README claim "Persistent Storage - Room Database").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserDaoRoomTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: UserDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.userDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun insertedUsersAreReadBack() = runTest {
        dao.insertUsers(listOf(User(id = 1, email = "a@x.io"), User(id = 2, email = "b@x.io")))
        assertEquals(listOf(1, 2), dao.getUsers().first().map { it.id }.sorted())
        assertEquals("b@x.io", dao.getUserById(2)?.email)
    }

    @Test
    fun upsertReplacesAndDeleteRemoves() = runTest {
        dao.upsertUser(User(id = 7, firstName = "Old"))
        dao.upsertUser(User(id = 7, firstName = "New"))
        assertEquals("New", dao.getUserById(7)?.firstName)
        dao.deleteUser(User(id = 7))
        assertNull(dao.getUserById(7))
    }
}
