package com.example.arcana.domain.repository

import com.example.arcana.domain.model.User
import com.example.arcana.domain.model.UserChange
import kotlinx.coroutines.flow.Flow

interface DataRepository {
    fun getUsers(): Flow<List<User>>
    fun getUserFlow(id: Int): Flow<User?>
    suspend fun getUserById(id: Int): Result<User>
    suspend fun getUsersPage(page: Int): Result<Pair<List<User>, Int>>
    suspend fun getTotalUserCount(): Int

    /**
     * The three writes store the change on the device first and then try to send it.
     * They return false only if the server refused the change; it stays in [getUnsentChanges].
     */
    suspend fun createUser(user: User): Boolean
    suspend fun updateUser(user: User): Boolean
    suspend fun deleteUser(id: Int): Boolean

    /** Changes the server does not have yet, at most one per user, refused ones included. */
    fun getUnsentChanges(): Flow<List<UserChange>>

    /** Sends the refused changes again. */
    suspend fun retryRefusedChanges()

    /** Gives up the refused changes; the next sync brings the server's version back. */
    suspend fun discardRefusedChanges()
}
