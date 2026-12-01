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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.projcast.tv.databinding.ActivityMainBinding
import com.projcast.tv.diag.DeviceDiagnostics
import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.OtaUpdater
import com.projcast.tv.diag.ParityDiagServer
import com.projcast.tv.diag.SsdpStats
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.player.PlaybackState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var playbackManager: PlaybackManager
    private lateinit var diagServer: ParityDiagServer

    private var lastQrUrl: String? = null
    private var osdHideJob: Job? = null
    private var lastRenderedStatus: String = PlaybackState.STATUS_IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        playbackManager = PlaybackManager(this, prefs)
        playbackManager.attachPlayerView(binding.playerView)

        diagServer = ParityDiagServer(
            context = this,
            playbackManager = playbackManager,
            onWakePlayerUi = {
                val wakeIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(wakeIntent)
            },
            onUpdateReceived = {
                Toast.makeText(this, "Update received — launching installer...", Toast.LENGTH_LONG).show()
            }
        )
        diagServer.start()

        binding.btnQualityToggle.setOnClickListener {
            val next = if (prefs.maxHeight <= 720) 1080 else 720
            playbackManager.setMaxHeight(next)
            updateQualityButton()
        }
        updateQualityButton()

        binding.btnAllowUpdates.setOnClickListener {
            if (!OtaUpdater.openUnknownAppSourcesSettings(this)) {
                Toast.makeText(this, "Could not open Install Unknown Apps settings", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnDevOptions.setOnClickListener {
            launchSettingsIntent(
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                Settings.ACTION_SETTINGS,
                "Developer Options blocked by OEM"
            )
        }

        binding.btnRefresh.setOnClickListener {
            renderDiagnostics(diagServer.ssdpStats.value)
        }

        binding.btnRefresh.requestFocus()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    diagServer.ssdpStats.collect { stats ->
                        renderDiagnostics(stats)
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

    override fun onDestroy() {
        playbackManager.attachPlayerView(null)
        diagServer.stop()
        playbackManager.shutdown()
        super.onDestroy()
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

    private fun renderDiagnostics(ssdpStats: SsdpStats) {
        val diag = HardwareProbe.collect(this, ssdpStats)
        val ip = diag.network.ipv4Address ?: "<no-lan-ip>"
        val url = "http://$ip:8080"
        binding.tvEndpointUrl.text = "Scan QR or open on Pixel/PC: $url"

        if (ip != "<no-lan-ip>" && lastQrUrl != url) {
            lastQrUrl = url
            binding.ivQrCode.setImageBitmap(QrCodeGenerator.generate(url, 260))
        }

        binding.tvSystemSummary.text = formatSystemSummary(diag)
        binding.tvCodecSummary.text = formatCodecSummary(diag)
    }

    private fun formatSystemSummary(diag: DeviceDiagnostics): String {
        val pkgLines = diag.packages.joinToString("\n") { pkg ->
            val mark = if (pkg.installed) "[OK] ${pkg.versionName ?: "installed"}" else "[--]"
            "  $mark ${pkg.packageName}"
        }
        val ifaceLines = if (diag.network.interfaceSummary.isEmpty()) {
            "  (none)"
        } else {
            diag.network.interfaceSummary.joinToString("\n") { "  $it" }
        }

        return buildString {
            appendLine("=== DEVICE & RAM ===")
            appendLine("Device : ${diag.manufacturer} ${diag.model}")
            appendLine("OS     : Android ${diag.androidRelease} (SDK ${diag.sdkInt})")
            appendLine("ABIs   : ${diag.abis.joinToString(", ")}")
            appendLine(
                "RAM    : ${diag.memory.availableMb} MB free / ${diag.memory.totalMb} MB total " +
                    "(lowMem=${diag.memory.isLowMemory})"
            )
            appendLine("OTA OK : ${diag.canInstallUpdates}")
            appendLine()
            appendLine("=== NETWORK & SSDP ===")
            appendLine(ifaceLines)
            appendLine("SSDP Bound : ${diag.ssdp.socketBound} (pkts=${diag.ssdp.totalPackets}, dial=${diag.ssdp.dialSearchCount})")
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
