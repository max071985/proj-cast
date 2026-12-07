package com.projcast.tv.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import kotlin.random.Random

class TwitchStreamResolver(
    private val httpClient: OkHttpClient,
    private val prefs: AppPrefs
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val playerProfiles = listOf("embed", "popout", "site")

    suspend fun resolveLive(channel: String): ResolvedMedia = withContext(Dispatchers.IO) {
        val cleanChannel = channel.trim().lowercase()
        val (token, sig) = fetchAccessToken(
            isLive = true,
            login = cleanChannel,
            isVod = false,
            vodId = ""
        )
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val clientId = prefs.twitchClientId
        val p = Random.nextInt(100_000, 9_999_999)
        val hlsUrl = buildString {
            append("https://usher.ttvnw.net/api/channel/hls/")
            append(cleanChannel)
            append(".m3u8?client_id=").append(clientId)
            append("&token=").append(encodedToken)
            append("&sig=").append(sig)
            append("&allow_source=true&allow_audio_only=true&fast_bread=true&p=").append(p)
        }

        ResolvedMedia(
            title = cleanChannel,
            subtitle = "Twitch Live",
            sourceType = "TWITCH",
            isLive = true,
            playbackSource = PlaybackSource.Hls(
                url = hlsUrl,
                headers = mapOf("User-Agent" to BROWSER_USER_AGENT)
            )
        )
    }

    suspend fun resolveVod(vodId: String): ResolvedMedia = withContext(Dispatchers.IO) {
        val (token, sig) = fetchAccessToken(
            isLive = false,
            login = "",
            isVod = true,
            vodId = vodId
        )
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val clientId = prefs.twitchClientId
        val p = Random.nextInt(100_000, 9_999_999)
        val hlsUrl = buildString {
            append("https://usher.ttvnw.net/vod/")
            append(vodId)
            append(".m3u8?client_id=").append(clientId)
            append("&token=").append(encodedToken)
            append("&sig=").append(sig)
            append("&allow_source=true&allow_audio_only=true&p=").append(p)
        }

        ResolvedMedia(
            title = "Twitch VOD #$vodId",
            subtitle = "Twitch VOD",
            sourceType = "TWITCH_VOD",
            isLive = false,
            playbackSource = PlaybackSource.Hls(
                url = hlsUrl,
                headers = mapOf("User-Agent" to BROWSER_USER_AGENT)
            )
        )
    }

    private fun fetchAccessToken(
        isLive: Boolean,
        login: String,
        isVod: Boolean,
        vodId: String
    ): Pair<String, String> {
        var lastError: String? = null
        val clientId = prefs.twitchClientId
        val sha256 = prefs.twitchSha256Hash

        for (profile in playerProfiles) {
            val bodyJson = buildJsonObject {
                put("operationName", "PlaybackAccessToken")
                putJsonObject("extensions") {
                    putJsonObject("persistedQuery") {
                        put("version", 1)
                        put("sha256Hash", sha256)
                    }
                }
                putJsonObject("variables") {
                    put("isLive", isLive)
                    put("login", login)
                    put("isVod", isVod)
                    put("vodID", vodId)
                    put("playerType", profile)
                }
            }.toString()

            val request = Request.Builder()
                .url("https://gql.twitch.tv/gql")
                .header("Client-ID", clientId)
                .header("User-Agent", BROWSER_USER_AGENT)
                .post(bodyJson.toRequestBody(jsonMediaType))
                .build()

            try {
                httpClient.newCall(request).execute().use { resp ->
                    val respText = readBoundedUtf8(resp, 128 * 1024)
                    if (!resp.isSuccessful) {
                        lastError = "GQL HTTP ${resp.code} ($profile)"
                        return@use
                    }
                    val root = json.parseToJsonElement(respText).jsonObject
                    val data = root["data"] as? JsonObject
                    val tokenObj = if (isLive) {
                        data?.get("streamPlaybackAccessToken") as? JsonObject
                    } else {
                        data?.get("videoPlaybackAccessToken") as? JsonObject
                    }
                    val value = tokenObj?.get("value")?.jsonPrimitive?.content
                    val signature = tokenObj?.get("signature")?.jsonPrimitive?.content
                    if (!value.isNullOrBlank() && !signature.isNullOrBlank()) {
                        return value to signature
                    }
                    lastError = "Empty token for profile=$profile (channel offline or hash changed)"
                }
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
            }
        }

        throw IllegalStateException(lastError ?: "Failed to obtain Twitch PlaybackAccessToken")
    }

    private fun readBoundedUtf8(resp: Response, maxBytes: Int): String {
        val src = resp.body?.source() ?: return ""
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = src.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Twitch GQL response exceeded $maxBytes byte limit")
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }
}
