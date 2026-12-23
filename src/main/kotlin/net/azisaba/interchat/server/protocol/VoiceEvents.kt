package net.azisaba.interchat.server.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class VoiceParticipant(val uuid: String, val muted: Boolean, val ready: Boolean, val published: Boolean)

@Serializable @SerialName("voice_state")
internal data class VoiceState(
    val guildId: Long, val epoch: String, val self: String, val participants: List<VoiceParticipant>,
) : OutgoingPacket

@Serializable @SerialName("voice_left")
internal data class VoiceLeft(val reason: String) : OutgoingPacket

@Serializable @SerialName("voice_error")
internal data class VoiceError(val code: String) : OutgoingPacket

@Serializable @SerialName("voice_mls")
internal data class VoiceMls(val epoch: String, val sender: String, val payload: String) : OutgoingPacket

@Serializable @SerialName("voice_answer")
internal data class VoiceAnswer(val epoch: String, val sdp: String) : OutgoingPacket

@Serializable @SerialName("voice_offer")
internal data class VoiceOffer(val epoch: String, val target: String, val mid: String, val sdp: String) : OutgoingPacket

@Serializable @SerialName("voice_negotiated")
internal data class VoiceNegotiated(val epoch: String) : OutgoingPacket

@Serializable @SerialName("voice_subscription_failed")
internal data class VoiceSubscriptionFailed(
    val epoch: String, val target: String, val retryable: Boolean, val uncertain: Boolean,
) : OutgoingPacket
