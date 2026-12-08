package net.azisaba.interchatserver

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.config.*
import io.ktor.server.resources.*
import io.ktor.server.resources.post
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.WebSocketRequestHandler
import net.azisaba.interchatserver.handler.handle
import net.azisaba.interchatserver.schemas.SchemaAzisabaAPI
import net.azisaba.interchatserver.schemas.SchemaInterChatServer
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

suspend fun Application.configureRouting() {
    val databaseConfig: DatabaseConfig = property("database")
    val database = Database.connect(
        url = databaseConfig.url,
        user = databaseConfig.user,
        password = databaseConfig.password,
        driver = databaseConfig.driver,
    )
    transaction(database) {
        SchemaUtils.create(
            SchemaInterChatServer.PlayersTable,
            SchemaInterChatServer.AccessTokensTable,
            SchemaInterChatServer.RefreshTokensTable,
            SchemaAzisabaAPI.APIKeyTable,
        )
    }
    routing {
        webSocket<net.azisaba.interchatserver.resources.RouteStream>("/interchat/stream")
        webSocket<net.azisaba.interchatserver.resources.RouteStreamWeb>("/interchat/stream/web")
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
