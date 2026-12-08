package net.azisaba.interchatserver.resources

import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.auth.*
import io.ktor.server.routing.RoutingContext
import kotlinx.serialization.Serializable
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.respondJson

@Suppress("unused")
@Serializable
@Resource("/interchat/guilds")
class RouteGuilds {
    @Serializable
    @Resource("list")
    data class List(val parent: RouteGuilds) : RequestHandler() {
        override suspend fun RoutingContext.handleRequest() {
            val uuid = call.authentication.principal<PlayerIdPrincipal>()?.player ?: return run {
                call.respondJson(mapOf("error" to "not found"), status = HttpStatusCode.NotFound)
            }
            call.respondJson(
                InterChatApi.guildManager.getGuildsOf(uuid).join()
                    .filter { !it.deleted() }
                    .map { guild ->
                        mapOf(
                            "id" to guild.id(),
                            "name" to guild.name(),
                            "format" to guild.format(),
                            "capacity" to guild.capacity(),
                            "deleted" to guild.deleted(),
                            "open" to guild.open(),
                        )
                    }
            )
        }
    }
}
