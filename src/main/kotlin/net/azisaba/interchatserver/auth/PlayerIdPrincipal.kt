package net.azisaba.interchatserver.auth

import java.util.UUID

data class PlayerIdPrincipal(val player: UUID, val sessionId: Long, val sessionExpiresAt: Long)
