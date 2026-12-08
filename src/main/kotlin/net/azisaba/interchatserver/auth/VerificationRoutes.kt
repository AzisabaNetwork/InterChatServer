package net.azisaba.interchatserver.auth

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.azisaba.interchat.server.InterChatPacketListener
import java.util.UUID

@Serializable
internal data class VerificationResponse(
    @SerialName("request_id") val requestId: String,
    @SerialName("expires_in") val expiresIn: Long,
)

@Serializable
internal data class ApprovalResponse(
    @SerialName("exchange_code") val exchangeCode: String,
    @SerialName("expires_in") val expiresIn: Long,
)

@Serializable
internal data class TokenResponse(
    @SerialName("token_type") val tokenType: String,
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Long,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("refresh_expires_in") val refreshExpiresIn: Long,
    @SerialName("minecraft_uuid") val minecraftUuid: String,
)

internal fun Route.installVerificationRoutes(verifyIdentity: CloudflareVerifyIdentity) {

    authPost("/verification-requests", perMinute = 30) {
        val body = readBody("minecraft_uuid", "code_challenge", "code_challenge_method")
            ?: return@authPost invalidRequest()
        val uuid = parseUuid(body.getValue("minecraft_uuid")) ?: return@authPost invalidRequest()
        val challenge = decodeCredential(body.getValue("code_challenge")) ?: return@authPost invalidRequest()
        if (body.getValue("code_challenge_method") != "S256") return@authPost invalidRequest()

        call.respond(HttpStatusCode.Created, VerificationStore.create(uuid, challenge))
    }

    authPost("/internal/verification-requests/{request_id}/approve") {
        verifyIdentity.rejection(call)?.let { status ->
            val code = if (status == HttpStatusCode.Forbidden) "forbidden" else "unauthorized"
            return@authPost error(status, code)
        }

        val id = call.parameters["request_id"]?.let(::decodeCredential) ?: return@authPost invalidRequest()
        val body = readBody("minecraft_uuid") ?: return@authPost invalidRequest()
        val uuid = parseUuid(body.getValue("minecraft_uuid")) ?: return@authPost invalidRequest()
        val approval = VerificationStore.approve(id, uuid) ?: return@authPost invalidGrant()
        call.respond(approval)
    }

    authPost("/token/exchange", perMinute = 30) {
        val body = readBody("request_id", "code_verifier", "exchange_code") ?: return@authPost invalidRequest()
        val id = decodeCredential(body.getValue("request_id")) ?: return@authPost invalidRequest()
        val verifier = body.getValue("code_verifier")
        val code = body.getValue("exchange_code")
        if (decodeCredential(verifier) == null || decodeCredential(code) == null) return@authPost invalidRequest()

        val tokens = VerificationStore.exchange(id, verifier, code) ?: return@authPost invalidGrant()
        call.respond(tokens)
    }

    authPost("/token/refresh", perMinute = 120) {
        val refresh = readRefresh() ?: return@authPost invalidRequest()
        val result = VerificationStore.refresh(refresh)
        result.revokedSession?.let { InterChatPacketListener.closeRevokedSession(it) }
        val tokens = result.tokens ?: return@authPost invalidGrant()
        call.respond(tokens)
    }

    authPost("/token/revoke", perMinute = 120) {
        val refresh = readRefresh() ?: return@authPost invalidRequest()
        VerificationStore.revoke(refresh)?.let { InterChatPacketListener.closeRevokedSession(it) }
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.authPost(
    path: String,
    perMinute: Int? = null,
    handle: suspend RoutingContext.() -> Unit,
) {
    val limits = perMinute?.let(::AuthRateLimit)
    post("/v1/auth$path") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val retryAfter = limits?.retryAfter(call.request.origin.remoteHost)
        if (retryAfter != null) {
            call.response.header(HttpHeaders.RetryAfter, retryAfter.toString())
            error(HttpStatusCode.TooManyRequests, "rate_limited")
            return@post
        }
        handle()
    }
}

private suspend fun RoutingContext.readRefresh(): String? =
    readBody("refresh_token")?.get("refresh_token")?.takeIf { decodeCredential(it) != null }

private suspend fun RoutingContext.readBody(vararg fields: String): Map<String, String>? {
    val bytes = call.receiveChannel().readBuffer(2049L).readByteArray()
    if (bytes.size > 2048) return null
    val body = try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    } ?: return null
    if (body.keys != fields.toSet()) return null
    return fields.associateWith { field ->
        val value = body[field] as? JsonPrimitive ?: return null
        if (!value.isString) return null
        value.content
    }
}

private val uuidPattern = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")

private fun parseUuid(value: String): UUID? =
    value.takeIf(uuidPattern::matches)?.let(UUID::fromString)

private suspend fun RoutingContext.invalidRequest() = error(HttpStatusCode.BadRequest, "invalid_request")

private suspend fun RoutingContext.invalidGrant() = error(HttpStatusCode.BadRequest, "invalid_grant")

private suspend fun RoutingContext.error(status: HttpStatusCode, code: String) {
    call.respond(status, mapOf("error" to code))
}

private class AuthRateLimit(private val perMinute: Int) {
    private val counts = mutableMapOf<String, Int>()
    private var resetAt = 0L

    @Synchronized
    fun retryAfter(source: String): Long? {
        val now = System.currentTimeMillis()
        if (now >= resetAt) {
            counts.clear()
            resetAt = now + 60_000
        }

        val count = counts[source] ?: 0
        if (count >= perMinute || (count == 0 && counts.size >= 4096)) {
            return (resetAt - now + 999) / 1000
        }
        counts[source] = count + 1
        return null
    }
}
