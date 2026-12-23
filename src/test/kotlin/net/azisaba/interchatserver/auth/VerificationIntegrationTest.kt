package net.azisaba.interchatserver.auth

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.azisaba.interchat.api.InterChatProviderProvider
import net.azisaba.interchat.server.InterChatApi
import net.azisaba.interchat.server.InterChatPacketListener
import net.azisaba.interchat.server.protocol.OutgoingGuildPacket
import net.azisaba.interchatserver.DatabaseConfig
import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.configureResources
import net.azisaba.interchatserver.configureRouting
import net.azisaba.interchatserver.configureSecurity
import net.azisaba.interchatserver.configureSerialization
import net.azisaba.interchatserver.configureWebsockets
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.AccessTokensTable
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.LinkSessionsTable
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.VerificationRequestsTable
import net.azisaba.interchatserver.util.TokenUtil
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.DriverManager
import java.util.UUID
import org.junit.Assume.assumeNotNull
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VerificationIntegrationTest {
    @Test
    fun verificationAndSessionLifecycle() {
        val configuredUrl = System.getenv("INTERCHAT_TEST_DATABASE_URL")
        assumeNotNull(configuredUrl)
        val url = checkNotNull(configuredUrl)
        val user = System.getenv("INTERCHAT_TEST_DATABASE_USER") ?: "root"
        val password = System.getenv("INTERCHAT_TEST_DATABASE_PASSWORD") ?: ""
        DatabaseHolder.database = DatabaseConfig(url, user, password, "org.mariadb.jdbc.Driver").createDatabase()
        DatabaseHolder.interChatConfig = DatabaseConfig(
            System.getenv("INTERCHAT_TEST_GUILD_DATABASE_URL") ?: error("Test guild database URL is required"),
            user, password, "org.mariadb.jdbc.Driver",
        )
        DriverManager.getConnection(DatabaseHolder.interChatConfig.url, user, password).use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE IF NOT EXISTS guild_members (guild_id BIGINT, uuid VARCHAR(36))")
                it.execute("CREATE TABLE IF NOT EXISTS guilds (id BIGINT PRIMARY KEY, deleted BOOLEAN)")
                it.execute(
                    """
                    CREATE TABLE IF NOT EXISTS players (
                        id VARCHAR(36) PRIMARY KEY, name VARCHAR(16), selected_guild BIGINT,
                        focused_guild BIGINT, accepting_invites BOOLEAN, translate_kana BOOLEAN
                    )
                    """.trimIndent(),
                )
            }
        }
        InterChatProviderProvider.register(InterChatApi)

        testApplication {
            environment { config = verifyTestConfig() }
            application {
                configureSerialization()
                configureSecurity()
                configureResources()
                configureWebsockets()
                configureRouting()
            }

            val client = createClient { install(WebSockets) }

            suspend fun post(path: String, body: String, certificate: String? = null): HttpResponse =
                client.post("/v1/auth$path") {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                    if (path.startsWith("/internal/")) header(HttpHeaders.Host, CloudflareVerifyIdentity.HOST)
                    if (certificate != null) header(CloudflareVerifyIdentity.HEADER, certificate)
                }.also { assertEquals("no-store", it.headers[HttpHeaders.CacheControl]) }

            suspend fun HttpResponse.field(name: String) =
                Json.parseToJsonElement(bodyAsText()).jsonObject.getValue(name).jsonPrimitive.content

            val uuid = UUID.randomUUID()
            val verifier = TokenUtil.generateToken(32)
            val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(TokenUtil.sha256(verifier))
            val createBody = """{"minecraft_uuid":"$uuid","code_challenge":"$challenge","code_challenge_method":"S256"}"""
            val approveBody = """{"minecraft_uuid":"$uuid"}"""

            suspend fun create(): String = post("/verification-requests", createBody).let {
                assertEquals(HttpStatusCode.Created, it.status)
                it.field("request_id")
            }

            suspend fun approve(id: String, body: String = approveBody, certificate: String? = testCertificateHeader) =
                post("/internal/verification-requests/$id/approve", body, certificate)

            suspend fun exchange(id: String, code: String, proof: String = verifier) =
                post("/token/exchange", """{"request_id":"$id","exchange_code":"$code","code_verifier":"$proof"}""")

            suspend fun tokenCall(operation: String, refresh: String) =
                post("/token/$operation", """{"refresh_token":"$refresh"}""")

            suspend fun assertGrant(response: HttpResponse) {
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("invalid_grant", response.field("error"))
            }

            val malformed = post("/verification-requests", createBody.replace(""""S256"""", "123"))
            assertEquals(HttpStatusCode.BadRequest, malformed.status)
            assertEquals("invalid_request", malformed.field("error"))

            val firstId = create()
            assertEquals(HttpStatusCode.Unauthorized, approve(firstId, certificate = null).status)
            assertGrant(approve(firstId, """{"minecraft_uuid":"${UUID.randomUUID()}"}"""))
            val code = approve(firstId).field("exchange_code")
            assertGrant(approve(firstId))
            assertGrant(exchange(firstId, code, TokenUtil.generateToken(32)))

            val secondId = create()
            val secondCode = approve(secondId).field("exchange_code")
            assertGrant(exchange(secondId, code))

            val expiredId = create()
            transaction(DatabaseHolder.database) {
                VerificationRequestsTable.update({ VerificationRequestsTable.requestId eq decodeCredential(expiredId)!! }) {
                    it[expiresAt] = 0L
                }
            }
            assertGrant(approve(expiredId))

            val exchanges = coroutineScope {
                List(2) { async { exchange(firstId, code) } }.awaitAll()
            }
            val firstTokens = exchanges.single { it.status == HttpStatusCode.OK }
            assertGrant(exchanges.single { it.status != HttpStatusCode.OK })
            val firstAccess = firstTokens.field("access_token")
            val firstRefresh = firstTokens.field("refresh_token")
            val firstSession = assertNotNull(VerificationStore.authenticate(firstAccess))
            assertEquals(uuid, firstSession.player)
            assertNull(VerificationStore.authenticate(firstRefresh))

            val secondTokens = exchange(secondId, secondCode)
            val secondAccess = secondTokens.field("access_token")
            val secondRefresh = secondTokens.field("refresh_token")
            assertNotNull(VerificationStore.authenticate(secondAccess))

            // userdata validates the bearer before checking that the UUID parameter is present.
            assertEquals(HttpStatusCode.OK, client.get("/v1/userdata") { bearerAuth(firstAccess) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/userdata") { bearerAuth(firstRefresh) }.status)

            client.webSocket("/v1/stream?server=integration") {
                send(Frame.Text("""{"type":"auth","access_token":"$firstAccess"}"""))
                assertTrue(withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }.contains("guild"))
                val voiceSocket = InterChatPacketListener.sockets.single { it.uuid == uuid }
                val guild = UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE
                val join = """{"type":"voice_join","guildId":$guild,"encryption":"mls-sframe-v1"}"""
                suspend fun response() = withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }
                send(Frame.Text(join))
                if (System.getenv("CLOUDFLARE_SFU_APP_ID").isNullOrBlank() ||
                    System.getenv("CLOUDFLARE_SFU_TOKEN").isNullOrBlank()) {
                    assertTrue(response().contains("disabled"))
                } else {
                    assertTrue(response().contains("forbidden"))
                    InterChatApi.getConnection().use { db ->
                        db.createStatement().use { stmt ->
                            stmt.execute("INSERT INTO guilds (id,deleted) VALUES ($guild,0)")
                            val insert = "INSERT INTO guild_members (guild_id,uuid) VALUES ($guild,'$uuid')"
                            stmt.execute(insert)
                            send(Frame.Text(join))
                            assertTrue(response().contains("voice_state"))
                            stmt.execute("DELETE FROM guild_members WHERE guild_id=$guild")
                            assertTrue(response().contains("access_lost"))
                            assertNull(voiceSocket.voiceGuild)
                            stmt.execute(insert)
                            send(Frame.Text(join))
                            assertTrue(response().contains("voice_state"))
                            assertEquals(guild, voiceSocket.voiceGuild)
                        }
                    }
                }
                val rotated = tokenCall("refresh", firstRefresh)
                assertEquals(HttpStatusCode.OK, rotated.status)
                val rotatedAccess = rotated.field("access_token")
                assertNotNull(VerificationStore.authenticate(rotatedAccess))

                assertGrant(tokenCall("refresh", firstRefresh))
                assertNull(VerificationStore.authenticate(rotatedAccess))
                assertNull(VerificationStore.authenticate(firstAccess))
                assertTrue(withTimeout(5000) { incoming.receiveCatching().isClosed })
                withTimeout(5000) { while (voiceSocket.voiceGuild != null) delay(10) }
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/userdata") { bearerAuth(firstAccess) }.status)
            assertNotNull(VerificationStore.authenticate(secondAccess))

            // Exercise token expiration without waiting five minutes.
            val thirdId = create()
            val thirdAccess = exchange(thirdId, approve(thirdId).field("exchange_code")).field("access_token")
            transaction(DatabaseHolder.database) {
                AccessTokensTable.update({ AccessTokensTable.hashedToken eq TokenUtil.sha256(thirdAccess) }) {
                    it[expiresAt] = System.currentTimeMillis() + 2000
                }
            }
            val thirdSession = assertNotNull(VerificationStore.authenticate(thirdAccess))
            client.webSocket("/v1/stream/web?server=integration") {
                send(Frame.Text("""{"type":"auth","access_token":"$thirdAccess"}"""))
                assertTrue(withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }.contains("guild"))
                withTimeout(5000) {
                    while (VerificationStore.authenticate(thirdAccess) != null) delay(50)
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/userdata") { bearerAuth(thirdAccess) }.status)
                val socket = InterChatPacketListener.sockets.single { it.principal?.sessionId == thirdSession.sessionId }
                assertTrue(socket.sendPacket(OutgoingGuildPacket(-1)))
                assertTrue(withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }.contains("guild"))

                transaction(DatabaseHolder.database) {
                    LinkSessionsTable.update({ LinkSessionsTable.id eq thirdSession.sessionId }) {
                        it[expiresAt] = System.currentTimeMillis()
                    }
                }
                assertTrue(withTimeout(5000) { incoming.receiveCatching().isClosed })
            }

            // Directly committing revocation exercises the shared-DB check without local notification.
            val secondSession = assertNotNull(VerificationStore.authenticate(secondAccess))
            client.webSocket("/v1/stream/web?server=integration") {
                send(Frame.Text("""{"type":"auth","access_token":"$secondAccess"}"""))
                assertTrue(withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }.contains("guild"))
                transaction(DatabaseHolder.database) {
                    LinkSessionsTable.update({ LinkSessionsTable.id eq secondSession.sessionId }) {
                        it[revokedAt] = System.currentTimeMillis()
                    }
                }
                assertTrue(withTimeout(5000) { incoming.receiveCatching().isClosed })
            }
            assertEquals(HttpStatusCode.NoContent, tokenCall("revoke", secondRefresh).status)

            val raceId = create()
            val raceTokens = exchange(raceId, approve(raceId).field("exchange_code"))
            val raceRefresh = raceTokens.field("refresh_token")
            val (updated, revoked) = coroutineScope {
                listOf(async { tokenCall("refresh", raceRefresh) }, async { tokenCall("revoke", raceRefresh) }).awaitAll()
            }
            assertEquals(HttpStatusCode.NoContent, revoked.status)
            if (updated.status == HttpStatusCode.OK) assertNull(VerificationStore.authenticate(updated.field("access_token")))
            else assertGrant(updated)
            assertNull(VerificationStore.authenticate(raceTokens.field("access_token")))

            client.webSocket("/v1/stream?server=integration") {
                send(Frame.Text("""{"type":"auth","access_token":"$raceRefresh"}"""))
                assertTrue(withTimeout(5000) { incoming.receiveCatching().isClosed })
            }
            assertTrue(InterChatPacketListener.sockets.isEmpty())

            val limited = List(31) { post("/verification-requests", "{}") }
                .first { it.status == HttpStatusCode.TooManyRequests }
            assertTrue(limited.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..60)
            assertEquals("rate_limited", limited.field("error"))
        }
    }
}
