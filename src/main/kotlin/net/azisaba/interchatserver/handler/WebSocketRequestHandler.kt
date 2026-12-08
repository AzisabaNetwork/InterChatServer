package net.azisaba.interchatserver.handler

import io.ktor.server.websocket.DefaultWebSocketServerSession

abstract class WebSocketRequestHandler {
    abstract suspend fun DefaultWebSocketServerSession.handleRequest()
}

suspend fun DefaultWebSocketServerSession.handle(handler: WebSocketRequestHandler) {
    with(handler) {
        handleRequest()
    }
}
