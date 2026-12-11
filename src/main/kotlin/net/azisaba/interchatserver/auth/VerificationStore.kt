package net.azisaba.interchatserver.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.AccessTokensTable as AccessTokens
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.LinkSessionsTable as LinkSessions
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.RefreshTokensTable as RefreshTokens
import net.azisaba.interchatserver.schemas.SchemaInterChatServer.VerificationRequestsTable as Requests
import net.azisaba.interchatserver.util.TokenUtil
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

internal object VerificationStore {
    private const val REQUEST_SECONDS = 120L
    private const val CODE_SECONDS = 30L
    private const val ACCESS_SECONDS = 300L
    private const val SESSION_SECONDS = 30L * 24 * 60 * 60

    suspend fun create(uuid: UUID, challenge: ByteArray): VerificationResponse = inDatabase {
        val requestId = TokenUtil.generateToken(32)
        Requests.insert {
            it[Requests.requestId] = checkNotNull(decodeCredential(requestId))
            it[claimedUuid] = uuid.toKotlinUuid()
            it[Requests.challenge] = challenge
            it[expiresAt] = now() + REQUEST_SECONDS * 1000
        }
        VerificationResponse(requestId, REQUEST_SECONDS)
    }

    suspend fun approve(requestId: ByteArray, uuid: UUID): ApprovalResponse? = inDatabase {
        val request = lockRequest(requestId) ?: return@inDatabase null
        val now = now()
        val expiresAt = request[Requests.expiresAt]
        val codeExpiresAt = minOf(expiresAt, now + CODE_SECONDS * 1000)
        if (codeExpiresAt <= now || request[Requests.claimedUuid] != uuid.toKotlinUuid() ||
            request[Requests.approvedUuid] != null || request[Requests.consumedAt] != null
        ) {
            return@inDatabase null
        }

        val code = TokenUtil.generateToken(32)
        Requests.update({ Requests.requestId eq requestId }) {
            it[approvedUuid] = uuid.toKotlinUuid()
            it[exchangeCodeHash] = TokenUtil.sha256(code)
            it[exchangeExpiresAt] = codeExpiresAt
        }
        ApprovalResponse(code, secondsRemaining(codeExpiresAt, now))
    }

    suspend fun exchange(requestId: ByteArray, verifier: String, code: String): TokenResponse? = inDatabase {
        val request = lockRequest(requestId) ?: return@inDatabase null
        val uuid = request[Requests.approvedUuid] ?: return@inDatabase null
        val codeHash = request[Requests.exchangeCodeHash] ?: return@inDatabase null
        val codeExpiresAt = request[Requests.exchangeExpiresAt] ?: return@inDatabase null
        val now = now()
        if (request[Requests.consumedAt] != null || request[Requests.expiresAt] <= now || codeExpiresAt <= now ||
            !MessageDigest.isEqual(request[Requests.challenge], TokenUtil.sha256(verifier)) ||
            !MessageDigest.isEqual(codeHash, TokenUtil.sha256(code))
        ) {
            return@inDatabase null
        }

        val sessionExpiresAt = now + SESSION_SECONDS * 1000
        val sessionId = LinkSessions.insertAndGetId {
            it[minecraftUuid] = uuid
            it[expiresAt] = sessionExpiresAt
        }
        Requests.update({ Requests.requestId eq requestId }) {
            it[consumedAt] = now
            it[exchangeCodeHash] = null
        }
        issue(sessionId, uuid.toJavaUuid(), sessionExpiresAt, now)
    }

    data class RefreshResult(val tokens: TokenResponse? = null, val revokedSession: Long? = null)

    suspend fun refresh(token: String): RefreshResult = inDatabase {
        val hash = TokenUtil.sha256(token)
        val sessionId = findRefreshSession(hash) ?: return@inDatabase RefreshResult()
        val session = lockSession(sessionId) ?: return@inDatabase RefreshResult()
        val now = now()
        val sessionExpiresAt = session[LinkSessions.expiresAt]
        if (session[LinkSessions.revokedAt] != null || sessionExpiresAt <= now) {
            return@inDatabase RefreshResult()
        }

        // Read the refresh row after taking the session lock, using a current read under repeatable read.
        val refresh = RefreshTokens.selectAll().where { RefreshTokens.hashedToken eq hash }
            .forUpdate().singleOrNull() ?: return@inDatabase RefreshResult()
        if (refresh[RefreshTokens.consumedAt] != null) {
            markRevoked(sessionId, now)
            return@inDatabase RefreshResult(revokedSession = sessionId.value)
        }
        if (refresh[RefreshTokens.expiresAt] <= now) return@inDatabase RefreshResult()

        RefreshTokens.update({ RefreshTokens.hashedToken eq hash }) { it[consumedAt] = now }
        RefreshResult(tokens = issue(sessionId, session[LinkSessions.minecraftUuid].toJavaUuid(), sessionExpiresAt, now))
    }

