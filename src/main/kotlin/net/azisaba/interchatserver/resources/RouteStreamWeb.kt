@file:Suppress("SqlResolve", "SqlNoDataSourceInspection")

package net.azisaba.interchatserver.resources

import io.ktor.resources.Resource
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.serialization.json.Json
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchat.server.InterChatPacketListener
import net.azisaba.interchatserver.handler.WebSocketRequestHandler

@Resource("/interchat/stream/web")
class RouteStreamWeb : WebSocketRequestHandler() {
    override suspend fun DefaultWebSocketServerSession.handleRequest() {
        val server = call.request.queryParameters["server"] ?: run {
            return close(CloseReason(CloseReason.Codes.GOING_AWAY, "server parameter must be specified"))
        }
        val conn = ConnectedSocket(null, server, this, plainText = true)
        InterChatPacketListener.sockets += conn
        try {
            for (frame in incoming) {
                frame as? Frame.Text ?: continue
                val packet = Json.decodeFromString<RouteStream.Packet>(frame.readText())
                if (conn.uuid == null && packet !is RouteStream.AuthPacket) continue
                packet.handle(conn)
            }
        } finally {
            InterChatPacketListener.sockets -= conn
        }
    }
}
