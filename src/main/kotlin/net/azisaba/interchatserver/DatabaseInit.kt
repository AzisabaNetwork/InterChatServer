package net.azisaba.interchatserver

import io.ktor.server.application.Application
import io.ktor.server.config.property
import net.azisaba.interchat.api.InterChatProviderProvider
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchat.server.JedisBoxProvider

fun Application.configureDatabase() {
    DatabaseHolder.database = property<DatabaseConfig>("database").createDatabase()
    DatabaseHolder.luckPerms = property<DatabaseConfig>("luckpermsDatabase").createDatabase()
    DatabaseHolder.interChatConfig = property<DatabaseConfig>("interchatDatabase")
    JedisBoxProvider.jedisBox = property<RedisConfig>("redis").createJedisBox()
    InterChatProviderProvider.register(InterChatApi)
}
