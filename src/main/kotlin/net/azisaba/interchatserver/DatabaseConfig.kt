package net.azisaba.interchatserver

import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.jdbc.Database

@Serializable
data class DatabaseConfig(val url: String, val user: String, val password: String, val driver: String) {
    fun createDatabase() = Database.connect(url, driver, user, password)
}
