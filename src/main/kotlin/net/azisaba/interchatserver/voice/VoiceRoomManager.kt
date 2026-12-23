package net.azisaba.interchatserver.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchat.server.protocol.*
import net.azisaba.interchatserver.resources.*
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64

internal val voiceRooms by lazy {
    val app = System.getenv("CLOUDFLARE_SFU_APP_ID")
    val token = System.getenv("CLOUDFLARE_SFU_TOKEN")
    val sfu = if (app.isNullOrBlank() || token.isNullOrBlank()) null else CloudflareSFUClient(app, token)
    VoiceRoomManager(sfu) { guild, player ->
        withContext(Dispatchers.IO) {
            InterChatApi.querySql(
                """SELECT 1 FROM guild_members m JOIN guilds g ON g.id = m.guild_id
                   WHERE g.id = ? AND g.deleted = 0 AND m.uuid = ?""",
            ) {
                it.setLong(1, guild)
                it.setString(2, player.toString())
                it.executeQuery().use { rows -> rows.next() }
            }
        }
    }
}

internal class VoiceRoomManager(
    private val sfu: CloudflareSFUClient?,
    private val member: suspend (Long, UUID) -> Boolean,
) {
    private class Peer(val socket: ConnectedSocket) {
        val id = socket.uuid.toString()
        var muted = false
        var ready = false
        var session: String? = null
        val mids = mutableMapOf<String, String>()
        var pending = false
    }

    private class Room(val guild: Long) {
        val peers = mutableMapOf<String, Peer>()
        var epoch = ""
    }

    private val log = LoggerFactory.getLogger(javaClass)
    private val rooms = ConcurrentHashMap<Long, Room>()
    private val locks = Array(256) { Mutex() }
    private fun lock(guild: Long) = locks[guild.hashCode() and 255]

    private suspend fun ConnectedSocket.emit(packet: OutgoingPacket) {
        if (hasActiveSession() && withTimeoutOrNull(1000) { sendPacket(packet) } != true) {
            invalidate()
            connection.cancel()
        }
    }

    private suspend fun Room.broadcast() = coroutineScope {
        val state = peers.values.map { VoiceParticipant(it.id, it.muted, it.ready, it.session != null) }
        peers.values.forEach { launch { it.socket.emit(VoiceState(guild, epoch, it.id, state)) } }
    }

    // A new roster always gets fresh peer connections. No subscription or pending SDP
    // from an earlier roster can survive into the next key exchange.
    private suspend fun Room.rotate(retired: Collection<Peer> = emptyList()) = coroutineScope {
        epoch = UUID.randomUUID().toString()
        for (peer in retired + peers.values) {
            val session = peer.session
            val mids = peer.mids.values.toList()
            peer.session = null
            peer.mids.clear()
            peer.pending = false
            peer.ready = false
            if (session != null) launch {
                try {
                    sfu!!.close(session, mids)
                } catch (_: Exception) {
                    log.warn("SFU track cleanup failed for guild {}", guild)
                }
            }
        }
        if (peers.isEmpty()) rooms.remove(guild, this@rotate) else broadcast()
    }

    private suspend fun Room.drop(peer: Peer, reason: String?) {
        peers.remove(peer.id)
        peer.socket.voiceGuild = null
        if (reason != null) peer.socket.emit(VoiceLeft(reason))
        rotate(listOf(peer))
    }

    private suspend fun allowed(guild: Long, socket: ConnectedSocket) = try {
        socket.hasActiveSession() && member(guild, socket.uuid!!) && socket.hasActiveSession()
    } catch (_: Exception) {
        log.warn("Voice membership lookup failed for guild {}", guild)
        false
    }

    suspend fun recheck(socket: ConnectedSocket) {
        val guild = socket.voiceGuild ?: return
        if (!allowed(guild, socket)) disconnect(socket, "access_lost")
    }

    suspend fun disconnect(socket: ConnectedSocket, reason: String? = null) {
        val guild = socket.voiceGuild ?: return
        withContext(NonCancellable) {
            lock(guild).withLock {
                val room = rooms[guild] ?: return@withLock
                val peer = room.peers[socket.uuid.toString()] ?: return@withLock
                if (peer.socket === socket) room.drop(peer, reason)
            }
        }
    }

    suspend fun deleted(guild: Long) {
        withContext(NonCancellable) {
            lock(guild).withLock {
                val room = rooms.remove(guild) ?: return@withLock
                val retired = room.peers.values.toList()
                room.peers.clear()
                retired.forEach { it.socket.voiceGuild = null }
                coroutineScope {
                    retired.forEach { launch { it.socket.emit(VoiceLeft("guild_deleted")) } }
                    room.rotate(retired)
                }
            }
        }
    }

    suspend fun handle(socket: ConnectedSocket, packet: VoicePacket) {
        if (packet is Leave) {
            disconnect(socket)
            // Also acknowledge a leave racing a rejection or forced departure.
            return socket.emit(VoiceLeft("left"))
        }
        if (sfu == null) return socket.emit(VoiceError("disabled"))
        val guild = (packet as? Join)?.guildId ?: socket.voiceGuild ?: return socket.emit(VoiceError("not_joined"))
        lock(guild).withLock {
            withContext(NonCancellable) {
                val id = socket.uuid.toString()
                if (packet is Join) {
                    if (packet.encryption != "mls-sframe-v1") return@withContext socket.emit(VoiceError("e2ee_required"))
                    if (socket.voiceGuild != null || rooms[guild]?.peers?.containsKey(id) == true)
                        return@withContext socket.emit(VoiceError("already_joined"))
                    if (!allowed(guild, socket)) return@withContext socket.emit(VoiceError("forbidden"))
                    val room = rooms.computeIfAbsent(guild) { Room(it) }
                    socket.voiceGuild = guild
                    room.peers[id] = Peer(socket)
                    return@withContext room.rotate()
                }

                val room = rooms[guild]
                val peer = room?.peers?.get(id)
                if (peer == null || peer.socket !== socket) return@withContext socket.emit(VoiceError("not_joined"))
                if (!allowed(guild, socket)) return@withContext room.drop(peer, "access_lost")
                if (packet !is RoomPacket || room.epoch != packet.epoch)
                    return@withContext socket.emit(VoiceError("stale_epoch"))
                try {
                    room.signal(peer, packet)
                } catch (_: Exception) {
                    log.warn("Voice signaling failed for guild {}", guild)
                    room.drop(peer, "sfu_error")
                }
            }
        }
    }

    private suspend fun Room.signal(peer: Peer, packet: RoomPacket) {
        suspend fun reject() = peer.socket.emit(VoiceError("invalid_signal"))
        when (packet) {
            is Mute -> {
                peer.muted = packet.muted
                broadcast()
            }
            is Mls -> {
                if (packet.payload.length !in 1..65536 || runCatching { Base64.decode(packet.payload) }.isFailure)
                    return reject()
                val recipients = peers.values.filter { it !== peer && (packet.target == null || it.id == packet.target) }
                if (packet.target != null && recipients.isEmpty()) return reject()
                for (recipient in recipients) {
                    if (!allowed(guild, recipient.socket)) return drop(recipient, "access_lost")
                    recipient.socket.emit(VoiceMls(epoch, peer.id, packet.payload))
                }
            }
            is Ready -> {
                peer.ready = true
                broadcast()
            }
            is Publish -> {
                if (!peer.ready || peer.session != null || !packet.mid.matches(Regex("[a-zA-Z0-9_-]{1,32}")) ||
                    !audioSdp(packet.sdp) || packet.sdp.lines().count { it.startsWith("m=") } != 1 ||
                    "a=mid:${packet.mid}" !in packet.sdp.lines()) return reject()
                val session = sfu!!.create()
                peer.session = session
                peer.mids[peer.id] = packet.mid
                val answer = sfu.publish(session, packet.mid, packet.sdp)
                peer.socket.emit(VoiceAnswer(epoch, answer))
                broadcast()
            }
            is Subscribe -> {
                val session = peer.session ?: return reject()
                val source = peers[packet.target] ?: return reject()
                if (peer.pending || packet.target in peer.mids) return reject()
                if (!allowed(guild, source.socket)) return drop(source, "access_lost")
                val (mid, offer) = sfu!!.subscribe(session, source.session ?: return reject())
                peer.mids[source.id] = mid
                peer.pending = true
                peer.socket.emit(VoiceOffer(epoch, source.id, mid, offer))
            }
            is Answer -> {
                if (!peer.pending || !audioSdp(packet.sdp)) return reject()
                sfu!!.answer(peer.session!!, packet.sdp)
                peer.pending = false
                peer.socket.emit(VoiceNegotiated(epoch))
            }
        }
    }

    private fun audioSdp(sdp: String) = sdp.length in 1..65536 && sdp.startsWith("v=0") &&
        sdp.lines().any { it.startsWith("m=audio ") } &&
        sdp.lines().none { it.startsWith("m=") && !it.startsWith("m=audio ") }
}
