package net.azisaba.interchatserver.voice

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

// Never log SDP, session URLs, credentials or the upstream response body.
internal class SfuFailure(
    operation: String,
    status: Int?,
    code: String,
    val uncertain: Boolean,
) : Exception("operation=$operation http=${status ?: "none"} code=$code") {
    val retryable = status == 429 || code in setOf(
        "empty_track_error", "not_found_track_error", "retryable_transient_error",
    )
}

internal class CloudflareSFUClient(
    private val appId: String,
    private val token: String,
    private val base: String = "https://rtc.live.cloudflare.com/v1",
) {
    private val http = HttpClient.newHttpClient()

    private suspend fun <T> request(
        operation: String, method: String, path: String, body: JsonObject? = null,
        decode: (JsonObject) -> T,
    ): T {
        val request = HttpRequest.newBuilder(URI.create("$base/apps/$appId/sessions/$path"))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) }
                ?: HttpRequest.BodyPublishers.noBody())
            .build()
        val response = try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        } catch (e: java.io.IOException) {
            throw SfuFailure(operation, null, e.javaClass.simpleName, true)
        }
        val status = response.statusCode()
        try {
            val result = Json.parseToJsonElement(response.body()).jsonObject
            val item = result["tracks"]?.jsonArray?.firstOrNull { "errorCode" in it.jsonObject }
            val error = result["errorCode"] ?: item?.jsonObject?.get("errorCode")
            if (status !in 200..299 || error != null) {
                val code = error?.jsonPrimitive?.content?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) }
                throw SfuFailure(operation, status, code ?: "http_error", (status >= 500 || status == 408) && item == null)
            }
            return decode(result)
        } catch (e: SfuFailure) {
            throw e
        } catch (e: Exception) {
            throw SfuFailure(operation, status, "invalid_response", status in 200..299 || status >= 500 || status == 408)
        }
    }

    private fun description(type: String, sdp: String) = buildJsonObject {
        put("type", type)
        put("sdp", sdp)
    }

    private fun JsonObject.sdp(type: String): String {
        val description = getValue("sessionDescription").jsonObject
        check(description.getValue("type").jsonPrimitive.content == type)
        return description.getValue("sdp").jsonPrimitive.content.also { check(it.isNotBlank()) }
    }

    suspend fun create(): String = request("create", "POST", "new") { result ->
        result.getValue("sessionId").jsonPrimitive.content.also { check(it.matches(Regex("[a-zA-Z0-9_-]+"))) }
    }

    suspend fun publish(session: String, mid: String, offer: String): String {
        return request("publish", "POST", "$session/tracks/new", buildJsonObject {
            put("sessionDescription", description("offer", offer))
            putJsonArray("tracks") {
                addJsonObject {
                    put("location", "local")
                    put("trackName", "mic")
                    put("mid", mid)
                }
            }
        }) { result ->
            check(result.getValue("tracks").jsonArray.single().jsonObject.getValue("mid").jsonPrimitive.content == mid)
            result.sdp("answer")
        }
    }

    suspend fun subscribe(session: String, source: String): Pair<String, String> {
        return request("subscribe", "POST", "$session/tracks/new", buildJsonObject {
            putJsonArray("tracks") {
                addJsonObject {
                    put("location", "remote")
                    put("sessionId", source)
                    put("trackName", "mic")
                }
            }
        }) { result ->
            val mid = result.getValue("tracks").jsonArray.single().jsonObject.getValue("mid").jsonPrimitive.content
            mid to result.sdp("offer")
        }
    }

    suspend fun answer(session: String, sdp: String) {
        request("answer", "PUT", "$session/renegotiate", buildJsonObject {
            put("sessionDescription", description("answer", sdp))
        }) { Unit }
    }

    suspend fun close(session: String, mids: Collection<String>) {
        request("close", "PUT", "$session/tracks/close", buildJsonObject {
            put("force", true)
            putJsonArray("tracks") {
                mids.forEach { mid -> addJsonObject { put("mid", mid) } }
            }
        }) { Unit }
    }
}
