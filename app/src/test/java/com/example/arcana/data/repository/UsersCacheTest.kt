package com.example.arcana.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.arcana.data.local.AppDatabase
import com.example.arcana.data.repository.impl.OfflineFirstDataRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains

/** The cache of [OfflineFirstDataRepository] with the real Room database under it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UsersCacheTest {

    private val logged = CompletableFuture<String>()
    private val log = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (t != null) logged.complete(message)
        }
    }

    @After
    fun tearDown() = Timber.uproot(log)

    /**
     * On a busy machine the coroutine that fills the cache gets its turn after the database was
     * closed. Uncaught, the error ends the app, or fails whichever test comes next.
     */
    @Test
    fun `a closed database is logged by the cache and not thrown at anybody`() = runTest {
        Timber.plant(log)
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .build()
        val userDao = database.userDao()
        val userChangeDao = database.userChangeDao()
        database.openHelper.writableDatabase
        database.close()

        OfflineFirstDataRepository(userDao, userChangeDao, mock(), mock(), mock(), mock())

        assertContains(logged.get(10, TimeUnit.SECONDS), "Could not read the users")
    }
}
