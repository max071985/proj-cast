package com.projcast.tv.discovery

import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.youtube.LoungeSessionClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
        val body = runCatching { call.receiveText() }.getOrDefault("")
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

private fun resolveHostIp(call: ApplicationCall): String {
    val lanIp = HardwareProbe.collectNetwork().ipv4Address
    if (!lanIp.isNullOrBlank()) return lanIp
    val local = call.request.local.localHost
    return if (local == "0.0.0.0" || local.isBlank()) "127.0.0.1" else local
}
