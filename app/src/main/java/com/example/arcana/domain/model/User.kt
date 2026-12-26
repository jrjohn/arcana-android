package com.example.arcana.domain.model

import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity
data class User(
    @PrimaryKey val id: Int,
    val email: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val avatar: String = "",
    val updatedAt: Long = System.currentTimeMillis(), // Local write time; the API sends none, so it never decides a conflict
    val version: Int = 1 // Not used yet: the API has no optimistic locking
) {
    val name: String
        get() = "$firstName $lastName".trim().ifEmpty { email }
}
