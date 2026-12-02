package com.projcast.tv.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream

class YouTubeStreamResolver(
    private val httpClient: OkHttpClient,
    private val prefs: AppPrefs
) {

    init {
        ensureInitialized(httpClient)
    }

    suspend fun resolve(canonicalUrl: String): ResolvedMedia = withContext(Dispatchers.IO) {
        val info = StreamInfo.getInfo(ServiceList.YouTube, canonicalUrl)
        val title = info.name ?: "YouTube Video"
        val channel = info.uploaderName ?: "YouTube"
        val isLive = info.streamType.name.contains("LIVE", ignoreCase = true)

        val hlsUrl = info.hlsUrl
        if (!hlsUrl.isNullOrBlank()) {
            return@withContext ResolvedMedia(
                title = title,
                subtitle = channel,
                sourceType = "YOUTUBE",
                isLive = isLive,
                playbackSource = PlaybackSource.Hls(hlsUrl)
            )
        }

        val maxHeight = prefs.maxHeight
        val bestVideoOnly = selectBestVideo(info.videoOnlyStreams, maxHeight)
        val bestAudio = selectBestAudio(info.audioStreams)

        if (bestVideoOnly != null && bestAudio != null) {
            return@withContext ResolvedMedia(
                title = title,
                subtitle = channel,
                sourceType = "YOUTUBE",
                isLive = isLive,
                playbackSource = PlaybackSource.Merged(
                    videoUrl = bestVideoOnly.content,
                    audioUrl = bestAudio.content
                )
            )
        }

        val bestMuxed = selectBestVideo(info.videoStreams, maxHeight)
            ?: throw IllegalStateException("No hardware-decodable YouTube streams found")

        ResolvedMedia(
            title = title,
            subtitle = channel,
            sourceType = "YOUTUBE",
            isLive = isLive,
            playbackSource = PlaybackSource.Progressive(bestMuxed.content)
        )
    }

    private fun selectBestVideo(streams: List<VideoStream>, maxHeight: Int): VideoStream? {
        val hwStreams = streams.filter { stream ->
            !stream.content.isNullOrBlank() && isAmlogicHardwareCodec(stream.codec)
        }
        val withinCap = hwStreams.filter { it.height in 1..maxHeight }
        val pool = if (withinCap.isNotEmpty()) withinCap else hwStreams
        return pool.maxWithOrNull(
            compareBy<VideoStream> { it.height }
                .thenBy { it.fps }
                .thenBy { if (it.codec?.startsWith("avc1", ignoreCase = true) == true) 1 else 0 }
        )
    }

    private fun selectBestAudio(streams: List<AudioStream>): AudioStream? {
        val valid = streams.filter { !it.content.isNullOrBlank() }
        return valid.maxWithOrNull(
            compareBy<AudioStream> {
                if (it.format?.mimeType?.contains("mp4", ignoreCase = true) == true) 1 else 0
            }.thenBy { it.averageBitrate }
        )
    }

    private class OkHttpNewPipeDownloader(
        private val client: OkHttpClient
    ) : Downloader() {
        override fun execute(request: NpRequest): NpResponse {
            val builder = Request.Builder().url(request.url())
            request.headers().forEach { (name, values) ->
                values.forEach { value -> builder.addHeader(name, value) }
            }
            if (!request.headers().containsKey("User-Agent")) {
                builder.header("User-Agent", TwitchStreamResolver.BROWSER_USER_AGENT)
            }
            val data = request.dataToSend()
            when (request.httpMethod().uppercase()) {
                "POST" -> builder.post((data ?: ByteArray(0)).toRequestBody(null))
                "HEAD" -> builder.head()
                else -> builder.get()
            }

            client.newCall(builder.build()).execute().use { resp ->
                if (resp.code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", request.url())
                }
                val maxBytes = 10L * 1024L * 1024L
                val body = resp.body?.source()?.use { src ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val read = src.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) {
                            throw java.io.IOException("Response exceeded 10 MB limit")
                        }
                        out.write(buf, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }.orEmpty()
                return NpResponse(
                    resp.code,
                    resp.message,
                    resp.headers.toMultimap(),
                    body,
                    resp.request.url.toString()
                )
            }
        }
    }

    companion object {
        @Volatile
        private var initialized = false

        private fun ensureInitialized(client: OkHttpClient) {
            if (!initialized) {
                synchronized(this) {
                    if (!initialized) {
                        NewPipe.init(OkHttpNewPipeDownloader(client))
                        initialized = true
                    }
                }
            }
        }

        /**
         * Verified on Droidlogic be30a3 (Amlogic Android 13):
         * Hardware decoders exist for AVC (H.264), HEVC, and VP9.
         * AV1 (av01) has NO hardware decoder and must be filtered out.
         */
        fun isAmlogicHardwareCodec(codec: String?): Boolean {
            if (codec.isNullOrBlank()) return true
            val lower = codec.lowercase()
            if (lower.startsWith("av01")) return false
            return lower.startsWith("avc1") ||
                lower.startsWith("vp9") ||
                lower.startsWith("vp09") ||
                lower.startsWith("hev1") ||
                lower.startsWith("hvc1")
        }
    }
}
