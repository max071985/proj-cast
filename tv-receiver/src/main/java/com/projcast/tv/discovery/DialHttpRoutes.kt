package com.projcast.tv.discovery

import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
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
import java.io.ByteArrayOutputStream

private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")

fun Route.registerDialRoutes(
    prefs: AppPrefs,
    playbackManager: PlaybackManager,
    loungeClient: LoungeSessionClient,
    onWakePlayerUi: () -> Unit,
    httpPort: Int = 8080
) {
    get("/dial/device-desc.xml") {
        val hostIp = resolveHostIp(call)
        call.response.header("Application-URL", "http://$hostIp:$httpPort/dial/apps/")
        val xml = DialXmlBuilder.buildDeviceDescription(prefs.deviceName, prefs.deviceUuid)
        call.respondText(xml, ContentType.Application.Xml, HttpStatusCode.OK)
    }

    suspend fun handleYouTubeStatus(call: ApplicationCall) {
        val status = loungeClient.status.value
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = prefs.deviceUuid,
            screenId = status.screenId ?: prefs.loungeScreenId,
            loungeToken = status.loungeToken,
            isRunning = !status.screenId.isNullOrBlank()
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
        val body = readBoundedBody(call, maxBytes = 8192)
        val params = DialXmlBuilder.parseFormBody(body)
        loungeClient.recordDialPost(body)
        loungeClient.start()

        val pairingCode = (params["pairingCode"] ?: params["pairing_code"])?.trim()
        if (!pairingCode.isNullOrEmpty()) {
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
        withContext(Dispatchers.Main) {
            playbackManager.stop()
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
