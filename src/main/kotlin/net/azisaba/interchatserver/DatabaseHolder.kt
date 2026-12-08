package net.azisaba.interchatserver

import org.jetbrains.exposed.v1.jdbc.Database

object DatabaseHolder {
    lateinit var database: Database
    lateinit var luckPerms: Database

    lateinit var interChatConfig: DatabaseConfig
}
