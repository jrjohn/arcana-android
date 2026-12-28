package com.example.arcana.data.repository.impl

import com.example.arcana.core.common.NetworkMonitor
import com.example.arcana.domain.repository.CacheEventBus
import com.example.arcana.domain.repository.CacheInvalidationEvent
import com.example.arcana.domain.repository.DataRepository
import com.example.arcana.data.local.LocalTransaction
import com.example.arcana.data.local.UserChangeDao
import com.example.arcana.data.local.UserDao
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.User
import com.example.arcana.domain.model.UserChange
import com.example.arcana.domain.model.compacted
import com.example.arcana.data.network.UserNetworkDataSource
import com.example.arcana.data.network.permanentRefusalCode
import com.example.arcana.data.remote.CreateUserRequest
import com.example.arcana.sync.Syncable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val DEFAULT_JOB = "Developer"

@Singleton
class OfflineFirstDataRepository @Inject constructor(
    private val userDao: UserDao,
    private val userChangeDao: UserChangeDao,
    private val localTransaction: LocalTransaction,
    private val networkDataSource: UserNetworkDataSource,
    private val networkMonitor: NetworkMonitor,
    private val cacheEventBus: CacheEventBus
) : DataRepository, Syncable {

    companion object {
        private const val PAGE_SIZE = 6
    }

    // ============================================
    // Shared StateFlow Cache (Optimization #1)
    // ============================================
    /**
     * Shared in-memory cache of users
     * - Single source of truth for all ViewModels
     * - Automatically updated from Room Flow
     * - Enables instant access without DB queries
     */
    private val usersCache = MutableStateFlow<Map<Int, User>>(emptyMap())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // Keep cache in sync with database
        // This ensures cache is always up-to-date
        scope.launch {
            // In a flow of its own: getUsers() itself throws when the database is closed
            flow { emitAll(userDao.getUsers()) }
                .catch { error ->
                    // Nobody waits for this coroutine: uncaught, the error would end the app.
                    // Without updates the cache would grow stale, so lookups go to the DB again.
                    Timber.e(error, "Could not read the users, cache is off")
                    emit(emptyList())
                }
                .collect { users ->
                    usersCache.update { users.associateBy { it.id } }
                    Timber.d("UsersCache updated: ${users.size} users")
                }
        }
    }

    override fun getUsers(): Flow<List<User>> {
        // Return Room Flow (reactive to DB changes)
        return userDao.getUsers()
    }

    /**
     * Get user by ID from shared cache (instant, no DB query)
     * Falls back to DB if cache miss
     */
    override suspend fun getUserById(id: Int): Result<User> {
        return try {
            // Try cache first (Optimization #1)
            val cachedUser = usersCache.value[id]
            if (cachedUser != null) {
                Timber.d("Cache HIT for user $id")
                return Result.success(cachedUser)
            }

            // Cache miss - query DB
            Timber.d("Cache MISS for user $id - querying DB")
            val user = userDao.getUserById(id)
            if (user != null) {
                Result.success(user)
            } else {
                Result.failure(Exception("User with id $id not found"))
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to get user by id $id")
            Result.failure(e)
        }
    }

    /**
     * Get reactive Flow for specific user (Optimization #1)
     * Automatically emits when user changes
     */
    override fun getUserFlow(id: Int): Flow<User?> {
        return usersCache.map { cache -> cache[id] }
    }

    override suspend fun getUsersPage(page: Int): Result<Pair<List<User>, Int>> {
        return try {
            if (!networkMonitor.isOnline.first()) {
                // When offline, read from local database
                Timber.d("Offline mode: Reading page $page from local database")
                val allLocalUsers = userDao.getUsers().first()

                // Calculate pagination from local data
                val totalPages = (allLocalUsers.size + PAGE_SIZE - 1) / PAGE_SIZE // Ceiling division

                if (page < 1 || (allLocalUsers.isNotEmpty() && page > totalPages)) {
                    Timber.w("Invalid page $page requested (total pages: $totalPages)")
                    return Result.failure(Exception("Invalid page number"))
                }

                // Get users for requested page
                val startIndex = (page - 1) * PAGE_SIZE
                val endIndex = minOf(startIndex + PAGE_SIZE, allLocalUsers.size)
                val pageUsers = if (startIndex < allLocalUsers.size) {
                    allLocalUsers.subList(startIndex, endIndex)
                } else {
                    emptyList()
                }

                Timber.d("Offline mode: Returning ${pageUsers.size} users for page $page/$totalPages")
                Result.success(Pair(pageUsers, maxOf(totalPages, 1)))
            } else {
                // When online, fetch from network
                Timber.d("Online mode: Fetching page $page from network")
                val (users, totalPages) = networkDataSource.getUsersPage(page)
                Result.success(Pair(withUnsentChanges(page, users), totalPages))
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to get users page $page")
            Result.failure(e)
        }
    }

    /**
     * The server's page with the unsent changes of this device on top. Without it the list would show,
     * and an edit made from the list would send back, the values from before the change.
     */
    private suspend fun withUnsentChanges(page: Int, serverUsers: List<User>): List<User> {
        val unsent = userChangeDao.getAll().compacted()
        val changedIds = unsent.map { it.userId }.toSet()
        val createdHere = if (page == 1) {
            unsent.filter { it.type == ChangeType.CREATE }.mapNotNull { userDao.getUserById(it.userId) }
        } else {
            emptyList()
        }
        return createdHere + serverUsers.mapNotNull { user ->
            if (user.id in changedIds) userDao.getUserById(user.id) else user
        }
    }

    /**
     * Only one sync runs at a time. The background worker, a user-triggered sync and the sync after
     * an online write can overlap; without this each would read the same queue and push it twice.
     */
    private val syncMutex = Mutex()

    override suspend fun sync(): Boolean = syncMutex.withLock { syncLocked() }

    private suspend fun syncLocked(): Boolean {
        if (!networkMonitor.isOnline.first()) {
            Timber.d("Sync skipped: Device is offline")
            return false
        }

        try {
            Timber.d("Starting sync process")
            pushQueuedChanges()

            // Fetch all pages of users from the network
            Timber.d("Fetching all users from network")
            val allNetworkUsers = mutableListOf<User>()
            var currentPage = 1
            var totalPages = 1 // NOSONAR kotlin:S6615

            do {
                val (pageUsers, pages) = networkDataSource.getUsersPage(currentPage)
                totalPages = pages
                allNetworkUsers.addAll(pageUsers)
                Timber.d("Fetched page $currentPage/$totalPages with ${pageUsers.size} users")
                currentPage++
            } while (currentPage <= totalPages)

            Timber.d("Received ${allNetworkUsers.size} total users from network across $totalPages pages")

            storeServerUsers(allNetworkUsers)
            Timber.d("Sync completed successfully")

            // Emit cache invalidation event after successful sync
            cacheEventBus.emit(CacheInvalidationEvent.SyncCompleted)

            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Sync failed for DataRepository")
            return false
        }
    }

    /**
     * The server's version replaces the local one, except for users with a change the server does not
     * have yet (waiting or refused). The API sends no timestamp or version, so there is nothing to
     * compare: an unsent change always wins on this device and overwrites the server once it is sent.
     */
    private suspend fun storeServerUsers(serverUsers: List<User>) = localTransaction.run {
        val unsentIds = userChangeDao.getAll().map { it.userId }.toSet()
        userDao.insertUsers(serverUsers.filterNot { it.id in unsentIds })
    }

    override suspend fun getTotalUserCount(): Int {
        return try {
            if (networkMonitor.isOnline.first()) {
                val (_, total) = networkDataSource.getUsersWithTotal()
                total
            } else {
                userDao.getUsers().first().size
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to get total user count")
            userDao.getUsers().first().size
        }
    }

    override fun getUnsentChanges(): Flow<List<UserChange>> =
        userChangeDao.observeAll().map { it.compacted() }

    override suspend fun createUser(user: User): Boolean {
        // Negative, so it cannot collide with an id of the server
        val localUser = user.copy(id = UUID.randomUUID().hashCode() or Int.MIN_VALUE)
        val changeId = save(localUser, ChangeType.CREATE)
        cacheEventBus.emit(CacheInvalidationEvent.InvalidateAll)
        return sendNow(changeId)
    }

    /** The change is visible in the UI at once and is sent right away if the device is online. */
    override suspend fun updateUser(user: User): Boolean {
        val changeId = save(user, ChangeType.UPDATE)
        cacheEventBus.emit(CacheInvalidationEvent.UserUpdated(user.id))
        return sendNow(changeId)
    }

    /** The user disappears from the UI at once; the server is told right away if the device is online. */
    override suspend fun deleteUser(id: Int): Boolean {
        val changeId = localTransaction.run {
            val name = userDao.getUserById(id)?.name
            userDao.deleteUser(User(id = id))
            userChangeDao.insert(UserChange(userId = id, type = ChangeType.DELETE, name = name))
        }
        cacheEventBus.emit(CacheInvalidationEvent.UserDeleted(id))
        return sendNow(changeId)
    }

    override suspend fun retryRefusedChanges() {
        userChangeDao.clearRefusals()
        sync()
    }

    override suspend fun discardRefusedChanges() {
        localTransaction.run {
            val queue = userChangeDao.getAll()
            val refused = queue.compacted().filter { it.isRefused }
            val refusedUserIds = refused.map { it.userId }.toSet()
            userChangeDao.delete(queue.filter { it.userId in refusedUserIds }.map { it.id })
            // Nobody else knows a user the server refused to create
            refused.filter { it.type == ChangeType.CREATE }.forEach { userDao.deleteUser(User(id = it.userId)) }
        }
        cacheEventBus.emit(CacheInvalidationEvent.InvalidateAll)
        sync()
    }

    /** Stores the user and the queued change together, so neither can exist without the other. */
    private suspend fun save(user: User, type: ChangeType): Long = localTransaction.run {
        userDao.upsertUser(user)
        userChangeDao.insert(
            UserChange(
                userId = user.id,
                type = type,
                name = user.name,
                job = DEFAULT_JOB,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                avatar = user.avatar
            )
        )
    }

    /** @return false if the server refused the change; an unsent change is not a failure */
    private suspend fun sendNow(changeId: Long): Boolean {
        if (!networkMonitor.isOnline.first()) return true
        sync()
        return userChangeDao.getAll().none { it.id == changeId && it.isRefused }
    }

    private suspend fun pushQueuedChanges() {
        val waiting = compactQueue().filterNot { it.isRefused }
        Timber.d("Pushing ${waiting.size} queued changes")

        waiting.forEach { change ->
            try {
                push(change)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refusedCode = e.permanentRefusalCode()
                if (refusedCode == null) {
                    Timber.w(e, "${change.type} for user ${change.userId} stays queued")
                } else {
                    Timber.w("${change.type} for user ${change.userId} refused with HTTP $refusedCode")
                    userChangeDao.markRefused(change.id, refusedCode)
                }
            }
        }
    }

    private suspend fun compactQueue(): List<UserChange> = localTransaction.run {
        val queue = userChangeDao.getAll()
        val compacted = queue.compacted()
        val replaced = queue.map { it.id } - compacted.map { it.id }.toSet()
        if (replaced.isNotEmpty()) userChangeDao.delete(replaced)
        (compacted - queue.toSet()).forEach { userChangeDao.update(it) }
        compacted
    }

    private suspend fun push(change: UserChange) {
        val serverId = when (change.type) {
            ChangeType.CREATE -> networkDataSource.createUser(change.toRequest())
            ChangeType.UPDATE -> {
                networkDataSource.updateUser(change.userId, change.toRequest())
                null
            }
            ChangeType.DELETE -> {
                networkDataSource.deleteUser(change.userId)
                null
            }
        }
        // Dequeue each change as soon as the server has it, even if this run is being stopped
        // (WorkManager cancels the worker when the network drops), so it is not pushed again.
        withContext(NonCancellable) {
            localTransaction.run {
                userChangeDao.delete(listOf(change.id))
                if (serverId != null) adoptServerId(change.userId, serverId)
            }
        }
    }

    /** From now on the user created here is known by the server's id, also in later queued changes. */
    private suspend fun adoptServerId(localId: Int, serverId: Int) {
        userDao.getUserById(localId)?.let { localUser ->
            userDao.deleteUser(localUser)
            userDao.upsertUser(localUser.copy(id = serverId))
        }
        userChangeDao.reassign(localId, serverId)
    }

    private fun UserChange.toRequest() = CreateUserRequest(
        name = requireNotNull(name) { "name is required for $type change" },
        job = job ?: DEFAULT_JOB,
        email = email,
        firstName = firstName,
        lastName = lastName,
        avatar = avatar
    )
}
