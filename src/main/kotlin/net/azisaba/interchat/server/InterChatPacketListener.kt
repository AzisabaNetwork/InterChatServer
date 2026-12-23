package net.azisaba.interchat.server

import kotlinx.coroutines.runBlocking
import net.azisaba.interchat.api.data.PlayerPosData
import net.azisaba.interchat.api.data.SenderInfo
import net.azisaba.interchat.api.guild.GuildInviteResult
import net.azisaba.interchat.api.guild.GuildMember
import net.azisaba.interchat.api.network.PacketListener
import net.azisaba.interchat.api.network.RedisKeys
import net.azisaba.interchat.api.network.protocol.*
import net.azisaba.interchat.api.text.MessageFormatter
import net.azisaba.interchat.api.util.AsyncUtil
import net.azisaba.interchat.server.protocol.OutgoingComponentPacket
import net.azisaba.interchat.server.protocol.OutgoingGuildDeletedPacket
import net.azisaba.interchat.server.protocol.OutgoingGuildPacket
import net.azisaba.interchat.server.protocol.OutgoingWebGuildInvitePacket
import net.azisaba.interchat.server.protocol.OutgoingWebGuildMessagePacket
import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.Logger
import net.azisaba.interchatserver.voice.voiceRooms
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.Message
import net.azisaba.interchatserver.util.MemoizeFunctions
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Collectors

@Suppress("SqlNoDataSourceInspection", "SqlResolve")
object InterChatPacketListener : PacketListener {
    val sockets: MutableSet<ConnectedSocket> = ConcurrentHashMap.newKeySet()

