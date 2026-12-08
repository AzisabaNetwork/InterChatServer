package net.azisaba.interchatserver.resources

import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.routing.RoutingContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.azisaba.interchat.api.data.PlayerPresenceData
import net.azisaba.interchat.api.network.RedisKeys
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchat.server.JedisBoxProvider
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.respondJson
import net.azisaba.interchatserver.schemas.SchemaInterChatServer

@Serializable
@Resource("/interchat/guilds/{id}")
data class RouteIdentifiedGuilds(val id: Long) {
    @Serializable
    @Resource("members")
    data class Members(val parent: RouteIdentifiedGuilds): RequestHandler() {
        override suspend fun RoutingContext.handleRequest() {
            val uuid = call.authentication.principal<PlayerIdPrincipal>()?.player ?: return run {
                call.respondJson(mapOf("error" to "not found"), status = HttpStatusCode.NotFound)
            }
            try {
                val members = InterChatApi.guildManager.getMembers(parent.id).join()
                if (members.none { it.uuid() == uuid }) {
                    return call.respondJson(mapOf("error" to "not found"), status = HttpStatusCode.NotFound)
                }
                call.respondJson(members.map {
                    val presenceData = JedisBoxProvider.jedisBox.getOptional(RedisKeys.playerPresence(it.uuid().toString()), PlayerPresenceData.CODEC, 100, true)
                    val extraData = mutableMapOf<String, JsonElement>()
                    if (presenceData.isPresent) {
                        extraData["presence"] = JsonObject(mapOf(
                            "server" to JsonPrimitive(presenceData.get().server()),
                            "last_seen" to JsonPrimitive(presenceData.get().lastSeen()),
                            "cause" to JsonPrimitive(presenceData.get().cause().name),
                        ))
                    }
                    JsonObject(mapOf(
                        "guild_id" to JsonPrimitive(it.guildId()),
                        "uuid" to JsonPrimitive(it.uuid().toString()),
                        "name" to JsonPrimitive(SchemaInterChatServer.getUsernameById(it.uuid())),
                        "role" to JsonPrimitive(it.role().name),
                        "nickname" to JsonPrimitive(it.nickname()),
                    )) + JsonObject(extraData)
                })
            } catch (e: Exception) {
                if (e is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                e.printStackTrace()
                return call.respondJson(mapOf("error" to "not found"), status = HttpStatusCode.NotFound)
            }
        }
    }
}
