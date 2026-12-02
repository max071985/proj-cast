package com.projcast.tv.diag

import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

object ServerSecurity {

    private val secureRandom = SecureRandom()
    private val twitchClientIdRegex = Regex("^[a-zA-Z0-9]{15,64}$")
    private val sha256HexRegex = Regex("^[a-fA-F0-9]{64}$")
    private val ipv4LiteralRegex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val ipv6LiteralRegex = Regex("^[0-9a-fA-F:]+$")

    fun generateAuthToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun generatePairingPin(): String {
        val pin = secureRandom.nextInt(1_000_000)
        return "%06d".format(pin)
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    fun isAllowedHostHeader(hostHeader: String?, allowedLanIp: String?, port: Int = 8080): Boolean {
        val normalized = hostHeader?.trim()?.lowercase() ?: return false
        if (normalized.isEmpty()) return false
        val allowed = mutableSetOf(
            "127.0.0.1",
            "127.0.0.1:$port",
            "localhost",
            "localhost:$port"
        )
        val lan = allowedLanIp?.trim()?.lowercase()
        if (!lan.isNullOrBlank()) {
            allowed += lan
            allowed += "$lan:$port"
        }
        return normalized in allowed
    }

    fun isAllowedOriginHeader(originHeader: String?, allowedLanIp: String?, port: Int = 8080): Boolean {
        val normalized = originHeader?.trim()?.lowercase()
        if (normalized.isNullOrEmpty()) return true
        val allowed = mutableSetOf(
            "http://127.0.0.1:$port",
            "http://localhost:$port"
        )
        val lan = allowedLanIp?.trim()?.lowercase()
        if (!lan.isNullOrBlank()) {
            allowed += "http://$lan:$port"
        }
        return normalized in allowed
    }

    fun isPrivateOrLoopbackIp(rawIp: String?): Boolean {
        var clean = rawIp?.trim()?.lowercase() ?: return false
        if (clean.isEmpty()) return false
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length - 1)
        }
        val zoneIdx = clean.indexOf('%')
        if (zoneIdx >= 0) {
            clean = clean.substring(0, zoneIdx)
        }
        if (clean.startsWith("::ffff:")) {
            clean = clean.removePrefix("::ffff:")
        }

        val isLiteral = if (ipv4LiteralRegex.matches(clean)) {
            clean.split('.').all { part ->
                val num = part.toIntOrNull()
                num != null && num in 0..255
            }
        } else {
            clean.count { it == ':' } >= 2 && ipv6LiteralRegex.matches(clean)
        }
        if (!isLiteral) return false

        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
        return addr.isLoopbackAddress || addr.isSiteLocalAddress
    }

    fun isValidTwitchClientId(value: String): Boolean = twitchClientIdRegex.matches(value.trim())

    fun isValidSha256Hex(value: String): Boolean = sha256HexRegex.matches(value.trim())
}

class PairRateLimiter(
    private val maxAttempts: Int = 5,
    private val windowMs: Long = 60_000L
) {
    private val attempts = ConcurrentHashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun tryConsume(ip: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = ip.ifBlank { "unknown" }
        val queue = attempts.getOrPut(key) { ArrayDeque() }
        while (queue.isNotEmpty() && nowMs - queue.first() >= windowMs) {
            queue.removeFirst()
        }
        if (queue.size >= maxAttempts) {
            return false
        }
        queue.addLast(nowMs)
        return true
    }
}

class OtaWindowGate(
    private val windowDurationMs: Long = 5 * 60_000L
) {
    @Volatile
    private var armedUntilMs: Long = 0L

    fun arm(nowMs: Long = System.currentTimeMillis()): Long {
        armedUntilMs = nowMs + windowDurationMs
        return armedUntilMs
    }

    fun disarm() {
        armedUntilMs = 0L
    }

    fun isArmed(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < armedUntilMs
    }

    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        val diff = armedUntilMs - nowMs
        return if (diff > 0L) (diff + 999L) / 1000L else 0L
    }
}
