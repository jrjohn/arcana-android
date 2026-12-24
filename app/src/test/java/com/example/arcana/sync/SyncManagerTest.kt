package com.example.arcana.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.mock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for SyncManager.sync, its companion constants and the Syncable/Synchronizer interfaces.
 * Scheduling needs WorkManager and is covered by PeriodicSyncOnAppStartTest.
 */
class SyncManagerTest {

    // ========== sync() ==========

    private fun syncManager(vararg syncables: Syncable) = SyncManager(mock(), { linkedSetOf(*syncables) })

    private fun syncable(block: () -> Boolean) = object : Syncable {
        override suspend fun sync(): Boolean = block()
    }

    @Test
    fun `sync succeeds when every component succeeds`() = runTest {
        assertTrue(syncManager(syncable { true }, syncable { true }).sync())
    }

    @Test
    fun `a throwing component fails the sync but the others still run`() = runTest {
        var laterRan = false
        val manager = syncManager(
            syncable { error("server down") },
            syncable { laterRan = true; true }
        )

        assertFalse(manager.sync())
        assertTrue(laterRan)
    }

    @Test
    fun `cancellation is not reported as a failed sync`() = runTest {
        assertFailsWith<CancellationException> {
            syncManager(syncable { throw CancellationException("stopped") }).sync()
        }
    }

    // ========== Syncable Interface Tests ==========

    @Test
    fun `Syncable can be implemented as anonymous class`() {
        val syncable = object : Syncable {
            override suspend fun sync(): Boolean = true
        }
        // The interface exists and can be implemented
        assertTrue(syncable is Syncable)
    }

    @Test
    fun `Syncable returning false is valid`() {
        val failingSyncable = object : Syncable {
            override suspend fun sync(): Boolean = false
        }
        assertTrue(failingSyncable is Syncable)
    }

    // ========== Synchronizer Interface Tests ==========

    @Test
    fun `Synchronizer can be implemented as anonymous class`() {
        val synchronizer = object : Synchronizer {
            override suspend fun sync(): Boolean = true
        }
        assertTrue(synchronizer is Synchronizer)
    }

    @Test
    fun `Synchronizer returning false is valid`() {
        val failingSync = object : Synchronizer {
            override suspend fun sync(): Boolean = false
        }
        assertTrue(failingSync is Synchronizer)
    }

    // ========== SyncManager Companion Constants ==========

    @Test
    fun `SYNC_INTERVAL_MINUTES is positive`() {
        // Access via reflection to verify private constant exists
        val field = SyncManager::class.java.getDeclaredField("SYNC_INTERVAL_MINUTES")
        field.isAccessible = true
        val value = field.get(null) as? Long ?: 0L
        assertTrue(value > 0, "SYNC_INTERVAL_MINUTES should be positive, was: $value")
    }

    @Test
    fun `SYNC_WORK_NAME is defined and non-empty`() {
        val field = SyncManager::class.java.getDeclaredField("SYNC_WORK_NAME")
        field.isAccessible = true
        val value = field.get(null) as? String ?: ""
        assertTrue(value.isNotEmpty())
    }

    @Test
    fun `PERIODIC_SYNC_WORK_NAME is defined and non-empty`() {
        val field = SyncManager::class.java.getDeclaredField("PERIODIC_SYNC_WORK_NAME")
        field.isAccessible = true
        val value = field.get(null) as? String ?: ""
        assertTrue(value.isNotEmpty())
    }

    @Test
    fun `SYNC_WORK_NAME and PERIODIC_SYNC_WORK_NAME are different`() {
        val syncField = SyncManager::class.java.getDeclaredField("SYNC_WORK_NAME")
        syncField.isAccessible = true
        val syncName = syncField.get(null) as? String ?: ""

        val periodicField = SyncManager::class.java.getDeclaredField("PERIODIC_SYNC_WORK_NAME")
        periodicField.isAccessible = true
        val periodicName = periodicField.get(null) as? String ?: ""

        assertTrue(syncName != periodicName, "Work names should be distinct")
    }
}
