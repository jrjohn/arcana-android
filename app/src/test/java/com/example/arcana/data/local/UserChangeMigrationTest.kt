package com.example.arcana.data.local

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.arcana.di.DatabaseModule
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.UserChange
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Opens database files of older app versions with the production [DatabaseModule] and checks that the
 * changes queued by those versions survive. The SQL is what Room generated for schema 5 and 4.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: the app's own would open the database itself
@Config(sdk = [35], application = Application::class)
class UserChangeMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var database: AppDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun `changes queued by version 5 are kept and completed from the local user`(): Unit = runBlocking {
        oldDatabase(version = 5) {
            execSQL(USER_5)
            execSQL(ANALYTICS)
            execSQL("INSERT INTO User VALUES (1,'ada@new.test','Ada','King','new.png',1,1)")
            execSQL("INSERT INTO User VALUES (2,'bob@server.test','Bob','Server','b.png',1,1)")
            execSQL("INSERT INTO User VALUES (-7,'grace@new.test','Grace','Hopper','g.png',1,1)")
            execSQL("INSERT INTO User VALUES (4,'only@new.test','','','',1,1)")
            queueOldChanges()
        }

        val queued = open().userChangeDao().getAll()

        assertEquals(
            listOf(
                // still the edited row: everything the user typed is recovered
                UserChange(1, 1, ChangeType.UPDATE, "Ada King", "Developer", "ada@new.test", "Ada", "King", "new.png"),
                // overwritten by an old sync: only the queued name is the user's
                UserChange(2, 2, ChangeType.UPDATE, "Robert Edited", "Developer"),
                UserChange(3, -7, ChangeType.CREATE, "Grace Hopper", "Developer", "grace@new.test", "Grace", "Hopper", "g.png"),
                UserChange(4, 3, ChangeType.DELETE),
                UserChange(5, 4, ChangeType.UPDATE, "only@new.test", "Developer", "only@new.test", "", "", "")
            ),
            queued
        )
    }

    @Test
    fun `changes queued by version 4 are kept as well`(): Unit = runBlocking {
        oldDatabase(version = 4) {
            execSQL(USER_5)
            execSQL("INSERT INTO User VALUES (1,'ada@new.test','Ada','King','new.png',1,1)")
            queueOldChanges()
        }

        val db = open()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), db.userChangeDao().getAll().map { it.id })
        assertEquals("ada@new.test", db.userChangeDao().getAll().first().email)
        assertNotNull(db.userDao().getUserById(1))
    }

    private fun open(): AppDatabase = DatabaseModule.provideAppDatabase(context).also { database = it }

    private fun oldDatabase(version: Int, fill: SQLiteDatabase.() -> Unit) {
        context.deleteDatabase("arcana.db")
        val file = context.getDatabasePath("arcana.db").apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `UserChange` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`userId` INTEGER NOT NULL, `type` TEXT NOT NULL, `name` TEXT, `job` TEXT)"
            )
            db.fill()
            db.version = version
        }
    }

    private fun SQLiteDatabase.queueOldChanges() {
        execSQL("INSERT INTO UserChange VALUES (1,1,'UPDATE','Ada King','Developer')")
        execSQL("INSERT INTO UserChange VALUES (2,2,'UPDATE','Robert Edited','Developer')")
        execSQL("INSERT INTO UserChange VALUES (3,-7,'CREATE','Grace Hopper','Developer')")
        execSQL("INSERT INTO UserChange VALUES (4,3,'DELETE',NULL,NULL)")
        execSQL("INSERT INTO UserChange VALUES (5,4,'UPDATE','only@new.test','Developer')")
    }

    private companion object {
        const val USER_5 = "CREATE TABLE `User` (`id` INTEGER NOT NULL, `email` TEXT NOT NULL, " +
            "`firstName` TEXT NOT NULL, `lastName` TEXT NOT NULL, `avatar` TEXT NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        const val ANALYTICS = "CREATE TABLE `analytics_events` (`eventId` TEXT NOT NULL, `eventType` TEXT NOT NULL, " +
            "`eventName` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `sessionId` TEXT NOT NULL, `userId` TEXT, " +
            "`screenName` TEXT, `params` TEXT NOT NULL, `deviceInfo` TEXT NOT NULL, `appInfo` TEXT NOT NULL, " +
            "`uploaded` INTEGER NOT NULL, `uploadAttempts` INTEGER NOT NULL, `lastUploadAttempt` INTEGER, " +
            "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`eventId`))"
    }
}
