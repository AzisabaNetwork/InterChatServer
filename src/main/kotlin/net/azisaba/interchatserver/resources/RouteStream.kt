@file:Suppress("SqlResolve", "SqlNoDataSourceInspection")

package net.azisaba.interchatserver.resources

import io.ktor.resources.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import net.azisaba.interchat.api.data.PlayerPosData
import net.azisaba.interchat.api.data.SenderInfo
import net.azisaba.interchat.api.guild.GuildInviteResult
import net.azisaba.interchat.api.guild.GuildMember
import net.azisaba.interchat.api.guild.GuildRole
import net.azisaba.interchat.api.Logger
import net.azisaba.interchat.api.network.Protocol
import net.azisaba.interchat.api.network.protocol.GuildSoftDeletePacket
import net.azisaba.interchat.api.network.RedisKeys
import net.azisaba.interchat.api.network.protocol.GuildInvitePacket
import net.azisaba.interchat.api.network.protocol.GuildInviteResultPacket
import net.azisaba.interchat.api.network.protocol.GuildMessagePacket
import net.azisaba.interchat.api.network.protocol.PrivateMessagePacket
import net.azisaba.interchat.api.text.KanaTranslator
import net.azisaba.interchat.api.text.MessageFormatter
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchat.server.GuildCreation
import net.azisaba.interchat.server.GuildDeletion
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchat.server.InterChatPacketListener
import net.azisaba.interchat.server.JedisBoxProvider
import net.azisaba.interchat.server.UserDataProviderImpl
import net.azisaba.interchat.server.clientMessage
import net.azisaba.interchat.server.protocol.OutgoingGuildDeletedPacket
import net.azisaba.interchat.server.protocol.OutgoingGuildPacket
import net.azisaba.interchatserver.handler.WebSocketRequestHandler
import net.azisaba.interchatserver.auth.VerificationStore
import net.azisaba.interchatserver.voice.voiceRooms
import net.azisaba.interchatserver.util.DurationUtil
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletionException

@Serializable
@Resource("/v1/stream")
class RouteStream : WebSocketRequestHandler() {
    override suspend fun DefaultWebSocketServerSession.handleRequest() = handleStream()

    @Serializable
    sealed interface Packet {
        suspend fun handle(connection: ConnectedSocket)
    }

