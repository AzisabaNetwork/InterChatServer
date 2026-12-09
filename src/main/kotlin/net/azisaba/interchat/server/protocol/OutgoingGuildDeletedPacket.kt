package net.azisaba.interchat.server.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@SerialName("guild_deleted")
@Serializable
data class OutgoingGuildDeletedPacket(val guildId: Long) : OutgoingPacket
