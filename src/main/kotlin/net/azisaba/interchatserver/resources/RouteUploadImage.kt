package net.azisaba.interchatserver.resources

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.HttpStatusCode
import io.ktor.resources.*
import io.ktor.server.auth.authentication
import io.ktor.server.request.receiveChannel
import io.ktor.server.routing.RoutingContext
import io.ktor.utils.io.availableForRead
import kotlinx.serialization.Serializable
import net.azisaba.interchatserver.WorkingDirectory
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.respondJson
import java.util.UUID

private val maxBytes = 1024 * 1024 * 8
private val client = HttpClient(CIO)
private val limiter = mutableMapOf<UUID, Long>() // <player, expire>

@Serializable
@Resource("/interchat/upload_image")
class RouteUploadImage : RequestHandler() {
    override suspend fun RoutingContext.handleRequest() {
        val uuid = call.authentication.principal<PlayerIdPrincipal>()?.player ?: return run {
            call.respondJson(mapOf("error" to "not found"), status = HttpStatusCode.NotFound)
        }
        if (limiter.containsKey(uuid) && limiter[uuid]!! > System.currentTimeMillis()) {
            return call.respondJson(mapOf("error" to "rate limited"), status = HttpStatusCode.TooManyRequests)
        }
        limiter[uuid] = System.currentTimeMillis() + 1000 * 10
        val randomUuid = UUID.randomUUID().toString()
        val channel = call.receiveChannel()
        if (channel.availableForRead > maxBytes) {
            return call.respondJson(mapOf("error" to "file too large"), status = HttpStatusCode.BadRequest)
        }
        WorkingDirectory.writeStream("images/$randomUuid.png", channel)
        call.respondJson(mapOf("status" to "accepted", "uuid" to randomUuid))
    }
}
