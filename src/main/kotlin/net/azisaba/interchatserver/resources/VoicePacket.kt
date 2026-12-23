package net.azisaba.interchatserver.resources

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchatserver.voice.voiceRooms

@Serializable
internal sealed interface VoicePacket : RouteStream.Packet {
    override suspend fun handle(connection: ConnectedSocket) = voiceRooms.handle(connection, this)
}

@Serializable @SerialName("voice_join")
internal data class Join(val guildId: Long, val encryption: String) : VoicePacket

@Serializable @SerialName("voice_leave")
internal class Leave : VoicePacket

@Serializable
internal sealed interface RoomPacket : VoicePacket {
    val epoch: String
}

@Serializable @SerialName("voice_mute")
internal data class Mute(override val epoch: String, val muted: Boolean) : RoomPacket

@Serializable @SerialName("voice_mls")
internal data class Mls(override val epoch: String, val payload: String, val target: String? = null) : RoomPacket

@Serializable @SerialName("voice_ready")
internal data class Ready(override val epoch: String) : RoomPacket

@Serializable @SerialName("voice_publish")
internal data class Publish(override val epoch: String, val mid: String, val sdp: String) : RoomPacket

@Serializable @SerialName("voice_subscribe")
internal data class Subscribe(override val epoch: String, val target: String) : RoomPacket

@Serializable @SerialName("voice_answer")
internal data class Answer(override val epoch: String, val sdp: String) : RoomPacket

@Serializable @SerialName("voice_connected")
internal data class VoiceConnected(override val epoch: String) : RoomPacket

@Serializable @SerialName("voice_subscription_abort")
internal data class SubscriptionAbort(override val epoch: String, val target: String) : RoomPacket
