package com.projcast.tv.player

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.ui.PlayerView
import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.media.MediaNetworkGuard
import com.projcast.tv.media.MediaUrlParser
import com.projcast.tv.media.ParsedMediaTarget
import com.projcast.tv.media.PlaybackSource
import com.projcast.tv.media.ResolvedMedia
import com.projcast.tv.media.TwitchStreamResolver
import com.projcast.tv.media.YouTubeStreamResolver
import com.projcast.tv.power.PowerShutdownBridge
import com.projcast.tv.power.ProjCastPowerService
import com.projcast.tv.power.ShutdownResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class PlaybackState(
    val status: String = STATUS_IDLE,
    val title: String = "",
    val subtitle: String = "",
    val sourceType: String = "",
    val currentVideoId: String? = null,
    val isLive: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volumePercent: Int = 100,
    val maxHeight: Int = 1080,
    val error: String? = null,
    val autoOffEnabled: Boolean = false,
    val autoOffGraceSeconds: Int = AppPrefs.DEFAULT_AUTO_OFF_GRACE_SECONDS,
    val autoOffReady: Boolean = false,
    val autoOffRemainingSeconds: Int = 0,
    val autoOffTotalSeconds: Int = 0,
    val autoOffReason: String? = null,
    val autoOffError: String? = null,
    val autoOffPoweringOff: Boolean = false
) {
    companion object {
        const val STATUS_IDLE = "IDLE"
        const val STATUS_LOADING = "LOADING"
        const val STATUS_BUFFERING = "BUFFERING"
        const val STATUS_PLAYING = "PLAYING"
        const val STATUS_PAUSED = "PAUSED"
        const val STATUS_ERROR = "ERROR"
    }
}

