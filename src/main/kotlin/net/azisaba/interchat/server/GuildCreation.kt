package net.azisaba.interchat.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.azisaba.interchat.api.guild.GuildRole
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object GuildCreation {
    private val namePattern = Regex("[a-zA-Z0-9_.+-]{2,32}")
    private val reservedNames = setOf(
        "create", "format", "chat", "delete", "select", "role", "invite", "kick", "ban", "ban-public", "unban", "pardon",
        "leave", "dontinviteme", "toggleinvites", "accept", "reject", "info", "log", "jp-on", "jp-off",
        "linkdiscord", "unlinkdiscord", "nick", "force-nick", "open", "join", "hideall", "hide-guild", "hide-player",
        "permission", "permissions",
    )
    private const val DEFAULT_FORMAT = "&b[&a%gname&7@&6%server&b] &r%username&a: &r%msg &7%prereplace-b"
    private val cooldownNanos = Duration.ofHours(1).toNanos()
    private val cooldowns = ConcurrentHashMap<UUID, Long>()
    private val locks = Array(64) { Any() }

    sealed interface Result {
        data class Created(val guildId: Long) : Result

        enum class Rejected(val messageKey: String) : Result {
            INVALID_NAME("guild.create.invalid_name"),
            COOLDOWN("guild.create.cooldown"),
            OWNER_LIMIT("guild.create.owner_limit"),
            ALREADY_EXISTS("guild.create.already_exists"),
            UNKNOWN_PLAYER("guild.create.unknown_player"),
        }
    }

    suspend fun create(player: UUID, name: String): Result = withContext(Dispatchers.IO) {
        if (!namePattern.matches(name) || name.lowercase() in reservedNames) {
            return@withContext Result.Rejected.INVALID_NAME
        }

        val now = System.nanoTime()
        cooldowns.entries.removeIf { now - it.value >= cooldownNanos }
        synchronized(locks[Math.floorMod(player.hashCode(), locks.size)]) {
            if (cooldowns[player]?.let { System.nanoTime() - it < cooldownNanos } == true) {
                return@synchronized Result.Rejected.COOLDOWN
            }
            createInDatabase(player, name).also {
                if (it is Result.Created) cooldowns[player] = System.nanoTime()
            }
        }
    }

    private fun createInDatabase(player: UUID, name: String): Result = InterChatApi.getConnection().use { connection ->
        connection.autoCommit = false
        try {
            val result = createGuild(connection, player.toString(), name)
            if (result is Result.Created) connection.commit() else connection.rollback()
            result
        } catch (e: Exception) {
            try {
                connection.rollback()
            } catch (rollbackError: SQLException) {
                e.addSuppressed(rollbackError)
            }
            throw e
        }
    }

    private fun createGuild(connection: Connection, player: String, name: String): Result {
        // Lock the player row before counting to serialize creation across server instances.
        val playerName = connection.prepareStatement("SELECT name FROM players WHERE id = ? FOR UPDATE").use {
            it.setString(1, player)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString("name") else null }
        } ?: return Result.Rejected.UNKNOWN_PLAYER

        val owned = connection.prepareStatement(
            """
            SELECT COUNT(*) FROM guild_members m JOIN guilds g ON g.id = m.guild_id
            WHERE m.uuid = ? AND m.role = ? AND g.deleted = 0
            """.trimIndent(),
        ).use {
            it.setString(1, player)
            it.setString(2, GuildRole.OWNER.name)
            it.executeQuery().use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }
        if (owned >= 3) return Result.Rejected.OWNER_LIMIT

        val guildId = try {
            connection.prepareStatement("INSERT INTO guilds (name, format) VALUES (?, ?)", Statement.RETURN_GENERATED_KEYS).use {
                it.setString(1, name)
                it.setString(2, DEFAULT_FORMAT)
                it.executeUpdate()
                it.generatedKeys.use { keys ->
                    check(keys.next()) { "Guild insert did not return an ID" }
                    keys.getLong(1)
                }
            }
        } catch (e: SQLException) {
            if (e.sqlState == "23000" && e.errorCode == 1062) return Result.Rejected.ALREADY_EXISTS
            throw e
        }

        connection.prepareStatement("INSERT INTO guild_members (guild_id, uuid, role) VALUES (?, ?, ?)").use {
            it.setLong(1, guildId)
            it.setString(2, player)
            it.setString(3, GuildRole.OWNER.name)
            it.executeUpdate()
        }
        connection.prepareStatement("UPDATE players SET selected_guild = ? WHERE id = ?").use {
            it.setLong(1, guildId)
            it.setString(2, player)
            it.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO guild_logs (guild_id, actor, actor_name, time, description) VALUES (?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setLong(1, guildId)
            statement.setString(2, player)
            statement.setString(3, playerName)
            statement.setLong(4, System.currentTimeMillis())
            for (description in listOf("Created guild", "Set owner to $playerName($player)")) {
                statement.setString(5, description)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        return Result.Created(guildId)
    }
}
