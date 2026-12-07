package com.projcast.tv.media

import java.net.URI

sealed class ParsedMediaTarget {
    data class YouTubeVideo(val videoId: String, val canonicalUrl: String) : ParsedMediaTarget()
    data class TwitchLive(val channel: String) : ParsedMediaTarget()
    data class TwitchVod(val vodId: String) : ParsedMediaTarget()
    data class DirectUrl(val url: String, val isHls: Boolean) : ParsedMediaTarget()
}

object MediaUrlParser {

    private val bareChannelRegex = Regex("^[a-zA-Z0-9_]{2,25}$")
    private val youtubeIdRegex = Regex("^[a-zA-Z0-9_-]{11}$")
    private val digitsRegex = Regex("^\\d{1,20}$")

    fun parse(rawInput: String): ParsedMediaTarget? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("twitch:", ignoreCase = true)) {
            val channel = trimmed.substringAfter(':').trim().lowercase()
            return if (bareChannelRegex.matches(channel)) ParsedMediaTarget.TwitchLive(channel) else null
        }

        if (!trimmed.contains("://") && !trimmed.contains('.') && !trimmed.contains('/')) {
            val clean = trimmed.removePrefix("@").lowercase()
            return if (bareChannelRegex.matches(clean)) ParsedMediaTarget.TwitchLive(clean) else null
        }

        val normalized = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null
        val pathSegments = (uri.path ?: "").split('/').filter { it.isNotBlank() }

        when {
            host == "youtu.be" -> {
                val id = pathSegments.firstOrNull() ?: return null
                if (youtubeIdRegex.matches(id)) {
                    return ParsedMediaTarget.YouTubeVideo(id, "https://www.youtube.com/watch?v=$id")
                }
            }

            host == "youtube.com" || host == "youtube-nocookie.com" -> {
                val queryId = parseQueryParam(uri.rawQuery, "v")
                if (queryId != null && youtubeIdRegex.matches(queryId)) {
                    return ParsedMediaTarget.YouTubeVideo(
                        queryId,
                        "https://www.youtube.com/watch?v=$queryId"
                    )
                }
                if (pathSegments.size >= 2 && pathSegments[0] in setOf("shorts", "live", "embed")) {
                    val id = pathSegments[1]
                    if (youtubeIdRegex.matches(id)) {
                        return ParsedMediaTarget.YouTubeVideo(
                            id,
                            "https://www.youtube.com/watch?v=$id"
                        )
                    }
                }
            }

            host == "twitch.tv" -> {
                if (pathSegments.size >= 2 && pathSegments[0].equals("videos", ignoreCase = true)) {
                    val vodId = pathSegments[1]
                    return if (digitsRegex.matches(vodId)) ParsedMediaTarget.TwitchVod(vodId) else null
                }
                val channel = pathSegments.firstOrNull()?.lowercase() ?: return null
                if (bareChannelRegex.matches(channel) && channel !in setOf("directory", "downloads", "settings", "videos")) {
                    return ParsedMediaTarget.TwitchLive(channel)
                }
            }
        }

        if (normalized.startsWith("https://", ignoreCase = true)) {
            val pathLower = (uri.path ?: "").lowercase()
            val isHls = pathLower.endsWith(".m3u8") || normalized.contains(".m3u8", ignoreCase = true)
            return ParsedMediaTarget.DirectUrl(normalized, isHls)
        }

        return null
    }

    private fun parseQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            if (pair.substring(0, idx) == key) {
                return pair.substring(idx + 1).trim()
            }
        }
        return null
    }
}