    suspend fun closeRevokedSession(sessionId: Long) {
        val affected = sockets.filter { it.principal?.sessionId == sessionId }
        affected.forEach { it.invalidate() }
        affected.forEach { it.closeAccess() }
    }
    val getHideAllUntil = MemoizeFunctions.memoize<UUID, Long>(10000) { uuid ->
        try {
            InterChatApi.querySql("SELECT `hide_all_until` FROM `players` WHERE `id` = ?") { ps ->
                ps.setString(1, uuid.toString())
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getLong("hide_all_until")
                    } else {
                        0L
                    }
                }
            }
        } catch (_: Exception) {
            0L
        }
    }

    override fun handlePrivateMessage(packet: PrivateMessagePacket) {
        UserDataProviderImpl.requestDataAsync(packet.sender(), packet.server())
        UserDataProviderImpl.requestDataAsync(packet.receiver(), packet.server())
        val senderFuture = InterChatApi.userManager.fetchUser(packet.sender())
        val receiverFuture = InterChatApi.userManager.fetchUser(packet.receiver())
        AsyncUtil.collectAsync(senderFuture, receiverFuture) { sender, receiver ->
            if (sender == null || receiver == null) {
                return@collectAsync
            }
            val pos = try {
                JedisBoxProvider.jedisBox.get(RedisKeys.azisabaReportPlayerPos(sender.id()), PlayerPosData.NETWORK_CODEC)
                    .toWorldPos()
            } catch (_: Exception) {
                null
            }
            val info = SenderInfo(sender, packet.server(), null, pos)
            val formattedText = MessageFormatter.formatPrivateChat(
                PrivateMessagePacket.FORMAT,
                info,
                receiver,
                packet.message(),
                packet.transliteratedMessage(),
                emptyMap(),
            )
            val coloredText =
                LegacyComponentSerializer.legacyAmpersand()
                    .deserialize(formattedText)
                    .let { LegacyComponentSerializer.legacySection().serialize(it) }
            val toRemove = sockets.parallelStream().filter { socket ->
                if (receiver.id() == socket.uuid) {
                    try {
                        if (getHideAllUntil(socket.uuid!!) > System.currentTimeMillis()) {
                            return@filter false // continue loop
                        }
                        if (InterChatApi.userManager.isBlocked(socket.uuid!!, sender.id()).join()) {
                            return@filter false // continue loop
                        }
                    } catch (_: Exception) {
                    }
                    runBlocking {
                        !socket.sendMessage(
                            LegacyComponentSerializer.legacySection().deserialize(coloredText)
                                .hoverEvent(clientMessage("chat.hover_reply").color(NamedTextColor.WHITE))
                                .clickEvent(ClickEvent.suggestCommand("/cguild tell ${sender.name()} "))
                        )
                    }
                } else {
                    false
                }
            }.collect(Collectors.toSet())
            sockets -= toRemove
        }
    }

    override fun handleGuildMessage(packet: GuildMessagePacket) {
        UserDataProviderImpl.requestDataAsync(packet.sender(), packet.server())
        val guildFuture = InterChatApi.guildManager.fetchGuildById(packet.guildId())
        val userFuture = InterChatApi.userManager.fetchUser(packet.sender())
        AsyncUtil.collectAsync(guildFuture, userFuture) { guild, user ->
            if (guild == null || user == null || guild.deleted()) {
                return@collectAsync
            }
            try {
                transaction(DatabaseHolder.database) {
                    Message.new {
                        guildId = packet.guildId()
                        server = packet.server()
                        sender = packet.sender().toString()
                        message = packet.message()
                        transliteratedMessage = packet.transliteratedMessage()
                    }
                }
            } catch (e: Exception) {
                Logger.currentLogger.error("Failed to save message to database: guildId=${packet.guildId()}, server=${packet.server()}, sender=${packet.sender()}, message=${packet.message()}", e)
            }
            val members = guild.members.join()
            val nickname = members.stream().filter { it.uuid() == user.id() }.findAny().map(GuildMember::nickname)
            val pos = try {
                JedisBoxProvider.jedisBox.get(RedisKeys.azisabaReportPlayerPos(user.id()), PlayerPosData.NETWORK_CODEC).toWorldPos()
            } catch (_: Exception) {
                null
            }
            val info = SenderInfo(user, packet.server(), nickname.orElse(null), pos)
            val formattedText = MessageFormatter.format(
                guild.format(),
                guild,
                info,
                packet.message(),
                packet.transliteratedMessage(),
                emptyMap(),
            )
            val coloredText = LegacyComponentSerializer.legacyAmpersand().deserialize(formattedText)
            val toRemove = sockets.parallelStream().filter { socket ->
                if (members.any { m -> !m.hiddenByMember() && m.uuid() == socket.uuid }) {
                    try {
                        if (getHideAllUntil(socket.uuid!!) > System.currentTimeMillis()) {
                            return@filter false // continue loop
                        }
                        if (InterChatApi.userManager.isBlocked(socket.uuid!!, packet.sender()).join()) {
                            return@filter false // continue loop
                        }
                    } catch (_: Exception) {
                    }
                    runBlocking {
                        val sent = if (socket.plainText) {
                            socket.sendPacket(
                                OutgoingWebGuildMessagePacket(
                                    packet.guildId(),
                                    packet.server(),
                                    packet.sender(),
                                    packet.message(),
                                    packet.transliteratedMessage(),
                                )
                            )
                        } else {
                            socket.sendPacket(OutgoingComponentPacket(coloredText))
                        }
                        !sent
                    }
                } else {
                    false
                }
            }.collect(Collectors.toSet())
            sockets -= toRemove
        }
    }

    override fun handleGuildInvite(packet: GuildInvitePacket) {
        val guildFuture = InterChatApi.guildManager.fetchGuildById(packet.guildId())
        val fromFuture = InterChatApi.userManager.fetchUser(packet.from())
        val toFuture = InterChatApi.userManager.fetchUser(packet.to())
        AsyncUtil.collectAsync(guildFuture, fromFuture, toFuture) { guild, from, to ->
            if (guild == null || from == null || to == null) {
                return@collectAsync
            }
            val members = guild.members.join().map { it.uuid() }
            val message = clientMessage(
                "invite.announced",
                Component.text(from.name(), NamedTextColor.AQUA),
                Component.text(to.name(), NamedTextColor.AQUA),
                Component.text(guild.name(), NamedTextColor.AQUA),
            ).color(NamedTextColor.GOLD)
            runBlocking {
                sockets.forEach { socket ->
                    if (socket.plainText) {
                        if (socket.uuid == to.id() || socket.uuid in members) {
                            socket.sendPacket(
                                OutgoingWebGuildInvitePacket(
                                    guild.id(),
                                    from.id(),
                                    from.name(),
                                    to.id(),
                                    to.name(),
                                    guild.name(),
                                )
                            )
                        }
                        return@forEach
                    }
                    if (socket.uuid == to.id()) {
                        socket.sendMessage(Component.text("------------------------------", NamedTextColor.YELLOW))
                        socket.sendMessage(clientMessage(
                                "invite.received",
                                Component.text(from.name(), NamedTextColor.AQUA),
                                Component.text(guild.name(), NamedTextColor.AQUA),
                            ).color(NamedTextColor.GOLD))
                        socket.sendMessage(
                            Component.join(
                                JoinConfiguration.noSeparators(), listOf(
                                    Component.text("[", NamedTextColor.GREEN)
                                        .append(clientMessage("invite.accept"))
                                        .append(Component.text("]"))
                                        .decorate(TextDecoration.BOLD)
                                        .clickEvent(ClickEvent.suggestCommand("/cguild accept ${guild.name()}")),
                                    Component.space(),
                                    Component.text("[", NamedTextColor.RED)
                                        .append(clientMessage("invite.reject"))
                                        .append(Component.text("]"))
                                        .decorate(TextDecoration.BOLD)
                                        .clickEvent(ClickEvent.suggestCommand("/cguild reject ${guild.name()}"))
                                )
                            )
                        )
                        socket.sendMessage(Component.text("------------------------------", NamedTextColor.YELLOW))
                    }
                    if (socket.uuid in members) {
                        socket.sendMessage(message)
                    }
                }
            }
        }
    }

    override fun handleGuildSoftDelete(packet: GuildSoftDeletePacket) {
        InterChatApi.getAsyncExecutor().execute {
            runBlocking { voiceRooms.deleted(packet.guildId()) }
        }
        val guildFuture = InterChatApi.guildManager.fetchGuildById(packet.guildId())
        val actorFuture = InterChatApi.userManager.fetchUser(packet.actor())
        AsyncUtil.collectAsync(guildFuture, actorFuture) { guild, actor ->
            if (guild == null || !guild.deleted()) return@collectAsync
            val members = guild.members.join().mapTo(HashSet()) { it.uuid() }
            val message = actor?.let {
                clientMessage("guild.delete.announcement", Component.text(it.name()), Component.text(guild.name()))
                    .color(NamedTextColor.GOLD)
            }
            runBlocking {
                sockets.forEach { socket ->
                    if (socket.uuid in members) {
                        if (!socket.plainText) socket.sendPacket(OutgoingGuildDeletedPacket(guild.id()))
                        socket.sendPacket(OutgoingGuildPacket(socket.getSelectedGuildId()))
                        if (message != null && socket.uuid != packet.actor()) socket.sendMessage(message)
                    }
                }
            }
        }
    }

    override fun handleGuildInviteResult(packet: GuildInviteResultPacket) {
        val guildFuture = InterChatApi.guildManager.fetchGuildById(packet.guildId())
        val userFuture = InterChatApi.userManager.fetchUser(packet.to())
        AsyncUtil.collectAsync(guildFuture, userFuture) { guild, user ->
            if (guild == null || user == null) {
                return@collectAsync
            }
            val members = guild.members.join().map { it.uuid() }
            val message = if (packet.result() == GuildInviteResult.ACCEPTED) {
                clientMessage("guild.joined", Component.text(user.name(), NamedTextColor.AQUA), Component.text(guild.name(), NamedTextColor.AQUA)).color(NamedTextColor.GOLD)
            } else {
                clientMessage("invite.declined", Component.text(user.name(), NamedTextColor.AQUA), Component.text(guild.name(), NamedTextColor.AQUA)).color(NamedTextColor.GOLD)
            }
            runBlocking {
                sockets.forEach { socket ->
                    if (socket.uuid in members) {
                        socket.sendMessage(message)
                    }
                }
            }
        }
    }

    override fun handleGuildJoin(packet: GuildJoinPacket) {
        val guildFuture = InterChatApi.guildManager.fetchGuildById(packet.guildId())
        val userFuture = InterChatApi.userManager.fetchUser(packet.player())
        AsyncUtil.collectAsync(guildFuture, userFuture) { guild, user ->
            if (guild == null || user == null) {
                return@collectAsync
            }
            val members = guild.members.join().map { it.uuid() }
            val message = clientMessage("guild.joined", Component.text(user.name(), NamedTextColor.AQUA), Component.text(guild.name(), NamedTextColor.AQUA)).color(NamedTextColor.GOLD)
            runBlocking {
                sockets.forEach { socket ->
                    if (socket.uuid in members) {
                        socket.sendMessage(message)
                    }
                }
            }
        }
    }
}
