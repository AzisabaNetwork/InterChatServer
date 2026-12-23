package net.azisaba.interchat.server

import io.ktor.websocket.*
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.azisaba.interchat.server.protocol.OutgoingComponentPacket
import net.azisaba.interchat.server.protocol.OutgoingErrorMessagePacket
import net.azisaba.interchat.server.protocol.OutgoingFeedbackPacket
import net.azisaba.interchat.server.protocol.OutgoingMessagePacket
import net.azisaba.interchat.server.protocol.OutgoingPacket
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.CompletionException
import net.azisaba.interchatserver.auth.PlayerIdPrincipal

@Suppress("SqlResolve", "SqlNoDataSourceInspection")
class ConnectedSocket(
    var server: String,
    val connection: DefaultWebSocketSession,
    val plainText: Boolean = false,
    private val translatable: Boolean = false,
) {
    @Volatile
    internal var voiceGuild: Long? = null

    @Volatile
    var principal: PlayerIdPrincipal? = null
        internal set

    @Volatile
    private var revoked = false

    val uuid: UUID?
        get() = principal?.player

    internal fun invalidate() {
        revoked = true
    }

    internal suspend fun closeAccess() {
        invalidate()
        withTimeoutOrNull(1000) {
            connection.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session expired or revoked"))
        }
    }

    internal fun hasActiveSession(): Boolean =
        !revoked && principal?.let { it.sessionExpiresAt > System.currentTimeMillis() } == true

    /**
     * Sends packet to the connected socket
     * @param packet Packet to send
     * @return If the packet was sent successfully
     */
    suspend fun sendPacket(packet: OutgoingPacket): Boolean {
        if (!hasActiveSession()) return false
        return try {
            val normalizedPacket = if (!plainText) {
                packet
            } else {
                when (packet) {
                    is OutgoingComponentPacket -> OutgoingMessagePacket(componentJsonToPlainText(packet.message))
                    is OutgoingFeedbackPacket -> OutgoingMessagePacket(componentJsonToPlainText(packet.json))
                    else -> packet
                }
            }
            connection.send(Json.encodeToString(normalizedPacket))
            true
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            false
        }
    }

    suspend fun sendMessage(message: String) = sendPacket(OutgoingMessagePacket(message))

    suspend fun sendMessage(component: Component) = sendPacket(OutgoingComponentPacket(renderForClient(component)))

    suspend fun sendFeedback(component: Component) = sendPacket(OutgoingFeedbackPacket(renderForClient(component)))

    internal suspend fun sendError(component: Component) = sendPacket(
        OutgoingErrorMessagePacket(
            message = PlainTextComponentSerializer.plainText().serialize(ClientMessage.renderFallback(component)),
            json = if (translatable && !plainText) GsonComponentSerializer.gson().serialize(component) else null,
        )
    )

    private fun renderForClient(component: Component) =
        if (translatable && !plainText) component else ClientMessage.renderFallback(component)

    fun getSelectedGuildId(): Long =
        try {
            InterChatApi.querySql(
                "SELECT p.selected_guild FROM players p JOIN guilds g ON g.id = p.selected_guild AND g.deleted = 0 WHERE p.id = ?",
            ) { statement ->
                statement.setString(1, uuid?.toString() ?: error("uuid is not set"))
                statement.executeQuery().use { if (it.next()) it.getLong(1) else -1L }
            }
        } catch (e: CompletionException) {
            if (e.cause !is NoSuchElementException) throw e
            -1L
        }

    private fun componentJsonToPlainText(json: String): String =
        try {
            val component = GsonComponentSerializer.gson().deserialize(json)
            PlainTextComponentSerializer.plainText().serialize(component)
        } catch (_: Exception) {
            json
        }
}
