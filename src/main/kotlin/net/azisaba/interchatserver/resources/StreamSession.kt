package net.azisaba.interchatserver.resources

import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchat.server.InterChatPacketListener
import net.azisaba.interchat.server.protocol.OutgoingGuildPacket
import net.azisaba.interchatserver.auth.VerificationStore

internal suspend fun DefaultWebSocketServerSession.handleStream(plainText: Boolean = false) {
    val server = call.request.queryParameters["server"]
        ?: return close(CloseReason(CloseReason.Codes.GOING_AWAY, "server parameter must be specified"))
    val translatable = call.request.queryParameters["translatable"] == "1"
    val socket = ConnectedSocket(server, this, plainText, translatable)

    coroutineScope {
        val authenticationTimeout = launch {
            delay(15_000)
            if (!socket.hasActiveAccess()) socket.closeAccess()
        }

        var accessWatcher: Job? = null
        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val packet = try {
                    Json.decodeFromString<RouteStream.Packet>(frame.readText())
                } catch (_: SerializationException) {
                    close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Invalid packet"))
                    break
                }

                val principal = socket.principal
                if (principal == null) {
                    if (packet !is RouteStream.AuthPacket) continue
                    packet.handle(socket)
                    val authenticated = socket.principal ?: break
                    InterChatPacketListener.sockets += socket
                    if (!socket.hasActiveAccess() || !VerificationStore.isSessionActive(authenticated.sessionId)) {
                        socket.closeAccess()
                        break
                    }
                    authenticationTimeout.cancel()
                    accessWatcher = launch { socket.watchAccess(authenticated.sessionId, authenticated.expiresAt) }
                    socket.sendPacket(OutgoingGuildPacket(socket.getSelectedGuildId()))
                } else {
                    if (!socket.hasActiveAccess()) break
                    packet.handle(socket)
                }
            }
        } finally {
            socket.invalidate()
            InterChatPacketListener.sockets -= socket
            // The socket's lifetime owns its timeout and revocation checks.
            authenticationTimeout.cancel()
            accessWatcher?.cancel()
        }
    }
}

private suspend fun ConnectedSocket.watchAccess(sessionId: Long, expiresAt: Long) {
    while (hasActiveAccess()) {
        val remaining = expiresAt - System.currentTimeMillis()
        if (remaining <= 0) break
        // Every instance observes committed revocations through the shared database.
        delay(minOf(remaining, 1000L))
        if (!hasActiveAccess() || !VerificationStore.isSessionActive(sessionId)) break
    }
    closeAccess()
}
