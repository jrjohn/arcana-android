package com.example.arcana.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.example.arcana.domain.model.UserChange
import kotlinx.coroutines.flow.Flow

@Dao
interface UserChangeDao {
    @Query("SELECT * FROM UserChange ORDER BY id ASC")
    suspend fun getAll(): List<UserChange>

    @Query("SELECT * FROM UserChange ORDER BY id ASC")
    fun observeAll(): Flow<List<UserChange>>

    @Insert
    suspend fun insert(userChange: UserChange): Long

    @Update
    suspend fun update(userChange: UserChange)

    @Query("DELETE FROM UserChange WHERE id IN (:ids)")
    suspend fun delete(ids: List<Long>)

    @Query("UPDATE UserChange SET refusedCode = :code WHERE id = :id")
    suspend fun markRefused(id: Long, code: Int)

    @Query("UPDATE UserChange SET refusedCode = NULL")
    suspend fun clearRefusals()

    /** Points queued changes of a user created offline at the id the server gave that user. */
    @Query("UPDATE UserChange SET userId = :serverId WHERE userId = :localId")
    suspend fun reassign(localId: Int, serverId: Int)
}
