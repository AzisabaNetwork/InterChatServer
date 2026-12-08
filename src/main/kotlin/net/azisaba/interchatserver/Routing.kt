package net.azisaba.interchatserver

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.resources.*
import io.ktor.server.resources.post
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.WebSocketRequestHandler
import net.azisaba.interchatserver.handler.handle
import net.azisaba.interchatserver.auth.CloudflareVerifyIdentity
import net.azisaba.interchatserver.auth.installVerificationRoutes
import net.azisaba.interchatserver.schemas.SchemaInterChatServer
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

suspend fun Application.configureRouting() {
    transaction(DatabaseHolder.database) {
        SchemaUtils.create(
            SchemaInterChatServer.PlayersTable,
            SchemaInterChatServer.MessagesTable,
            SchemaInterChatServer.VerificationRequestsTable,
            SchemaInterChatServer.LinkSessionsTable,
            SchemaInterChatServer.AccessTokensTable,
            SchemaInterChatServer.RefreshTokensTable,
        )
    }
    routing {
        installVerificationRoutes(
            CloudflareVerifyIdentity(
                environment.config.propertyOrNull("verify.clientCertSha256")?.getString().orEmpty(),
                environment.config.propertyOrNull("verify.trustedProxyAddresses")?.getString() ?: "127.0.0.1",
            )
        )
        webSocket<net.azisaba.interchatserver.resources.RouteStream>("/v1/stream")
        webSocket<net.azisaba.interchatserver.resources.RouteStreamWeb>("/v1/stream/web")
        get<net.azisaba.interchatserver.resources.RouteImage>()

        authenticate("token") {
            get<net.azisaba.interchatserver.resources.RouteGuilds.List>()
            get<net.azisaba.interchatserver.resources.RouteIdentifiedGuilds.Members>()
            get<net.azisaba.interchatserver.resources.RouteUserData>()
            post<net.azisaba.interchatserver.resources.RouteUploadImage>()
        }
    }
}

inline fun <reified T : RequestHandler> Route.get() = this.get<T> { this.handle(it) }
inline fun <reified T : RequestHandler> Route.post() = this.post<T> { this.handle(it) }
inline fun <reified T : WebSocketRequestHandler> Route.webSocket(path: String) = this.webSocket(path) { this.handle(T::class.java.getConstructor().newInstance()) }
