package net.azisaba.interchatserver.auth

import java.net.InetAddress
import java.net.UnknownHostException

internal class TrustedProxyAddresses(config: String) {
    private val entries = config.split(',').map(String::trim).filter(String::isNotEmpty)
    private val exact = entries.filterNot { '/' in it }.toSet()
    private val networks = entries.filter { '/' in it }.map(::parseNetwork)

    operator fun contains(peer: String): Boolean {
        if (peer in exact) return true
        val address = parseIp(peer) ?: return false
        return networks.any { it.contains(address) }
    }

    private fun parseNetwork(entry: String): ProxyNetwork {
        val address = parseIp(entry.substringBefore('/'))
        val prefixLength = entry.substringAfter('/').toIntOrNull()
        require(address != null && prefixLength != null && prefixLength in 1..(address.size * 8)) {
            "Invalid restricted CIDR in VERIFY_TRUSTED_PROXY_ADDRESSES: $entry"
        }
        return ProxyNetwork(address, prefixLength)
    }

    private fun parseIp(value: String): ByteArray? {
        // The literal checks prevent InetAddress from resolving a configured name over DNS.
        val literal = if (':' in value) ipv6Literal.matches(value) else ipv4Literal.matches(value)
        if (!literal) return null
        return try {
            InetAddress.getByName(value).address
        } catch (_: UnknownHostException) {
            null
        }
    }

    private class ProxyNetwork(private val address: ByteArray, private val prefixLength: Int) {
        fun contains(peer: ByteArray): Boolean {
            if (peer.size != address.size) return false
            val fullBytes = prefixLength / 8
            if ((0 until fullBytes).any { peer[it] != address[it] }) return false

            val remainingBits = prefixLength % 8
            if (remainingBits == 0) return true
            val mask = 0xFF shl (8 - remainingBits)
            return (peer[fullBytes].toInt() and mask) == (address[fullBytes].toInt() and mask)
        }
    }

    private companion object {
        val ipv4Literal = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
        val ipv6Literal = Regex("[0-9a-fA-F:.]+")
    }
}
