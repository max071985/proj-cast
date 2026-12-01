package com.projcast.tv.media

sealed class PlaybackSource {
    data class Hls(val url: String, val headers: Map<String, String> = emptyMap()) : PlaybackSource()
    data class Progressive(val url: String, val headers: Map<String, String> = emptyMap()) : PlaybackSource()
    data class Merged(
        val videoUrl: String,
        val audioUrl: String,
        val headers: Map<String, String> = emptyMap()
    ) : PlaybackSource()
}

data class ResolvedMedia(
    val title: String,
    val subtitle: String,
    val sourceType: String,
    val isLive: Boolean,
    val playbackSource: PlaybackSource
)
