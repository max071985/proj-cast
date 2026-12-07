package com.projcast.phone.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

class ProjectorClient(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = CompanionPrefs(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    @Volatile
    private var cachedPinnedFingerprint: String? = null

    @Volatile
    private var cachedPinnedClient: OkHttpClient? = null

    private val _projectorIp = MutableStateFlow(prefs.projectorIp)
    val projectorIp: StateFlow<String?> = _projectorIp.asStateFlow()

    private val _connectionStatus = MutableStateFlow(ConnectionStatus.SEARCHING)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _pairingRequired = MutableStateFlow(
        prefs.authToken.isNullOrBlank() || prefs.certFingerprint.isNullOrBlank()
    )
    val pairingRequired: StateFlow<Boolean> = _pairingRequired.asStateFlow()

    private val _pendingCertFingerprint = MutableStateFlow(prefs.certFingerprint)
    val pendingCertFingerprint: StateFlow<String?> = _pendingCertFingerprint.asStateFlow()

    private val _pendingCertIp = MutableStateFlow(
        prefs.projectorIp.takeIf { !prefs.certFingerprint.isNullOrBlank() }
    )
    val pendingCertIp: StateFlow<String?> = _pendingCertIp.asStateFlow()

    private val _pendingPairPayload = MutableStateFlow<PairingQrPayload?>(null)
    val pendingPairPayload: StateFlow<PairingQrPayload?> = _pendingPairPayload.asStateFlow()

    private val _isPairing = MutableStateFlow(false)
    val isPairing: StateFlow<Boolean> = _isPairing.asStateFlow()

    private val _pendingShareTarget = MutableStateFlow<String?>(null)
    val pendingShareTarget: StateFlow<String?> = _pendingShareTarget.asStateFlow()

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val volumeSync = VolumeSyncController()

    private val _uiVolumePercent = MutableStateFlow(100)
    val uiVolumePercent: StateFlow<Int> = _uiVolumePercent.asStateFlow()

    private val _favorites = MutableStateFlow(prefs.favoriteChannels)
    val favorites: StateFlow<List<String>> = _favorites.asStateFlow()

    private val _config = MutableStateFlow<ConfigPayload?>(null)
    val config: StateFlow<ConfigPayload?> = _config.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    private var webSocket: WebSocket? = null
    private var discoveryJob: Job? = null
    private var reconnectJob: Job? = null
    private var pendingCastTarget: String? = null
    private var pendingWsVolumeJob: Job? = null
    private var volumeCommitJob: Job? = null

    @Volatile
    private var lastWsVolumeSentAtMs: Long = 0L

    @Volatile
    private var lastWsVolumeSentValue: Int = -1

    private fun getPinnedClient(): OkHttpClient? {
        val fp = prefs.certFingerprint?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val existing = cachedPinnedClient
        if (existing != null && cachedPinnedFingerprint == fp) {
            return existing
        }
        val created = ProjectorTls.createPinnedClient(httpClient, fp)
        cachedPinnedFingerprint = fp
        cachedPinnedClient = created
        return created
    }

    private fun buildApiUrl(ip: String, vararg segments: String): HttpUrl? {
        val cleanIp = ip.trim()
        if (!ProjectorDiscovery.isValidLanIpv4(cleanIp)) return null
        val builder = HttpUrl.Builder()
            .scheme("https")
            .host(cleanIp)
            .port(HTTPS_PORT)
        for (seg in segments) {
            builder.addPathSegment(seg)
        }
        return builder.build()
    }

    private fun authorizedRequest(url: HttpUrl): Request.Builder? {
        val token = prefs.authToken?.takeIf { it.isNotBlank() } ?: return null
        if (prefs.certFingerprint.isNullOrBlank()) return null
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
    }

    private fun handleUnauthorized() {
        reconnectJob?.cancel()
        webSocket?.close(1000, "auth required")
        webSocket = null
        _pairingRequired.value = true
        _connectionStatus.value = ConnectionStatus.OFFLINE
    }

    fun stageSharedTarget(target: String) {
        val clean = target.trim()
        if (clean.isNotEmpty()) {
            _pendingShareTarget.value = clean
        }
    }

    fun confirmSharedTarget() {
        val target = _pendingShareTarget.value ?: return
        _pendingShareTarget.value = null
        queueOrPlay(target)
    }

    fun dismissSharedTarget() {
        _pendingShareTarget.value = null
    }

    fun stageExternalPairPayload(payload: PairingQrPayload) {
        if (!ProjectorDiscovery.isValidLanIpv4(payload.ip) || payload.port != HTTPS_PORT) {
            _snackbarMessage.tryEmit("Invalid projector pairing link")
            return
        }
        _pendingPairPayload.value = payload
    }

    fun confirmExternalPairPayload() {
        val payload = _pendingPairPayload.value ?: return
        _pendingPairPayload.value = null
        if (!_pairingRequired.value) {
            clearPairingCredentials()
        }
        pairWithQr(payload)
    }

    fun dismissExternalPairPayload() {
        _pendingPairPayload.value = null
    }

    private fun clearPairingCredentials() {
        prefs.authToken = null
        prefs.projectorUuid = null
        prefs.certFingerprint = null
        cachedPinnedClient = null
        cachedPinnedFingerprint = null
        _pendingCertFingerprint.value = null
        _pendingCertIp.value = null
        handleUnauthorized()
    }

    fun discoverAndConnect() {
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            _connectionStatus.value = ConnectionStatus.SEARCHING
            val pinnedFp = prefs.certFingerprint
            val discovered = ProjectorDiscovery.discoverProjector(
                context = appContext,
                lastKnownIp = prefs.projectorIp,
                httpClient = httpClient,
                expectedUuid = prefs.projectorUuid,
                pinnedCertSha256Hex = pinnedFp
            )
            if (discovered != null) {
                if (pinnedFp.isNullOrBlank() || prefs.authToken.isNullOrBlank()) {
                    prefs.projectorIp = discovered.ip
                    _projectorIp.value = discovered.ip
                    _pendingCertIp.value = discovered.ip
                    _pendingCertFingerprint.value = discovered.certFingerprint
                    _pairingRequired.value = true
                    _connectionStatus.value = ConnectionStatus.OFFLINE
                } else {
                    connectToIp(discovered.ip)
                }
            } else {
                _connectionStatus.value = ConnectionStatus.OFFLINE
            }
        }
    }

    fun setManualIp(ip: String) {
        val clean = ip.trim()
        if (!ProjectorDiscovery.isValidLanIpv4(clean)) {
            _snackbarMessage.tryEmit("Enter a valid LAN IPv4 address")
            return
        }
        discoveryJob?.cancel()
        scope.launch {
            _connectionStatus.value = ConnectionStatus.SEARCHING
            val existingFp = prefs.certFingerprint
            if (!existingFp.isNullOrBlank() && !prefs.authToken.isNullOrBlank()) {
                val pinnedMatch = ProjectorDiscovery.probeCandidate(
                    ip = clean,
                    client = httpClient,
                    expectedUuid = prefs.projectorUuid,
                    pinnedCertSha256Hex = existingFp
                )
                if (pinnedMatch != null) {
                    connectToIp(clean)
                    _snackbarMessage.tryEmit("Connected to $clean")
                    return@launch
                }
                val mismatchedHost = ProjectorTls.probeUnpairedHealth(clean, httpClient)
                _connectionStatus.value = ConnectionStatus.OFFLINE
                _snackbarMessage.tryEmit(
                    if (mismatchedHost != null) {
                        "TLS certificate mismatch at $clean — tap Unpair first if projector was reset"
                    } else {
                        "Could not reach paired projector at $clean:$HTTPS_PORT"
                    }
                )
                return@launch
            }

            val unpaired = ProjectorDiscovery.probeCandidate(clean, httpClient)
            if (unpaired != null) {
                prefs.projectorIp = clean
                _projectorIp.value = clean
                _pendingCertIp.value = clean
                _pendingCertFingerprint.value = unpaired.certFingerprint
                _pairingRequired.value = true
                _connectionStatus.value = ConnectionStatus.OFFLINE
                _snackbarMessage.tryEmit("Found projector at $clean — enter PIN to pair")
            } else {
                _connectionStatus.value = ConnectionStatus.OFFLINE
                _snackbarMessage.tryEmit("Could not reach ProjCast at $clean:$HTTPS_PORT")
            }
        }
    }

    fun pairWithPin(pin: String) {
        pairInternal(ipOverride = null, pin = pin, expectedCertFingerprint = null)
    }

    fun pairWithIpAndPin(ip: String, pin: String) {
        val cleanIp = ip.trim()
        if (!ProjectorDiscovery.isValidLanIpv4(cleanIp)) {
            _snackbarMessage.tryEmit("Enter a valid LAN IPv4 address")
            return
        }
        pairInternal(ipOverride = cleanIp, pin = pin, expectedCertFingerprint = null)
    }

    fun pairWithQr(payload: PairingQrPayload) {
        if (!ProjectorDiscovery.isValidLanIpv4(payload.ip) || payload.port != HTTPS_PORT) {
            _snackbarMessage.tryEmit("Invalid projector QR code")
            return
        }
        pairInternal(
            ipOverride = payload.ip,
            pin = payload.code,
            expectedCertFingerprint = payload.certFingerprint
        )
    }

    private fun pairInternal(
        ipOverride: String?,
        pin: String,
        expectedCertFingerprint: String?
    ) {
        if (_isPairing.value) return
        val ip = ipOverride?.trim()?.takeIf { it.isNotEmpty() } ?: _projectorIp.value
        val cleanCode = pin.filter { it.isLetterOrDigit() }.uppercase()
        if (ip.isNullOrBlank() || !ProjectorDiscovery.isValidLanIpv4(ip)) {
            _snackbarMessage.tryEmit("Enter or discover a valid projector IP address")
            return
        }
        if (cleanCode.length != 8) {
            _snackbarMessage.tryEmit("Enter the 8-character pairing code from the projector")
            return
        }
        if (ipOverride != null) {
            prefs.projectorIp = ip
            _projectorIp.value = ip
        }
        val challengeUrl = buildApiUrl(ip, "api", "pair", "challenge") ?: return
        val pairUrl = buildApiUrl(ip, "api", "pair") ?: return
        _isPairing.value = true
        scope.launch {
            try {
                val explicitFp = expectedCertFingerprint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val cachedFpForIp = _pendingCertFingerprint.value?.takeIf { _pendingCertIp.value == ip }
                val pendingFp = explicitFp
                    ?: cachedFpForIp
                    ?: ProjectorDiscovery.probeCandidate(ip, httpClient)?.certFingerprint
                if (pendingFp.isNullOrBlank()) {
                    _snackbarMessage.tryEmit("Could not verify projector TLS certificate")
                    return@launch
                }
                _pendingCertIp.value = ip
                _pendingCertFingerprint.value = pendingFp

                val pinned = ProjectorTls.createPinnedClient(httpClient, pendingFp)
                runCatching {
                    val challengeReq = Request.Builder().url(challengeUrl).get().build()
                    val challenge = pinned.newCall(challengeReq).execute().use { chResp ->
                        when {
                            chResp.isSuccessful -> json.decodeFromString<PairChallengeResponse>(
                                ProjectorTls.readBoundedUtf8(chResp)
                            )
                            chResp.code == 403 -> {
                                _snackbarMessage.tryEmit("Open the ProjCast standby screen on the projector to pair")
                                return@launch
                            }
                            chResp.code == 429 -> {
                                _snackbarMessage.tryEmit("Too many pairing attempts. Wait 60s.")
                                return@launch
                            }
                            else -> {
                                _snackbarMessage.tryEmit("Pairing challenge failed (HTTP ${chResp.code})")
                                return@launch
                            }
                        }
                    }
                    if (challenge.certFingerprint.isNotBlank() &&
                        !ProjectorTls.constantTimeEquals(challenge.certFingerprint, pendingFp)
                    ) {
                        _snackbarMessage.tryEmit("Certificate fingerprint mismatch")
                        return@launch
                    }

                    val clientNonce = ProjectorTls.generateClientNonce()
                    val proof = ProjectorTls.computePairingProof(
                        code = cleanCode,
                        spkiSha256Hex = pendingFp,
                        serverNonce = challenge.nonce,
                        clientNonce = clientNonce
                    )
                    val body = json.encodeToString(
                        PairRequest(
                            nonce = challenge.nonce,
                            clientNonce = clientNonce,
                            proof = proof
                        )
                    ).toRequestBody(jsonMediaType)
                    val req = Request.Builder().url(pairUrl).post(body).build()
                    pinned.newCall(req).execute().use { resp ->
                        when {
                            resp.isSuccessful -> {
                                val pair = json.decodeFromString<PairResponse>(ProjectorTls.readBoundedUtf8(resp))
                                if (pair.certFingerprint.isNotBlank() &&
                                    !ProjectorTls.constantTimeEquals(pair.certFingerprint, pendingFp)
                                ) {
                                    _snackbarMessage.tryEmit("Certificate fingerprint mismatch")
                                    return@use
                                }
                                prefs.certFingerprint = pendingFp
                                prefs.authToken = pair.token
                                prefs.projectorUuid = pair.deviceUuid
                                _pairingRequired.value = false
                                _snackbarMessage.tryEmit("Paired with projector")
                                connectToIp(ip)
                            }
                            resp.code == 403 -> _snackbarMessage.tryEmit("Open the ProjCast standby screen on the projector to pair")
                            resp.code == 429 -> _snackbarMessage.tryEmit("Too many pairing attempts. Wait 60s.")
                            else -> _snackbarMessage.tryEmit("Invalid pairing code")
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    _snackbarMessage.tryEmit("Pairing error: ${it.message}")
                }
            } finally {
                _isPairing.value = false
            }
        }
    }

    fun unpair() {
        clearPairingCredentials()
        _snackbarMessage.tryEmit("Unpaired from projector")
    }

    fun queueOrPlay(target: String) {
        val clean = target.trim()
        if (clean.isEmpty()) return
        if (_connectionStatus.value == ConnectionStatus.CONNECTED &&
            !_projectorIp.value.isNullOrBlank() &&
            !_pairingRequired.value
        ) {
            play(clean)
        } else {
            pendingCastTarget = clean
            _snackbarMessage.tryEmit(
                if (_pairingRequired.value) "Pair with projector first to cast" else "Finding projector to cast..."
            )
            if (_connectionStatus.value == ConnectionStatus.OFFLINE && !_pairingRequired.value) {
                discoverAndConnect()
            }
        }
    }

    fun play(target: String) {
        val clean = target.trim()
        val ip = _projectorIp.value
        if (clean.isEmpty() || ip.isNullOrBlank()) {
            _snackbarMessage.tryEmit("Projector not connected")
            return
        }
        val pinned = getPinnedClient()
        val url = buildApiUrl(ip, "api", "play") ?: return
        val reqBuilder = authorizedRequest(url)
        if (pinned == null || reqBuilder == null) {
            handleUnauthorized()
            _snackbarMessage.tryEmit("Pairing required")
            return
        }
        scope.launch {
            val payload = json.encodeToString(PlayRequest(clean)).toRequestBody(jsonMediaType)
            val req = reqBuilder.post(payload).build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                        _snackbarMessage.tryEmit("Pairing required")
                    } else if (!resp.isSuccessful) {
                        _snackbarMessage.tryEmit("Cast failed (HTTP ${resp.code})")
                    } else {
                        val body = ProjectorTls.readBoundedUtf8(resp)
                        runCatching { json.decodeFromString<PlaybackState>(body) }
                            .onSuccess {
                                _playbackState.value = it
                                _uiVolumePercent.value = volumeSync.onRemoteVolume(it.volumePercent)
                            }
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                _snackbarMessage.tryEmit("Cast error: ${it.message}")
            }
        }
    }

    fun sendControl(action: String, value: Long? = null) {
        val msg = json.encodeToString(ControlRequest(action, value))
        val ws = webSocket
        if (ws != null && _connectionStatus.value == ConnectionStatus.CONNECTED) {
            if (ws.send(msg)) return
        }
        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "control") ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val req = reqBuilder.post(msg.toRequestBody(jsonMediaType)).build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) handleUnauthorized()
                }
            }
        }
    }

    fun onVolumeDrag(percent: Int) {
        val (_, target) = volumeSync.onDrag(percent)
        _uiVolumePercent.value = target
        volumeCommitJob?.cancel()
        scheduleThrottledWsVolumePreview(target)
    }

    fun onVolumeCommit(percent: Int) {
        pendingWsVolumeJob?.cancel()
        val (commitRev, target) = volumeSync.onCommitStart(percent)
        _uiVolumePercent.value = target
        commitVolumeToProjector(commitRev, target, debounceMs = 0L)
    }

    fun adjustVolumeBy(deltaPercent: Int): Boolean {
        if (_connectionStatus.value != ConnectionStatus.CONNECTED) return false
        val (commitRev, target) = volumeSync.onStep(deltaPercent)
        _uiVolumePercent.value = target
        scheduleThrottledWsVolumePreview(target)
        commitVolumeToProjector(commitRev, target, debounceMs = VOLUME_KEY_COMMIT_DEBOUNCE_MS)
        return true
    }

    private fun scheduleThrottledWsVolumePreview(target: Int) {
        if (target == lastWsVolumeSentValue) return
        val elapsed = System.currentTimeMillis() - lastWsVolumeSentAtMs
        if (elapsed >= VOLUME_PREVIEW_THROTTLE_MS) {
            pendingWsVolumeJob?.cancel()
            sendWsVolumeNow(target)
        } else {
            pendingWsVolumeJob?.cancel()
            pendingWsVolumeJob = scope.launch {
                delay(VOLUME_PREVIEW_THROTTLE_MS - elapsed)
                sendWsVolumeNow(target)
            }
        }
    }

    private fun sendWsVolumeNow(value: Int) {
        val ws = webSocket ?: return
        if (_connectionStatus.value != ConnectionStatus.CONNECTED) return
        val msg = json.encodeToString(ControlRequest("volume", value.toLong()))
        if (ws.send(msg)) {
            lastWsVolumeSentAtMs = System.currentTimeMillis()
            lastWsVolumeSentValue = value
        }
    }

    private fun commitVolumeToProjector(commitRev: Long, target: Int, debounceMs: Long) {
        volumeCommitJob?.cancel()
        volumeCommitJob = scope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val ip = _projectorIp.value
            val pinned = getPinnedClient()
            val url = ip?.let { buildApiUrl(it, "api", "control") }
            val reqBuilder = url?.let { authorizedRequest(it) }
            if (ip == null || pinned == null || reqBuilder == null ||
                _connectionStatus.value != ConnectionStatus.CONNECTED
            ) {
                handleVolumeCommitFailure(commitRev, "Volume update failed: projector not connected")
                return@launch
            }

            val callClient = pinned.newBuilder()
                .callTimeout(4, TimeUnit.SECONDS)
                .build()
            try {
                val msg = json.encodeToString(ControlRequest("volume", target.toLong()))
                val req = reqBuilder.post(msg.toRequestBody(jsonMediaType)).build()
                callClient.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 401 -> {
                            handleUnauthorized()
                            handleVolumeCommitFailure(commitRev, "Volume update failed: pairing required")
                        }
                        !resp.isSuccessful -> {
                            handleVolumeCommitFailure(commitRev, "Volume update failed (HTTP ${resp.code})")
                        }
                        else -> {
                            val body = ProjectorTls.readBoundedUtf8(resp)
                            val serverState = runCatching {
                                json.decodeFromString<PlaybackState>(body)
                            }.getOrNull()
                            if (serverState == null) {
                                handleVolumeCommitFailure(
                                    commitRev,
                                    "Volume update failed: invalid projector response"
                                )
                            } else {
                                _playbackState.value = serverState
                                when (
                                    val outcome = volumeSync.onCommitSucceeded(
                                        commitRev,
                                        target,
                                        serverState.volumePercent
                                    )
                                ) {
                                    is VolumeSyncController.CommitOutcome.Settled -> {
                                        lastWsVolumeSentValue = target
                                    }
                                    is VolumeSyncController.CommitOutcome.Desynced -> {
                                        _uiVolumePercent.value = outcome.projectorPercent
                                        lastWsVolumeSentValue = outcome.projectorPercent
                                        _snackbarMessage.tryEmit(
                                            "Volume out of sync with projector — set to ${outcome.projectorPercent}%"
                                        )
                                    }
                                    is VolumeSyncController.CommitOutcome.Stale,
                                    is VolumeSyncController.CommitOutcome.FailedReverted -> Unit
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                handleVolumeCommitFailure(commitRev, "Failed to update projector volume")
            }
        }
    }

    private fun handleVolumeCommitFailure(commitRev: Long, reason: String) {
        val outcome = volumeSync.onCommitFailed(commitRev)
        if (outcome is VolumeSyncController.CommitOutcome.FailedReverted) {
            _uiVolumePercent.value = outcome.revertedPercent
            lastWsVolumeSentValue = outcome.revertedPercent
            _snackbarMessage.tryEmit("$reason — set to ${outcome.revertedPercent}%")
        }
    }

    fun refreshFavorites() {
        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "favorites") ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val req = reqBuilder.get().build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                    } else if (resp.isSuccessful) {
                        val remote = json.decodeFromString<List<String>>(ProjectorTls.readBoundedUtf8(resp))
                        val local = prefs.favoriteChannels
                        val localOnly = local.filterNot { it in remote }
                        val merged = (remote + localOnly).distinct().take(CompanionPrefs.MAX_FAVORITES)
                        prefs.favoriteChannels = merged
                        _favorites.value = merged
                        for (channel in localOnly) {
                            val postUrl = buildApiUrl(ip, "api", "favorites") ?: break
                            val postReqBuilder = authorizedRequest(postUrl) ?: break
                            val payload = json.encodeToString(FavoriteRequest(channel)).toRequestBody(jsonMediaType)
                            runCatching {
                                pinned.newCall(postReqBuilder.post(payload).build()).execute().close()
                            }
                        }
                    }
                }
            }
        }
    }

    fun addFavorite(channel: String) {
        val clean = normalizeTwitchChannel(channel)
        if (clean == null) {
            _snackbarMessage.tryEmit("Enter a valid Twitch channel name (2-25 letters/digits/_)")
            return
        }
        val current = _favorites.value
        if (clean !in current && current.size >= CompanionPrefs.MAX_FAVORITES) {
            _snackbarMessage.tryEmit("Maximum ${CompanionPrefs.MAX_FAVORITES} favorites reached")
            return
        }
        val updatedLocal = (current + clean).distinct().take(CompanionPrefs.MAX_FAVORITES)
        prefs.favoriteChannels = updatedLocal
        _favorites.value = updatedLocal
        _snackbarMessage.tryEmit("Saved $clean")

        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "favorites") ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val payload = json.encodeToString(FavoriteRequest(clean)).toRequestBody(jsonMediaType)
            val req = reqBuilder.post(payload).build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                    } else if (resp.isSuccessful) {
                        val remote = json.decodeFromString<List<String>>(ProjectorTls.readBoundedUtf8(resp))
                        val merged = (remote + _favorites.value).distinct().take(CompanionPrefs.MAX_FAVORITES)
                        prefs.favoriteChannels = merged
                        _favorites.value = merged
                    }
                }
            }
        }
    }

    fun removeFavorite(channel: String) {
        val clean = normalizeTwitchChannel(channel) ?: channel.trim().lowercase()
        val updatedLocal = _favorites.value.filterNot { it == clean }
        prefs.favoriteChannels = updatedLocal
        _favorites.value = updatedLocal

        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "favorites", clean) ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val req = reqBuilder.delete().build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                    } else if (resp.isSuccessful) {
                        val remote = json.decodeFromString<List<String>>(ProjectorTls.readBoundedUtf8(resp))
                        val merged = remote.filterNot { it == clean }
                        prefs.favoriteChannels = merged
                        _favorites.value = merged
                    }
                }
            }
        }
    }

    fun loadConfig() {
        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "config") ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val req = reqBuilder.get().build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                    } else if (resp.isSuccessful) {
                        _config.value = json.decodeFromString(ProjectorTls.readBoundedUtf8(resp))
                    }
                }
            }
        }
    }

    fun saveConfig(payload: ConfigPayload) {
        val ip = _projectorIp.value ?: return
        val pinned = getPinnedClient() ?: return
        val url = buildApiUrl(ip, "api", "config") ?: return
        val reqBuilder = authorizedRequest(url) ?: return
        scope.launch {
            val req = reqBuilder
                .post(json.encodeToString(payload).toRequestBody(jsonMediaType))
                .build()
            runCatching {
                pinned.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        handleUnauthorized()
                    } else if (resp.isSuccessful) {
                        _config.value = json.decodeFromString(ProjectorTls.readBoundedUtf8(resp))
                        _snackbarMessage.tryEmit("Settings saved")
                    }
                }
            }
        }
    }

    private suspend fun connectToIp(ip: String) = withContext(Dispatchers.IO) {
        if (!ProjectorDiscovery.isValidLanIpv4(ip)) return@withContext
        prefs.projectorIp = ip
        _projectorIp.value = ip
        if (prefs.authToken.isNullOrBlank() || prefs.certFingerprint.isNullOrBlank()) {
            _pairingRequired.value = true
            _connectionStatus.value = ConnectionStatus.OFFLINE
            return@withContext
        }
        _pairingRequired.value = false
        openWebSocket(ip)
        refreshFavorites()
        loadConfig()
        pendingCastTarget?.let { target ->
            pendingCastTarget = null
            play(target)
        }
    }

    private fun openWebSocket(ip: String) {
        if (!ProjectorDiscovery.isValidLanIpv4(ip)) return
        val token = prefs.authToken
        val pinned = getPinnedClient()
        if (token.isNullOrBlank() || pinned == null) {
            _pairingRequired.value = true
            _connectionStatus.value = ConnectionStatus.OFFLINE
            return
        }
        reconnectJob?.cancel()
        webSocket?.close(1000, "reconnect")
        val req = Request.Builder()
            .url("wss://$ip:$HTTPS_PORT/ws/control")
            .header("Authorization", "Bearer $token")
            .build()
        webSocket = pinned.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@ProjectorClient.webSocket !== webSocket) return
                _connectionStatus.value = ConnectionStatus.CONNECTED
                _pairingRequired.value = false
                volumeSync.onReconnected()
                pendingCastTarget?.let { target ->
                    pendingCastTarget = null
                    play(target)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@ProjectorClient.webSocket !== webSocket) return
                runCatching { json.decodeFromString<PlaybackState>(text) }
                    .onSuccess {
                        _playbackState.value = it
                        _uiVolumePercent.value = volumeSync.onRemoteVolume(it.volumePercent)
                    }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@ProjectorClient.webSocket !== webSocket) return
                if (response?.code == 401 || response?.code == 403) {
                    handleUnauthorized()
                } else {
                    _connectionStatus.value = ConnectionStatus.OFFLINE
                    scheduleReconnect(ip)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@ProjectorClient.webSocket !== webSocket) return
                if (code == 1008) {
                    handleUnauthorized()
                } else if (code != 1000) {
                    _connectionStatus.value = ConnectionStatus.OFFLINE
                    scheduleReconnect(ip)
                }
            }
        })
    }

    private fun scheduleReconnect(ip: String) {
        if (_pairingRequired.value) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val delays = longArrayOf(2500L, 5000L, 10_000L, 15_000L)
            var attempt = 0
            while (isActive && _projectorIp.value == ip && !_pairingRequired.value) {
                delay(delays[attempt.coerceAtMost(delays.lastIndex)])
                attempt++
                if (!isActive || _projectorIp.value != ip || _pairingRequired.value) break
                if (ProjectorDiscovery.isProjCastAlive(ip, httpClient, prefs.projectorUuid, prefs.certFingerprint)) {
                    openWebSocket(ip)
                    break
                }
            }
        }
    }

    fun close() {
        discoveryJob?.cancel()
        reconnectJob?.cancel()
        pendingWsVolumeJob?.cancel()
        volumeCommitJob?.cancel()
        webSocket?.close(1000, "app closed")
        scope.cancel()
    }

    companion object {
        const val HTTPS_PORT = 8443
        const val VOLUME_PREVIEW_THROTTLE_MS = 80L
        const val VOLUME_KEY_COMMIT_DEBOUNCE_MS = 250L
        private val twitchChannelRegex = Regex("^[a-z0-9_]{2,25}$")
        private val twitchUrlRegex = Regex(
            """^(?:https?://)?(?:(?:www|m)\.)?twitch\.tv/([a-zA-Z0-9_]{2,25})(?:[/?#].*)?$""",
            RegexOption.IGNORE_CASE
        )

        fun normalizeTwitchChannel(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val fromPrefix = if (trimmed.startsWith("twitch:", ignoreCase = true)) {
                trimmed.substringAfter(':').trim()
            } else {
                trimmed
            }
            val urlMatch = twitchUrlRegex.matchEntire(fromPrefix)
            val candidate = (urlMatch?.groupValues?.get(1) ?: fromPrefix)
                .trim()
                .removePrefix("@")
                .lowercase()
            return candidate.takeIf { twitchChannelRegex.matches(it) }
        }
    }
}
