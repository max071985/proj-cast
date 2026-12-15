package com.projcast.tv.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.projcast.tv.databinding.ActivityMainBinding
import com.projcast.tv.diag.DeviceDiagnostics
import com.projcast.tv.diag.GitHubReleaseUpdater
import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.OtaUpdater
import com.projcast.tv.diag.SsdpStats
import com.projcast.tv.diag.UpdateCheckResult
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackAutoOffController
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.power.ProjCastPowerService
import com.projcast.tv.service.DiscoveryForegroundService
import com.projcast.tv.service.ProjCastRuntime
import com.projcast.tv.youtube.LoungeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var runtime: ProjCastRuntime
    private lateinit var prefs: AppPrefs
    private lateinit var playbackManager: PlaybackManager

    private var lastQrUrl: String? = null
    private var lastOnboardingQrPayload: String? = null
    private var lastFocusQrPayload: String? = null
    private var isQrFocusOpen = false
    private var isAutoOffOverlayVisible = false
    private var lastShownAutoOffError: String? = null
    private var lastAutoOffSummaryKey: String? = null
    private var lastPairedState: Boolean? = null
    private var osdHideJob: Job? = null
    private var lastRenderedStatus: String = PlaybackState.STATUS_IDLE
    private var updateCheckRunning = false
    private val diagRefreshSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        runtime = ProjCastRuntime.get(this)
        runtime.ensureStarted()
        ContextCompat.startForegroundService(
            this,
            Intent(this, DiscoveryForegroundService::class.java)
        )

        prefs = runtime.prefs
        playbackManager = runtime.playbackManager

        val (appVer, appCode) = getAppVersionPair()
        val versionText = "v$appVer ($appCode)"
        binding.tvVersionLabel.text = versionText
        binding.tvOnboardingVersionLabel.text = versionText

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val st = playbackManager.state.value
                if (st.autoOffRemainingSeconds > 0 || st.autoOffPoweringOff) {
                    playbackManager.cancelAutoOff()
                    return
                }
                if (isQrFocusOpen) {
                    closeQrFocus()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        binding.btnQualityToggle.setOnClickListener {
            val next = if (prefs.maxHeight <= 720) 1080 else 720
            playbackManager.setMaxHeight(next)
            updateQualityButton()
        }
        updateQualityButton()

        val dialToggleClickListener = View.OnClickListener {
            val next = !prefs.dialEnabled
            runtime.setDialEnabled(next)
            updateDialButton()
            diagRefreshSignal.tryEmit(Unit)
            Toast.makeText(
                this,
                if (next) "YouTube DIAL Cast enabled" else "YouTube DIAL Cast disabled",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnDialToggle.setOnClickListener(dialToggleClickListener)
        binding.btnOnboardingDialToggle.setOnClickListener(dialToggleClickListener)
        updateDialButton()

        binding.btnAutoOffToggle.setOnClickListener {
            if (!ProjCastPowerService.isReady()) {
                playbackManager.setAutoOffEnabled(true)
                if (!ProjCastPowerService.openAccessibilitySettings(this)) {
                    Toast.makeText(this, "Open Android Accessibility settings and enable ProjCast Power Control", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Enable 'ProjCast Power Control' in Accessibility settings", Toast.LENGTH_LONG).show()
                }
            } else {
                val next = !prefs.autoOffEnabled
                playbackManager.setAutoOffEnabled(next)
                Toast.makeText(
                    this,
                    if (next) "Auto power-off enabled (${prefs.autoOffGraceSeconds}s)" else "Auto power-off disabled",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        binding.btnCancelAutoOff.setOnClickListener {
            playbackManager.cancelAutoOff()
        }
        binding.btnPowerOffNow.setOnClickListener {
            playbackManager.powerOffNow()
        }
        updateAutoOffButton(playbackManager.state.value)

        binding.btnAllowUpdates.setOnClickListener {
            runtime.diagServer.armOtaWindow()
            Toast.makeText(this, "OTA window open for 5 min (see one-time code)", Toast.LENGTH_LONG).show()
            if (!packageManager.canRequestPackageInstalls()) {
                if (!OtaUpdater.openUnknownAppSourcesSettings(this)) {
                    Toast.makeText(this, "Could not open Install Unknown Apps settings", Toast.LENGTH_LONG).show()
                }
            }
            diagRefreshSignal.tryEmit(Unit)
        }

        binding.btnCheckUpdate.setOnClickListener { triggerUpdateCheck() }
        binding.btnOnboardingCheckUpdate.setOnClickListener { triggerUpdateCheck() }

        binding.btnDevOptions.setOnClickListener {
            launchSettingsIntent(
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                Settings.ACTION_SETTINGS,
                "Developer Options blocked by OEM"
            )
        }

        val refreshClickListener = View.OnClickListener {
            diagRefreshSignal.tryEmit(Unit)
        }
        binding.btnRefresh.setOnClickListener(refreshClickListener)
        binding.btnOnboardingRefresh.setOnClickListener(refreshClickListener)

        val focusQrClickListener = View.OnClickListener { openQrFocus() }
        binding.btnFocusQr.setOnClickListener(focusQrClickListener)
        binding.btnOnboardingFocusQr.setOnClickListener(focusQrClickListener)
        binding.ivQrCode.setOnClickListener(focusQrClickListener)
        binding.ivOnboardingQr.setOnClickListener(focusQrClickListener)
        binding.btnCloseFocusQr.setOnClickListener { closeQrFocus() }
        binding.layoutQrFocusOverlay.setOnClickListener { closeQrFocus() }

        binding.btnResetPairing.setOnClickListener {
            runtime.resetPairing()
            lastQrUrl = null
            lastOnboardingQrPayload = null
            lastFocusQrPayload = null
            closeQrFocus()
            diagRefreshSignal.tryEmit(Unit)
            Toast.makeText(this, "Pairing token & Cast identity reset", Toast.LENGTH_LONG).show()
        }

        updateStandbyMode(prefs.pairedClientCount.value > 0)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    diagRefreshSignal.conflate().collect {
                        val ssdp = runtime.ssdpResponder.stats.value
                        val lounge = runtime.loungeClient.status.value
                        val pin = runtime.diagServer.currentPairingPin()
                        val tls = runtime.diagServer.currentTlsBundle()
                        val (diag, qrBitmaps) = withContext(Dispatchers.Default) {
                            val collected = HardwareProbe.collect(
                                this@MainActivity,
                                ssdp,
                                lounge.toPublic(),
                                HardwareProbe.collectAutoOffDiagnostics(
                                    this@MainActivity,
                                    prefs,
                                    ProjCastPowerService.isReady()
                                )
                            )
                            val ip = collected.network.ipv4Address ?: "<no-lan-ip>"
                            val qrPayload = "projcast://pair?ip=$ip&port=8443&code=$pin&fp=${tls.spkiSha256Hex}"
                            val bitmaps = if (ip != "<no-lan-ip>") {
                                Triple(
                                    if (lastQrUrl != qrPayload) QrCodeGenerator.generate(qrPayload, 260) else null,
                                    if (lastOnboardingQrPayload != qrPayload) QrCodeGenerator.generate(qrPayload, 480) else null,
                                    if (lastFocusQrPayload != qrPayload) QrCodeGenerator.generate(qrPayload, 640) else null
                                )
                            } else {
                                null
                            }
                            collected to (qrPayload to bitmaps)
                        }
                        applyDiagnostics(diag, lounge, pin, tls.shortFingerprint, qrBitmaps.first, qrBitmaps.second)
                        delay(250L)
                    }
                }
                launch {
                    var lastPinShown: String? = null
                    var lastOtaSecShown: Long = -1L
                    while (true) {
                        val isIdle = playbackManager.state.value.status == PlaybackState.STATUS_IDLE
                        if (isIdle) {
                            val pin = runtime.diagServer.currentPairingPin()
                            runtime.diagServer.refreshOtaUiState()
                            val otaSec = runtime.diagServer.otaGate.remainingSeconds()
                            if (pin != lastPinShown || otaSec != lastOtaSecShown) {
                                lastPinShown = pin
                                lastOtaSecShown = otaSec
                                diagRefreshSignal.tryEmit(Unit)
                            }
                        }
                        val tickMs = if (runtime.diagServer.otaGate.isArmed()) 1_000L else 15_000L
                        delay(tickMs)
                    }
                }
                launch {
                    runtime.ssdpResponder.stats.collect {
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    runtime.loungeClient.status.collect {
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    runtime.networkMonitor.currentIpv4.collect {
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    runtime.diagServer.pairingPinFlow.collect {
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    runtime.diagServer.otaArmedState.collect {
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    prefs.pairedClientCount.collect { count ->
                        updateStandbyMode(count > 0)
                        diagRefreshSignal.tryEmit(Unit)
                    }
                }
                launch {
                    playbackManager.state.collect { state ->
                        renderPlaybackState(state)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        playbackManager.attachPlayerView(binding.playerView)
        val isIdle = playbackManager.state.value.status == PlaybackState.STATUS_IDLE
        runtime.diagServer.setStandbyPairingVisible(isIdle)
        diagRefreshSignal.tryEmit(Unit)
    }

    override fun onStop() {
        runtime.diagServer.setStandbyPairingVisible(false)
        playbackManager.attachPlayerView(null)
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val currentState = playbackManager.state.value
        if ((currentState.autoOffRemainingSeconds > 0 || currentState.autoOffPoweringOff) &&
            keyCode == KeyEvent.KEYCODE_BACK
        ) {
            playbackManager.cancelAutoOff()
            return true
        }
        val status = currentState.status
        if (status == PlaybackState.STATUS_IDLE && isQrFocusOpen && keyCode == KeyEvent.KEYCODE_BACK) {
            closeQrFocus()
            return true
        }
        if (currentState.autoOffRemainingSeconds == 0 &&
            !currentState.autoOffPoweringOff &&
            status != PlaybackState.STATUS_IDLE
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    playbackManager.togglePlayPause()
                    showOsdTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    playbackManager.seekBy(-10_000L)
                    showOsdTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    playbackManager.seekBy(10_000L)
                    showOsdTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    showOsdTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    playbackManager.stop()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun renderPlaybackState(state: PlaybackState) {
        updateAutoOffButton(state)

        val autoOffSummaryKey = "${state.autoOffEnabled}|${state.autoOffGraceSeconds}|" +
            "${state.autoOffReady}|${state.autoOffPoweringOff}|${state.autoOffError}"
        if (autoOffSummaryKey != lastAutoOffSummaryKey) {
            lastAutoOffSummaryKey = autoOffSummaryKey
            diagRefreshSignal.tryEmit(Unit)
        }

        val autoOffErr = state.autoOffError
        if (!autoOffErr.isNullOrBlank()) {
            if (autoOffErr != lastShownAutoOffError) {
                lastShownAutoOffError = autoOffErr
                Toast.makeText(this, autoOffErr, Toast.LENGTH_LONG).show()
            }
        } else {
            lastShownAutoOffError = null
        }

        val showAutoOffOverlay = state.autoOffRemainingSeconds > 0 || state.autoOffPoweringOff
        binding.layoutAutoOffOverlay.visibility = if (showAutoOffOverlay) View.VISIBLE else View.GONE
        if (showAutoOffOverlay) {
            binding.tvAutoOffReason.text = state.autoOffReason
                ?: if (state.autoOffPoweringOff) PlaybackAutoOffController.POWERING_OFF_MESSAGE else "Stream ended"
            binding.tvAutoOffCountdown.text =
                if (state.autoOffRemainingSeconds > 0) "${state.autoOffRemainingSeconds}s" else "..."
            binding.pbAutoOffProgress.max = state.autoOffTotalSeconds.coerceAtLeast(1)
            binding.pbAutoOffProgress.progress =
                if (state.autoOffRemainingSeconds > 0) state.autoOffRemainingSeconds else 0
            binding.btnPowerOffNow.isEnabled = !state.autoOffPoweringOff
            if (!isAutoOffOverlayVisible) {
                isAutoOffOverlayVisible = true
                binding.btnCancelAutoOff.requestFocus()
            }
        } else if (isAutoOffOverlayVisible) {
            isAutoOffOverlayVisible = false
        }

        val isIdle = state.status == PlaybackState.STATUS_IDLE
        val isVisible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        runtime.diagServer.setStandbyPairingVisible(isVisible && isIdle)
        binding.layoutStandby.visibility = if (isIdle) View.VISIBLE else View.GONE
        binding.layoutPlayer.visibility = if (isIdle) View.GONE else View.VISIBLE

        if (isIdle) {
            lastRenderedStatus = state.status
            osdHideJob?.cancel()
            if (showAutoOffOverlay) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (!isQrFocusOpen) {
                    if (prefs.pairedClientCount.value > 0) {
                        binding.btnRefresh.requestFocus()
                    } else {
                        binding.btnOnboardingFocusQr.requestFocus()
                    }
                }
            }
            return
        }

        closeQrFocus()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.tvOsdTitle.text = state.title.ifBlank { "ProjCast" }
        val meta = buildString {
            if (state.isLive) append("LIVE · ")
            append(state.status)
            if (state.subtitle.isNotBlank()) append(" · ${state.subtitle}")
            append(" · ${state.maxHeight}p cap")
            state.error?.let { append("\nERROR: $it") }
        }
        binding.tvOsdMeta.text = meta

        if (state.status != lastRenderedStatus) {
            osdHideJob?.cancel()
            binding.layoutOsd.visibility = if (state.status == PlaybackState.STATUS_PLAYING) {
                View.GONE
            } else {
                View.VISIBLE
            }
            lastRenderedStatus = state.status
        }
    }

    private fun showOsdTemporarily() {
        binding.layoutOsd.visibility = View.VISIBLE
        osdHideJob?.cancel()
        osdHideJob = lifecycleScope.launch {
            delay(3000L)
            if (playbackManager.state.value.status == PlaybackState.STATUS_PLAYING) {
                binding.layoutOsd.visibility = View.GONE
            }
        }
    }

    private fun updateQualityButton() {
        binding.btnQualityToggle.text = "Cap: ${prefs.maxHeight}p"
    }

    private fun updateDialButton() {
        val label = if (prefs.dialEnabled) "DIAL: ON" else "DIAL: OFF"
        binding.btnDialToggle.text = label
        binding.btnOnboardingDialToggle.text = label
    }

    private fun updateAutoOffButton(state: PlaybackState) {
        binding.btnAutoOffToggle.text = when {
            !state.autoOffReady -> "Auto-Off: Setup"
            state.autoOffEnabled -> "Auto-Off: ${state.autoOffGraceSeconds}s"
            else -> "Auto-Off: OFF"
        }
    }

    private fun updateStandbyMode(isPaired: Boolean) {
        if (lastPairedState == isPaired) return
        lastPairedState = isPaired
        binding.layoutOnboarding.visibility = if (isPaired) View.GONE else View.VISIBLE
        binding.layoutPairedStatus.visibility = if (isPaired) View.VISIBLE else View.GONE
        if (isPaired) {
            closeQrFocus()
            binding.btnRefresh.requestFocus()
        } else if (!isQrFocusOpen) {
            binding.btnOnboardingFocusQr.requestFocus()
        }
    }

    private fun openQrFocus() {
        isQrFocusOpen = true
        binding.layoutQrFocusOverlay.visibility = View.VISIBLE
        binding.btnCloseFocusQr.requestFocus()
    }

    private fun closeQrFocus() {
        if (!isQrFocusOpen) return
        isQrFocusOpen = false
        binding.layoutQrFocusOverlay.visibility = View.GONE
        if (prefs.pairedClientCount.value > 0) {
            binding.btnFocusQr.requestFocus()
        } else {
            binding.btnOnboardingFocusQr.requestFocus()
        }
    }

    private fun setCheckUpdateButtonsState(enabled: Boolean, label: String) {
        binding.btnCheckUpdate.isEnabled = enabled
        binding.btnCheckUpdate.text = label
        binding.btnOnboardingCheckUpdate.isEnabled = enabled
        binding.btnOnboardingCheckUpdate.text = label
    }

    private fun triggerUpdateCheck() {
        if (updateCheckRunning) return
        lifecycleScope.launch {
            updateCheckRunning = true
            setCheckUpdateButtonsState(false, "Checking...")
            try {
                when (val res = GitHubReleaseUpdater.checkLatestRelease(this@MainActivity, playbackManager.httpClient)) {
                    is UpdateCheckResult.UpToDate -> {
                        Toast.makeText(
                            this@MainActivity,
                            "Already up to date (${res.currentVersion})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is UpdateCheckResult.Error -> {
                        Toast.makeText(
                            this@MainActivity,
                            "Update check failed: ${res.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is UpdateCheckResult.UpdateAvailable -> {
                        if (!packageManager.canRequestPackageInstalls()) {
                            OtaUpdater.openUnknownAppSourcesSettings(this@MainActivity)
                            Toast.makeText(
                                this@MainActivity,
                                "Update ${res.latestTag} found — enable Install Unknown Apps then tap Check Update again",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            setCheckUpdateButtonsState(false, "Downloading...")
                            val dl = GitHubReleaseUpdater.downloadAndVerifyUpdate(
                                this@MainActivity,
                                playbackManager.httpClient,
                                res
                            )
                            if (dl.success && dl.file != null) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Installing ${res.latestTag}...",
                                    Toast.LENGTH_LONG
                                ).show()
                                OtaUpdater.triggerInstall(this@MainActivity, dl.file)
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Update failed: ${dl.error ?: "Unknown error"}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            } finally {
                updateCheckRunning = false
                setCheckUpdateButtonsState(true, "Check Update")
            }
        }
    }

    private fun applyDiagnostics(
        diag: DeviceDiagnostics,
        loungeStatus: LoungeStatus,
        pin: String,
        shortFingerprint: String,
        qrPayload: String,
        qrBitmaps: Triple<Bitmap?, Bitmap?, Bitmap?>?
    ) {
        val ip = diag.network.ipv4Address ?: "<no-lan-ip>"
        val baseUrl = "https://$ip:8443"
        val (appVer, appCode) = getAppVersionPair()

        // Onboarding views
        binding.tvOnboardingCode.text = pin
        val ytSummary = when {
            !prefs.dialEnabled -> "DIAL Disabled"
            loungeStatus.connected && !loungeStatus.pairingCode.isNullOrBlank() ->
                "Ready (TV Code: ${loungeStatus.pairingCode})"
            loungeStatus.connected -> "Ready"
            else -> "Connecting..."
        }
        binding.tvOnboardingDetails.text = buildString {
            appendLine("IPv4    : $ip")
            appendLine("SPKI    : $shortFingerprint")
            appendLine("YouTube : $ytSummary")
            append("Version : v$appVer (code $appCode)")
        }
        binding.tvOnboardingVersionLabel.text = "v$appVer ($appCode)"

        // Paired status views
        binding.tvEndpointUrl.text = "Open $baseUrl  |  Code: $pin  |  SPKI: $shortFingerprint"
        binding.tvSystemSummary.text = formatSystemSummary(diag, loungeStatus)
        binding.tvCodecSummary.text = formatCodecSummary(diag)

        // QR Focus overlay views
        binding.tvFocusCode.text = pin
        binding.tvFocusMeta.text = "IPv4 : $ip\nSPKI : $shortFingerprint"

        if (qrBitmaps != null) {
            qrBitmaps.first?.let {
                lastQrUrl = qrPayload
                binding.ivQrCode.setImageBitmap(it)
            }
            qrBitmaps.second?.let {
                lastOnboardingQrPayload = qrPayload
                binding.ivOnboardingQr.setImageBitmap(it)
            }
            qrBitmaps.third?.let {
                lastFocusQrPayload = qrPayload
                binding.ivFocusQr.setImageBitmap(it)
            }
        }
    }

    private fun formatSystemSummary(diag: DeviceDiagnostics, lounge: LoungeStatus): String {
        val pkgLines = diag.packages.joinToString("\n") { pkg ->
            val mark = if (pkg.installed) "[OK] ${pkg.versionName ?: "installed"}" else "[--]"
            "  $mark ${pkg.packageName}"
        }
        val ifaceLines = if (diag.network.interfaceSummary.isEmpty()) {
            "  (none)"
        } else {
            diag.network.interfaceSummary.joinToString("\n") { "  $it" }
        }
        val otaRemaining = runtime.diagServer.otaGate.remainingSeconds()
        val otaCode = runtime.diagServer.otaGate.currentCode()
        val tls = runtime.diagServer.currentTlsBundle()
        val (appVer, appCode) = getAppVersionPair()

        return buildString {
            appendLine("=== DEVICE & RAM ===")
            appendLine("App    : v$appVer (code $appCode)")
            appendLine("Device : ${diag.manufacturer} ${diag.model}")
            appendLine("OS     : Android ${diag.androidRelease} (SDK ${diag.sdkInt})")
            appendLine("ABIs   : ${diag.abis.joinToString(", ")}")
            appendLine(
                "RAM    : ${diag.memory.availableMb} MB free / ${diag.memory.totalMb} MB total " +
                    "(lowMem=${diag.memory.isLowMemory})"
            )
            appendLine("TLS    : ${tls.shortFingerprint}")
            appendLine("Paired : ${prefs.pairedClientCount.value} device(s)")
            val powerStatus = if (ProjCastPowerService.isReady()) "READY" else "SETUP NEEDED (Accessibility)"
            val autoOffSummary = if (prefs.autoOffEnabled) "ON (${prefs.autoOffGraceSeconds}s)" else "OFF"
            appendLine("Power  : $powerStatus · Auto-Off: $autoOffSummary")
            playbackManager.state.value.autoOffError?.takeIf { it.isNotBlank() }?.let { err ->
                appendLine("AutoOffErr: $err")
            }
            diag.autoOff?.lastProcessExit?.let { exitInfo ->
                appendLine("LastExit: $exitInfo")
            }
            val recent = diag.autoOff?.recentEvents.orEmpty().takeLast(3)
            if (recent.isNotEmpty()) {
                appendLine("AutoOffLog:")
                for (ev in recent) {
                    appendLine("  $ev")
                }
            }
            appendLine("OTA OK : ${diag.canInstallUpdates} (armed=${if (otaRemaining > 0) "${otaRemaining}s" else "no"})")
            if (otaRemaining > 0 && otaCode != null) {
                appendLine("OTA Code: $otaCode")
                appendLine("SPKI Pin: ${tls.spkiSha256Base64}")
            }
            appendLine()
            appendLine("=== YOUTUBE CAST (DIAL + LOUNGE) ===")
            appendLine("DIAL   : ${if (prefs.dialEnabled) "ENABLED (:8080)" else "DISABLED"}")
            appendLine("Lounge : ${if (lounge.connected) "CONNECTED" else "CONNECTING"} (clients=${lounge.connectedClients})")
            lounge.pairingCode?.let { appendLine("TV Code: $it") }
            lounge.lastError?.let { appendLine("YT Err : $it") }
            appendLine()
            appendLine("=== NETWORK & SSDP ===")
            appendLine(ifaceLines)
            appendLine(
                "SSDP Bound : ${diag.ssdp.socketBound} (pkts=${diag.ssdp.totalPackets}, " +
                    "dial=${diag.ssdp.dialSearchCount}, replies=${diag.ssdp.responsesSent}, rebinds=${diag.ssdp.rebindCount})"
            )
            diag.ssdp.error?.let { appendLine("SSDP Error : $it") }
            appendLine()
            appendLine("=== CAST PACKAGES ===")
            append(pkgLines)
        }
    }

    private fun getAppVersionPair(): Pair<String, Long> {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        }.getOrNull()
        val appVer = pkgInfo?.versionName ?: "?"
        val appCode = pkgInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
        return appVer to appCode
    }

    private fun formatCodecSummary(diag: DeviceDiagnostics): String {
        return buildString {
            appendLine("=== HARDWARE VIDEO DECODERS (${diag.hardwareVideoDecoders.size}) ===")
            for (c in diag.hardwareVideoDecoders) {
                appendLine("${c.mimeType} -> ${c.name} (${c.maxWidth}x${c.maxHeight}@${c.maxFps})")
            }
        }
    }

    private fun launchSettingsIntent(primaryAction: String, fallbackAction: String, errorMsg: String) {
        try {
            startActivity(Intent(primaryAction))
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(fallbackAction)) }
            Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            runCatching { startActivity(Intent(fallbackAction)) }
            Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
        }
    }
}
