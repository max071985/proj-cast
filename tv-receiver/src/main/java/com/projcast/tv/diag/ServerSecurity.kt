package com.projcast.tv.diag

import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object ServerSecurity {

    private val secureRandom = SecureRandom()
    private val twitchClientIdRegex = Regex("^[a-zA-Z0-9]{15,64}$")
    private val twitchChannelRegex = Regex("^[a-z0-9_]{2,25}$")
    private val sha256HexRegex = Regex("^[a-fA-F0-9]{64}$")
    private val ipv4LiteralRegex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val ipv6LiteralRegex = Regex("^[0-9a-fA-F:]+$")
    private val otaAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray()
    private val ALLOWED_DIAL_ORIGINS = setOf(
        "package:com.google.android.youtube",
        "package:com.google.android.apps.youtube.music",
        "package:com.google.android.apps.youtube.kids",
        "package:com.google.android.youtube.tv",
        "package:com.google.ios.youtube",
        "https://www.youtube.com",
        "https://m.youtube.com",
        "https://music.youtube.com",
        "https://tv.youtube.com",
        "https://youtube.com"
    )

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun generateAuthToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun generatePairingPin(): String {
        val chars = CharArray(8) { otaAlphabet[secureRandom.nextInt(otaAlphabet.size)] }
        return "${String(chars, 0, 4)}-${String(chars, 4, 4)}"
    }

    fun normalizePairingCode(raw: String?): String {
        return raw.orEmpty().filter { it.isLetterOrDigit() }.uppercase()
    }

    fun computePairingProof(
        code: String,
        spkiSha256Hex: String,
        serverNonce: String,
        clientNonce: String
    ): String {
        val cleanCode = normalizePairingCode(code)
        val cleanSpki = spkiSha256Hex.trim().lowercase()
        val salt = "projcast-pair-salt-v1:$cleanSpki".toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(cleanCode.toCharArray(), salt, 100_000, 256)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
        spec.clearPassword()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(derived, "HmacSHA256"))
        val msg = "projcast-pair-v1:$cleanSpki:$serverNonce:$clientNonce".toByteArray(Charsets.UTF_8)
        return mac.doFinal(msg).joinToString("") { "%02x".format(it) }
    }

    fun generateOtaCode(): String {
        val chars = CharArray(12) { otaAlphabet[secureRandom.nextInt(otaAlphabet.size)] }
        return "${String(chars, 0, 4)}-${String(chars, 4, 4)}-${String(chars, 8, 4)}"
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    fun isAllowedHostHeader(
        hostHeader: String?,
        allowedLanIps: Collection<String>,
        port: Int = 8443
    ): Boolean {
        val normalized = hostHeader?.trim()?.lowercase() ?: return false
        if (normalized.isEmpty()) return false
        val allowed = mutableSetOf(
            "127.0.0.1",
            "127.0.0.1:$port",
            "localhost",
            "localhost:$port"
        )
        for (rawLan in allowedLanIps) {
            val lan = rawLan.trim().lowercase()
            if (lan.isNotBlank()) {
                allowed += lan
                allowed += "$lan:$port"
            }
        }
        return normalized in allowed
    }

    fun isAllowedHostHeader(hostHeader: String?, allowedLanIp: String?, port: Int = 8080): Boolean {
        return isAllowedHostHeader(hostHeader, listOfNotNull(allowedLanIp), port)
    }

    fun isAllowedOriginHeader(
        originHeader: String?,
        allowedLanIps: Collection<String>,
        scheme: String = "https",
        port: Int = 8443
    ): Boolean {
        val normalized = originHeader?.trim()?.lowercase()
        if (normalized.isNullOrEmpty()) return true
        val normScheme = scheme.trim().lowercase()
        val allowed = mutableSetOf(
            "$normScheme://127.0.0.1:$port",
            "$normScheme://localhost:$port"
        )
        for (rawLan in allowedLanIps) {
            val lan = rawLan.trim().lowercase()
            if (lan.isNotBlank()) {
                allowed += "$normScheme://$lan:$port"
            }
        }
        return normalized in allowed
    }

    fun isAllowedOriginHeader(
        originHeader: String?,
        allowedLanIp: String?,
        port: Int = 8080,
        scheme: String = "http"
    ): Boolean {
        return isAllowedOriginHeader(originHeader, listOfNotNull(allowedLanIp), scheme, port)
    }

    fun isAllowedDialOriginHeader(originHeader: String?): Boolean {
        val normalized = originHeader?.trim()?.lowercase()
        if (normalized.isNullOrEmpty()) return true
        return normalized in ALLOWED_DIAL_ORIGINS
    }

    fun isAllowedSecFetchSite(secFetchSite: String?): Boolean {
        val normalized = secFetchSite?.trim()?.lowercase()
        if (normalized.isNullOrEmpty()) return true
        return normalized == "same-origin" || normalized == "none"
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

    fun isValidTwitchChannel(value: String): Boolean = twitchChannelRegex.matches(value.trim().lowercase())
}

class PairRateLimiter(
    private val maxAttempts: Int = 5,
    private val windowMs: Long = 60_000L,
    private val maxTrackedIps: Int = 512,
    private val maxGlobalFailures: Int = 10,
    private val globalWindowMs: Long = 5 * 60_000L,
    private val globalLockDurationMs: Long = 60_000L
) {
    data class FailureResult(
        val shouldRotatePin: Boolean,
        val globallyLocked: Boolean
    )

    private val attempts = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val insertionOrder = ArrayDeque<String>()
    private val globalFailures = ArrayDeque<Long>()

    @Volatile
    private var globalLockedUntilMs: Long = 0L

    @Synchronized
    fun isGloballyLocked(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < globalLockedUntilMs
    }

    @Synchronized
    fun tryConsume(ip: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (nowMs < globalLockedUntilMs) return false
        val key = ip.ifBlank { "unknown" }

        pruneExpired(nowMs)
        if (!attempts.containsKey(key)) {
            while (attempts.size >= maxTrackedIps && insertionOrder.isNotEmpty()) {
                val oldest = insertionOrder.removeFirst()
                attempts.remove(oldest)
            }
            insertionOrder.addLast(key)
        }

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

    @Synchronized
    fun recordFailure(nowMs: Long = System.currentTimeMillis()): FailureResult {
        while (globalFailures.isNotEmpty() && nowMs - globalFailures.first() >= globalWindowMs) {
            globalFailures.removeFirst()
        }
        globalFailures.addLast(nowMs)
        if (globalFailures.size >= maxGlobalFailures) {
            globalFailures.clear()
            globalLockedUntilMs = nowMs + globalLockDurationMs
            return FailureResult(shouldRotatePin = true, globallyLocked = true)
        }
        return FailureResult(shouldRotatePin = false, globallyLocked = nowMs < globalLockedUntilMs)
    }

    @Synchronized
    fun recordSuccess() {
        globalFailures.clear()
        globalLockedUntilMs = 0L
    }

    @Synchronized
    internal fun trackedIpCount(): Int = attempts.size

    private fun pruneExpired(nowMs: Long) {
        val it = attempts.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val q = entry.value
            while (q.isNotEmpty() && nowMs - q.first() >= windowMs) {
                q.removeFirst()
            }
            if (q.isEmpty()) {
                it.remove()
                insertionOrder.remove(entry.key)
            }
        }
    }
}

class OtaWindowGate(
    private val windowDurationMs: Long = 5 * 60_000L,
    private val maxFailedAttempts: Int = 5
) {
    @Volatile
    private var armedUntilMs: Long = 0L

    @Volatile
    private var otaCode: String? = null

    private var failedAttempts: Int = 0

    @Synchronized
    fun arm(nowMs: Long = System.currentTimeMillis()): String {
        val code = ServerSecurity.generateOtaCode()
        otaCode = code
        failedAttempts = 0
        armedUntilMs = nowMs + windowDurationMs
        return code
    }

    @Synchronized
    fun disarm() {
        armedUntilMs = 0L
        otaCode = null
        failedAttempts = 0
    }

    fun isArmed(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < armedUntilMs && otaCode != null
    }

    @Synchronized
    fun currentCode(nowMs: Long = System.currentTimeMillis()): String? {
        return if (isArmed(nowMs)) otaCode else null
    }

    @Synchronized
    fun verifyOtaCode(candidate: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isArmed(nowMs)) return false
        val expected = normalizeCode(otaCode)
        val provided = normalizeCode(candidate)
        if (ServerSecurity.constantTimeEquals(provided, expected)) {
            return true
        }
        failedAttempts++
        if (failedAttempts >= maxFailedAttempts) {
            disarm()
        }
        return false
    }

    @Synchronized
    fun consumeOtaCode(candidate: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        val valid = verifyOtaCode(candidate, nowMs)
        if (valid) {
            disarm()
        }
        return valid
    }

    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        val diff = armedUntilMs - nowMs
        return if (diff > 0L) (diff + 999L) / 1000L else 0L
    }

    private fun normalizeCode(raw: String?): String {
        return raw.orEmpty().filter { it.isLetterOrDigit() }.uppercase()
    }
}

class PairChallengeStore(
    private val maxChallenges: Int = 128,
    private val ttlMs: Long = 60_000L
) {
    private val secureRandom = SecureRandom()
    private val challenges = LinkedHashMap<String, Long>()

    @Synchronized
    fun issueChallenge(nowMs: Long = System.currentTimeMillis()): String {
        pruneExpired(nowMs)
        while (challenges.size >= maxChallenges) {
            val oldestKey = challenges.keys.firstOrNull() ?: break
            challenges.remove(oldestKey)
        }
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        challenges[nonce] = nowMs + ttlMs
        return nonce
    }

    @Synchronized
    fun consumeChallenge(nonce: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneExpired(nowMs)
        val clean = nonce?.trim()?.lowercase() ?: return false
        if (clean.isEmpty()) return false
        val expiresAt = challenges.remove(clean) ?: return false
        return nowMs <= expiresAt
    }

    private fun pruneExpired(nowMs: Long) {
        val it = challenges.entries.iterator()
        while (it.hasNext()) {
            if (nowMs > it.next().value) {
                it.remove()
            }
        }
    }
}
