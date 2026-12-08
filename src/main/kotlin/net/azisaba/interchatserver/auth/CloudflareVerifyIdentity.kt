package net.azisaba.interchatserver.auth

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import java.security.MessageDigest
import java.util.Base64

internal class CloudflareVerifyIdentity(fingerprints: String, trustedPeers: String) {
    private val allowedFingerprints = fingerprints.split(',').filter { it.isNotBlank() }.map { fingerprint ->
        val hex = fingerprint.trim().replace(":", "").lowercase()
        require(Regex("[0-9a-f]{64}").matches(hex)) {
            "VERIFY_CLIENT_CERT_SHA256 must contain SHA-256 certificate fingerprints"
        }
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
    private val peers = TrustedProxyAddresses(trustedPeers)

    fun rejection(call: ApplicationCall): HttpStatusCode? {
        val connection = call.request.local
        if (!connection.serverHost.equals(HOST, ignoreCase = true) || connection.remoteAddress !in peers) {
            return HttpStatusCode.Unauthorized
        }

        val header = call.request.headers.getAll(HEADER)?.singleOrNull()
            ?: return HttpStatusCode.Unauthorized
        val der = decodeCertificate(header) ?: return HttpStatusCode.Unauthorized
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(der)
        return if (allowedFingerprints.any { MessageDigest.isEqual(it, fingerprint) }) null
        else HttpStatusCode.Forbidden
    }

    private fun decodeCertificate(header: String): ByteArray? {
        if (header.length !in 3..10240 || header.first() != ':' || header.last() != ':') return null
        return try {
            Base64.getDecoder().decode(header.substring(1, header.lastIndex))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val HOST = "interchat-api.azisaba.net"
        const val HEADER = "Client-Cert"
    }
}
