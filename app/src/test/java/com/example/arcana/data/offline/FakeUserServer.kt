package com.example.arcana.data.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import de.jensklingenberg.ktorfit.Ktorfit
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/** A REST backend with the API's contract that remembers what it is told. Reached through the real client. */
@Singleton
class FakeUserServer @Inject constructor() {
    data class Write(val method: String, val path: String, val body: JsonObject)

    val users = linkedMapOf(1 to user(1, "Ada", "Lovelace", "ada@server.test", "old.png"))
    val writes = CopyOnWriteArrayList<Write>()

    /** Answer for POST, PUT and DELETE instead of doing them */
    @Volatile var writeStatus: HttpStatusCode? = null

    /** The connection breaks while a write is under way */
    @Volatile var dropWrites = false

    /** Runs while the server handles a write, i.e. while the app waits for the answer */
    @Volatile var duringWrite: suspend () -> Unit = {}

    fun field(id: Int, name: String): String? = users.getValue(id)[name]?.jsonPrimitive?.contentOrNull

    fun ktorfit(): Ktorfit = Ktorfit.Builder()
        .baseUrl("https://server.test/api/")
        .httpClient(
            HttpClient(MockEngine { handle(it) }) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                defaultRequest { contentType(ContentType.Application.Json) }
                expectSuccess = true
            }
        )
        .build()

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        if (request.method == HttpMethod.Get) return json(page())

        val body = (request.body as? TextContent)?.let { Json.parseToJsonElement(it.text).jsonObject }
        writes += Write(request.method.value, request.url.encodedPath, body ?: JsonObject(emptyMap()))
        val pause = duringWrite
        duringWrite = {}
        pause()
        if (dropWrites) throw IOException("connection reset")
        writeStatus?.let { return respond("{}", it) }

        if (request.method == HttpMethod.Post) {
            val id = users.keys.max() + 1
            users[id] = JsonObject(EMPTY + body.orEmpty() + ("id" to JsonPrimitive(id)))
            return json(JsonObject(users.getValue(id) + ("id" to JsonPrimitive("$id"))))
        }
        val id = request.url.encodedPath.substringAfterLast('/').toInt()
        val known = users[id] ?: return respond("{}", HttpStatusCode.NotFound)
        if (request.method == HttpMethod.Delete) {
            users.remove(id)
            return respond("", HttpStatusCode.NoContent)
        }
        users[id] = JsonObject(known + body.orEmpty())
        return json(JsonObject(users.getValue(id) - "id"))
    }

    private fun page() = buildJsonObject {
        put("page", 1)
        put("per_page", 6)
        put("total", users.size)
        put("total_pages", 1)
        put("data", JsonArray(users.values.toList()))
    }

    private fun MockRequestHandleScope.json(body: JsonElement) =
        respond(body.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    companion object {
        private val EMPTY = listOf("email", "first_name", "last_name", "avatar").associateWith { JsonPrimitive("") }

        fun user(id: Int, first: String, last: String, email: String, avatar: String) = buildJsonObject {
            put("id", id)
            put("email", email)
            put("first_name", first)
            put("last_name", last)
            put("avatar", avatar)
        }

        /** What the real network monitor sees */
        fun setOnline(context: Context, online: Boolean) {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = ShadowNetworkCapabilities.newInstance()
            if (online) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        }
    }
}
