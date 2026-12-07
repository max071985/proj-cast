package com.projcast.phone.data

import java.net.URI
import java.net.URLDecoder

data class PairingQrPayload(
    val ip: String,
    val port: Int = ProjectorClient.HTTPS_PORT,
    val code: String,
    val certFingerprint: String? = null
)

object PairingQrParser {

    private val sha256HexRegex = Regex("^[a-f0-9]{64}$")

    fun parse(raw: String?): PairingQrPayload? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1024 } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null

        return when (scheme) {
            "projcast" -> parseProjCastUri(uri)
            "https" -> parseLegacyHttpsUri(uri)
            else -> null
        }
    }

    private fun parseProjCastUri(uri: URI): PairingQrPayload? {
        if (!uri.host.equals("pair", ignoreCase = true)) return null
        val params = parseParams(uri.rawQuery)
        val ip = params["ip"]?.trim().orEmpty()
        if (!ProjectorDiscovery.isValidLanIpv4(ip)) return null

        val portRaw = params["port"]?.trim()
        val port = if (portRaw.isNullOrEmpty()) {
            ProjectorClient.HTTPS_PORT
        } else {
            portRaw.toIntOrNull() ?: return null
        }
        if (port != ProjectorClient.HTTPS_PORT) return null

        val code = normalizeCode(params["code"] ?: params["pin"]) ?: return null
        val fp = normalizeFingerprint(params["fp"], allowMissing = true) ?: return null
        return PairingQrPayload(
            ip = ip,
            port = port,
            code = code,
            certFingerprint = fp.ifEmpty { null }
        )
    }

    private fun parseLegacyHttpsUri(uri: URI): PairingQrPayload? {
        val ip = uri.host?.trim().orEmpty()
        if (!ProjectorDiscovery.isValidLanIpv4(ip)) return null
        val port = if (uri.port == -1) ProjectorClient.HTTPS_PORT else uri.port
        if (port != ProjectorClient.HTTPS_PORT) return null

        val params = parseParams(uri.rawFragment)
        val code = normalizeCode(params["code"] ?: params["pin"]) ?: return null
        val fp = normalizeFingerprint(params["fp"], allowMissing = true) ?: return null
        return PairingQrPayload(
            ip = ip,
            port = port,
            code = code,
            certFingerprint = fp.ifEmpty { null }
        )
    }

    private fun normalizeCode(raw: String?): String? {
        val clean = raw.orEmpty().filter { it.isLetterOrDigit() }.uppercase()
        return clean.takeIf { it.length == 8 }
    }

    private fun normalizeFingerprint(raw: String?, allowMissing: Boolean): String? {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) return if (allowMissing) "" else null
        return clean.takeIf { sha256HexRegex.matches(it) }
    }

    private fun parseParams(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }
}
