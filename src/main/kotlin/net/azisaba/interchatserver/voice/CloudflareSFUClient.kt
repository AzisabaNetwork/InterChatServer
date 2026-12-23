package net.azisaba.interchatserver.voice

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal class CloudflareSFUClient(
    private val appId: String,
    private val token: String,
    private val base: String = "https://rtc.live.cloudflare.com/v1",
) {
    private val http = HttpClient.newHttpClient()

    private suspend fun request(method: String, path: String, body: JsonObject? = null): JsonObject {
        val request = HttpRequest.newBuilder(URI.create("$base/apps/$appId/sessions/$path"))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) }
                ?: HttpRequest.BodyPublishers.noBody())
            .build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        check(response.statusCode() in 200..299)
        val result = Json.parseToJsonElement(response.body()).jsonObject
        check("errorCode" !in result)
        result["tracks"]?.jsonArray?.forEach { check("errorCode" !in it.jsonObject) }
        return result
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

    suspend fun create(): String = request("POST", "new").getValue("sessionId").jsonPrimitive.content
        .also { check(it.matches(Regex("[a-zA-Z0-9_-]+"))) }

    suspend fun publish(session: String, mid: String, offer: String): String {
        val result = request("POST", "$session/tracks/new", buildJsonObject {
            put("sessionDescription", description("offer", offer))
            putJsonArray("tracks") {
                addJsonObject {
                    put("location", "local")
                    put("trackName", "mic")
                    put("mid", mid)
                }
            }
        })
        check(result.getValue("tracks").jsonArray.single().jsonObject.getValue("mid").jsonPrimitive.content == mid)
        return result.sdp("answer")
    }

    suspend fun subscribe(session: String, source: String): Pair<String, String> {
        val result = request("POST", "$session/tracks/new", buildJsonObject {
            putJsonArray("tracks") {
                addJsonObject {
                    put("location", "remote")
                    put("sessionId", source)
                    put("trackName", "mic")
                }
            }
        })
        val mid = result.getValue("tracks").jsonArray.single().jsonObject.getValue("mid").jsonPrimitive.content
        return mid to result.sdp("offer")
    }

    suspend fun answer(session: String, sdp: String) {
        request("PUT", "$session/renegotiate", buildJsonObject {
            put("sessionDescription", description("answer", sdp))
        })
    }

    suspend fun close(session: String, mids: Collection<String>) {
        request("PUT", "$session/tracks/close", buildJsonObject {
            put("force", true)
            putJsonArray("tracks") {
                mids.forEach { mid -> addJsonObject { put("mid", mid) } }
            }
        })
    }
}
