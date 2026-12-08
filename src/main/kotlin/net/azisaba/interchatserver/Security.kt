package net.azisaba.interchatserver

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.cors.routing.*
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.schemas.SchemaInterChatServer
import net.azisaba.interchatserver.util.MemoizeFunctions
import net.azisaba.interchatserver.util.TokenUtil
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.*

fun Application.configureSecurity() {
    install(CallLogging)
    install(CORS) {
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Head)
        allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        anyHost()
    }
    TaskScheduler.init()

    authentication {
        bearer("token") {
            realm = "token"
            authenticate { (token) ->
                return@authenticate authSimple(token)
            }
        }
    }
}

fun authSimple(token: String): PlayerIdPrincipal? {
    // Legacy user-based API keys are not supported here
    val accessToken = accessTokenAuthenticator(token)
    if (accessToken != null) {
        return PlayerIdPrincipal(UUID.fromString(accessToken.player.uuid))
    }
    return null
}

private val accessTokenAuthenticator: (String) -> SchemaInterChatServer.AccessToken? = MemoizeFunctions.memoize(1000 * 30) { key ->
    val hashed = TokenUtil.sha256Hex(key)
    transaction(DatabaseHolder.database) {
        SchemaInterChatServer.AccessToken
            .find(SchemaInterChatServer.AccessTokensTable.hashedToken eq hashed)
            .firstOrNull()
    }
}