@OptIn(UnstableApi::class)
class PlaybackManager(
    context: Context,
    val prefs: AppPrefs,
    private val onWakePlayerUi: () -> Unit = {},
    private val powerController: PowerShutdownBridge = ProjCastPowerService.Bridge
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val autoOffController = PlaybackAutoOffController(
        scope = scope,
        isEnabled = { prefs.autoOffEnabled },
        graceSecondsProvider = { prefs.autoOffGraceSeconds },
        isPowerControlReady = { powerController.isReadyNow() },
        onTriggerShutdown = { triggerPowerOffInternal() }
    )

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .followRedirects(true)
        .followSslRedirects(false)
        .dns(MediaNetworkGuard.safeDns)
        .addInterceptor(MediaNetworkGuard.strictMediaInterceptor)
        .addNetworkInterceptor(MediaNetworkGuard.safeNetworkInterceptor)
        .build()

    private val twitchResolver = TwitchStreamResolver(httpClient, prefs)
    private val youtubeResolver = YouTubeStreamResolver(httpClient, prefs)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val _state = MutableStateFlow(
        PlaybackState(
            volumePercent = readSystemVolumePercent(),
            maxHeight = prefs.maxHeight,
            autoOffEnabled = prefs.autoOffEnabled,
            autoOffGraceSeconds = prefs.autoOffGraceSeconds,
            autoOffReady = powerController.isReadyNow()
        )
    )
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var attachedView: PlayerView? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockAcquiredAtElapsedMs: Long = 0L
    private var tickerJob: Job? = null
    private var loadJob: Job? = null
    private var recoveryJob: Job? = null
    private var sourceActive = false
    private var activeSessionPersisted = false
    private var consecutiveStallSeconds = 0
    private var healthyPlaybackSeconds = 0
    private var lastObservedPositionMs = -1L

    private var lastRawInput: String? = null
    private var retryCount = 0

    init {
        scope.launch {
            var prevRemaining = 0
            autoOffController.state.collect { countdown ->
                if (prevRemaining == 0 && countdown.remainingSeconds > 0) {
                    prefs.recordAutoOffEvent(
                        "COUNTDOWN_START",
                        "${countdown.reason ?: "Stopped"} (${countdown.totalSeconds}s)"
                    )
                    onWakePlayerUi()
                }
                prevRemaining = countdown.remainingSeconds
                syncAutoOffIntoState(countdown)
                syncWakeLockForSession()
            }
        }
        scope.launch {
            powerController.isReady.collect { ready ->
                autoOffController.onPowerControlReadyChanged(ready)
                syncAutoOffIntoState(autoOffController.state.value, readyOverride = ready)
            }
        }
    }

    fun checkStartupAutoOffRecovery() {
        scope.launch {
            val pendingTeardown = prefs.getPendingAutoOffTeardown()
            val activeSession = prefs.getActivePlaybackSession()
            prefs.clearPendingAutoOffTeardown()
            prefs.clearActivePlaybackSession()
            if (pendingTeardown == null && activeSession == null) return@launch

            val bootCount = HardwareProbe.readBootCount(appContext)
            val lastInvoluntaryExit = HardwareProbe.readLastInvoluntaryExitReason(appContext)
            val decision = AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = prefs.autoOffEnabled,
                pendingTeardown = pendingTeardown,
                activeSession = activeSession,
                currentBootCount = bootCount,
                nowMs = System.currentTimeMillis(),
                lastInvoluntaryExitReason = lastInvoluntaryExit
            )
            if (decision == null) {
                prefs.recordAutoOffEvent(
                    "RECOVERY_SKIPPED",
                    "boot=$bootCount, exit=${lastInvoluntaryExit ?: "none"}, on=${prefs.autoOffEnabled}"
                )
                return@launch
            }

            prefs.recordAutoOffEvent("RECOVERY_ARMED", decision.detail)
            recoveryJob?.cancel()
            recoveryJob = scope.launch {
                val ready = if (powerController.isReadyNow()) {
                    true
                } else {
                    withTimeoutOrNull(RECOVERY_WAIT_POWER_SERVICE_MS) {
                        powerController.isReady.first { it }
                    } ?: false
                }
                if (sourceActive || !prefs.autoOffEnabled) return@launch
                if (!ready) {
                    prefs.recordAutoOffEvent(
                        "RECOVERY_NOT_READY",
                        "Power Control service did not connect within ${RECOVERY_WAIT_POWER_SERVICE_MS / 1000}s"
                    )
                }
                autoOffController.markActivePlayback()
                autoOffController.onStreamStopped(decision.reason)
            }
        }
    }

    fun attachPlayerView(view: PlayerView?) {
        attachedView = view
        view?.player = player
    }

    fun playUrl(rawInput: String, startPositionMs: Long = 0L) {
        recoveryJob?.cancel()
        recoveryJob = null
        powerController.cancelShutdown()
        autoOffController.resetSession()
        prefs.clearActivePlaybackSession()
        activeSessionPersisted = false
        val safeLabel = sanitizeDisplayInput(rawInput)
        val parsed = MediaUrlParser.parse(rawInput)
        if (parsed == null) {
            _state.update {
                it.copy(
                    status = PlaybackState.STATUS_ERROR,
                    title = safeLabel,
                    currentVideoId = null,
                    error = "Unsupported URL or channel: $safeLabel"
                )
            }
            return
        }

        lastRawInput = rawInput
        retryCount = 0
        consecutiveStallSeconds = 0
        healthyPlaybackSeconds = 0
        lastObservedPositionMs = -1L
        loadTarget(parsed, safeLabel, resumePositionMs = startPositionMs.coerceAtLeast(0L))
    }

    private fun sanitizeDisplayInput(raw: String): String {
        return raw.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(120)
    }

    private fun canonicalSourceType(target: ParsedMediaTarget): String {
        return when (target) {
            is ParsedMediaTarget.YouTubeVideo -> "YOUTUBE"
            is ParsedMediaTarget.TwitchLive -> "TWITCH"
            is ParsedMediaTarget.TwitchVod -> "TWITCH_VOD"
            is ParsedMediaTarget.DirectUrl -> "DIRECT"
        }
    }

    private fun loadTarget(
        parsed: ParsedMediaTarget,
        rawLabel: String,
        resumePositionMs: Long,
        isRetry: Boolean = false
    ) {
        loadJob?.cancel()
        sourceActive = false
        runCatching {
            player?.playWhenReady = false
            player?.stop()
            player?.clearMediaItems()
        }
        loadJob = scope.launch {
            val videoId = (parsed as? ParsedMediaTarget.YouTubeVideo)?.videoId
            _state.update {
                it.copy(
                    status = PlaybackState.STATUS_LOADING,
                    title = rawLabel,
                    subtitle = "Resolving stream...",
                    sourceType = canonicalSourceType(parsed),
                    currentVideoId = videoId,
                    error = null
                )
            }

            try {
                val resolved = resolveTarget(parsed)
                ensureActive()
                startExoPlayer(resolved, resumePositionMs)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isRetry && autoOffController.hadActivePlayback) {
                    stop(StreamStopReason.STREAM_OFFLINE)
                    return@launch
                }
                autoOffController.onStreamStopped(StreamStopReason.INITIAL_LOAD_ERROR)
                syncWakeLockForSession()
                _state.update {
                    it.copy(
                        status = PlaybackState.STATUS_ERROR,
                        subtitle = "",
                        error = "Stream error (${t.javaClass.simpleName})"
                    )
                }
            }
        }
    }

    private suspend fun resolveTarget(target: ParsedMediaTarget): ResolvedMedia {
        return when (target) {
            is ParsedMediaTarget.TwitchLive -> twitchResolver.resolveLive(target.channel)
            is ParsedMediaTarget.TwitchVod -> twitchResolver.resolveVod(target.vodId)
            is ParsedMediaTarget.YouTubeVideo -> youtubeResolver.resolve(target.canonicalUrl)
            is ParsedMediaTarget.DirectUrl -> withContext(Dispatchers.IO) {
                val src = if (target.isHls) {
                    PlaybackSource.Hls(target.url)
                } else {
                    PlaybackSource.Progressive(target.url)
                }
                ResolvedMedia(
                    title = target.url.substringAfterLast('/').ifBlank { "Direct Stream" },
                    subtitle = if (target.isHls) "HLS Stream" else "Direct Video",
                    sourceType = "DIRECT",
                    isLive = target.isHls,
                    playbackSource = src
                )
            }
        }
    }

    private fun startExoPlayer(resolved: ResolvedMedia, resumePositionMs: Long) {
        val exo = ensurePlayer()
        acquireWakeLock()

        val mediaSource = buildMediaSource(resolved.playbackSource)
        exo.setMediaSource(mediaSource)
        if (resumePositionMs > 0L && !resolved.isLive) {
            exo.seekTo(resumePositionMs)
        }

        consecutiveStallSeconds = 0
        healthyPlaybackSeconds = 0
        lastObservedPositionMs = -1L
        sourceActive = true

        _state.update {
            it.copy(
                status = PlaybackState.STATUS_BUFFERING,
                title = resolved.title,
                subtitle = resolved.subtitle,
                sourceType = resolved.sourceType,
                isLive = resolved.isLive,
                positionMs = resumePositionMs,
                durationMs = 0L,
                volumePercent = readSystemVolumePercent(),
                maxHeight = prefs.maxHeight,
                error = null
            )
        }
        exo.prepare()
        exo.playWhenReady = true
        startTicker()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }

        val maxH = prefs.maxHeight
        val maxW = if (maxH <= 720) 1280 else 1920
        val selector = DefaultTrackSelector(appContext).apply {
            setParameters(
                buildUponParameters()
                    .setMaxVideoSize(maxW, maxH)
                    .setMaxVideoFrameRate(60)
                    .setPreferredVideoMimeTypes(
                        MimeTypes.VIDEO_H264,
                        MimeTypes.VIDEO_VP9,
                        MimeTypes.VIDEO_H265
                    )
                    .setMaxAudioChannelCount(2)
            )
        }
        trackSelector = selector

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                10_000,
                20_000,
                2_000,
                4_000
            )
            .setTargetBufferBytes(12 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val exo = ExoPlayer.Builder(appContext)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .setReleaseTimeoutMs(PLAYER_RELEASE_TIMEOUT_MS)
            .setDetachSurfaceTimeoutMs(PLAYER_DETACH_SURFACE_TIMEOUT_MS)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== exo || !sourceActive) return
                syncStateFromPlayer(exo)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== exo || !sourceActive) return
                syncStateFromPlayer(exo)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exo || !sourceActive) return
                val raw = lastRawInput
                if (retryCount < 1 && raw != null) {
                    val parsed = MediaUrlParser.parse(raw)
                    if (parsed != null) {
                        retryCount++
                        val resumePos = exo.currentPosition.coerceAtLeast(0L)
                        loadTarget(parsed, raw, resumePos, isRetry = true)
                        return
                    }
                }
                if (autoOffController.hadActivePlayback) {
                    stop(StreamStopReason.STREAM_OFFLINE)
                    return
                }
                sourceActive = false
                prefs.clearActivePlaybackSession()
                activeSessionPersisted = false
                autoOffController.onStreamStopped(StreamStopReason.INITIAL_LOAD_ERROR)
                syncWakeLockForSession()
                _state.update {
                    it.copy(
                        status = PlaybackState.STATUS_ERROR,
                        error = "Playback error (${error.errorCodeName})"
                    )
                }
            }
        })

        player = exo
        attachedView?.player = exo
        return exo
    }

    private fun buildMediaSource(source: PlaybackSource): androidx.media3.exoplayer.source.MediaSource {
        val headers = when (source) {
            is PlaybackSource.Hls -> source.headers
            is PlaybackSource.Progressive -> source.headers
            is PlaybackSource.Merged -> source.headers
        }
        val dataSourceFactory = OkHttpDataSource.Factory(httpClient).apply {
            setUserAgent(TwitchStreamResolver.BROWSER_USER_AGENT)
            if (headers.isNotEmpty()) {
                setDefaultRequestProperties(headers)
            }
        }

        return when (source) {
            is PlaybackSource.Hls -> {
                HlsMediaSource.Factory(dataSourceFactory)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(MediaItem.fromUri(source.url))
            }

            is PlaybackSource.Progressive -> {
                ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(source.url))
            }

            is PlaybackSource.Merged -> {
                val videoSrc = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(source.videoUrl))
                val audioSrc = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(source.audioUrl))
                MergingMediaSource(videoSrc, audioSrc)
            }
        }
    }

    private fun syncStateFromPlayer(exo: ExoPlayer) {
        if (player !== exo || !sourceActive) return

        val mappedStatus = when (exo.playbackState) {
            Player.STATE_BUFFERING -> PlaybackState.STATUS_BUFFERING
            Player.STATE_READY -> if (exo.playWhenReady) {
                autoOffController.markActivePlayback()
                if (!activeSessionPersisted) {
                    activeSessionPersisted = true
                    prefs.setActivePlaybackSession(
                        ActiveSessionMarker(
                            bootCount = HardwareProbe.readBootCount(appContext),
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }
                consecutiveStallSeconds = 0
                PlaybackState.STATUS_PLAYING
            } else {
                consecutiveStallSeconds = 0
                PlaybackState.STATUS_PAUSED
            }
            Player.STATE_ENDED -> PlaybackState.STATUS_IDLE
            else -> _state.value.status
        }

        if (exo.playbackState == Player.STATE_ENDED) {
            stop(StreamStopReason.NATURAL_END)
            return
        }

        _state.update {
            it.copy(
                status = mappedStatus,
                positionMs = exo.currentPosition.coerceAtLeast(0L),
                durationMs = exo.duration.takeIf { d -> d != C.TIME_UNSET && d > 0 } ?: 0L,
                volumePercent = readSystemVolumePercent(),
                maxHeight = prefs.maxHeight
            )
        }
    }

    fun play() {
        player?.playWhenReady = true
        player?.let { syncStateFromPlayer(it) }
    }

    fun pause() {
        player?.playWhenReady = false
        player?.let { syncStateFromPlayer(it) }
    }

    fun togglePlayPause() {
        val exo = player ?: return
        exo.playWhenReady = !exo.playWhenReady
        syncStateFromPlayer(exo)
    }

    fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        if (_state.value.isLive) return
        val target = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        val dur = exo.duration
        val clamped = if (dur != C.TIME_UNSET && dur > 0) target.coerceAtMost(dur) else target
        exo.seekTo(clamped)
        syncStateFromPlayer(exo)
    }

    fun seekTo(positionMs: Long) {
        val exo = player ?: return
        if (_state.value.isLive) return
        exo.seekTo(positionMs.coerceAtLeast(0L))
        syncStateFromPlayer(exo)
    }

    fun jumpToLive() {
        val exo = player ?: return
        exo.seekToDefaultPosition()
        exo.playWhenReady = true
        syncStateFromPlayer(exo)
    }

    fun refreshStream() {
        val raw = lastRawInput ?: return
        val parsed = MediaUrlParser.parse(raw) ?: return
        retryCount = 0
        val resumePos = if (_state.value.isLive) 0L else (player?.currentPosition?.coerceAtLeast(0L) ?: 0L)
        loadTarget(parsed, raw, resumePos)
    }

    fun setVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetVol = Math.round((clamped / 100f) * maxVol)
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
        }
        _state.update { it.copy(volumePercent = readSystemVolumePercent()) }
    }

    fun setMaxHeight(height: Int) {
        prefs.maxHeight = height
        val maxH = prefs.maxHeight
        val maxW = if (maxH <= 720) 1280 else 1920
        trackSelector?.let { selector ->
            selector.setParameters(
                selector.buildUponParameters()
                    .setMaxVideoSize(maxW, maxH)
            )
        }
        _state.update { it.copy(maxHeight = maxH) }
    }

    fun stop(reason: StreamStopReason = StreamStopReason.USER_MANUAL) {
        recoveryJob?.cancel()
        recoveryJob = null
        val wasPlaying = autoOffController.hadActivePlayback
        val shouldArmTeardownRecovery = reason.eligibleForAutoOff && wasPlaying && prefs.autoOffEnabled
        if (shouldArmTeardownRecovery) {
            prefs.setPendingAutoOffTeardown(
                PendingTeardownMarker(
                    reasonLabel = reason.label,
                    bootCount = HardwareProbe.readBootCount(appContext),
                    timestampMs = System.currentTimeMillis()
                )
            )
        }

        sourceActive = false
        consecutiveStallSeconds = 0
        healthyPlaybackSeconds = 0
        lastObservedPositionMs = -1L
        loadJob?.cancel()
        loadJob = null
        tickerJob?.cancel()
        tickerJob = null

        val exo = player
        val view = attachedView
        player = null
        trackSelector = null
        if (exo != null) {
            runCatching {
                exo.playWhenReady = false
                exo.stop()
                exo.clearMediaItems()
            }
            runCatching { view?.player = null }
            runCatching { exo.release() }
        } else {
            runCatching { view?.player = null }
        }

        prefs.clearPendingAutoOffTeardown()
        prefs.clearActivePlaybackSession()
        activeSessionPersisted = false
        if (wasPlaying || reason.eligibleForAutoOff) {
            prefs.recordAutoOffEvent(
                "STOP",
                "${reason.label} (played=$wasPlaying, on=${prefs.autoOffEnabled}, ready=${powerController.isReadyNow()})"
            )
        }

        autoOffController.onStreamStopped(reason)
        val countdown = autoOffController.state.value
        syncWakeLockForSession()
        _state.update {
            PlaybackState(
                status = PlaybackState.STATUS_IDLE,
                currentVideoId = null,
                volumePercent = readSystemVolumePercent(),
                maxHeight = prefs.maxHeight,
                autoOffEnabled = prefs.autoOffEnabled,
                autoOffGraceSeconds = prefs.autoOffGraceSeconds,
                autoOffReady = powerController.isReadyNow(),
                autoOffRemainingSeconds = countdown.remainingSeconds,
                autoOffTotalSeconds = countdown.totalSeconds,
                autoOffReason = countdown.reason,
                autoOffError = countdown.error,
                autoOffPoweringOff = countdown.isPoweringOff
            )
        }
    }

    fun setAutoOffEnabled(enabled: Boolean) {
        prefs.autoOffEnabled = enabled
        if (!enabled) {
            recoveryJob?.cancel()
            recoveryJob = null
            powerController.cancelShutdown()
        }
        autoOffController.onEnabledChanged(enabled)
        syncAutoOffIntoState(autoOffController.state.value)
        syncWakeLockForSession()
    }

    fun setAutoOffGraceSeconds(seconds: Int) {
        prefs.autoOffGraceSeconds = seconds
        syncAutoOffIntoState(autoOffController.state.value)
    }

    fun cancelAutoOff() {
        recoveryJob?.cancel()
        recoveryJob = null
        powerController.cancelShutdown()
        val prev = autoOffController.state.value
        if (prev.remainingSeconds > 0 || prev.isPoweringOff) {
            prefs.recordAutoOffEvent("COUNTDOWN_CANCEL", "Canceled by user")
        }
        autoOffController.cancel()
        syncAutoOffIntoState(autoOffController.state.value)
        syncWakeLockForSession()
    }

    fun powerOffNow() {
        if (sourceActive || _state.value.status != PlaybackState.STATUS_IDLE) {
            stop(StreamStopReason.USER_MANUAL)
        }
        triggerPowerOffInternal()
    }

    private fun triggerPowerOffInternal() {
        if (!powerController.isReadyNow()) {
            prefs.recordAutoOffEvent("SHUTDOWN_FAILED", PlaybackAutoOffController.SETUP_REQUIRED_MESSAGE)
            autoOffController.reportShutdownFailure(PlaybackAutoOffController.SETUP_REQUIRED_MESSAGE)
            syncAutoOffIntoState(autoOffController.state.value)
            syncWakeLockForSession()
            return
        }
        prefs.recordAutoOffEvent("SHUTDOWN_START", "Opening system power menu")
        autoOffController.markPoweringOff()
        syncAutoOffIntoState(autoOffController.state.value)
        syncWakeLockForSession()
        powerController.requestShutdown { result ->
            scope.launch {
                when (result) {
                    is ShutdownResult.Triggered -> {
                        prefs.recordAutoOffEvent("SHUTDOWN_TRIGGERED", "System shutdown in progress")
                    }
                    is ShutdownResult.Failed -> {
                        prefs.recordAutoOffEvent("SHUTDOWN_FAILED", result.message)
                        autoOffController.reportShutdownFailure(result.message)
                        syncAutoOffIntoState(autoOffController.state.value)
                        syncWakeLockForSession()
                    }
                }
            }
        }
    }

    private fun syncAutoOffIntoState(
        countdown: AutoOffCountdownState,
        readyOverride: Boolean? = null
    ) {
        val ready = readyOverride ?: powerController.isReadyNow()
        _state.update {
            it.copy(
                autoOffEnabled = prefs.autoOffEnabled,
                autoOffGraceSeconds = prefs.autoOffGraceSeconds,
                autoOffReady = ready,
                autoOffRemainingSeconds = countdown.remainingSeconds,
                autoOffTotalSeconds = countdown.totalSeconds,
                autoOffReason = countdown.reason,
                autoOffError = countdown.error,
                autoOffPoweringOff = countdown.isPoweringOff
            )
        }
    }

    private fun syncWakeLockForSession() {
        val countdown = autoOffController.state.value
        val keepWakeLock = sourceActive || countdown.remainingSeconds > 0 || countdown.isPoweringOff
        if (keepWakeLock) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }
    }

    fun shutdown() {
        autoOffController.resetSession()
        stop(StreamStopReason.USER_MANUAL)
        scope.cancel()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(1000L)
                val exo = player ?: break
                if (!sourceActive) break
                val pos = exo.currentPosition.coerceAtLeast(0L)
                if (SystemClock.elapsedRealtime() - wakeLockAcquiredAtElapsedMs >= WAKELOCK_RENEW_INTERVAL_MS) {
                    acquireWakeLock(forceRenew = true)
                }
                val isPlayingOrBuffering = exo.playbackState == Player.STATE_BUFFERING ||
                    exo.playbackState == Player.STATE_READY
                if (isPlayingOrBuffering &&
                    exo.playWhenReady &&
                    autoOffController.hadActivePlayback
                ) {
                    if (lastObservedPositionMs == pos) {
                        consecutiveStallSeconds++
                        healthyPlaybackSeconds = 0
                    } else {
                        lastObservedPositionMs = pos
                        consecutiveStallSeconds = 0
                        if (exo.playbackState == Player.STATE_READY) {
                            healthyPlaybackSeconds++
                            if (healthyPlaybackSeconds >= HEALTHY_RETRY_RESET_SECONDS) {
                                retryCount = 0
                            }
                        }
                    }
                    if (consecutiveStallSeconds >= STALL_TIMEOUT_SECONDS) {
                        consecutiveStallSeconds = 0
                        val raw = lastRawInput
                        val parsed = raw?.let { MediaUrlParser.parse(it) }
                        if (retryCount < 1 && raw != null && parsed != null) {
                            retryCount++
                            val resumePos = if (_state.value.isLive) 0L else pos
                            loadTarget(parsed, raw, resumePos, isRetry = true)
                            break
                        } else {
                            stop(StreamStopReason.STREAM_STALLED)
                            break
                        }
                    }
                } else {
                    lastObservedPositionMs = pos
                    consecutiveStallSeconds = 0
                    healthyPlaybackSeconds = 0
                }
                if (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_BUFFERING) {
                    _state.update {
                        it.copy(
                            positionMs = pos,
                            durationMs = exo.duration.takeIf { d -> d != C.TIME_UNSET && d > 0 } ?: 0L,
                            volumePercent = readSystemVolumePercent()
                        )
                    }
                }
            }
        }
    }

    private fun readSystemVolumePercent(): Int {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur * 100f) / maxVol).toInt().coerceIn(0, 100)
    }

    private fun acquireWakeLock(forceRenew: Boolean = false) {
        if (!forceRenew && wakeLock?.isHeld == true) return
        val lock = wakeLock ?: powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "projcast:playback").apply {
            setReferenceCounted(false)
            wakeLock = this
        }
        runCatching {
            lock.acquire(WAKELOCK_TIMEOUT_MS)
            wakeLockAcquiredAtElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
        wakeLockAcquiredAtElapsedMs = 0L
    }

    companion object {
        private const val STALL_TIMEOUT_SECONDS = 90
        private const val HEALTHY_RETRY_RESET_SECONDS = 30
        private const val PLAYER_RELEASE_TIMEOUT_MS = 4_000L
        private const val PLAYER_DETACH_SURFACE_TIMEOUT_MS = 4_000L
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60_000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 30L * 60_000L
        private const val RECOVERY_WAIT_POWER_SERVICE_MS = 25_000L
    }
}
