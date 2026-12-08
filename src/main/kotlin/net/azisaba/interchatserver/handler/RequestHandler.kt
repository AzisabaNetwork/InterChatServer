package net.azisaba.interchatserver.handler

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.Json

abstract class RequestHandler {
    abstract suspend fun RoutingContext.handleRequest()
}

suspend fun RoutingContext.handle(handler: RequestHandler) {
    with(handler) {
        handleRequest()
    }
}

suspend inline fun <reified T> ApplicationCall.respondJson(
    value: T,
    contentType: ContentType? = ContentType.Application.Json,
    status: HttpStatusCode? = null,
    configure: OutgoingContent.() -> Unit = {},
) {
    val text = Json.encodeToString(value)
    val message = TextContent(text, defaultTextContentType(contentType), status).apply(configure)
    respond(message)
}
