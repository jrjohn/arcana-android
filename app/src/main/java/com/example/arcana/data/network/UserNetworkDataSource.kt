package com.example.arcana.data.network

import com.example.arcana.domain.model.User
import com.example.arcana.data.remote.ApiService
import com.example.arcana.data.remote.CreateUserRequest
import com.example.arcana.data.remote.UserDto
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.HttpStatusCode
import timber.log.Timber
import javax.inject.Inject

private val ALREADY_DELETED = setOf(HttpStatusCode.NotFound, HttpStatusCode.Gone)

/** 4xx answers that ask the client to try the same request again later. */
private val TEMPORARY_CLIENT_ERRORS = setOf(
    HttpStatusCode.RequestTimeout,
    HttpStatusCode.TooEarly,
    HttpStatusCode.TooManyRequests
)

/**
 * The HTTP status if the server refused the request for good (any 4xx except 408, 425 and 429).
 * Null for everything that may work later: no connection, timeouts, 5xx.
 */
internal fun Throwable.permanentRefusalCode(): Int? =
    (this as? ClientRequestException)?.response?.status
        ?.takeUnless { it in TEMPORARY_CLIENT_ERRORS }
        ?.value

class UserNetworkDataSource @Inject constructor(
    private val apiService: ApiService,
) {
    suspend fun getUsers(): List<User> {
        Timber.d("API Request: GET /users")
        val response = apiService.getUsers()
        Timber.d("API Response: GET /users - ${response.data.size} users received")
        return response.data.map { it.toUser() }
    }

    suspend fun getUsersWithTotal(): Pair<List<User>, Int> {
        Timber.d("API Request: GET /users (with total)")
        val response = apiService.getUsers()
        Timber.d("API Response: GET /users - ${response.data.size} users, total: ${response.total}")
        return Pair(response.data.map { it.toUser() }, response.total)
    }

    suspend fun getUsersPage(page: Int): Pair<List<User>, Int> {
        Timber.d("API Request: GET /users?page=$page")
        val response = apiService.getUsersPage(page)
        Timber.d("API Response: GET /users?page=$page - ${response.data.size} users, totalPages: ${response.totalPages}")
        return Pair(response.data.map { it.toUser() }, response.totalPages)
    }

    /** @return the id the server gave the new user, or null if the response has no usable id */
    suspend fun createUser(request: CreateUserRequest): Int? {
        Timber.d("API Request: POST /users - name=${request.name}, job=${request.job}")
        val response = apiService.createUser(request)
        Timber.d("API Response: POST /users - id=${response.id}, name=${response.name}, createdAt=${response.createdAt}")
        return response.id?.toIntOrNull()
    }

    suspend fun updateUser(id: Int, request: CreateUserRequest) {
        Timber.d("API Request: PUT /users/$id - name=${request.name}, job=${request.job}")
        val response = apiService.updateUser(id, request)
        Timber.d("API Response: PUT /users/$id - name=${response.name}, job=${response.job}, updatedAt=${response.updatedAt}")
    }

    /** Succeeds as well when the server no longer has the user: that is what the caller asked for. */
    suspend fun deleteUser(id: Int) {
        Timber.d("API Request: DELETE /users/$id")
        try {
            apiService.deleteUser(id)
        } catch (e: ClientRequestException) {
            if (e.response.status !in ALREADY_DELETED) throw e
        }
        Timber.d("API Response: DELETE /users/$id - Success")
    }
}

private fun UserDto.toUser(): User {
    return User(
        id = id,
        email = email,
        firstName = firstName,
        lastName = lastName,
        avatar = avatar
    )
}
