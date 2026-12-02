package com.projcast.tv.discovery

import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.PairRateLimiter
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.youtube.LoungeSessionClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
private val PAIRING_CODE_REGEX = Regex("^[a-zA-Z0-9_-]{8,64}$")

fun Route.registerDialRoutes(
    prefs: AppPrefs,
    playbackManager: PlaybackManager,
    loungeClient: LoungeSessionClient,
    onWakePlayerUi: () -> Unit,
    httpPort: Int = 8080
) {
    val dialMutationLimiter = PairRateLimiter(maxAttempts = 6, windowMs = 60_000L)

    get("/dial/device-desc.xml") {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return@get
        }
        val hostIp = resolveHostIp(call)
        call.response.header("Application-URL", "http://$hostIp:$httpPort/dial/apps/")
        val xml = DialXmlBuilder.buildDeviceDescription(prefs.deviceName, prefs.deviceUuid)
        call.respondText(xml, ContentType.Application.Xml, HttpStatusCode.OK)
    }

    suspend fun handleYouTubeStatus(call: ApplicationCall) {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return
        }
        val status = loungeClient.status.value
        val isActiveSession = status.connectedClients > 0 ||
            playbackManager.state.value.sourceType == "YOUTUBE"
        // Never expose screenId or loungeToken over unauthenticated LAN HTTP
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = prefs.deviceUuid,
            screenId = null,
            loungeToken = null,
            isRunning = isActiveSession
        )
        call.respondText(xml, ContentType.Application.Xml, HttpStatusCode.OK)
    }

    get("/dial/apps/YouTube") {
        handleYouTubeStatus(call)
    }

    get("/dial/apps/YouTube/") {
        handleYouTubeStatus(call)
    }

    suspend fun handleYouTubeLaunch(call: ApplicationCall) {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return
        }
        val remoteIp = call.request.local.remoteAddress
        if (!dialMutationLimiter.tryConsume(remoteIp)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many DIAL requests")
            return
        }
        val curState = playbackManager.state.value
        val isBusyWithOtherSource = curState.status != PlaybackState.STATUS_IDLE &&
            curState.status != PlaybackState.STATUS_ERROR &&
            curState.sourceType.isNotBlank() &&
            !curState.sourceType.startsWith("YOUTUBE", ignoreCase = true)
        if (isBusyWithOtherSource) {
            call.respond(HttpStatusCode.Conflict, "Another stream is currently playing")
            return
        }
        val body = withTimeoutOrNull(10_000L) {
            readBoundedBody(call, maxBytes = 8192)
        }
        if (body == null) {
            call.respond(HttpStatusCode.RequestTimeout, "DIAL request body timed out")
            return
        }
        val params = DialXmlBuilder.parseFormBody(body)
        loungeClient.recordDialPost(body)
        loungeClient.start()

        val pairingCode = (params["pairingCode"] ?: params["pairing_code"])?.trim()
        if (!pairingCode.isNullOrEmpty() && PAIRING_CODE_REGEX.matches(pairingCode)) {
            loungeClient.registerPairingCode(pairingCode)
        }

        val videoId = params["v"]?.trim()
        val startMs = params["t"]?.toDoubleOrNull()?.let { (it * 1000.0).toLong().coerceAtLeast(0L) } ?: 0L

        withContext(Dispatchers.Main) {
            onWakePlayerUi()
            if (!videoId.isNullOrEmpty() && VIDEO_ID_REGEX.matches(videoId)) {
                playbackManager.playUrl(
                    "https://www.youtube.com/watch?v=$videoId",
                    startPositionMs = startMs
                )
            }
        }

        val hostIp = resolveHostIp(call)
        call.response.header(HttpHeaders.Location, "http://$hostIp:$httpPort/dial/apps/YouTube/run")
        call.respond(HttpStatusCode.Created, "")
    }

    post("/dial/apps/YouTube") {
        handleYouTubeLaunch(call)
    }

    post("/dial/apps/YouTube/") {
        handleYouTubeLaunch(call)
    }

    delete("/dial/apps/YouTube/run") {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return@delete
        }
        val remoteIp = call.request.local.remoteAddress
        if (!dialMutationLimiter.tryConsume(remoteIp)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many DIAL requests")
            return@delete
        }
        withContext(Dispatchers.Main) {
            if (playbackManager.state.value.sourceType == "YOUTUBE") {
                playbackManager.stop()
            }
        }
        call.respond(HttpStatusCode.OK, "")
    }
}

private suspend fun readBoundedBody(call: ApplicationCall, maxBytes: Int): String {
    return runCatching {
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val read = channel.readAvailable(buf, 0, toRead)
            if (read == -1) break
            if (read > 0) {
                out.write(buf, 0, read)
                total += read
            }
        }
        out.toString(Charsets.UTF_8.name())
    }.getOrDefault("")
}

private fun resolveHostIp(call: ApplicationCall): String {
    val lanIp = HardwareProbe.collectNetwork().ipv4Address
    if (!lanIp.isNullOrBlank()) return lanIp
    val local = call.request.local.localHost
    return if (local == "0.0.0.0" || local.isBlank()) "127.0.0.1" else local
}
