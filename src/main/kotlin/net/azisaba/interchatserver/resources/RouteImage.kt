package net.azisaba.interchatserver.resources

import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import net.azisaba.interchatserver.WorkingDirectory
import net.azisaba.interchatserver.handler.RequestHandler
import net.azisaba.interchatserver.util.toUUIDOrNull
import kotlin.io.path.readBytes

@Serializable
@Resource("/v1/image")
class RouteImage : RequestHandler() {
    override suspend fun RoutingContext.handleRequest() {
        val key = call.request.queryParameters["key"]
        val uuid = key?.toUUIDOrNull() ?: return call.respondText("Invalid key", status = HttpStatusCode.BadRequest)
        return call.respondBytes(WorkingDirectory.images.resolve("$uuid.png").readBytes(), ContentType.Image.PNG)
    }
}
