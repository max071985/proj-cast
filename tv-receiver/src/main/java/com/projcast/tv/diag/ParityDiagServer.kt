package com.projcast.tv.diag

import android.content.Context
import com.projcast.tv.discovery.SsdpDialResponder
import com.projcast.tv.discovery.registerDialRoutes
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.player.ProjectorPower
import com.projcast.tv.youtube.LoungeSessionClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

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
    val otaArmed: Boolean = false,
    val httpsPort: Int = 8443,
    val certFingerprint: String = ""
)

@Serializable
data class PairChallengeResponse(
    val nonce: String,
    val certFingerprint: String = ""
)

@Serializable
data class PairRequest(
    val nonce: String = "",
    val clientNonce: String = "",
    val proof: String = ""
)

@Serializable
data class PairResponse(
    val token: String,
    val deviceUuid: String,
    val certFingerprint: String = ""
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

data class OtaUiState(
    val armed: Boolean = false,
    val otaCode: String? = null,
    val spkiPin: String? = null,
    val remainingSeconds: Long = 0L
)

class ParityDiagServer(
    context: Context,
    private val playbackManager: PlaybackManager,
    private val ssdpResponder: SsdpDialResponder,
    private val loungeClient: LoungeSessionClient,
    private val tlsKeyStore: LocalTlsKeyStore,
    private val activeInterfacesProvider: () -> List<ActiveLanInterface> = { HardwareProbe.collectLanInterfaces() },
    private val httpDialPort: Int = 8080,
    private val httpsPort: Int = 8443,
    private val requireVisibleStandbyForPairing: Boolean = true,
    private val onWakePlayerUi: () -> Unit = {},
    private val onUpdateReceived: (File) -> Unit = {}
) {

    private val appContext = context.applicationContext
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val compactJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    val otaGate = OtaWindowGate()
    private val otaMutex = Mutex()
    private val pairRateLimiter = PairRateLimiter(
        maxAttempts = 3,
        windowMs = 60_000L,
        maxGlobalFailures = 25,
        globalWindowMs = 10 * 60_000L,
        globalLockDurationMs = 60_000L
    )
    private val challengeRateLimiter = PairRateLimiter(maxAttempts = 10, windowMs = 60_000L)
    private val authFailureLimiter = PairRateLimiter(maxAttempts = 30, windowMs = 60_000L)
    private val wsConnectLimiter = PairRateLimiter(maxAttempts = 60, windowMs = 60_000L)
    private val challengeStore = PairChallengeStore()
    private val activeWebSockets = AtomicInteger(0)
    private val pendingWebSockets = AtomicInteger(0)

    private val _pairingPinFlow = MutableStateFlow(ServerSecurity.generatePairingPin())
    val pairingPinFlow: StateFlow<String> = _pairingPinFlow.asStateFlow()

    @Volatile
    private var pairingPinCreatedAtMs: Long = System.currentTimeMillis()

    @Volatile
    private var standbyPairingVisible: Boolean = false

    val pairingPin: String
        get() = currentPairingPin()

    private val _otaArmedState = MutableStateFlow(OtaUiState())
    val otaArmedState: StateFlow<OtaUiState> = _otaArmedState.asStateFlow()

    private var httpServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    fun currentTlsBundle(): LocalTlsKeyStore.TlsBundle {
        return tlsKeyStore.getOrCreate(activeLanIp())
    }

    fun armOtaWindow(): OtaUiState {
        val code = otaGate.arm()
        val tls = currentTlsBundle()
        val state = OtaUiState(
            armed = true,
            otaCode = code,
            spkiPin = tls.spkiSha256Base64,
            remainingSeconds = otaGate.remainingSeconds()
        )
        _otaArmedState.value = state
        return state
    }

    fun refreshOtaUiState() {
        if (otaGate.isArmed()) {
            val tls = currentTlsBundle()
            _otaArmedState.value = OtaUiState(
                armed = true,
                otaCode = otaGate.currentCode(),
                spkiPin = tls.spkiSha256Base64,
                remainingSeconds = otaGate.remainingSeconds()
            )
        } else {
            _otaArmedState.value = OtaUiState()
        }
    }

    fun setStandbyPairingVisible(visible: Boolean) {
        standbyPairingVisible = visible
    }

    @Synchronized
    fun currentPairingPin(nowMs: Long = System.currentTimeMillis()): String {
        if (nowMs - pairingPinCreatedAtMs >= PAIRING_CODE_TTL_MS) {
            val next = ServerSecurity.generatePairingPin()
            pairingPinCreatedAtMs = nowMs
            _pairingPinFlow.value = next
        }
        return _pairingPinFlow.value
    }

    @Synchronized
    fun rotatePairingPin(): String {
        val next = ServerSecurity.generatePairingPin()
        pairingPinCreatedAtMs = System.currentTimeMillis()
        _pairingPinFlow.value = next
        return next
    }

    fun start() {
        if (!scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        startHttpServer()
    }

    fun stop() {
        runCatching { httpServer?.stop(250, 500) }
        httpServer = null
        scope.cancel()
    }

    fun restartForSanUpdate() {
        stop()
        start()
    }

    fun restartForTlsRotation() {
        stop()
        tlsKeyStore.regenerate(activeLanIp())
        start()
    }

    private fun activeLanIp(): String? {
        val interfaces = activeInterfacesProvider()
        return HardwareProbe.selectBestLanIpv4(interfaces.map { it.name to it.ipv4Address })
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
        return playbackManager.prefs.isValidSessionToken(token)
    }

    private suspend inline fun <reified T> receiveBoundedJson(
        call: ApplicationCall,
        maxBytes: Int = MAX_JSON_BODY_BYTES
    ): T? {
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        val completed = withTimeoutOrNull(10_000L) {
            while (true) {
                val read = channel.readAvailable(buf, 0, minOf(buf.size, maxBytes - total + 1))
                if (read == -1) break
                if (read > 0) {
                    total += read
                    if (total > maxBytes) {
                        call.respond(HttpStatusCode.PayloadTooLarge, "Request body too large")
                        return@withTimeoutOrNull false
                    }
                    out.write(buf, 0, read)
                }
            }
            true
        }
        if (completed == null) {
            call.respond(HttpStatusCode.RequestTimeout, "Request body read timed out")
            return null
        }
        if (!completed) return null
        val text = out.toString(Charsets.UTF_8.name())
        val parsed = runCatching { compactJson.decodeFromString<T>(text) }.getOrNull()
        if (parsed == null) {
            call.respond(HttpStatusCode.BadRequest, "Invalid JSON payload")
            return null
        }
        return parsed
    }

    private fun startHttpServer() {
        if (httpServer != null) return
        val tlsBundle = currentTlsBundle()
        httpServer = embeddedServer(Netty, configure = {
            enableHttp2 = false
            requestReadTimeoutSeconds = 15
            responseWriteTimeoutSeconds = 30
            connector {
                host = "0.0.0.0"
                port = httpDialPort
            }
            sslConnector(
                keyStore = tlsBundle.keyStore,
                keyAlias = tlsBundle.alias,
                keyStorePassword = { tlsBundle.password },
                privateKeyPassword = { tlsBundle.password }
            ) {
                host = "0.0.0.0"
                port = httpsPort
            }
        }) {
            install(ContentNegotiation) {
                json(json)
            }
            install(WebSockets) {
                maxFrameSize = MAX_WS_FRAME_BYTES
            }

            intercept(ApplicationCallPipeline.Plugins) {
                val isHttps = call.request.local.scheme.equals("https", ignoreCase = true)
                val connectorPort = if (isHttps) httpsPort else httpDialPort
                val connectorScheme = if (isHttps) "https" else "http"

                call.response.header("X-Frame-Options", "DENY")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
                call.response.header(
                    "Content-Security-Policy",
                    "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self' wss:; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; object-src 'none'"
                )
                if (isHttps) {
                    call.response.header("Strict-Transport-Security", "max-age=31536000")
                }

                val interfaces = activeInterfacesProvider()
                val lanIps = interfaces.map { it.ipv4Address }
                val remoteIp = call.request.local.remoteAddress
                val host = call.request.header(HttpHeaders.Host)
                    ?: call.request.header(":authority")
                val origin = call.request.header(HttpHeaders.Origin)
                val secFetchSite = call.request.header("Sec-Fetch-Site")

                if (!HardwareProbe.isLocalSubnetOrLoopback(remoteIp, interfaces) ||
                    !ServerSecurity.isAllowedHostHeader(host, lanIps, connectorPort)
                ) {
                    call.respond(HttpStatusCode.Forbidden, "Forbidden")
                    finish()
                    return@intercept
                }

                val path = call.request.path()
                if (path != "/" && path != "/app.js") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                }
                if (!isHttps) {
                    if (!path.startsWith("/dial/")) {
                        call.respond(HttpStatusCode.Forbidden, "HTTPS required on :$httpsPort")
                        finish()
                        return@intercept
                    }
                    if (HardwareProbe.isLoopbackAddressLiteral(remoteIp)) {
                        call.respond(HttpStatusCode.Forbidden, "Loopback not allowed on DIAL")
                        finish()
                        return@intercept
                    }
                    if (!ServerSecurity.isAllowedDialOriginHeader(origin)) {
                        call.respond(HttpStatusCode.Forbidden, "Origin not allowed on DIAL")
                        finish()
                        return@intercept
                    }
                    if (!origin.isNullOrBlank()) {
                        call.response.header(HttpHeaders.AccessControlAllowOrigin, origin.trim())
                        call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, DELETE, OPTIONS")
                        call.response.header(HttpHeaders.AccessControlAllowHeaders, "Content-Type")
                        call.response.header(HttpHeaders.Vary, "Origin")
                    }
                    if (call.request.httpMethod == HttpMethod.Options) {
                        call.respond(HttpStatusCode.NoContent, "")
                        finish()
                        return@intercept
                    }
                    return@intercept
                }

                if (!ServerSecurity.isAllowedOriginHeader(origin, lanIps, connectorScheme, connectorPort) ||
                    !ServerSecurity.isAllowedSecFetchSite(secFetchSite)
                ) {
                    call.respond(HttpStatusCode.Forbidden, "Forbidden")
                    finish()
                    return@intercept
                }

                if (path.startsWith("/dial/")) {
                    call.respond(HttpStatusCode.NotFound, "Not found on HTTPS")
                    finish()
                    return@intercept
                }

                val rawAuthHeader = call.request.header(HttpHeaders.Authorization)
                if (path == "/ws/control" && !rawAuthHeader.isNullOrBlank() && !isValidAuthHeader(rawAuthHeader)) {
                    if (!authFailureLimiter.tryConsume(remoteIp)) {
                        call.respond(HttpStatusCode.TooManyRequests, "Too many unauthorized attempts")
                    } else {
                        call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
                    }
                    finish()
                    return@intercept
                }

                val isPublic = path == "/" ||
                    path == "/app.js" ||
                    path == "/api/health" ||
                    path == "/api/pair/challenge" ||
                    path == "/api/pair" ||
                    path == "/ws/control" ||
                    path == "/update"

                if (!isPublic && !isValidAuthHeader(rawAuthHeader)) {
                    if (!authFailureLimiter.tryConsume(remoteIp)) {
                        call.respond(HttpStatusCode.TooManyRequests, "Too many unauthorized attempts")
                    } else {
                        call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
                    }
                    finish()
                    return@intercept
                }
            }

            routing {
                registerDialRoutes(
                    prefs = playbackManager.prefs,
                    playbackManager = playbackManager,
                    loungeClient = loungeClient,
                    onWakePlayerUi = onWakePlayerUi,
                    httpPort = httpDialPort,
                    activeLanIpProvider = ::activeLanIp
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
                            otaArmed = false,
                            httpsPort = httpsPort,
                            certFingerprint = currentTlsBundle().spkiSha256Hex
                        )
                    )
                }

                get("/api/pair/challenge") {
                    if (requireVisibleStandbyForPairing && !standbyPairingVisible) {
                        call.respond(
                            HttpStatusCode.Forbidden,
                            "Open the ProjCast standby screen on the projector to pair."
                        )
                        return@get
                    }
                    val remoteIp = call.request.local.remoteAddress
                    if (!challengeRateLimiter.tryConsume(remoteIp)) {
                        call.respond(HttpStatusCode.TooManyRequests, "Too many pairing challenge requests")
                        return@get
                    }
                    call.respond(
                        HttpStatusCode.OK,
                        PairChallengeResponse(
                            nonce = challengeStore.issueChallenge(),
                            certFingerprint = currentTlsBundle().spkiSha256Hex
                        )
                    )
                }

                post("/api/pair") {
                    if (requireVisibleStandbyForPairing && !standbyPairingVisible) {
                        call.respond(
                            HttpStatusCode.Forbidden,
                            "Open the ProjCast standby screen on the projector to pair."
                        )
                        return@post
                    }
                    val remoteIp = call.request.local.remoteAddress
                    if (pairRateLimiter.isGloballyLocked() || !pairRateLimiter.tryConsume(remoteIp)) {
                        call.respond(HttpStatusCode.TooManyRequests, "Too many pairing attempts")
                        return@post
                    }
                    val req = receiveBoundedJson<PairRequest>(call, 1024) ?: return@post
                    val clientNonce = req.clientNonce.trim().lowercase()
                    val proof = req.proof.trim().lowercase()
                    if (clientNonce.length !in 16..64 || !clientNonce.all { it in '0'..'9' || it in 'a'..'f' } ||
                        !ServerSecurity.isValidSha256Hex(proof) ||
                        !challengeStore.consumeChallenge(req.nonce)
                    ) {
                        val failure = pairRateLimiter.recordFailure()
                        if (failure.shouldRotatePin) {
                            rotatePairingPin()
                        }
                        call.respond(HttpStatusCode.Unauthorized, "Expired or invalid pairing challenge")
                        return@post
                    }
                    val spkiHex = currentTlsBundle().spkiSha256Hex
                    val expectedProof = ServerSecurity.computePairingProof(
                        code = currentPairingPin(),
                        spkiSha256Hex = spkiHex,
                        serverNonce = req.nonce.trim().lowercase(),
                        clientNonce = clientNonce
                    )
                    if (!ServerSecurity.constantTimeEquals(proof, expectedProof)) {
                        val failure = pairRateLimiter.recordFailure()
                        if (failure.shouldRotatePin) {
                            rotatePairingPin()
                        }
                        call.respond(HttpStatusCode.Unauthorized, "Invalid pairing code")
                        return@post
                    }
                    pairRateLimiter.recordSuccess()
                    val sessionToken = ServerSecurity.generateAuthToken()
                    playbackManager.prefs.addSessionToken(sessionToken)
                    rotatePairingPin()
                    call.respond(
                        HttpStatusCode.OK,
                        PairResponse(
                            token = sessionToken,
                            deviceUuid = playbackManager.prefs.deviceUuid,
                            certFingerprint = spkiHex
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
                    call.respond(HttpStatusCode.OK, publicPlaybackState())
                }

                post("/api/play") {
                    val req = receiveBoundedJson<PlayRequest>(call, MAX_JSON_BODY_BYTES) ?: return@post
                    val trimmedUrl = req.url.trim()
                    if (trimmedUrl.isEmpty() || trimmedUrl.length > 2048) {
                        call.respond(HttpStatusCode.BadRequest, "Invalid media URL")
                        return@post
                    }
                    withContext(Dispatchers.Main) {
                        onWakePlayerUi()
                        playbackManager.playUrl(trimmedUrl)
                    }
                    call.respond(HttpStatusCode.OK, publicPlaybackState())
                }

                post("/api/control") {
                    val req = receiveBoundedJson<ControlRequest>(call, MAX_JSON_BODY_BYTES) ?: return@post
                    handleControl(req)
                    call.respond(HttpStatusCode.OK, publicPlaybackState())
                }

                post("/api/power/claim") {
                    val off = withContext(Dispatchers.Main) { ProjectorPower.claim() }
                    call.respond(HttpStatusCode.OK, mapOf("off" to off))
                }

                get("/api/favorites") {
                    call.respond(HttpStatusCode.OK, playbackManager.prefs.getFavoriteChannels())
                }

                post("/api/favorites") {
                    val req = receiveBoundedJson<FavoriteRequest>(call, 1024) ?: return@post
                    val clean = req.channel.trim().lowercase().removePrefix("@")
                    if (!ServerSecurity.isValidTwitchChannel(clean)) {
                        call.respond(HttpStatusCode.BadRequest, "Invalid Twitch channel name")
                        return@post
                    }
                    val list = playbackManager.prefs.addFavoriteChannel(clean)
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
                    val req = receiveBoundedJson<ConfigPayload>(call, 2048) ?: return@post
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
                    val remoteIp = call.request.local.remoteAddress
                    val headerToken = extractBearerToken(call.request.header(HttpHeaders.Authorization))
                    val headerAuthed = headerToken != null && playbackManager.prefs.isValidSessionToken(headerToken)
                    var authedToken: String? = if (headerAuthed) headerToken else null

                    if (!headerAuthed) {
                        if (!wsConnectLimiter.tryConsume(remoteIp)) {
                            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many connection attempts"))
                            return@webSocket
                        }
                        if (pendingWebSockets.incrementAndGet() > MAX_PENDING_WS) {
                            pendingWebSockets.decrementAndGet()
                            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many pending handshakes"))
                            return@webSocket
                        }
                        val firstFrameToken = try {
                            withTimeoutOrNull(5_000L) {
                                for (frame in incoming) {
                                    if (frame is Frame.Text) {
                                        val req = runCatching {
                                            compactJson.decodeFromString<ControlRequest>(frame.readText())
                                        }.getOrNull()
                                        val candidate = req?.token?.trim()
                                        if (req != null &&
                                            req.action.equals("auth", ignoreCase = true) &&
                                            !candidate.isNullOrEmpty() &&
                                            playbackManager.prefs.isValidSessionToken(candidate)
                                        ) {
                                            return@withTimeoutOrNull candidate
                                        }
                                        return@withTimeoutOrNull null
                                    }
                                }
                                null
                            }
                        } finally {
                            pendingWebSockets.decrementAndGet()
                        }

                        if (firstFrameToken == null) {
                            if (!authFailureLimiter.tryConsume(remoteIp)) {
                                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many auth attempts"))
                            } else {
                                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                            }
                            return@webSocket
                        }
                        authedToken = firstFrameToken
                    }

                    if (activeWebSockets.incrementAndGet() > MAX_CONCURRENT_WS) {
                        activeWebSockets.decrementAndGet()
                        close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many connections"))
                        return@webSocket
                    }
                    try {
                        val senderJob = launch {
                            combine(
                                playbackManager.state,
                                playbackManager.autoOffRemainingSeconds,
                                playbackManager.prefs.autoOffEnabledFlow
                            ) { state, remainingSeconds, enabled ->
                                publicPlaybackState(state, remainingSeconds, enabled)
                            }.collectLatest { state ->
                                send(Frame.Text(compactJson.encodeToString(state)))
                            }
                        }
                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    val text = frame.readText()
                                    val req = runCatching {
                                        compactJson.decodeFromString<ControlRequest>(text)
                                    }.getOrNull() ?: continue
                                    if (!req.action.equals("auth", ignoreCase = true)) {
                                        if (!playbackManager.prefs.isValidSessionToken(authedToken)) {
                                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session expired"))
                                            break
                                        }
                                        handleControl(req)
                                    }
                                }
                            }
                        } finally {
                            senderJob.cancel()
                        }
                    } finally {
                        activeWebSockets.decrementAndGet()
                    }
                }

                post("/update") {
                    if (!otaMutex.tryLock()) {
                        call.respond(
                            HttpStatusCode.Conflict,
                            UpdateResponse(
                                status = "error",
                                error = "Another OTA update is already in progress."
                            )
                        )
                        return@post
                    }
                    try {
                        if (!otaGate.isArmed()) {
                            _otaArmedState.value = OtaUiState()
                            call.respond(
                                HttpStatusCode.Forbidden,
                                UpdateResponse(
                                    status = "error",
                                    error = "OTA window is locked. Press 'Allow Updates' on the projector remote."
                                )
                            )
                            return@post
                        }

                        val otaCandidate = call.request.header("X-ProjCast-OTA-Token")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: extractBearerToken(call.request.header(HttpHeaders.Authorization))

                        if (!otaGate.consumeOtaCode(otaCandidate)) {
                            if (!otaGate.isArmed()) {
                                _otaArmedState.value = OtaUiState()
                            }
                            call.respond(
                                HttpStatusCode.Unauthorized,
                                UpdateResponse(
                                    status = "error",
                                    error = "Invalid or expired one-time OTA code."
                                )
                            )
                            return@post
                        }
                        _otaArmedState.value = OtaUiState()

                        val expectedContentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
                        if (expectedContentLength != null && expectedContentLength > OtaUpdater.MAX_APK_BYTES) {
                            call.respond(
                                HttpStatusCode.PayloadTooLarge,
                                UpdateResponse(
                                    status = "error",
                                    error = "APK exceeds maximum allowed size (50 MB)."
                                )
                            )
                            return@post
                        }

                        val expectedSha256 = call.request.header("X-ProjCast-OTA-SHA256")?.trim()?.lowercase()
                        if (!expectedSha256.isNullOrEmpty() && !ServerSecurity.isValidSha256Hex(expectedSha256)) {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                UpdateResponse(
                                    status = "error",
                                    error = "Invalid X-ProjCast-OTA-SHA256 header."
                                )
                            )
                            return@post
                        }

                        val tempFile = OtaUpdater.createTempUpdateFile(appContext)
                        if (tempFile.exists()) tempFile.delete()

                        val channel = call.receiveChannel()
                        val shaDigest = MessageDigest.getInstance("SHA-256")
                        var totalBytes = 0L
                        var exceededLimit = false
                        val completedRead = try {
                            withTimeoutOrNull(60_000L) {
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
                                                shaDigest.update(buf, 0, read)
                                                fos.write(buf, 0, read)
                                            }
                                        }
                                    }
                                }
                                true
                            }
                        } catch (e: CancellationException) {
                            tempFile.delete()
                            throw e
                        } catch (_: Throwable) {
                            tempFile.delete()
                            call.respond(
                                HttpStatusCode.BadRequest,
                                UpdateResponse(
                                    status = "error",
                                    bytes = totalBytes,
                                    error = "APK upload interrupted."
                                )
                            )
                            return@post
                        }

                        if (completedRead == null) {
                            tempFile.delete()
                            call.respond(
                                HttpStatusCode.RequestTimeout,
                                UpdateResponse(
                                    status = "error",
                                    bytes = totalBytes,
                                    error = "APK upload timed out."
                                )
                            )
                            return@post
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
                            return@post
                        }

                        if (expectedContentLength != null && expectedContentLength >= 0 && totalBytes != expectedContentLength) {
                            tempFile.delete()
                            call.respond(
                                HttpStatusCode.BadRequest,
                                UpdateResponse(
                                    status = "error",
                                    bytes = totalBytes,
                                    error = "Incomplete APK upload (expected $expectedContentLength bytes, got $totalBytes)."
                                )
                            )
                            return@post
                        }

                        if (!expectedSha256.isNullOrEmpty()) {
                            val actualSha256 = shaDigest.digest().joinToString("") { "%02x".format(it) }
                            if (!ServerSecurity.constantTimeEquals(actualSha256, expectedSha256)) {
                                tempFile.delete()
                                call.respond(
                                    HttpStatusCode.BadRequest,
                                    UpdateResponse(
                                        status = "error",
                                        bytes = totalBytes,
                                        error = "APK SHA-256 checksum mismatch."
                                    )
                                )
                                return@post
                            }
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
                            return@post
                        }

                        val targetFile = OtaUpdater.createTargetUpdateFile(appContext)
                        if (!tempFile.renameTo(targetFile)) {
                            tempFile.copyTo(targetFile, overwrite = true)
                            tempFile.delete()
                        }
                        OtaUpdater.pruneOldUpdateFiles(appContext, keepFile = targetFile)

                        withContext(Dispatchers.Main) {
                            onUpdateReceived(targetFile)
                            OtaUpdater.triggerInstall(appContext, targetFile)
                        }

                        call.respond(
                            HttpStatusCode.OK,
                            UpdateResponse(status = "installing", bytes = totalBytes)
                        )
                    } finally {
                        otaMutex.unlock()
                    }
                }
            }
        }.start(wait = false)
    }

    private fun publicPlaybackState(
        state: PlaybackState = playbackManager.state.value,
        remainingSeconds: Int = playbackManager.autoOffRemainingSeconds.value,
        autoOffEnabled: Boolean = playbackManager.prefs.autoOffEnabled
    ): JsonObject = JsonObject(
        compactJson.encodeToJsonElement(PlaybackState.serializer(), state).jsonObject + mapOf(
            "autoOffEnabled" to JsonPrimitive(autoOffEnabled),
            "autoOffRemainingSeconds" to JsonPrimitive(remainingSeconds)
        )
    )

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
                "cancel_auto_off" -> playbackManager.cancelAutoOff()
                "auto_off_enabled" -> {
                    val value = req.value
                    if (value == 0L || value == 1L) {
                        playbackManager.prefs.autoOffEnabled = value == 1L
                        if (value == 0L) playbackManager.cancelAutoOff()
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_JSON_BODY_BYTES = 8 * 1024
        const val MAX_WS_FRAME_BYTES = 16L * 1024L
        const val MAX_CONCURRENT_WS = 8
        const val MAX_PENDING_WS = 4
        const val PAIRING_CODE_TTL_MS = 10 * 60_000L
    }
}