    @SerialName("auth")
    @Serializable
    class AuthPacket(@SerialName("access_token") private val accessToken: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            if (connection.uuid == null) {
                val principal = VerificationStore.authenticate(accessToken) ?: run {
                    return connection.connection.close(
                        CloseReason(
                            CloseReason.Codes.GOING_AWAY,
                            "Failed to authenticate you."
                        )
                    )
                }
                connection.principal = principal
            }
        }
    }

    @SerialName("message")
    @Serializable
    data class MessagePacket(val guildId: Long? = null, val message: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            if (InterChatPacketListener.getHideAllUntil(connection.uuid!!) > System.currentTimeMillis()) {
                connection.sendError(clientMessage("error.hide_all"))
                return
            }
            val guildId = guildId ?: connection.getSelectedGuildId()
            if (guildId == -1L) {
                connection.sendError(clientMessage("guild.not_selected"))
                return
            }
            val self = InterChatApi.guildManager.getMember(guildId, connection.uuid!!)
                .exceptionally { if (it is NoSuchElementException || it.cause is NoSuchElementException) null else throw it }
                .join()
            if (self == null || self.guild.join().deleted()) {
                connection.sendError(clientMessage("guild.unavailable"))
                return
            }
            if (self.hiddenByMember()) {
                connection.sendError(clientMessage("error.guild_hidden"))
                return
            }
            var newMessage: String = message
            val transliteratedMessage =
                if (newMessage.startsWith("#")) {
                    newMessage = newMessage.substring(1)
                    null
                } else {
                    val translateKana = InterChatApi.userManager.fetchUser(connection.uuid!!).join().translateKana()
                    if (translateKana) {
                        val suggestions = withContext(Dispatchers.IO) {
                            KanaTranslator.translateSync(newMessage)
                        }
                        suggestions.firstOrNull()
                    } else {
                        null
                    }
                }
            InterChatApi.guildManager.getMember(guildId, connection.uuid!!).exceptionally { null }.join() ?: return
            val guildMessagePacket =
                GuildMessagePacket(guildId, connection.server, connection.uuid!!, message, transliteratedMessage)
            Protocol.GUILD_MESSAGE.send(JedisBoxProvider.jedisBox.pubSubHandler, guildMessagePacket)
        }
    }

    @SerialName("create")
    @Serializable
    data class CreateGuildPacket(val name: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            when (val result = GuildCreation.create(connection.uuid!!, name)) {
                is GuildCreation.Result.Created -> {
                    connection.sendPacket(OutgoingGuildPacket(result.guildId))
                    connection.sendFeedback(clientMessage("guild.created"))
                }
                is GuildCreation.Result.Rejected -> connection.sendError(clientMessage(result.messageKey))
            }
        }
    }

    @SerialName("delete")
    @Serializable
    data class DeleteGuildPacket(val guildId: Long) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val actor = connection.uuid!!
            val result = try {
                withContext(Dispatchers.IO) {
                    InterChatApi.getConnection().use { GuildDeletion.delete(it, actor, guildId) }
                }
            } catch (e: SQLException) {
                Logger.getCurrentLogger().error("Failed to delete guild $guildId", e)
                connection.sendError(clientMessage("guild.delete.failed"))
                return
            }
            when (result) {
                is GuildDeletion.Result.Deleted -> {
                    voiceRooms.deleted(guildId)
                    try {
                        Protocol.GUILD_SOFT_DELETE.send(JedisBoxProvider.jedisBox.pubSubHandler, GuildSoftDeletePacket(guildId, actor))
                    } catch (e: Exception) {
                        Logger.getCurrentLogger().error("Failed to publish soft deletion of guild $guildId", e)
                    }
                    if (!connection.plainText) connection.sendPacket(OutgoingGuildDeletedPacket(guildId))
                    connection.sendPacket(OutgoingGuildPacket(connection.getSelectedGuildId()))
                    connection.sendFeedback(clientMessage("guild.delete.success", Component.text(result.name)).color(NamedTextColor.GREEN))
                }
                is GuildDeletion.Result.Rejected -> {
                    connection.sendPacket(OutgoingGuildPacket(connection.getSelectedGuildId()))
                    connection.sendError(clientMessage(result.messageKey))
                }
            }
        }
    }

    @SerialName("select")
    @Serializable
    data class SelectPacket(val guildId: Long) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            InterChatApi.queryExecutor.query(
                """
                UPDATE players p
                LEFT JOIN guilds g ON g.id = ? AND g.deleted = 0
                LEFT JOIN guild_members m ON m.guild_id = g.id AND m.uuid = p.id
                SET p.selected_guild = ?
                WHERE p.id = ? AND (? = -1 OR m.uuid IS NOT NULL)
                """.trimIndent(),
            ) { ps ->
                ps.setLong(1, guildId)
                ps.setLong(2, guildId)
                ps.setString(3, connection.uuid.toString())
                ps.setLong(4, guildId)
                ps.executeUpdate()
            }
            val selectedGuild = connection.getSelectedGuildId()
            connection.sendPacket(OutgoingGuildPacket(selectedGuild))
            if (selectedGuild != guildId) connection.sendError(clientMessage("guild.unavailable"))
        }
    }

    @SerialName("switch_server")
    @Serializable
    data class SwitchServerPacket(val server: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            connection.server = server
            UserDataProviderImpl.requestDataAsync(connection.uuid!!, server)
            connection.sendPacket(OutgoingGuildPacket(connection.getSelectedGuildId()))
        }
    }

    @SerialName("invite")
    @Serializable
    data class InvitePacket(val player: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val selectedGuild = connection.getSelectedGuildId()
            if (selectedGuild == -1L) return
            val self = InterChatApi.guildManager.getMember(selectedGuild, connection.uuid!!).join()
            // check permission
            if (GuildRole.MODERATOR.ordinal < self.role().ordinal) {
                connection.sendError(clientMessage("error.permission"))
                return
            }
            // resolve uuid
            val user = InterChatApi.getUserByName(connection, player) ?: return
            // check existing member
            try {
                InterChatApi.guildManager.getMember(selectedGuild, user.id()).join()
                connection.sendError(clientMessage("guild.already_member", Component.text(player)))
                return
            } catch (_: CompletionException) {
                // not in guild, that's expected
            }
            // check if player is accepting invites
            if (!user.acceptingInvites()) {
                connection.sendError(clientMessage("guild.invites_disabled", Component.text(player)))
                return
            }
            // check ban
            InterChatApi.guildManager.getBan(selectedGuild, user.id()).join().orElse(null)?.let { ban ->
                val reason = ban.reason()
                val canSeeReason = ban.reasonPublic() || GuildRole.MODERATOR.ordinal >= self.role().ordinal
                val message = if (canSeeReason && reason != null) {
                    clientMessage("guild.banned_reason", Component.text(player), Component.text(reason))
                } else {
                    clientMessage("guild.banned", Component.text(player))
                }
                connection.sendError(message)
                return
            }
            // add invite entry to database
            InterChatApi.queryExecutor.query("INSERT INTO `guild_invites` (`guild_id`, `target`, `actor`, `expires_at`) VALUES (?, ?, ?, ?)") { ps ->
                ps.setLong(1, selectedGuild)
                ps.setString(2, user.id().toString())
                ps.setString(3, self.uuid().toString())
                ps.setLong(4, System.currentTimeMillis() + 1000 * 60 * 5)
                ps.executeUpdate()
            }
            // notify others
            Protocol.GUILD_INVITE.send(
                JedisBoxProvider.jedisBox.pubSubHandler,
                GuildInvitePacket(selectedGuild, self.uuid(), user.id())
            )
        }
    }

    @SerialName("respond_invite")
    @Serializable
    data class RespondInvitePacket(val guildName: String, val accept: Boolean) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val guild = try {
                InterChatApi.guildManager.fetchGuildByName(guildName).join()
            } catch (_: CompletionException) {
                connection.sendError(clientMessage("guild.not_invited", Component.text(guildName)))
                return
            }
            if (guild.deleted()) {
                connection.sendError(clientMessage("guild.unavailable"))
                return
            }
            val invite = try {
                InterChatApi.guildManager.getInvite(guild.id(), connection.uuid!!).join().apply { delete().join() }
            } catch (_: CompletionException) {
                connection.sendError(clientMessage("guild.not_invited", Component.text(guildName)))
                return
            }
            if (accept) {
                // check ban
                if (InterChatApi.checkBan(connection, guild.id(), connection.uuid!!) != null) {
                    return
                }
                // add member to guild
                GuildMember(guild.id(), invite.target(), GuildRole.MEMBER).update().join()
                // set selected guild
                InterChatApi.queryExecutor.query("UPDATE `players` SET `selected_guild` = ? WHERE `id` = ?") { ps ->
                    ps.setLong(1, guild.id())
                    ps.setString(2, connection.uuid.toString())
                    ps.executeUpdate()
                }
                // add log entry
                val actor = InterChatApi.userManager.fetchUser(connection.uuid!!).join()
                InterChatApi.submitLog(guild.id(), actor, "Accepted the invite from " + invite.actor() + " (" + actor.name() + ") and joined the guild")
            } else {
                connection.sendFeedback(clientMessage("guild.invite_declined", Component.text(guild.name())).color(NamedTextColor.GREEN))
            }
            Protocol.GUILD_INVITE_RESULT.send(
                JedisBoxProvider.jedisBox.pubSubHandler,
                GuildInviteResultPacket(invite, if (accept) GuildInviteResult.ACCEPTED else GuildInviteResult.REJECTED)
            )
        }
    }

    @SerialName("nick")
    @Serializable
    data class NickPacket(val nickname: String? = null) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val selectedGuild = connection.getSelectedGuildId()
            if (selectedGuild == -1L) {
                connection.sendError(clientMessage("guild.not_selected"))
                return
            }
            val member = InterChatApi.guildManager.getMember(selectedGuild, connection.uuid!!).join()
            GuildMember(member.guildId(), member.uuid(), member.role(), nickname, member.hiddenByMember()).update().join()
            val feedback = if (nickname == null) {
                clientMessage("guild.nickname_cleared")
            } else {
                clientMessage("guild.nickname_set", Component.text(nickname))
            }
            connection.sendFeedback(feedback.color(NamedTextColor.GREEN))
        }
    }

    @SerialName("toggle_translate")
    @Serializable
    data class ToggleTranslatePacket(val doTranslate: Boolean) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            InterChatApi.queryExecutor.query("UPDATE `players` SET `translate_kana` = ? WHERE `id` = ?") { ps ->
                ps.setBoolean(1, doTranslate)
                ps.setString(2, connection.uuid.toString())
                ps.executeUpdate()
            }
            if (doTranslate) {
                connection.sendFeedback(clientMessage("translation.enabled").color(NamedTextColor.GREEN))
            } else {
                connection.sendFeedback(clientMessage("translation.disabled").color(NamedTextColor.GREEN))
            }
        }
    }

    @SerialName("role")
    @Serializable
    data class RolePacket(
        @SerialName("member")
        val memberName: String,
        @SerialName("role")
        val roleString: String,
    ) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val self = InterChatApi.guildManager.getMember(connection.getSelectedGuildId(), connection.uuid!!).join()
            // resolve uuid
            val user = InterChatApi.getUserByName(connection, memberName) ?: return
            val member = InterChatApi.guildManager.getMember(connection.getSelectedGuildId(), user.id()).join()
            val role = GuildRole.valueOf(roleString.uppercase())
            if (self.role() != GuildRole.OWNER) {
                // member must be owner
                connection.sendError(clientMessage("guild.owner_required"))
                return
            }
            if (member.role() == GuildRole.OWNER && role != GuildRole.OWNER) {
                val owners = self.guild.join().members.join().count { it.role() == GuildRole.OWNER }
                if (owners == 1) {
                    // guild must have at least one owner
                    connection.sendError(clientMessage("guild.last_owner"))
                    return
                }
            }
            member.update(role).join()
            val roleName = clientMessage("guild.role.${role.name.lowercase()}")
            connection.sendFeedback(clientMessage("guild.role_changed", Component.text(user.name()), roleName).color(NamedTextColor.GREEN))
        }
    }

    @SerialName("toggle_invites")
    @Serializable
    data object ToggleInvitesPacket : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val self = InterChatApi.userManager.fetchUser(connection.uuid!!).join()
            InterChatApi.queryExecutor.query("UPDATE `players` SET `accepting_invites` = ? WHERE `id` = ?") { ps ->
                ps.setBoolean(1, !self.acceptingInvites())
                ps.setString(2, connection.uuid.toString())
                ps.executeUpdate()
            }
            if (self.acceptingInvites()) {
                // now false
                connection.sendFeedback(clientMessage("guild.invites_off").color(NamedTextColor.GREEN))
            } else {
                // now true
                connection.sendFeedback(clientMessage("guild.invites_on").color(NamedTextColor.GREEN))
            }
        }
    }

    @SerialName("hide_guild")
    @Serializable
    data object HideGuildPacket : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val guild = InterChatApi.guildManager.fetchGuildById(connection.getSelectedGuildId()).join()
            val self = InterChatApi.guildManager.getMember(connection.getSelectedGuildId(), connection.uuid!!).join()
            GuildMember(self.guildId(), self.uuid(), self.role(), self.nickname(), !self.hiddenByMember()).update().join()
            if (self.hiddenByMember()) {
                // now unhidden
                connection.sendFeedback(clientMessage("guild.unhidden", Component.text(guild.name())).color(NamedTextColor.GREEN))
            } else {
                // now hidden
                connection.sendFeedback(clientMessage("guild.hidden", Component.text(guild.name())).color(NamedTextColor.GREEN))
            }
        }
    }

    @SerialName("hide_all")
    @Serializable
    data class HideAllPacket(val duration: String) : Packet {
        private val disableWords: List<String> = mutableListOf("off", "disable", "disabled", "no")

        override suspend fun handle(connection: ConnectedSocket) {
            val duration = if (duration.isEmpty()) {
                val current = InterChatApi.querySql("SELECT `hide_all_until` FROM `players` WHERE `id` = ?") { ps ->
                    ps.setString(1, connection.uuid.toString())
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            rs.getLong("hide_all_until")
                        } else {
                            0L
                        }
                    }
                }
                if (current < System.currentTimeMillis()) {
                    Duration.ofMinutes(30)
                } else {
                    Duration.ZERO
                }
            } else if (disableWords.contains(duration.lowercase())) {
                Duration.ZERO
            } else {
                try {
                    DurationUtil.convertStringToDuration(duration)
                } catch (_: IllegalArgumentException) {
                    connection.sendError(clientMessage("duration.invalid", Component.text(duration)))
                    return
                }
            }
            if (duration.isNegative || duration.seconds > 30 * 24 * 60 * 60) { // negative or more than 30 days
                connection.sendError(clientMessage("duration.out_of_range"))
                return
            }
            InterChatApi.querySql("UPDATE `players` SET `hide_all_until` = ? WHERE `id` = ?") { ps ->
                ps.setLong(1, System.currentTimeMillis() + duration.toMillis())
                ps.setString(2, connection.uuid.toString())
                ps.executeUpdate()
            }
            if (duration.isZero) {
                connection.sendFeedback(clientMessage("hide_all.disabled").color(NamedTextColor.GREEN))
            } else {
                connection.sendFeedback(clientMessage("hide_all.enabled", DurationUtil.durationComponent(duration)).color(NamedTextColor.GREEN))
            }
        }
    }

    @SerialName("format")
    @Serializable
    data class FormatPacket(val format: String) : Packet {
        private val playerNameVariables = setOf("%playername", "%username", "%username-n")

        override suspend fun handle(connection: ConnectedSocket) {
            if (!format.contains("%msg") || playerNameVariables.none { format.contains(it) }) {
                connection.sendError(
                    clientMessage(
                        "format.invalid",
                        Component.text("%msg"),
                        Component.text("%playername"),
                        Component.text("%username"),
                        Component.text("%username-n"),
                    )
                )
                return
            }
            val self = InterChatApi.guildManager.getMember(connection.getSelectedGuildId(), connection.uuid!!).join()
            if (GuildRole.MODERATOR < self.role()) {
                connection.sendError(clientMessage("error.permission"))
                return
            }
            InterChatApi.querySql("UPDATE `guilds` SET `format` = ? WHERE `id` = ?") { ps ->
                ps.setString(1, format)
                ps.setLong(2, connection.getSelectedGuildId())
                ps.executeUpdate()
            }
            connection.sendFeedback(clientMessage("format.changed", Component.text(format)).color(NamedTextColor.GREEN))
            InterChatApi.submitLog(
                connection.getSelectedGuildId(),
                InterChatApi.userManager.fetchUser(connection.uuid!!).join(),
                "Set format to $format"
            )
        }
    }

    @SerialName("block")
    @Serializable
    data class BlockPacket(val player: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val user = InterChatApi.getUserByName(connection, player) ?: return
            val blocked = InterChatApi.userManager.blockUser(connection.uuid!!, user.id()).join()
            if (blocked) {
                connection.sendFeedback(clientMessage("player.blocked", Component.text(player)).color(NamedTextColor.GREEN))
            } else {
                connection.sendError(clientMessage("player.already_blocked", Component.text(player)))
            }
        }
    }

    @SerialName("unblock")
    @Serializable
    data class UnblockPacket(val player: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val user = InterChatApi.getUserByName(connection, player) ?: return
            InterChatApi.userManager.unblockUser(connection.uuid!!, user.id()).join()
            connection.sendFeedback(clientMessage("player.unblocked", Component.text(player)).color(NamedTextColor.GREEN))
        }
    }

    @SerialName("tell")
    @Serializable
    data class TellPacket(val player: String, val message: String) : Packet {
        override suspend fun handle(connection: ConnectedSocket) {
            val user = InterChatApi.getUserByName(connection, player) ?: return
            if (connection.uuid!! == user.id()) {
                connection.sendError(clientMessage("player.self_message"))
                return
            }
            if (InterChatApi.userManager.isBlocked(connection.uuid!!, user.id()).join()) {
                connection.sendError(clientMessage("player.is_blocked", Component.text(player)))
                return
            }
            val self = InterChatApi.userManager.fetchUser(connection.uuid!!).join()
            var newMessage: String = message
            val transliteratedMessage =
                if (newMessage.startsWith("#")) {
                    newMessage = newMessage.substring(1)
                    null
                } else {
                    val translateKana = InterChatApi.userManager.fetchUser(connection.uuid!!).join().translateKana()
                    if (translateKana) {
                        val suggestions = withContext(Dispatchers.IO) {
                            KanaTranslator.translateSync(newMessage)
                        }
                        suggestions.firstOrNull()
                    } else {
                        null
                    }
                }
            Protocol.PRIVATE_MESSAGE.send(
                JedisBoxProvider.jedisBox.pubSubHandler,
                PrivateMessagePacket(connection.uuid!!, user.id(), connection.server, message, transliteratedMessage)
            )
            val worldPos = try {
                JedisBoxProvider.jedisBox.get(RedisKeys.azisabaReportPlayerPos(connection.uuid!!), PlayerPosData.NETWORK_CODEC).toWorldPos()
            } catch (_: Exception) {
                null
            }
            val info = SenderInfo(self, connection.server, null, worldPos)
            val formatted = MessageFormatter.formatPrivateChat(
                PrivateMessagePacket.FORMAT,
                info,
                user,
                message,
                transliteratedMessage,
                emptyMap()
            )
            connection.sendFeedback(LegacyComponentSerializer.legacyAmpersand().deserialize(formatted)
                .hoverEvent(HoverEvent.showText(clientMessage("chat.hover_write")))
                .clickEvent(ClickEvent.suggestCommand("/cguild tell $player ")))
        }
    }
}
