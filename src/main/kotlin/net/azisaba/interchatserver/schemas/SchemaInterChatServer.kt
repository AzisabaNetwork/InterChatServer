@file:Suppress("ExposedReference")

package net.azisaba.interchatserver.schemas

import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.PlayersTable.uuid
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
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

    object VerificationRequestsTable : Table("verification_requests") {
        val requestId = binary("request_id", 32)
        val claimedUuid = uuid("claimed_uuid")
        val challenge = binary("challenge", 32)
        val expiresAt = long("expires_at")
        val approvedUuid = uuid("approved_uuid").nullable()
        val exchangeCodeHash = binary("exchange_code_hash", 32).nullable()
        val exchangeExpiresAt = long("exchange_expires_at").nullable()
        val consumedAt = long("consumed_at").nullable()

        override val primaryKey = PrimaryKey(requestId)
    }

    object LinkSessionsTable : LongIdTable("link_sessions") {
        val minecraftUuid = uuid("minecraft_uuid")
        val expiresAt = long("expires_at")
        val revokedAt = long("revoked_at").nullable()
    }

    object AccessTokensTable : Table("access_tokens") {
        val hashedToken = binary("hashed_token", 32)
        val expiresAt = long("expires_at")
        val sessionId = reference("session_id", LinkSessionsTable)

        override val primaryKey = PrimaryKey(hashedToken)
    }

    object RefreshTokensTable : Table("refresh_tokens") {
        val hashedToken = binary("hashed_token", 32)
        val expiresAt = long("expires_at")
        val sessionId = reference("session_id", LinkSessionsTable)
        val consumedAt = long("consumed_at").nullable()

        override val primaryKey = PrimaryKey(hashedToken)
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
            Player.find { uuid eq id.toString() }.singleOrNull()?.name
        } ?: InterChatApi.userManager.fetchUser(id).join().name()
}
