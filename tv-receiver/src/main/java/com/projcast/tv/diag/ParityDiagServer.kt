package com.projcast.tv.diag

import android.content.Context
import com.projcast.tv.discovery.SsdpDialResponder
import com.projcast.tv.discovery.registerDialRoutes
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.youtube.LoungeSessionClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readAvailable
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

@Serializable
data class UpdateResponse(
    val status: String,
    val bytes: Long = 0,
    val error: String? = null
)

@Serializable
data class HealthResponse(
    val service: String = "projcast",
    val deviceUuid: String,
    val pairingRequired: Boolean = true,
    val otaArmed: Boolean = false
)

@Serializable
data class PairRequest(
    val pin: String
)

@Serializable
data class PairResponse(
    val token: String,
    val deviceUuid: String
)

@Serializable
data class PlayRequest(
    val url: String
)

@Serializable
data class ControlRequest(
    val action: String,
    val value: Long? = null,
    val token: String? = null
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
    context: Context,
    private val playbackManager: PlaybackManager,
    private val ssdpResponder: SsdpDialResponder,
    private val loungeClient: LoungeSessionClient,
    private val onWakePlayerUi: () -> Unit = {},
    private val onUpdateReceived: (File) -> Unit = {}
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val compactJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    val otaGate = OtaWindowGate()
    private val otaMutex = Mutex()
    private val pairRateLimiter = PairRateLimiter()

    @Volatile
    var pairingPin: String = ServerSecurity.generatePairingPin()
        private set

    private var httpServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    fun armOtaWindow(): Long {
        otaGate.arm()
        return otaGate.remainingSeconds()
    }

    fun rotatePairingPin(): String {
        val next = ServerSecurity.generatePairingPin()
        pairingPin = next
        return next
    }

    fun start() {
        startHttpServer()
    }

    fun stop() {
        runCatching { httpServer?.stop(250, 500) }
        httpServer = null
        scope.cancel()
    }

    private fun extractBearerToken(authHeader: String?): String? {
        if (authHeader.isNullOrBlank()) return null
        val prefix = "Bearer "
        return if (authHeader.startsWith(prefix, ignoreCase = true)) {
            authHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
    }

    private fun isValidAuthHeader(authHeader: String?): Boolean {
        val token = extractBearerToken(authHeader) ?: return false
        return ServerSecurity.constantTimeEquals(token, playbackManager.prefs.authToken)
    }

    private fun startHttpServer() {
        if (httpServer != null) return
        httpServer = embeddedServer(CIO, port = 8080, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(json)
            }
            install(WebSockets)

            intercept(ApplicationCallPipeline.Plugins) {
                call.response.header("X-Frame-Options", "DENY")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
                call.response.header(
                    "Content-Security-Policy",
                    "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self' ws:; frame-ancestors 'none'"
                )

                val lanIp = HardwareProbe.collectNetwork().ipv4Address
                val remoteIp = call.request.local.remoteAddress
                val host = call.request.header(HttpHeaders.Host)
                val origin = call.request.header(HttpHeaders.Origin)

                if (!ServerSecurity.isPrivateOrLoopbackIp(remoteIp) ||
                    !ServerSecurity.isAllowedHostHeader(host, lanIp, 8080) ||
                    !ServerSecurity.isAllowedOriginHeader(origin, lanIp, 8080)
                ) {
                    call.respond(HttpStatusCode.Forbidden, "Forbidden")
                    finish()
                    return@intercept
                }

                val path = call.request.path()
                if (path.startsWith("/dial/")) {
                    if (!origin.isNullOrBlank()) {
                        call.respond(HttpStatusCode.Forbidden, "Origin not allowed on DIAL")
                        finish()
                        return@intercept
                    }
                    return@intercept
                }

                val isPublic = path == "/" ||
                    path == "/app.js" ||
                    path == "/api/health" ||
                    path == "/api/pair" ||
                    path == "/ws/control"

                if (!isPublic && !isValidAuthHeader(call.request.header(HttpHeaders.Authorization))) {
                    call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
                    finish()
                    return@intercept
                }
            }

            routing {
                registerDialRoutes(
                    prefs = playbackManager.prefs,
                    playbackManager = playbackManager,
                    loungeClient = loungeClient,
                    onWakePlayerUi = onWakePlayerUi
                )

                get("/") {
                    val html = appContext.assets.open("web/index.html").bufferedReader().use { it.readText() }
                    call.respondText(html, ContentType.Text.Html)
                }

                get("/app.js") {
                    val js = appContext.assets.open("web/app.js").bufferedReader().use { it.readText() }
                    call.respondText(js, ContentType.Application.JavaScript)
                }

                get("/api/health") {
                    call.respond(
                        HttpStatusCode.OK,
                        HealthResponse(
                            service = "projcast",
                            deviceUuid = playbackManager.prefs.deviceUuid,
                            pairingRequired = true,
                            otaArmed = otaGate.isArmed()
                        )
                    )
                }

                post("/api/pair") {
                    val remoteIp = call.request.local.remoteAddress
                    if (!pairRateLimiter.tryConsume(remoteIp)) {
                        call.respond(HttpStatusCode.TooManyRequests, "Too many pairing attempts")
                        return@post
                    }
                    val req = call.receive<PairRequest>()
                    val digitsOnly = req.pin.filter { it.isDigit() }
                    if (!ServerSecurity.constantTimeEquals(digitsOnly, pairingPin)) {
                        call.respond(HttpStatusCode.Unauthorized, "Invalid pairing PIN")
                        return@post
                    }
                    call.respond(
                        HttpStatusCode.OK,
                        PairResponse(
                            token = playbackManager.prefs.authToken,
                            deviceUuid = playbackManager.prefs.deviceUuid
                        )
                    )
                }

                get("/diag") {
                    val diag = HardwareProbe.collect(
                        appContext,
                        ssdpResponder.stats.value,
                        loungeClient.status.value.toPublic()
                    )
                    call.respond(HttpStatusCode.OK, diag)
                }

                get("/api/lounge") {
                    call.respond(HttpStatusCode.OK, loungeClient.status.value.toPublic())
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
                    if (!ServerSecurity.isValidTwitchClientId(req.twitchClientId) ||
                        !ServerSecurity.isValidSha256Hex(req.twitchSha256Hash)
                    ) {
                        call.respond(HttpStatusCode.BadRequest, "Invalid Twitch Client-ID or SHA-256 hash")
                        return@post
                    }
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
                    val headerAuthed = isValidAuthHeader(call.request.header(HttpHeaders.Authorization))
                    if (!headerAuthed) {
                        val firstAuthOk = withTimeoutOrNull(5_000L) {
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    val req = runCatching {
                                        compactJson.decodeFromString<ControlRequest>(frame.readText())
                                    }.getOrNull()
                                    if (req != null &&
                                        req.action.equals("auth", ignoreCase = true) &&
                                        ServerSecurity.constantTimeEquals(req.token, playbackManager.prefs.authToken)
                                    ) {
                                        return@withTimeoutOrNull true
                                    }
                                    return@withTimeoutOrNull false
                                }
                            }
                            false
                        } ?: false

                        if (!firstAuthOk) {
                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                            return@webSocket
                        }
                    }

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
                                    if (!req.action.equals("auth", ignoreCase = true)) {
                                        handleControl(req)
                                    }
                                }
                            }
                        }
                    } finally {
                        senderJob.cancel()
                    }
                }

                post("/update") {
                    if (!otaGate.isArmed()) {
                        call.respond(
                            HttpStatusCode.Forbidden,
                            UpdateResponse(
                                status = "error",
                                error = "OTA window is locked. Press 'Allow Updates' on the projector remote."
                            )
                        )
                        return@post
                    }

                    otaMutex.withLock {
                        val tempFile = OtaUpdater.createTempUpdateFile(appContext)
                        if (tempFile.exists()) tempFile.delete()

                        val channel = call.receiveChannel()
                        var totalBytes = 0L
                        var exceededLimit = false
                        withContext(Dispatchers.IO) {
                            FileOutputStream(tempFile).use { fos ->
                                val buf = ByteArray(16_384)
                                while (true) {
                                    val read = channel.readAvailable(buf, 0, buf.size)
                                    if (read == -1) break
                                    if (read > 0) {
                                        totalBytes += read
                                        if (totalBytes > OtaUpdater.MAX_APK_BYTES) {
                                            exceededLimit = true
                                            break
                                        }
                                        fos.write(buf, 0, read)
                                    }
                                }
                            }
                        }

                        if (exceededLimit) {
                            tempFile.delete()
                            call.respond(
                                HttpStatusCode.PayloadTooLarge,
                                UpdateResponse(
                                    status = "error",
                                    bytes = totalBytes,
                                    error = "APK exceeds maximum allowed size (50 MB)."
                                )
                            )
                            return@withLock
                        }

                        val verification = OtaUpdater.verifyApkArchive(appContext, tempFile)
                        if (!verification.valid) {
                            tempFile.delete()
                            call.respond(
                                HttpStatusCode.BadRequest,
                                UpdateResponse(
                                    status = "error",
                                    bytes = totalBytes,
                                    error = verification.error ?: "APK verification failed."
                                )
                            )
                            return@withLock
                        }

                        val targetFile = OtaUpdater.getUpdateFile(appContext)
                        if (targetFile.exists()) targetFile.delete()
                        if (!tempFile.renameTo(targetFile)) {
                            tempFile.copyTo(targetFile, overwrite = true)
                            tempFile.delete()
                        }
                        otaGate.disarm()

                        withContext(Dispatchers.Main) {
                            onUpdateReceived(targetFile)
                            OtaUpdater.triggerInstall(appContext, targetFile)
                        }

                        call.respond(
                            HttpStatusCode.OK,
                            UpdateResponse(status = "installing", bytes = totalBytes)
                        )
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
}
