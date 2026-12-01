package com.projcast.tv.diag

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.provider.Settings
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket

@Serializable
data class UpdateResponse(
    val status: String,
    val bytes: Long = 0,
    val error: String? = null
)

@Serializable
data class SettingsLaunchResponse(
    val launched: Boolean,
    val target: String
)

@Serializable
data class PlayRequest(
    val url: String
)

@Serializable
data class ControlRequest(
    val action: String,
    val value: Long? = null
)

@Serializable
data class FavoriteRequest(
    val channel: String
)

@Serializable
data class ConfigPayload(
    val maxHeight: Int,
    val twitchClientId: String,
    val twitchSha256Hash: String
)

class ParityDiagServer(
    private val context: Context,
    private val playbackManager: PlaybackManager,
    private val onWakePlayerUi: () -> Unit = {},
    private val onUpdateReceived: (File) -> Unit = {}
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val compactJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val _ssdpStats = MutableStateFlow(SsdpStats())
    val ssdpStats: StateFlow<SsdpStats> = _ssdpStats.asStateFlow()

    private var httpServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var ssdpJob: Job? = null
    private var multicastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        startHttpServer()
        startSsdpListener()
    }

    fun stop() {
        ssdpJob?.cancel()
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
        runCatching { httpServer?.stop(250, 500) }
        httpServer = null
        scope.cancel()
    }

    private fun startHttpServer() {
        if (httpServer != null) return
        httpServer = embeddedServer(CIO, port = 8080, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(json)
            }
            install(WebSockets)

            routing {
                get("/") {
                    val html = appContext.assets.open("web/index.html").bufferedReader().use { it.readText() }
                    call.respondText(html, ContentType.Text.Html)
                }

                get("/diag") {
                    val diag = HardwareProbe.collect(appContext, _ssdpStats.value)
                    call.respond(HttpStatusCode.OK, diag)
                }

                get("/api/state") {
                    call.respond(HttpStatusCode.OK, playbackManager.state.value)
                }

                post("/api/play") {
                    val req = call.receive<PlayRequest>()
                    withContext(Dispatchers.Main) {
                        onWakePlayerUi()
                        playbackManager.playUrl(req.url)
                    }
                    call.respond(HttpStatusCode.OK, playbackManager.state.value)
                }

                post("/api/control") {
                    val req = call.receive<ControlRequest>()
                    handleControl(req)
                    call.respond(HttpStatusCode.OK, playbackManager.state.value)
                }

                get("/api/favorites") {
                    call.respond(HttpStatusCode.OK, playbackManager.prefs.getFavoriteChannels())
                }

                post("/api/favorites") {
                    val req = call.receive<FavoriteRequest>()
                    val list = playbackManager.prefs.addFavoriteChannel(req.channel)
                    call.respond(HttpStatusCode.OK, list)
                }

                delete("/api/favorites/{channel}") {
                    val channel = call.parameters["channel"].orEmpty()
                    val list = playbackManager.prefs.removeFavoriteChannel(channel)
                    call.respond(HttpStatusCode.OK, list)
                }

                get("/api/config") {
                    call.respond(
                        HttpStatusCode.OK,
                        ConfigPayload(
                            maxHeight = playbackManager.prefs.maxHeight,
                            twitchClientId = playbackManager.prefs.twitchClientId,
                            twitchSha256Hash = playbackManager.prefs.twitchSha256Hash
                        )
                    )
                }

                post("/api/config") {
                    val req = call.receive<ConfigPayload>()
                    withContext(Dispatchers.Main) {
                        playbackManager.setMaxHeight(req.maxHeight)
                    }
                    playbackManager.prefs.twitchClientId = req.twitchClientId
                    playbackManager.prefs.twitchSha256Hash = req.twitchSha256Hash
                    call.respond(
                        HttpStatusCode.OK,
                        ConfigPayload(
                            maxHeight = playbackManager.prefs.maxHeight,
                            twitchClientId = playbackManager.prefs.twitchClientId,
                            twitchSha256Hash = playbackManager.prefs.twitchSha256Hash
                        )
                    )
                }

                webSocket("/ws/control") {
                    val senderJob = launch {
                        playbackManager.state.collectLatest { state ->
                            send(Frame.Text(compactJson.encodeToString<PlaybackState>(state)))
                        }
                    }
                    try {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val text = frame.readText()
                                runCatching {
                                    val req = compactJson.decodeFromString<ControlRequest>(text)
                                    handleControl(req)
                                }
                            }
                        }
                    } finally {
                        senderJob.cancel()
                    }
                }

                post("/update") {
                    val targetFile = OtaUpdater.getUpdateFile(appContext)
                    val channel = call.receiveChannel()
                    withContext(Dispatchers.IO) {
                        FileOutputStream(targetFile).use { fos ->
                            channel.copyTo(fos)
                        }
                    }

                    val header = ByteArray(4)
                    val readCount = FileInputStream(targetFile).use { it.read(header) }
                    val totalBytes = targetFile.length()
                    if (readCount < 4 || !OtaUpdater.isValidApkHeader(header) || totalBytes < 100_000L) {
                        targetFile.delete()
                        call.respond(
                            HttpStatusCode.BadRequest,
                            UpdateResponse(
                                status = "error",
                                bytes = totalBytes,
                                error = "Invalid APK payload (bad ZIP magic bytes or file too small)."
                            )
                        )
                        return@post
                    }

                    withContext(Dispatchers.Main) {
                        onUpdateReceived(targetFile)
                        OtaUpdater.triggerInstall(appContext, targetFile)
                    }

                    call.respond(
                        HttpStatusCode.OK,
                        UpdateResponse(status = "installing", bytes = totalBytes)
                    )
                }

                post("/settings/{target}") {
                    val target = call.parameters["target"] ?: ""
                    val launched = withContext(Dispatchers.Main) {
                        when (target) {
                            "install-perms" -> OtaUpdater.openUnknownAppSourcesSettings(appContext)
                            "dev" -> launchSetting(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            "about" -> launchSetting(Settings.ACTION_DEVICE_INFO_SETTINGS)
                            else -> false
                        }
                    }
                    if (launched) {
                        call.respond(HttpStatusCode.OK, SettingsLaunchResponse(true, target))
                    } else {
                        call.respond(HttpStatusCode.BadRequest, SettingsLaunchResponse(false, target))
                    }
                }
            }
        }.start(wait = false)
    }

    private suspend fun handleControl(req: ControlRequest) {
        withContext(Dispatchers.Main) {
            when (req.action.lowercase()) {
                "play" -> playbackManager.play()
                "pause" -> playbackManager.pause()
                "toggle" -> playbackManager.togglePlayPause()
                "stop" -> playbackManager.stop()
                "refresh" -> playbackManager.refreshStream()
                "live" -> playbackManager.jumpToLive()
                "seek" -> req.value?.let { playbackManager.seekTo(it) }
                "seek_by" -> req.value?.let { playbackManager.seekBy(it) }
                "volume" -> req.value?.let { playbackManager.setVolumePercent(it.toInt()) }
                "quality" -> req.value?.let { playbackManager.setMaxHeight(it.toInt()) }
            }
        }
    }

    private fun launchSetting(action: String): Boolean {
        return try {
            appContext.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun startSsdpListener() {
        if (ssdpJob?.isActive == true) return
        ssdpJob = scope.launch {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("projcast-ssdp")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
            _ssdpStats.update { it.copy(multicastLockHeld = lock?.isHeld == true) }

            try {
                val group = InetAddress.getByName("239.255.255.250")
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(1900))
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }
                multicastSocket = socket
                _ssdpStats.update { it.copy(socketBound = true, error = null) }

                val buf = ByteArray(4096)
                while (isActive) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val st = HardwareProbe.parseSsdpSearchTarget(text)
                    val isDial = st?.contains("dial", ignoreCase = true) == true
                    _ssdpStats.update { current ->
                        current.copy(
                            totalPackets = current.totalPackets + 1,
                            dialSearchCount = current.dialSearchCount + if (isDial) 1 else 0,
                            lastSenderIp = packet.address?.hostAddress,
                            lastSearchTarget = st ?: current.lastSearchTarget
                        )
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    _ssdpStats.update {
                        it.copy(
                            socketBound = false,
                            error = "${t.javaClass.simpleName}: ${t.message}"
                        )
                    }
                }
            }
        }
    }
}
