package com.projcast.phone.data

import android.content.Context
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _projectorIp = MutableStateFlow(prefs.projectorIp)
    val projectorIp: StateFlow<String?> = _projectorIp.asStateFlow()

    private val _connectionStatus = MutableStateFlow(ConnectionStatus.SEARCHING)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _favorites = MutableStateFlow<List<String>>(emptyList())
    val favorites: StateFlow<List<String>> = _favorites.asStateFlow()

    private val _config = MutableStateFlow<ConfigPayload?>(null)
    val config: StateFlow<ConfigPayload?> = _config.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    private var webSocket: WebSocket? = null
    private var discoveryJob: Job? = null
    private var reconnectJob: Job? = null
    private var pendingCastTarget: String? = null

    fun discoverAndConnect() {
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            _connectionStatus.value = ConnectionStatus.SEARCHING
            val foundIp = ProjectorDiscovery.discoverProjectorIp(
                context = appContext,
                lastKnownIp = prefs.projectorIp,
                httpClient = httpClient
            )
            if (foundIp != null) {
                connectToIp(foundIp)
            } else {
                _connectionStatus.value = ConnectionStatus.OFFLINE
            }
        }
    }

    fun setManualIp(ip: String) {
        val clean = ip.trim()
        if (clean.isBlank()) return
        discoveryJob?.cancel()
        scope.launch {
            _connectionStatus.value = ConnectionStatus.SEARCHING
            val alive = ProjectorDiscovery.isProjCastAlive(clean, httpClient)
            if (alive) {
                connectToIp(clean)
                _snackbarMessage.tryEmit("Connected to $clean")
            } else {
                _connectionStatus.value = ConnectionStatus.OFFLINE
                _snackbarMessage.tryEmit("Could not reach ProjCast at $clean:8080")
            }
        }
    }

    fun queueOrPlay(target: String) {
        val clean = target.trim()
        if (clean.isEmpty()) return
        if (_connectionStatus.value == ConnectionStatus.CONNECTED && !_projectorIp.value.isNullOrBlank()) {
            play(clean)
        } else {
            pendingCastTarget = clean
            _snackbarMessage.tryEmit("Finding projector to cast...")
            if (_connectionStatus.value == ConnectionStatus.OFFLINE) {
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
        scope.launch {
            val payload = json.encodeToString(PlayRequest(clean)).toRequestBody(jsonMediaType)
            val req = Request.Builder()
                .url("http://$ip:8080/api/play")
                .post(payload)
                .build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        _snackbarMessage.tryEmit("Cast failed (HTTP ${resp.code})")
                    } else {
                        val body = resp.body?.string().orEmpty()
                        runCatching { json.decodeFromString<PlaybackState>(body) }
                            .onSuccess { _playbackState.value = it }
                    }
                }
            }.onFailure {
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
        scope.launch {
            val req = Request.Builder()
                .url("http://$ip:8080/api/control")
                .post(msg.toRequestBody(jsonMediaType))
                .build()
            runCatching { httpClient.newCall(req).execute().close() }
        }
    }

    fun adjustVolumeBy(deltaPercent: Int): Boolean {
        if (_connectionStatus.value != ConnectionStatus.CONNECTED) return false
        val next = (_playbackState.value.volumePercent + deltaPercent).coerceIn(0, 100)
        _playbackState.value = _playbackState.value.copy(volumePercent = next)
        sendControl("volume", next.toLong())
        return true
    }

    fun refreshFavorites() {
        val ip = _projectorIp.value ?: return
        scope.launch {
            val req = Request.Builder().url("http://$ip:8080/api/favorites").get().build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val list = json.decodeFromString<List<String>>(resp.body?.string().orEmpty())
                        _favorites.value = list
                    }
                }
            }
        }
    }

    fun addFavorite(channel: String) {
        val clean = channel.trim().removePrefix("@").lowercase()
        val ip = _projectorIp.value ?: return
        if (clean.isBlank()) return
        scope.launch {
            val payload = json.encodeToString(FavoriteRequest(clean)).toRequestBody(jsonMediaType)
            val req = Request.Builder().url("http://$ip:8080/api/favorites").post(payload).build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        _favorites.value = json.decodeFromString(resp.body?.string().orEmpty())
                        _snackbarMessage.tryEmit("Saved $clean")
                    }
                }
            }
        }
    }

    fun removeFavorite(channel: String) {
        val ip = _projectorIp.value ?: return
        scope.launch {
            val req = Request.Builder()
                .url("http://$ip:8080/api/favorites/$channel")
                .delete()
                .build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        _favorites.value = json.decodeFromString(resp.body?.string().orEmpty())
                    }
                }
            }
        }
    }

    fun loadConfig() {
        val ip = _projectorIp.value ?: return
        scope.launch {
            val req = Request.Builder().url("http://$ip:8080/api/config").get().build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        _config.value = json.decodeFromString(resp.body?.string().orEmpty())
                    }
                }
            }
        }
    }

    fun saveConfig(payload: ConfigPayload) {
        val ip = _projectorIp.value ?: return
        scope.launch {
            val req = Request.Builder()
                .url("http://$ip:8080/api/config")
                .post(json.encodeToString(payload).toRequestBody(jsonMediaType))
                .build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        _config.value = json.decodeFromString(resp.body?.string().orEmpty())
                        _snackbarMessage.tryEmit("Settings saved")
                    }
                }
            }
        }
    }

    private suspend fun connectToIp(ip: String) = withContext(Dispatchers.IO) {
        prefs.projectorIp = ip
        _projectorIp.value = ip
        openWebSocket(ip)
        refreshFavorites()
        loadConfig()
        pendingCastTarget?.let { target ->
            pendingCastTarget = null
            play(target)
        }
    }

    private fun openWebSocket(ip: String) {
        reconnectJob?.cancel()
        webSocket?.close(1000, "reconnect")
        val req = Request.Builder().url("ws://$ip:8080/ws/control").build()
        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _connectionStatus.value = ConnectionStatus.CONNECTED
                pendingCastTarget?.let { target ->
                    pendingCastTarget = null
                    play(target)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { json.decodeFromString<PlaybackState>(text) }
                    .onSuccess { _playbackState.value = it }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _connectionStatus.value = ConnectionStatus.OFFLINE
                scheduleReconnect(ip)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (code != 1000) {
                    _connectionStatus.value = ConnectionStatus.OFFLINE
                    scheduleReconnect(ip)
                }
            }
        })
    }

    private fun scheduleReconnect(ip: String) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(2500L)
            if (isActive && _projectorIp.value == ip) {
                if (ProjectorDiscovery.isProjCastAlive(ip, httpClient)) {
                    openWebSocket(ip)
                }
            }
        }
    }

    fun close() {
        discoveryJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.close(1000, "app closed")
        scope.cancel()
    }
}