    suspend fun revoke(token: String): Long? = inDatabase {
        val sessionId = findRefreshSession(TokenUtil.sha256(token)) ?: return@inDatabase null
        val session = lockSession(sessionId) ?: return@inDatabase null
        if (session[LinkSessions.revokedAt] != null) return@inDatabase null
        markRevoked(sessionId, now())
        sessionId.value
    }

    suspend fun authenticate(token: String): PlayerIdPrincipal? {
        if (decodeCredential(token) == null) return null
        return inDatabase {
            val hash = TokenUtil.sha256(token)
            val now = now()
            val row = (AccessTokens innerJoin LinkSessions)
                .select(LinkSessions.id, LinkSessions.minecraftUuid, LinkSessions.expiresAt)
                .where {
                    (AccessTokens.hashedToken eq hash) and (AccessTokens.expiresAt greater now) and
                        (LinkSessions.expiresAt greater now) and (LinkSessions.revokedAt eq null)
                }.singleOrNull() ?: return@inDatabase null
            PlayerIdPrincipal(row[LinkSessions.minecraftUuid].toJavaUuid(), row[LinkSessions.id].value, row[LinkSessions.expiresAt])
        }
    }

    suspend fun isSessionActive(sessionId: Long): Boolean = inDatabase {
        LinkSessions.select(LinkSessions.id).where {
            (LinkSessions.id eq sessionId) and (LinkSessions.expiresAt greater now()) and (LinkSessions.revokedAt eq null)
        }.any()
    }

    private fun lockRequest(id: ByteArray) =
        Requests.selectAll().where { Requests.requestId eq id }.forUpdate().singleOrNull()

    private fun lockSession(id: EntityID<Long>) =
        LinkSessions.selectAll().where { LinkSessions.id eq id }.forUpdate().singleOrNull()

    private fun findRefreshSession(hash: ByteArray) =
        RefreshTokens.select(RefreshTokens.sessionId).where { RefreshTokens.hashedToken eq hash }
            .singleOrNull()?.get(RefreshTokens.sessionId)

    private fun markRevoked(id: EntityID<Long>, now: Long) {
        LinkSessions.update({ LinkSessions.id eq id }) { it[revokedAt] = now }
    }

    private fun issue(session: EntityID<Long>, uuid: UUID, expiresAt: Long, now: Long): TokenResponse {
        val access = TokenUtil.generateToken(32)
        val refresh = TokenUtil.generateToken(32)
        val accessExpiresAt = minOf(expiresAt, now + ACCESS_SECONDS * 1000)
        AccessTokens.insert {
            it[hashedToken] = TokenUtil.sha256(access)
            it[sessionId] = session
            it[AccessTokens.expiresAt] = accessExpiresAt
        }
        RefreshTokens.insert {
            it[hashedToken] = TokenUtil.sha256(refresh)
            it[sessionId] = session
            it[RefreshTokens.expiresAt] = expiresAt
        }
        return TokenResponse("Bearer", access, secondsRemaining(accessExpiresAt, now),
            refresh, secondsRemaining(expiresAt, now), uuid.toString())
    }

    private suspend fun <T> inDatabase(block: () -> T): T =
        withContext(Dispatchers.IO) { transaction(DatabaseHolder.database) { block() } }

    private fun now() = System.currentTimeMillis()

    private fun secondsRemaining(expiresAt: Long, now: Long) = (expiresAt - now) / 1000
}

private val credentialPattern = Regex("[A-Za-z0-9_-]{43}")

internal fun decodeCredential(value: String): ByteArray? {
    if (!credentialPattern.matches(value)) return null
    val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(value)
    return bytes.takeIf { Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(it) == value }
}
