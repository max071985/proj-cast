package com.projcast.tv.discovery

import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.PairRateLimiter
import com.projcast.tv.diag.ServerSecurity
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
    httpPort: Int = 8080,
    activeLanIpProvider: () -> String? = { HardwareProbe.collectNetwork().ipv4Address }
) {
    val dialMutationLimiter = PairRateLimiter(maxAttempts = 6, windowMs = 60_000L)
    val dialReadLimiter = PairRateLimiter(maxAttempts = 120, windowMs = 60_000L)

    get("/dial/device-desc.xml") {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return@get
        }
        val remoteIp = call.request.local.remoteAddress
        if (!dialReadLimiter.tryConsume(remoteIp)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many DIAL requests")
            return@get
        }
        val hostIp = resolveHostIp(call, activeLanIpProvider)
        call.response.header("Application-URL", "http://$hostIp:$httpPort/dial/apps/")
        val xml = DialXmlBuilder.buildDeviceDescription(prefs.deviceName, prefs.deviceUuid)
        call.respondText(xml, ContentType.Application.Xml, HttpStatusCode.OK)
    }

    suspend fun handleYouTubeStatus(call: ApplicationCall) {
        if (!prefs.dialEnabled) {
            call.respond(HttpStatusCode.NotFound, "DIAL disabled")
            return
        }
        val remoteIp = call.request.local.remoteAddress
        if (!dialReadLimiter.tryConsume(remoteIp)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many DIAL requests")
            return
        }
        val status = loungeClient.status.value
        val isRunning = status.connected && !status.screenId.isNullOrBlank()
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = prefs.deviceUuid,
            screenId = if (isRunning) status.screenId else null,
            loungeToken = if (isRunning) status.loungeToken else null,
            isRunning = isRunning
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
        val bodyResult = withTimeoutOrNull(10_000L) {
            readBoundedBody(call, maxBytes = 8192)
        }
        if (bodyResult == null) {
            call.respond(HttpStatusCode.RequestTimeout, "DIAL request body timed out")
            return
        }
        val body = when (bodyResult) {
            is BoundedBodyResult.TooLarge -> {
                call.respond(HttpStatusCode.PayloadTooLarge, "DIAL request body too large")
                return
            }
            is BoundedBodyResult.Ok -> bodyResult.text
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

        val hostIp = resolveHostIp(call, activeLanIpProvider)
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
            if (playbackManager.state.value.sourceType.startsWith("YOUTUBE", ignoreCase = true)) {
                playbackManager.stop()
            }
        }
        call.respond(HttpStatusCode.OK, "")
    }
}

private sealed class BoundedBodyResult {
    data class Ok(val text: String) : BoundedBodyResult()
    data object TooLarge : BoundedBodyResult()
}

private suspend fun readBoundedBody(call: ApplicationCall, maxBytes: Int): BoundedBodyResult {
    val channel = call.receiveChannel()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(1024)
    var total = 0
    while (true) {
        val toRead = minOf(buf.size, maxBytes - total + 1)
        val read = channel.readAvailable(buf, 0, toRead)
        if (read == -1) break
        if (read > 0) {
            total += read
            if (total > maxBytes) {
                return BoundedBodyResult.TooLarge
            }
            out.write(buf, 0, read)
        }
    }
    return BoundedBodyResult.Ok(out.toString(Charsets.UTF_8.name()))
}

private fun resolveHostIp(call: ApplicationCall, activeLanIpProvider: () -> String?): String {
    val lanIp = activeLanIpProvider()
    if (!lanIp.isNullOrBlank()) return lanIp
    val localAddr = call.request.local.localAddress.trim()
    if (localAddr != "0.0.0.0" && ServerSecurity.isPrivateOrLoopbackIp(localAddr)) {
        return localAddr
    }
    return "127.0.0.1"
}
