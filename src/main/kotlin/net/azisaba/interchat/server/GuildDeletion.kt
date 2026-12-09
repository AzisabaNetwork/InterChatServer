package net.azisaba.interchat.server

import net.azisaba.interchat.api.guild.GuildRole
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

internal object GuildDeletion {
    sealed interface Result {
        data class Deleted(val name: String) : Result

        enum class Rejected(val messageKey: String) : Result {
            SELECTION_CHANGED("guild.delete.selection_changed"),
            UNAVAILABLE("guild.unavailable"),
            NOT_OWNER("guild.delete.not_owner"),
        }
    }

    fun delete(connection: Connection, actor: UUID, guildId: Long): Result {
        connection.autoCommit = false
        try {
            val result = deleteSelectedGuild(connection, actor.toString(), guildId)
            if (result is Result.Deleted) connection.commit() else connection.rollback()
            return result
        } catch (e: SQLException) {
            try {
                connection.rollback()
            } catch (rollbackError: SQLException) {
                e.addSuppressed(rollbackError)
            }
            throw e
        }
    }

    private fun deleteSelectedGuild(connection: Connection, actor: String, guildId: Long): Result {
        val actorName = connection.prepareStatement(
            "SELECT name FROM players WHERE id = ? AND selected_guild = ? FOR UPDATE",
        ).use {
            it.setString(1, actor)
            it.setLong(2, guildId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        } ?: return Result.Rejected.SELECTION_CHANGED

        val (name, role) = connection.prepareStatement(
            """
            SELECT g.name, m.role FROM guilds g
            LEFT JOIN guild_members m ON m.guild_id = g.id AND m.uuid = ?
            WHERE g.id = ? AND g.deleted = 0
            FOR UPDATE
            """.trimIndent(),
        ).use {
            it.setString(1, actor)
            it.setLong(2, guildId)
            it.executeQuery().use { rows ->
                if (!rows.next()) return Result.Rejected.UNAVAILABLE
                rows.getString(1) to rows.getString(2)
            }
        }
        if (role != GuildRole.OWNER.name) return Result.Rejected.NOT_OWNER

        connection.prepareStatement("UPDATE guilds SET deleted = 1 WHERE id = ?").use {
            it.setLong(1, guildId)
            it.executeUpdate()
        }
        connection.prepareStatement(
            """
            UPDATE players
            SET selected_guild = IF(selected_guild = ?, -1, selected_guild),
                focused_guild = IF(focused_guild = ?, -1, focused_guild)
            WHERE selected_guild = ? OR focused_guild = ?
            """.trimIndent(),
        ).use {
            for (index in 1..4) it.setLong(index, guildId)
            it.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO guild_logs (guild_id, actor, actor_name, time, description) VALUES (?, ?, ?, ?, ?)",
        ).use {
            it.setLong(1, guildId)
            it.setString(2, actor)
            it.setString(3, actorName)
            it.setLong(4, System.currentTimeMillis())
            it.setString(5, "Deleted guild (soft)")
            it.executeUpdate()
        }
        return Result.Deleted(name)
    }
}
