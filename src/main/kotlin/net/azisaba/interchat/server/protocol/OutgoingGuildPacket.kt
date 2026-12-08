package net.azisaba.interchat.server.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@SerialName("guild")
@Serializable
data class OutgoingGuildPacket(val guildId: Long) : OutgoingPacket
