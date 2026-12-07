package com.projcast.tv.media

import okhttp3.Dns
import okhttp3.Interceptor
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

object MediaNetworkGuard {

    private val httpsRequiredDomains = listOf(
        "youtube.com",
        "googlevideo.com",
        "ytimg.com",
        "twitch.tv",
        "ttvnw.net"
    )

    private val ipv4LiteralRegex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val ipv6LiteralRegex = Regex("^[0-9a-fA-F:.]+$")

    fun isBlockedMediaAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isAnyLocalAddress ||
            address.isMulticastAddress ||
            address.isSiteLocalAddress
        ) {
            return true
        }

        return when (address) {
            is Inet4Address -> isBlockedIpv4Bytes(address.address)
            is Inet6Address -> isBlockedIpv6Bytes(address.address)
            else -> true
        }
    }

    private fun isBlockedIpv4Bytes(b: ByteArray): Boolean {
        if (b.size != 4) return true
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        val o2 = b[2].toInt() and 0xFF

        return when {
            o0 == 0 -> true                                          // 0.0.0.0/8
            o0 == 10 -> true                                         // 10.0.0.0/8
            o0 == 100 && o1 in 64..127 -> true                       // 100.64.0.0/10 CGNAT
            o0 == 127 -> true                                        // 127.0.0.0/8 loopback
            o0 == 169 && o1 == 254 -> true                           // 169.254.0.0/16 link-local
            o0 == 172 && o1 in 16..31 -> true                        // 172.16.0.0/12 private
            o0 == 192 && o1 == 0 && o2 == 0 -> true                  // 192.0.0.0/24 IETF protocol
            o0 == 192 && o1 == 0 && o2 == 2 -> true                  // 192.0.2.0/24 TEST-NET-1
            o0 == 192 && o1 == 88 && o2 == 99 -> true                // 192.88.99.0/24 6to4 relay anycast
            o0 == 192 && o1 == 168 -> true                           // 192.168.0.0/16 private
            o0 == 198 && o1 in 18..19 -> true                        // 198.18.0.0/15 benchmarking
            o0 == 198 && o1 == 51 && o2 == 100 -> true               // 198.51.100.0/24 TEST-NET-2
            o0 == 203 && o1 == 0 && o2 == 113 -> true                // 203.0.113.0/24 TEST-NET-3
            o0 >= 224 -> true                                        // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
            else -> false
        }
    }

    private fun isBlockedIpv6Bytes(b: ByteArray): Boolean {
        if (b.size != 16) return true
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        val b4 = b[4].toInt() and 0xFF
        val b5 = b[5].toInt() and 0xFF

        // ::/128, ::1/128, and deprecated IPv4-compatible ::/96
        if ((0..11).all { b[it] == 0.toByte() }) {
            return true
        }
        // fc00::/7 Unique Local Addresses
        if ((b0 and 0xFE) == 0xFC) return true
        // fe80::/10 Link-local, fec0::/10 Site-local, ff00::/8 Multicast
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
        if (b0 == 0xFF) return true

        // IPv4-mapped ::ffff:0:0/96
        val isIpv4Mapped = (0..9).all { b[it] == 0.toByte() } &&
            b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            return isBlockedIpv4Bytes(b.copyOfRange(12, 16))
        }

        // Well-known NAT64 64:ff9b::/96
        val isNat64 = b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B &&
            (4..11).all { b[it] == 0.toByte() }
        if (isNat64) {
            return isBlockedIpv4Bytes(b.copyOfRange(12, 16))
        }

        // RFC 8215 local-use NAT64 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) {
            return true
        }

        // Require IANA Global Unicast 2000::/3 (covers 100::/64 discard, reserved blocks, etc.)
        if ((b0 and 0xE0) != 0x20) {
            return true
        }

        // Special-purpose / transition ranges inside 2000::/3
        if (b0 == 0x20 && b1 == 0x02) return true // 2002::/16 (6to4)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true // 2001:0000::/32 (Teredo)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return true // 2001:2::/48 (Benchmarking)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true // 2001:db8::/32 (Documentation)

        return false
    }

    fun requiresHttps(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isEmpty()) return false
        return httpsRequiredDomains.any { domain ->
            lower == domain || lower.endsWith(".$domain")
        }
    }

    private fun parseIpLiteral(host: String): InetAddress? {
        var clean = host.trim().lowercase()
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length - 1)
        }
        val zoneIdx = clean.indexOf('%')
        if (zoneIdx >= 0) clean = clean.substring(0, zoneIdx)
        val isLiteral = ipv4LiteralRegex.matches(clean) ||
            (clean.count { it == ':' } >= 2 && ipv6LiteralRegex.matches(clean))
        if (!isLiteral) return null
        return runCatching { InetAddress.getByName(clean) }.getOrNull()
    }

    val safeDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            val filtered = resolved.filterNot { isBlockedMediaAddress(it) }
            if (filtered.isEmpty()) {
                throw UnknownHostException("Blocked unsafe media address for host: $hostname")
            }
            return filtered
        }
    }

    /**
     * Application interceptor: enforces HTTPS for all media traffic and blocks
     * IP-literal SSRF targets before OkHttp skips Dns.lookup() and opens a socket.
     */
    val strictMediaInterceptor: Interceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (!url.isHttps) {
            throw IOException("HTTPS required for media playback: ${url.host}")
        }
        val literalAddr = parseIpLiteral(url.host)
        if (literalAddr != null && isBlockedMediaAddress(literalAddr)) {
            throw IOException("Blocked internal media IP literal: ${url.host}")
        }
        chain.proceed(req)
    }

    /**
     * Network interceptor: inspects the actual connected peer SocketAddress across
     * all DNS results, redirects, and HLS playlist segment/key fetches.
     */
    val safeNetworkInterceptor: Interceptor = Interceptor { chain ->
        val remoteAddr = chain.connection()?.route()?.socketAddress?.address
            ?: throw IOException("Missing remote address on media connection")
        if (isBlockedMediaAddress(remoteAddr)) {
            throw IOException("Blocked internal media address: ${remoteAddr.hostAddress}")
        }
        chain.proceed(chain.request())
    }
}
