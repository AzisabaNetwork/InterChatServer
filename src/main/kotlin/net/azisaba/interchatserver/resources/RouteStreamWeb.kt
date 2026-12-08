package net.azisaba.interchatserver.resources

import io.ktor.resources.Resource
import io.ktor.server.websocket.DefaultWebSocketServerSession
import net.azisaba.interchatserver.handler.WebSocketRequestHandler

@Resource("/v1/stream/web")
class RouteStreamWeb : WebSocketRequestHandler() {
    override suspend fun DefaultWebSocketServerSession.handleRequest() = handleStream(plainText = true)
}
