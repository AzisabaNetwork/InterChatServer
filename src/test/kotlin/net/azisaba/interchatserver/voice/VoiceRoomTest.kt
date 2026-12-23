package net.azisaba.interchatserver.voice

import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.websocket.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import net.azisaba.interchat.server.ConnectedSocket
import net.azisaba.interchatserver.auth.PlayerIdPrincipal
import net.azisaba.interchatserver.configureWebsockets
import net.azisaba.interchatserver.resources.*
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class VoiceRoomTest {
    private suspend fun WebSocketSession.event(type: String): JsonObject {
        val raw = withTimeout(3000) { (incoming.receive() as Frame.Text).readText() }
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("voice_$type", obj.field("type"), raw)
        return obj
    }

    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun lifecycle() {
        val requests = CopyOnWriteArrayList<String>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var next = 0
        var pulls = 0
        http.createContext("/apps/app/sessions/") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            val path = exchange.requestURI.path.substringAfter("sessions/")
            requests += "${exchange.requestMethod} $path $body"
            val result = when {
                exchange.requestHeaders.getFirst("Authorization") != "Bearer secret" -> """{"errorCode":"auth"}"""
                path == "new" -> """{"sessionId":"s${++next}"}"""
                path == "s1/tracks/new" && "remote" in body -> """{"tracks":[{"mid":"1"}]}"""
                path == "s3/tracks/new" -> """{"tracks":[{"errorCode":"failed"}]}"""
                path.endsWith("/tracks/new") && "remote" in body && ++pulls == 1 ->
                    """{"tracks":[{"errorCode":"empty_track_error","errorDescription":"private details"}]}"""
                path.endsWith("/tracks/new") && "remote" in body ->
                    """{"tracks":[{"mid":"1"}],"sessionDescription":{"type":"offer","sdp":"pull"}}"""
                path.endsWith("/tracks/new") ->
                    """{"tracks":[{"mid":"0"}],"sessionDescription":{"type":"answer","sdp":"push"}}"""
                else -> "{}"
            }.toByteArray()
            exchange.sendResponseHeaders(200, result.size.toLong())
            exchange.responseBody.use { it.write(result) }
        }
        http.start()
        try {
            val sfu = CloudflareSFUClient("app", "secret", "http://127.0.0.1:${http.address.port}")
            val members = mutableSetOf<UUID>()
            val rooms = VoiceRoomManager(sfu) { guild, player -> guild == 7L && player in members }
            val sockets = Channel<ConnectedSocket>(2)
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    configureWebsockets()
                    routing {
                        webSocket("/test") {
                            val socket = ConnectedSocket("dummy", this)
                            socket.principal = PlayerIdPrincipal(UUID.randomUUID(), 1, Long.MAX_VALUE)
                            sockets.send(socket)
                            for (frame in incoming) {
                                val packet = Json.decodeFromString<RouteStream.Packet>((frame as Frame.Text).readText())
                                rooms.handle(socket, packet as VoicePacket)
                            }
                            rooms.disconnect(socket)
                        }
                    }
                }
                val client = createClient { install(WebSockets) }
                client.webSocket("/test") outer@{
                    val a = sockets.receive()
                    val join = """{"type":"voice_join","guildId":7,"encryption":"mls-sframe-v1"}"""
                    send(join)
                    assertEquals("forbidden", event("error").field("code"))
                    members += a.uuid!!
                    send(join.replace("mls-sframe-v1", "none"))
                    assertEquals("e2ee_required", event("error").field("code"))
                    send(join)
                    val first = event("state").field("epoch")
                    send(join)
                    assertEquals("already_joined", event("error").field("code"))
                    client.webSocket("/test") {
                        val b = sockets.receive()
                        members += b.uuid!!
                        send(join)
                        val epoch = event("state").field("epoch")
                        assertNotEquals(first, epoch)
                        assertEquals(epoch, this@outer.event("state").field("epoch"))
                        send("""{"type":"voice_ready","epoch":"$first"}""")
                        assertEquals("stale_epoch", event("error").field("code"))
                        send("""{"type":"voice_mls","epoch":"$epoch","target":"${a.uuid}","payload":"AQI="}""")
                        assertEquals(b.uuid.toString(), this@outer.event("mls").field("sender"))
                        send("""{"type":"voice_mute","epoch":"$epoch","muted":true}""")
                        assertTrue(event("state")["participants"]!!.jsonArray.last().jsonObject["muted"]!!.jsonPrimitive.boolean)
                        this@outer.event("state")
                        val sdp = """v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\n"""
                        val publish = """{"type":"voice_publish","epoch":"$epoch","mid":"0","sdp":"$sdp"}"""
                        send(publish)
                        event("error")
                        assertTrue(requests.isEmpty())
                        for (ws in listOf(this@outer, this)) {
                            ws.send("""{"type":"voice_ready","epoch":"$epoch"}""")
                            event("state")
                            this@outer.event("state")
                            ws.send(publish)
                            assertEquals("push", ws.event("answer").field("sdp"))
                            event("state")
                            this@outer.event("state")
                        }
                        val pull = """{"type":"voice_subscribe","epoch":"$epoch","target":"${a.uuid}"}"""
                        val connected = """{"type":"voice_connected","epoch":"$epoch"}"""
                        send(connected)
                        val before = event("state").getValue("participants").jsonArray
                        assertFalse(before.first().jsonObject["published"]!!.jsonPrimitive.boolean)
                        assertTrue(before.last().jsonObject["published"]!!.jsonPrimitive.boolean)
                        this@outer.event("state")
                        send(pull)
                        assertEquals("true", event("subscription_failed").field("retryable"))
                        assertTrue(requests.none { "remote" in it })
                        this@outer.send(connected)
                        event("state")
                        this@outer.event("state")
                        send(pull)
                        val failure = event("subscription_failed")
                        assertEquals(epoch, failure.field("epoch"))
                        assertEquals(a.uuid.toString(), failure.field("target"))
                        assertEquals("true", failure.field("retryable"))
                        assertEquals(7L, b.voiceGuild)
                        assertTrue(requests.none { "/tracks/close" in it })
                        send("""{"type":"voice_subscribe","epoch":"$epoch","target":"unknown"}""")
                        event("error")
                        send("""{"type":"voice_subscribe","epoch":"$epoch","target":"${a.uuid}"}""")
                        assertEquals("1", event("offer").field("mid"))
                        send("""{"type":"voice_answer","epoch":"$epoch","sdp":"$sdp"}""")
                        event("negotiated")
                        assertTrue(requests.any { it.startsWith("POST s2/tracks/new") && "s1" in it })
                        assertTrue(requests.any { it.startsWith("PUT s2/renegotiate") })
                        // Simulate a successful allocation whose SDP is missing. Retain both
                        // participants and replace the ambiguous connections without a duplicate pull.
                        this@outer.send("""{"type":"voice_subscribe","epoch":"$epoch","target":"${b.uuid}"}""")
                        val recovered = event("state")
                        val replacement = recovered.field("epoch")
                        assertNotEquals(epoch, replacement)
                        assertEquals(replacement, this@outer.event("state").field("epoch"))
                        assertEquals(2, recovered.getValue("participants").jsonArray.size)
                        assertTrue(recovered.getValue("participants").jsonArray.all {
                            !it.jsonObject.getValue("published").jsonPrimitive.boolean
                        })
                        assertEquals(7L, a.voiceGuild)
                        assertEquals(7L, b.voiceGuild)
                        assertEquals(1, requests.count { "s1/tracks/new" in it && "remote" in it })
                        send(pull)
                        assertEquals("stale_epoch", event("error").field("code"))
                        members -= b.uuid!!
                        rooms.recheck(b)
                        assertNull(b.voiceGuild)
                        assertEquals("access_lost", event("left").field("reason"))
                        val fresh = this@outer.event("state")
                        assertNotEquals(replacement, fresh.field("epoch"))
                        assertEquals("false", fresh["participants"]!!.jsonArray.single().jsonObject.field("ready"))
                        assertEquals(2, requests.count { "/tracks/close" in it && "force" in it })
                        assertTrue(requests.any { "s2/tracks/close" in it && """"mid":"1"""" in it })
                    }
                    rooms.deleted(7)
                    assertEquals("guild_deleted", event("left").field("reason"))
                    assertNull(a.voiceGuild)
                    send(join)
                    event("state")
                    send("""{"type":"voice_leave"}""")
                    event("left")
                    send(join)
                    val activeEpoch = event("state").field("epoch")
                    send("""{"type":"voice_ready","epoch":"$activeEpoch"}""")
                    event("state")
                    send("""{"type":"voice_publish","epoch":"$activeEpoch","mid":"0","sdp":"v=0\r\nm=audio 9 RTP/AVP 0\r\na=mid:0\r\n"}""")
                    assertEquals("sfu_error", event("left").field("reason"))
                    assertNull(a.voiceGuild)
                    send(join)
                    event("state")
                    // Processing the next join proves the preceding cleanup finished.
                    assertFalse(requests.any { "s3/tracks/close" in it })
                    a.invalidate()
                    rooms.disconnect(a)
                    assertNull(a.voiceGuild)
                }
            }
        } finally {
            http.stop(0)
        }
    }
}
