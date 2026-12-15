package com.projcast.tv.youtube

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull

object LoungeProtocolParser {

    val YOUTUBE_VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    const val MAX_QUEUE_SIZE = 200
    const val MAX_LONG_POLL_BUFFER_CHARS = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    fun isValidVideoId(id: String?): Boolean {
        val trimmed = id?.trim() ?: return false
        return YOUTUBE_VIDEO_ID_REGEX.matches(trimmed)
    }

    fun sanitizeVideoIdList(raw: String?, maxSize: Int = MAX_QUEUE_SIZE): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .map { it.trim() }
            .filter { isValidVideoId(it) }
            .take(maxSize)
    }

    fun parseChunk(jsonText: String): List<LoungeEvent> {
        val trimmed = jsonText.trim()
        if (!trimmed.startsWith("[")) return emptyList()

        val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonArray
            ?: return emptyList()

        val events = mutableListOf<LoungeEvent>()
        for (item in root) {
            val entry = item as? JsonArray ?: continue
            if (entry.size < 2) continue
            val aid = (entry[0] as? JsonPrimitive)?.longOrNull ?: continue
            val body = entry[1] as? JsonArray ?: continue
            if (body.isEmpty()) continue
            val type = (body[0] as? JsonPrimitive)?.contentOrNull ?: continue
            val payload: JsonElement? = if (body.size >= 2) body[1] else null
            events += LoungeEvent(aid = aid, type = type, payload = payload)
        }
        return events
    }

    fun parseLengthPrefixedStream(raw: String): List<LoungeEvent> {
        val events = mutableListOf<LoungeEvent>()
        val buffer = StringBuilder()

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (buffer.isEmpty()) {
                if (trimmed.isEmpty() || trimmed.all { it.isDigit() }) {
                    continue
                }
            }
            buffer.append(line).append('\n')
            val candidate = buffer.toString().trim()
            if (candidate.startsWith("[") && candidate.endsWith("]")) {
                val parsed = runCatching { json.parseToJsonElement(candidate).jsonArray }.getOrNull()
                if (parsed != null) {
                    events += parseChunk(candidate)
                    buffer.clear()
                }
            }
        }
        return events
    }

    fun extractSessionHandshake(events: List<LoungeEvent>): Pair<String?, String?> {
        var sid: String? = null
        var gsessionid: String? = null
        for (ev in events) {
            when (ev.type) {
                "c" -> sid = (ev.payload as? JsonPrimitive)?.contentOrNull ?: sid
                "S" -> gsessionid = (ev.payload as? JsonPrimitive)?.contentOrNull ?: gsessionid
            }
        }
        return sid to gsessionid
    }

    fun countRemoteClients(payload: JsonElement?): Int {
        val obj = payload as? JsonObject ?: return 0
        val devicesStr = (obj["devices"] as? JsonPrimitive)?.contentOrNull ?: return 0
        val arr = runCatching { json.parseToJsonElement(devicesStr) }.getOrNull() as? JsonArray
            ?: return 0
        return arr.count { elem ->
            val dev = elem as? JsonObject ?: return@count false
            val type = (dev["type"] as? JsonPrimitive)?.contentOrNull
            type.equals("REMOTE_CONTROL", ignoreCase = true)
        }
    }

    fun formatPairingCode(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        if (digits.length != 12) return raw.trim()
        return digits.chunked(3).joinToString("-")
    }

    fun parseGeneratedScreenCredentials(raw: String): Pair<String, String?>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("{")) {
            return trimmed to null
        }
        val obj = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
            ?: return null
        val screenId = (obj["screenId"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val secret = (obj["screenIdSecret"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
        return screenId to secret
    }
}
