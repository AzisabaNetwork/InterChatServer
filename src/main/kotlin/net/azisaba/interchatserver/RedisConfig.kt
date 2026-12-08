package net.azisaba.interchatserver

import kotlinx.serialization.Serializable
import net.azisaba.interchat.api.Logger
import net.azisaba.interchat.api.network.JedisBox
import net.azisaba.interchat.api.network.Side
import net.azisaba.interchat.server.InterChatPacketListener

@Serializable
data class RedisConfig(val hostname: String, val port: String, val username: String, val password: String) {
    fun createJedisBox() =
        JedisBox(
            Side.PROXY,
            Logger.getCurrentLogger(),
            InterChatPacketListener,
            hostname,
            port.toInt(),
            username.ifEmpty { null },
            password.ifEmpty { null },
        )
}
