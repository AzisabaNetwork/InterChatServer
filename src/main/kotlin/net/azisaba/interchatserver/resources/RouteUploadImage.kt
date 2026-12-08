package net.azisaba.interchatserver.resources

import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.serialization.Serializable
import net.azisaba.interchatserver.WorkingDirectory
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.handler.respondJson
import java.util.*
import kotlin.io.path.writeBytes

private const val maxBytes = 1024 * 1024 * 8
private val limiter = mutableMapOf<UUID, Long>() // <player, expire>
private val PNG_MAGIC_BYTES = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47,
    0x0D, 0x0A, 0x1A, 0x0A
)

fun ByteArray.isPng(): Boolean {
    if (this.size < PNG_MAGIC_BYTES.size) return false
    return PNG_MAGIC_BYTES.indices.all { i -> this[i] == PNG_MAGIC_BYTES[i] }
}

@Serializable
@Resource("/v1/upload_image")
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
        val data = channel.toByteArray()
        if (!data.isPng()) {
            return call.respondJson(mapOf("error" to "invalid file"), status = HttpStatusCode.BadRequest)
        }
        WorkingDirectory.images.resolve("$randomUuid.png").writeBytes(data)
        call.respondJson(mapOf("status" to "accepted", "uuid" to randomUuid))
    }
}
