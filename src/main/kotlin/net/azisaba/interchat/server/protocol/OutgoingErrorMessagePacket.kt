package net.azisaba.interchat.server.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@SerialName("error_message")
@Serializable
data class OutgoingErrorMessagePacket(val message: String, val json: String? = null) : OutgoingPacket
