package com.projcast.tv.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.projcast.tv.databinding.ActivityMainBinding
import com.projcast.tv.diag.DeviceDiagnostics
import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.OtaUpdater
import com.projcast.tv.diag.SsdpStats
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import com.projcast.tv.service.DiscoveryForegroundService
import com.projcast.tv.service.ProjCastRuntime
import com.projcast.tv.youtube.LoungeStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var runtime: ProjCastRuntime
    private lateinit var prefs: AppPrefs
    private lateinit var playbackManager: PlaybackManager

    private var lastQrUrl: String? = null
    private var osdHideJob: Job? = null
    private var lastRenderedStatus: String = PlaybackState.STATUS_IDLE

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

        binding.btnQualityToggle.setOnClickListener {
            val next = if (prefs.maxHeight <= 720) 1080 else 720
            playbackManager.setMaxHeight(next)
            updateQualityButton()
        }
        updateQualityButton()

        binding.btnAllowUpdates.setOnClickListener {
            runtime.diagServer.armOtaWindow()
            Toast.makeText(this, "OTA window open for 5 min", Toast.LENGTH_LONG).show()
            if (!packageManager.canRequestPackageInstalls()) {
                if (!OtaUpdater.openUnknownAppSourcesSettings(this)) {
                    Toast.makeText(this, "Could not open Install Unknown Apps settings", Toast.LENGTH_LONG).show()
                }
            }
            renderDiagnostics(runtime.ssdpResponder.stats.value, runtime.loungeClient.status.value)
        }

        binding.btnDevOptions.setOnClickListener {
            launchSettingsIntent(
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                Settings.ACTION_SETTINGS,
                "Developer Options blocked by OEM"
            )
        }

        binding.btnRefresh.setOnClickListener {
            renderDiagnostics(runtime.ssdpResponder.stats.value, runtime.loungeClient.status.value)
        }

        binding.btnResetPairing.setOnClickListener {
            runtime.resetPairing()
            lastQrUrl = null
            renderDiagnostics(runtime.ssdpResponder.stats.value, runtime.loungeClient.status.value)
            Toast.makeText(this, "Pairing token & Cast identity reset", Toast.LENGTH_LONG).show()
        }

        binding.btnRefresh.requestFocus()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    runtime.ssdpResponder.stats.collect { stats ->
                        renderDiagnostics(stats, runtime.loungeClient.status.value)
                    }
                }
                launch {
                    runtime.loungeClient.status.collect { lounge ->
                        renderDiagnostics(runtime.ssdpResponder.stats.value, lounge)
                    }
                }
                launch {
                    runtime.networkMonitor.currentIpv4.collect {
                        renderDiagnostics(runtime.ssdpResponder.stats.value, runtime.loungeClient.status.value)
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
    }

    override fun onStop() {
        playbackManager.attachPlayerView(null)
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val status = playbackManager.state.value.status
        if (status != PlaybackState.STATUS_IDLE) {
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
        val isIdle = state.status == PlaybackState.STATUS_IDLE
        binding.layoutStandby.visibility = if (isIdle) View.VISIBLE else View.GONE
        binding.layoutPlayer.visibility = if (isIdle) View.GONE else View.VISIBLE

        if (isIdle) {
            lastRenderedStatus = state.status
            osdHideJob?.cancel()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            binding.btnRefresh.requestFocus()
            return
        }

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

    private fun renderDiagnostics(ssdpStats: SsdpStats, loungeStatus: LoungeStatus) {
        val diag = HardwareProbe.collect(this, ssdpStats, loungeStatus.toPublic())
        val ip = diag.network.ipv4Address ?: "<no-lan-ip>"
        val baseUrl = "http://$ip:8080"
        val qrUrl = "$baseUrl/#token=${prefs.authToken}"
        binding.tvEndpointUrl.text = "Scan QR or open $baseUrl  |  PIN: ${runtime.diagServer.pairingPin}"

        if (ip != "<no-lan-ip>" && lastQrUrl != qrUrl) {
            lastQrUrl = qrUrl
            binding.ivQrCode.setImageBitmap(QrCodeGenerator.generate(qrUrl, 260))
        }

        binding.tvSystemSummary.text = formatSystemSummary(diag, loungeStatus)
        binding.tvCodecSummary.text = formatCodecSummary(diag)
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

        return buildString {
            appendLine("=== DEVICE & RAM ===")
            appendLine("Device : ${diag.manufacturer} ${diag.model}")
            appendLine("OS     : Android ${diag.androidRelease} (SDK ${diag.sdkInt})")
            appendLine("ABIs   : ${diag.abis.joinToString(", ")}")
            appendLine(
                "RAM    : ${diag.memory.availableMb} MB free / ${diag.memory.totalMb} MB total " +
                    "(lowMem=${diag.memory.isLowMemory})"
            )
            appendLine("OTA OK : ${diag.canInstallUpdates} (armed=${if (otaRemaining > 0) "${otaRemaining}s" else "no"})")
            appendLine()
            appendLine("=== YOUTUBE CAST (DIAL + LOUNGE) ===")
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
