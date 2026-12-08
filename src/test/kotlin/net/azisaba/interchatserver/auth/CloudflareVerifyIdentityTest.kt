package net.azisaba.interchatserver.auth

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import net.azisaba.interchatserver.configureSerialization
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The edge supplies the verified DER bytes. The origin uses their exact SHA-256 digest.
private val testCertificate = byteArrayOf(1, 2, 3)
internal val testCertificateHeader = ":${java.util.Base64.getEncoder().encodeToString(testCertificate)}:"
private val testFingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(testCertificate).toHexString()
private const val testPeer = "localhost"

internal fun verifyTestConfig() = MapApplicationConfig(
    "verify.clientCertSha256" to testFingerprint,
    "verify.trustedProxyAddresses" to testPeer,
)

class CloudflareVerifyIdentityTest {
    @Test
    fun onlyPinnedCertificateFromTrustedProxyOnVerifyHostReachesApproval() = testApplication {
        application {
            configureSerialization()
            routing { installVerificationRoutes(CloudflareVerifyIdentity(testFingerprint, testPeer)) }
        }

        suspend fun approve(host: String = CloudflareVerifyIdentity.HOST, vararg certificates: String) =
            client.post("/v1/auth/internal/verification-requests/invalid/approve") {
                header(HttpHeaders.Host, host)
                certificates.forEach { header(CloudflareVerifyIdentity.HEADER, it) }
                bearerAuth("old-service-secret")
                setBody("{}")
            }

        assertEquals(HttpStatusCode.Unauthorized, approve().status)
        assertEquals(HttpStatusCode.Unauthorized, approve("interchat-verify.azisaba.net", testCertificateHeader).status)
        assertEquals(HttpStatusCode.Unauthorized, approve(certificates = arrayOf("malformed")).status)
        assertEquals(HttpStatusCode.Unauthorized, approve(certificates = arrayOf(testCertificateHeader, testCertificateHeader)).status)
        assertEquals(HttpStatusCode.Forbidden, approve(certificates = arrayOf(":BAUG:")).status)
        // Invalid request ID reaches validation only after the certificate is accepted.
        assertEquals(HttpStatusCode.BadRequest, approve(certificates = arrayOf(testCertificateHeader)).status)
    }

    @Test
    fun ignoresCertificateAndForwardedAddressFromUntrustedPeer() = testApplication {
        application {
            configureSerialization()
            routing { installVerificationRoutes(CloudflareVerifyIdentity(testFingerprint, "192.0.2.10")) }
        }
        val response = client.post("/v1/auth/internal/verification-requests/invalid/approve") {
            header(HttpHeaders.Host, CloudflareVerifyIdentity.HOST)
            header(HttpHeaders.XForwardedFor, "192.0.2.10")
            header(CloudflareVerifyIdentity.HEADER, testCertificateHeader)
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }
}

class TrustedProxyAddressesTest {
    @Test
    fun matchesExactAddressesAndIpv4AndIpv6Prefixes() {
        val peers = TrustedProxyAddresses("127.0.0.1,10.244.8.0/25,fd00:10:244:8::/64")
        assertTrue("127.0.0.1" in peers)
        assertTrue("10.244.8.127" in peers)
        assertFalse("10.244.8.128" in peers)
        assertTrue("fd00:10:244:8::42" in peers)
        assertFalse("fd00:10:244:9::42" in peers)
        assertFalse("proxy.example.net" in peers)
    }

    @Test
    fun rejectsInvalidOrUnrestrictedPrefixes() {
        for (cidr in listOf("10.244.8.0/33", "proxy.example.net/24", "0.0.0.0/0", "::/0")) {
            assertFailsWith<IllegalArgumentException> { TrustedProxyAddresses(cidr) }
        }
    }
}
