package com.projcast.tv.youtube

import com.projcast.tv.discovery.DialXmlBuilder
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.player.StreamStopReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LoungeSessionClient(
    private val prefs: AppPrefs,
    private val playbackManager: PlaybackManager,
    private val onWakePlayerUi: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val cookieStore = ConcurrentHashMap<String, Cookie>()
    private val loungeCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (cookie in cookies) {
                cookieStore["${cookie.domain}|${cookie.name}"] = cookie
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val valid = mutableListOf<Cookie>()
            val it = cookieStore.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val cookie = entry.value
                if (cookie.expiresAt < now) {
                    it.remove()
                } else if (cookie.matches(url)) {
                    valid += cookie
                }
            }
            return valid
        }
    }

    private val controlClient: OkHttpClient = playbackManager.httpClient.newBuilder()
        .cookieJar(loungeCookieJar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val longPollClient: OkHttpClient = playbackManager.httpClient.newBuilder()
        .cookieJar(loungeCookieJar)
        .readTimeout(75, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(
        LoungeStatus(screenId = prefs.loungeScreenId)
    )
    val status: StateFlow<LoungeStatus> = _status.asStateFlow()

    private val lifecycleLock = Any()
    private var sessionJob: Job? = null
    private var stateSyncJob: Job? = null

    @Volatile
    private var activeSid: String? = null

    @Volatile
    private var activeGsessionId: String? = null

    @Volatile
    private var activeToken: String? = null

    @Volatile
    private var activeScreenIdSecret: String? = null

    @Volatile
    private var lastAid: Long = 0L
    private val ofsCounter = AtomicInteger(0)
    private val ridCounter = AtomicInteger(2)
    private val commandMutex = Mutex()

    private var queueVideoIds: MutableList<String> = mutableListOf()

    @Volatile
    private var queueIndex: Int = 0

    @Volatile
    private var activeListId: String? = null

    fun start() {
        synchronized(lifecycleLock) {
            if (sessionJob?.isActive == true) return
            sessionJob = scope.launch {
                runConnectionLoop()
            }
            startStateSyncLoop()
        }
    }

    fun reconnectNow() {
        synchronized(lifecycleLock) {
            sessionJob?.cancel()
            sessionJob = scope.launch {
                runConnectionLoop()
            }
            startStateSyncLoop()
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            sessionJob?.cancel()
            sessionJob = null
            stateSyncJob?.cancel()
            stateSyncJob = null
            activeSid = null
            activeGsessionId = null
            activeScreenIdSecret = null
            _status.update { it.copy(connected = false) }
        }
    }

    fun resetAndReconnect() {
        synchronized(lifecycleLock) {
            stop()
            activeToken = null
            activeScreenIdSecret = null
            cookieStore.clear()
            queueVideoIds.clear()
            queueIndex = 0
            activeListId = null
            _status.value = LoungeStatus(screenId = prefs.loungeScreenId)
            start()
        }
    }

    fun recordDialPost(rawBody: String) {
        val params = DialXmlBuilder.parseFormBody(rawBody)
        val keys = if (params.isEmpty()) "none" else params.keys.sorted().joinToString(",")
        _status.update { it.copy(lastDialPost = "keys=$keys, bytes=${rawBody.length}") }
    }

    suspend fun registerPairingCode(code: String): Boolean = withContext(Dispatchers.IO) {
        val clean = code.trim()
        if (clean.isBlank()) return@withContext false

        runCatching {
            val (screenId, screenIdSecret) = ensureScreenCredentials()
            val token = activeToken ?: fetchLoungeToken(screenId).also { activeToken = it }
            val bodyBuilder = FormBody.Builder()
                .add("pairing_code", clean)
                .add("screen_id", screenId)
                .add("screen_name", prefs.deviceName)
                .add("lounge_token", token)
                .add("access_type", "permanent")
                .add("app", "youtube-desktop")
                .add("device_id", prefs.deviceUuid)
            if (!screenIdSecret.isNullOrBlank()) {
                bodyBuilder
                    .add("screenId", screenId)
                    .add("screenIdSecret", screenIdSecret)
                    .add("enforce_screen_id_secret_validation", "true")
            }
            val body = bodyBuilder.build()
            val req = Request.Builder()
                .url("https://www.youtube.com/api/lounge/pairing/register_pairing_code")
                .post(body)
                .build()
            controlClient.newCall(req).execute().use { resp ->
                val respBody = runCatching { readBoundedBody(resp) }.getOrDefault("")
                if (!resp.isSuccessful) {
                    _status.update {
                        it.copy(lastError = "register_pairing_code HTTP ${resp.code}: ${respBody.take(120)}")
                    }
                    false
                } else {
                    _status.update { it.copy(lastEvent = "registeredPairingCode", lastError = null) }
                    true
                }
            }
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            _status.update {
                it.copy(lastError = "register_pairing_code ${t.javaClass.simpleName}: ${t.message}")
            }
            false
        }
    }

    private suspend fun runConnectionLoop() {
        val backoffMs = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)
        var attempt = 0
        var consecutiveAuthFailures = 0
        var tokenFetchedAtMs = 0L

        while (currentCoroutineContext().isActive) {
            try {
                val (screenId, screenIdSecret) = ensureScreenCredentials()
                val now = System.currentTimeMillis()
                val token = if (activeToken == null || now - tokenFetchedAtMs > 20 * 60_000L) {
                    fetchLoungeToken(screenId).also {
                        activeToken = it
                        tokenFetchedAtMs = now
                    }
                } else {
                    activeToken!!
                }

                val pairingCode = runCatching { fetchPairingCode(screenId, screenIdSecret, token) }.getOrNull()

                _status.update {
                    it.copy(
                        screenId = screenId,
                        loungeToken = token,
                        pairingCode = pairingCode ?: it.pairingCode,
                        lastError = null
                    )
                }

                cookieStore.clear()
                lastAid = 0L
                val (sid, gsessionId) = performInitialBind(token, screenIdSecret)
                activeSid = sid
                activeGsessionId = gsessionId
                activeScreenIdSecret = screenIdSecret
                ofsCounter.set(0)
                ridCounter.set(2)
                attempt = 0
                consecutiveAuthFailures = 0

                _status.update { it.copy(connected = true, lastError = null) }
                pushNowPlayingAndState(playbackManager.state.value)

                runLongPoll(sid, gsessionId, token, screenIdSecret)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) break
                activeSid = null
                activeGsessionId = null
                activeScreenIdSecret = null
                val msg = "${t.javaClass.simpleName}: ${t.message}"
                if (msg.contains("400") || msg.contains("401") || msg.contains("403") || msg.contains("410")) {
                    activeToken = null
                    consecutiveAuthFailures++
                    if (msg.contains("403") || consecutiveAuthFailures >= 2) {
                        prefs.loungeScreenId = null
                        prefs.loungeScreenIdSecret = null
                        consecutiveAuthFailures = 0
                    }
                }
                _status.update {
                    it.copy(
                        connected = false,
                        lastError = msg
                    )
                }
                val wait = backoffMs[attempt.coerceAtMost(backoffMs.lastIndex)]
                attempt++
                delay(wait)
            }
        }
    }

    private fun ensureScreenCredentials(): Pair<String, String?> {
        val existingId = prefs.loungeScreenId
        val existingSecret = prefs.loungeScreenIdSecret
        if (!existingId.isNullOrBlank() && !existingSecret.isNullOrBlank()) {
            return existingId to existingSecret
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/api/lounge/pairing/generate_screen_id?enable_screen_id_secret_generation=true")
            .get()
            .build()
        val raw = controlClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("generate_screen_id HTTP ${resp.code}")
            }
            readBoundedBody(resp, 4096).trim()
        }
        val parsed = LoungeProtocolParser.parseGeneratedScreenCredentials(raw)
            ?: throw IllegalStateException("Empty or invalid screenId from YouTube")
        prefs.loungeScreenId = parsed.first
        prefs.loungeScreenIdSecret = parsed.second
        return parsed
    }

    private fun fetchLoungeToken(screenId: String): String {
        val body = FormBody.Builder()
            .add("screen_ids", screenId)
            .build()
        val req = Request.Builder()
            .url("https://www.youtube.com/api/lounge/pairing/get_lounge_token_batch")
            .post(body)
            .build()
        val raw = controlClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("get_lounge_token_batch HTTP ${resp.code}")
            }
            readBoundedBody(resp, 64 * 1024)
        }
        val obj = json.parseToJsonElement(raw) as? JsonObject
            ?: throw IllegalStateException("Invalid token JSON")
        val screens = obj["screens"] as? JsonArray
            ?: throw IllegalStateException("Missing screens array")
        val first = screens.firstOrNull() as? JsonObject
            ?: throw IllegalStateException("Empty screens array")
        return (first["loungeToken"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing loungeToken")
    }

    private fun fetchPairingCode(screenId: String, screenIdSecret: String?, token: String): String {
        val bodyBuilder = FormBody.Builder()
            .add("access_type", "permanent")
            .add("app", "youtube-desktop")
            .add("lounge_token", token)
            .add("screen_id", screenId)
            .add("screen_name", prefs.deviceName)
            .add("device_id", prefs.deviceUuid)
        if (!screenIdSecret.isNullOrBlank()) {
            bodyBuilder
                .add("screenId", screenId)
                .add("screenIdSecret", screenIdSecret)
                .add("enforce_screen_id_secret_validation", "true")
        }
        val body = bodyBuilder.build()
        val req = Request.Builder()
            .url("https://www.youtube.com/api/lounge/pairing/get_pairing_code?ctx=pair")
            .post(body)
            .build()
        val raw = controlClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("get_pairing_code HTTP ${resp.code}")
            }
            readBoundedBody(resp, 4096).trim()
        }
        return LoungeProtocolParser.formatPairingCode(raw)
    }

    private fun performInitialBind(token: String, screenIdSecret: String?): Pair<String, String> {
        val urlBuilder = "https://www.youtube.com/api/lounge/bc/bind".toHttpUrl().newBuilder()
            .addQueryParameter("RID", "1")
            .addQueryParameter("CVER", "1")
            .addQueryParameter("VER", "8")
            .addQueryParameter("device", "LOUNGE_SCREEN")
            .addQueryParameter("id", prefs.deviceUuid)
            .addQueryParameter("name", prefs.deviceName)
            .addQueryParameter("app", "youtube-desktop")
            .addQueryParameter("theme", "cl")
            .addQueryParameter("capabilities", "dsp,mic,dpa")
            .addQueryParameter("loungeIdToken", token)
            .addQueryParameter("mdx-version", "2")
            .addQueryParameter("ui", "false")
        if (!screenIdSecret.isNullOrBlank()) {
            urlBuilder
                .addQueryParameter("screenIdSecret", screenIdSecret)
                .addQueryParameter("enforce_screen_id_secret_validation", "true")
        }
        val url = urlBuilder.build()

        val body = FormBody.Builder()
            .add("count", "0")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("X-YouTube-LoungeId-Token", token)
            .post(body)
            .build()
        val raw = controlClient.newCall(req).execute().use { resp ->
            val respBody = readBoundedBody(resp)
            if (!resp.isSuccessful) {
                throw IllegalStateException("Initial bind HTTP ${resp.code}: ${respBody.take(120)}")
            }
            respBody
        }

        val events = LoungeProtocolParser.parseLengthPrefixedStream(raw)
        if (events.isNotEmpty()) {
            lastAid = maxOf(lastAid, events.maxOf { it.aid })
        }
        val (sid, gsessionId) = LoungeProtocolParser.extractSessionHandshake(events)
        if (sid.isNullOrBlank() || gsessionId.isNullOrBlank()) {
            throw IllegalStateException("Missing SID/gsessionid in bind handshake")
        }
        return sid to gsessionId
    }

    private suspend fun runLongPoll(
        sid: String,
        gsessionId: String,
        token: String,
        screenIdSecret: String?
    ) {
        while (currentCoroutineContext().isActive) {
            val urlBuilder = "https://www.youtube.com/api/lounge/bc/bind".toHttpUrl().newBuilder()
                .addQueryParameter("RID", "rpc")
                .addQueryParameter("SID", sid)
                .addQueryParameter("CI", "0")
                .addQueryParameter("AID", lastAid.toString())
                .addQueryParameter("TYPE", "xmlhttp")
                .addQueryParameter("VER", "8")
                .addQueryParameter("CVER", "1")
                .addQueryParameter("gsessionid", gsessionId)
                .addQueryParameter("device", "LOUNGE_SCREEN")
                .addQueryParameter("id", prefs.deviceUuid)
                .addQueryParameter("name", prefs.deviceName)
                .addQueryParameter("app", "youtube-desktop")
                .addQueryParameter("loungeIdToken", token)
            if (!screenIdSecret.isNullOrBlank()) {
                urlBuilder
                    .addQueryParameter("screenIdSecret", screenIdSecret)
                    .addQueryParameter("enforce_screen_id_secret_validation", "true")
            }
            val url = urlBuilder.build()

            val req = Request.Builder()
                .url(url)
                .header("X-YouTube-LoungeId-Token", token)
                .get()
                .build()
            longPollClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = runCatching { readBoundedBody(resp, 1024) }.getOrDefault("")
                    throw IllegalStateException("Long-poll HTTP ${resp.code}: ${errBody.take(120)}")
                }
                val source = resp.body?.source() ?: return@use
                val buffer = StringBuilder()

                while (currentCoroutineContext().isActive) {
                    val line = source.readUtf8Line() ?: break
                    val trimmed = line.trim()
                    if (buffer.isEmpty() && (trimmed.isEmpty() || trimmed.all { it.isDigit() })) {
                        continue
                    }
                    if (buffer.length + line.length + 1 > LoungeProtocolParser.MAX_LONG_POLL_BUFFER_CHARS) {
                        buffer.clear()
                    }
                    buffer.append(line).append('\n')
                    val candidate = buffer.toString().trim()
                    if (candidate.startsWith("[") && candidate.endsWith("]")) {
                        val parsed = runCatching { json.parseToJsonElement(candidate).jsonArray }.getOrNull()
                        if (parsed != null) {
                            buffer.clear()
                            val events = LoungeProtocolParser.parseChunk(candidate)
                            for (ev in events) {
                                if (ev.aid > lastAid) lastAid = ev.aid
                                dispatchEvent(ev)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun dispatchEvent(event: LoungeEvent) {
        _status.update { it.copy(lastEvent = event.type) }
        val obj = event.payload as? JsonObject

        when (event.type) {
            "noop" -> Unit
            "loungeStatus" -> {
                val prevCount = _status.value.connectedClients
                val count = LoungeProtocolParser.countRemoteClients(event.payload)
                _status.update { it.copy(connectedClients = count) }
                if (prevCount > 0 && count == 0) {
                    stopYouTubeCastPlayback(
                        rotateScreenId = true,
                        reason = StreamStopReason.REMOTE_DISCONNECTED
                    )
                }
            }
            "remoteConnected" -> {
                pushNowPlayingAndState(playbackManager.state.value)
                pushVolume(playbackManager.state.value.volumePercent)
            }
            "remoteDisconnected" -> {
                val prevClients = _status.value.connectedClients
                _status.update { it.copy(connectedClients = (it.connectedClients - 1).coerceAtLeast(0)) }
                stopYouTubeCastPlayback(
                    rotateScreenId = prevClients > 0,
                    reason = StreamStopReason.REMOTE_DISCONNECTED
                )
            }
            "clearPlaylist" -> stopYouTubeCastPlayback()
            "setPlaylist" -> if (obj != null) {
                val videoId = str(obj, "videoId")?.trim()?.takeIf { LoungeProtocolParser.isValidVideoId(it) }
                val videoIdsRaw = str(obj, "videoIds")
                val idx = str(obj, "currentIndex")?.toIntOrNull() ?: 0
                val listId = str(obj, "listId")
                val startSec = str(obj, "currentTime")?.toDoubleOrNull() ?: 0.0
                val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)

                if (!videoIdsRaw.isNullOrBlank()) {
                    queueVideoIds = LoungeProtocolParser.sanitizeVideoIdList(videoIdsRaw).toMutableList()
                    queueIndex = idx.coerceIn(0, (queueVideoIds.size - 1).coerceAtLeast(0))
                } else if (videoId != null) {
                    queueVideoIds = mutableListOf(videoId)
                    queueIndex = 0
                }
                activeListId = listId

                val targetId = videoId ?: queueVideoIds.getOrNull(queueIndex)
                if (targetId != null && LoungeProtocolParser.isValidVideoId(targetId)) {
                    withContext(Dispatchers.Main) {
                        onWakePlayerUi()
                        playbackManager.playUrl(
                            "https://www.youtube.com/watch?v=$targetId",
                            startPositionMs = startMs
                        )
                    }
                }
            }
            "play" -> withContext(Dispatchers.Main) { playbackManager.play() }
            "pause" -> withContext(Dispatchers.Main) { playbackManager.pause() }
            "stopVideo" -> {
                queueVideoIds.clear()
                queueIndex = 0
                activeListId = null
                val cur = playbackManager.state.value
                if (cur.sourceType.startsWith("YOUTUBE", ignoreCase = true) && cur.status != PlaybackState.STATUS_IDLE) {
                    withContext(Dispatchers.Main) { playbackManager.stop() }
                }
            }
            "seekTo" -> if (obj != null) {
                val newTimeSec = str(obj, "newTime")?.toDoubleOrNull() ?: return
                withContext(Dispatchers.Main) {
                    playbackManager.seekTo((newTimeSec * 1000.0).toLong().coerceAtLeast(0L))
                }
            }
            "setVolume" -> if (obj != null) {
                val vol = str(obj, "volume")?.toIntOrNull() ?: return
                withContext(Dispatchers.Main) { playbackManager.setVolumePercent(vol) }
                pushVolume(vol.coerceIn(0, 100))
            }
            "getVolume" -> pushVolume(playbackManager.state.value.volumePercent)
            "getNowPlaying" -> pushNowPlayingAndState(playbackManager.state.value)
            "getDiscoveryDeviceId" -> sendCommand("onDiscoveryDeviceId", mapOf("deviceId" to prefs.deviceUuid))
            "next" -> playQueueOffset(+1)
            "previous" -> playQueueOffset(-1)
            "addVideo" -> if (obj != null) {
                val vid = str(obj, "videoId")?.trim()
                if (vid != null && LoungeProtocolParser.isValidVideoId(vid) &&
                    vid !in queueVideoIds && queueVideoIds.size < LoungeProtocolParser.MAX_QUEUE_SIZE
                ) {
                    queueVideoIds.add(vid)
                }
            }
            "insertVideo" -> if (obj != null) {
                val vid = str(obj, "videoId")?.trim() ?: return
                if (!LoungeProtocolParser.isValidVideoId(vid) || queueVideoIds.size >= LoungeProtocolParser.MAX_QUEUE_SIZE) {
                    return
                }
                val insertIdx = (queueIndex + 1).coerceAtMost(queueVideoIds.size)
                queueVideoIds.add(insertIdx, vid)
            }
            "removeVideo" -> if (obj != null) {
                str(obj, "videoId")?.trim()?.let { queueVideoIds.remove(it) }
            }
            "updatePlaylist" -> if (obj != null) {
                val videoIdsRaw = str(obj, "videoIds")
                if (!videoIdsRaw.isNullOrBlank()) {
                    queueVideoIds = LoungeProtocolParser.sanitizeVideoIdList(videoIdsRaw).toMutableList()
                    queueIndex = queueIndex.coerceIn(0, (queueVideoIds.size - 1).coerceAtLeast(0))
                }
            }
        }
    }

    private suspend fun stopYouTubeCastPlayback(
        rotateScreenId: Boolean = false,
        reason: StreamStopReason = StreamStopReason.USER_MANUAL
    ) {
        queueVideoIds.clear()
        queueIndex = 0
        activeListId = null
        val cur = playbackManager.state.value
        if (cur.sourceType.startsWith("YOUTUBE", ignoreCase = true) && cur.status != PlaybackState.STATUS_IDLE) {
            withContext(Dispatchers.Main) {
                playbackManager.stop(reason)
            }
        }
        pushNowPlayingAndState(playbackManager.state.value)
        if (rotateScreenId) {
            prefs.loungeScreenId = null
            prefs.loungeScreenIdSecret = null
            resetAndReconnect()
        }
    }

    private suspend fun playQueueOffset(delta: Int) {
        if (queueVideoIds.isEmpty()) return
        val nextIdx = (queueIndex + delta).coerceIn(0, queueVideoIds.lastIndex)
        if (nextIdx == queueIndex && delta != 0) return
        queueIndex = nextIdx
        val targetId = queueVideoIds.getOrNull(queueIndex) ?: return
        if (!LoungeProtocolParser.isValidVideoId(targetId)) return
        withContext(Dispatchers.Main) {
            onWakePlayerUi()
            playbackManager.playUrl("https://www.youtube.com/watch?v=$targetId")
        }
    }

    private fun startStateSyncLoop() {
        if (stateSyncJob?.isActive == true) return
        stateSyncJob = scope.launch {
            var lastStatus: String? = null
            var lastVideoId: String? = null
            var lastVol: Int = -1
            var lastPushMs = 0L

            playbackManager.state.collect { st ->
                if (!_status.value.connected) return@collect
                val now = System.currentTimeMillis()
                val changed = st.status != lastStatus || st.currentVideoId != lastVideoId
                val volChanged = st.volumePercent != lastVol
                val periodic = st.status == PlaybackState.STATUS_PLAYING && (now - lastPushMs >= 5_000L)

                if (changed || periodic) {
                    pushNowPlayingAndState(st)
                    lastStatus = st.status
                    lastVideoId = st.currentVideoId
                    lastPushMs = now
                }
                if (volChanged) {
                    pushVolume(st.volumePercent)
                    lastVol = st.volumePercent
                }
            }
        }
    }

    private fun pushNowPlayingAndState(st: PlaybackState) {
        val videoId = st.currentVideoId
        val ytState = when (st.status) {
            PlaybackState.STATUS_PLAYING -> "1"
            PlaybackState.STATUS_PAUSED -> "2"
            PlaybackState.STATUS_BUFFERING, PlaybackState.STATUS_LOADING -> "3"
            else -> "-1"
        }
        val currentTimeSec = String.format(java.util.Locale.US, "%.3f", st.positionMs / 1000.0)
        val durationSec = String.format(java.util.Locale.US, "%.3f", st.durationMs / 1000.0)

        if (!videoId.isNullOrBlank()) {
            val npParams = buildMap {
                put("videoId", videoId)
                put("currentTime", currentTimeSec)
                put("duration", durationSec)
                put("state", ytState)
                put("currentIndex", queueIndex.toString())
                activeListId?.let { put("listId", it) }
            }
            sendCommand("nowPlaying", npParams)
        } else {
            sendCommand("nowPlaying", emptyMap())
        }

        sendCommand(
            "onStateChange",
            mapOf(
                "currentTime" to currentTimeSec,
                "duration" to durationSec,
                "state" to ytState
            )
        )
    }

    private fun pushVolume(volumePercent: Int) {
        sendCommand(
            "onVolumeChanged",
            mapOf(
                "volume" to volumePercent.coerceIn(0, 100).toString(),
                "muted" to (volumePercent <= 0).toString()
            )
        )
    }

    private fun sendCommand(eventName: String, params: Map<String, String>) {
        scope.launch {
            commandMutex.withLock {
                val sid = activeSid ?: return@withLock
                val gsessionId = activeGsessionId ?: return@withLock
                val token = activeToken ?: return@withLock
                val screenIdSecret = activeScreenIdSecret

                runCatching {
                    val rid = ridCounter.getAndIncrement()
                    val ofs = ofsCounter.getAndIncrement()
                    val urlBuilder = "https://www.youtube.com/api/lounge/bc/bind".toHttpUrl().newBuilder()
                        .addQueryParameter("RID", rid.toString())
                        .addQueryParameter("SID", sid)
                        .addQueryParameter("AID", lastAid.toString())
                        .addQueryParameter("VER", "8")
                        .addQueryParameter("CVER", "1")
                        .addQueryParameter("gsessionid", gsessionId)
                        .addQueryParameter("device", "LOUNGE_SCREEN")
                        .addQueryParameter("id", prefs.deviceUuid)
                        .addQueryParameter("name", prefs.deviceName)
                        .addQueryParameter("app", "youtube-desktop")
                        .addQueryParameter("loungeIdToken", token)
                    if (!screenIdSecret.isNullOrBlank()) {
                        urlBuilder
                            .addQueryParameter("screenIdSecret", screenIdSecret)
                            .addQueryParameter("enforce_screen_id_secret_validation", "true")
                    }
                    val url = urlBuilder.build()

                    val form = FormBody.Builder()
                        .add("count", "1")
                        .add("ofs", ofs.toString())
                        .add("req0__sc", eventName)
                    for ((k, v) in params) {
                        form.add("req0_$k", v)
                    }

                    val req = Request.Builder()
                        .url(url)
                        .header("X-YouTube-LoungeId-Token", token)
                        .post(form.build())
                        .build()
                    controlClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val errBody = runCatching { readBoundedBody(resp, 1024) }.getOrDefault("")
                            _status.update {
                                it.copy(lastError = "sendCommand($eventName) HTTP ${resp.code}: ${errBody.take(100)}")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun readBoundedBody(resp: Response, maxBytes: Int = 256 * 1024): String {
        val src = resp.body?.source() ?: return ""
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = src.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Lounge response exceeded $maxBytes byte limit")
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun str(obj: JsonObject, key: String): String? {
        return (obj[key] as? JsonPrimitive)?.contentOrNull
    }
}
