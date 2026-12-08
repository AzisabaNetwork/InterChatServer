package net.azisaba.interchatserver.util

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

object TokenUtil {
    private val secureRandom = SecureRandom()

    fun generateToken(length: Int): String {
        val bytes = ByteArray(length)
        secureRandom.nextBytes(bytes)
        return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes)
    }

    fun sha256(input: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
}
