package com.example.arcana.domain.model

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A change made on this device that the server does not have yet.
 *
 * CREATE and UPDATE hold every field the user can edit. Rows queued before database version 6 may
 * lack [email], [firstName], [lastName] and [avatar]; those fields are then left out of the request.
 *
 * @property refusedCode HTTP status of a permanent refusal. Such a change is kept but not sent again
 * until the user edits the user, asks for a retry or discards it. Null while it waits to be sent.
 */
@Entity
data class UserChange(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val userId: Int,
    val type: ChangeType,
    val name: String? = null,
    val job: String? = null,
    val email: String? = null,
    val firstName: String? = null,
    val lastName: String? = null,
    val avatar: String? = null,
    val refusedCode: Int? = null
) {
    val isRefused: Boolean
        get() = refusedCode != null
}

enum class ChangeType {
    CREATE, UPDATE, DELETE
}

/**
 * Reduces the queue to at most one change per user, because every change holds the full record:
 * - edits of a user who is not on the server yet become part of the CREATE,
 * - a user created and deleted before being sent disappears from the queue,
 * - otherwise the newest change replaces the older ones, refused ones included.
 *
 * The result keeps the id of the newest change it replaces.
 */
fun List<UserChange>.compacted(): List<UserChange> =
    sortedBy { it.id }
        .groupBy { it.userId }
        .values
        .mapNotNull { it.mergedForOneUser() }
        .sortedBy { it.id }

private fun List<UserChange>.mergedForOneUser(): UserChange? {
    val newest = last()
    val isNewUser = any { it.type == ChangeType.CREATE }
    if (newest.type == ChangeType.DELETE) return newest.takeUnless { isNewUser }

    val merged = reduce { older, newer ->
        newer.copy(
            name = newer.name ?: older.name,
            job = newer.job ?: older.job,
            email = newer.email ?: older.email,
            firstName = newer.firstName ?: older.firstName,
            lastName = newer.lastName ?: older.lastName,
            avatar = newer.avatar ?: older.avatar
        )
    }
    return if (isNewUser) merged.copy(type = ChangeType.CREATE) else merged
}
