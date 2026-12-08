@file:Suppress("ExposedReference")

package net.azisaba.interchatserver.schemas

import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.PlayersTable.uuid
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.dao.id.ULongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.dao.UIntEntity
import org.jetbrains.exposed.v1.dao.UIntEntityClass
import org.jetbrains.exposed.v1.dao.ULongEntity
import org.jetbrains.exposed.v1.dao.ULongEntityClass
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID

object SchemaInterChatServer {
    object PlayersTable : UIntIdTable("players", "id") {
        val uuid = varchar("uuid", length = 36).uniqueIndex() // uuid
        val name = varchar("name", length = 16) // player name
    }

    class Player(id: EntityID<UInt>) : UIntEntity(id) {
        companion object : UIntEntityClass<Player>(PlayersTable)

        var uuid by PlayersTable.uuid
        var name by PlayersTable.name
    }

    object AccessTokensTable : UIntIdTable("access_tokens", "id") {
        val hashedToken = varchar("hashed_token", length = 256).uniqueIndex()
        val playerId = reference("player_id", PlayersTable)
    }

    class AccessToken(id: EntityID<UInt>) : UIntEntity(id) {
        companion object : UIntEntityClass<AccessToken>(AccessTokensTable)

        var hashedToken by AccessTokensTable.hashedToken
        val player by Player referencedOn AccessTokensTable.playerId
    }

    object RefreshTokensTable : UIntIdTable("refresh_tokens", "id") {
        val hashedToken = varchar("hashed_token", length = 256).uniqueIndex()
        val playerId = reference("player_id", PlayersTable)
    }

    class RefreshToken(id: EntityID<UInt>) : UIntEntity(id) {
        companion object : UIntEntityClass<RefreshToken>(RefreshTokensTable)

        var hashedToken by RefreshTokensTable.hashedToken
        val player by Player referencedOn RefreshTokensTable.playerId
    }

    object MessagesTable : ULongIdTable("messages", "id") {
        val guildId = long("guild_id")
        val server = varchar("server", length = 1024)
        val sender = varchar("sender", length = 36) // uuid
        val message = varchar("message", length = 1024)
        val transliteratedMessage = varchar("transliterated_message", length = 1024).nullable()
    }

    class Message(id: EntityID<ULong>) : ULongEntity(id) {
        companion object : ULongEntityClass<Message>(MessagesTable)

        var guildId by MessagesTable.guildId
        var server by MessagesTable.server
        var sender by MessagesTable.sender
        var message by MessagesTable.message
        var transliteratedMessage by MessagesTable.transliteratedMessage
    }

    // Functions

    fun getUsernameById(id: UUID) =
        transaction(DatabaseHolder.database) {
            Player.find { uuid eq id.toString() }.single().name
        }
}
