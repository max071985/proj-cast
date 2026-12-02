package com.projcast.tv.service

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.projcast.tv.diag.ParityDiagServer
import com.projcast.tv.discovery.SsdpDialResponder
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.player.PlaybackManager
import com.projcast.tv.ui.MainActivity
import com.projcast.tv.youtube.LoungeSessionClient

class ProjCastRuntime private constructor(context: Context) {

    private val appContext = context.applicationContext

    val prefs = AppPrefs(appContext)
    val playbackManager = PlaybackManager(appContext, prefs)
    val ssdpResponder = SsdpDialResponder(
        context = appContext,
        deviceUuidProvider = { prefs.deviceUuid },
        httpPort = 8080
    )
    val loungeClient = LoungeSessionClient(
        prefs = prefs,
        playbackManager = playbackManager,
        onWakePlayerUi = ::wakePlayerUi
    )
    val diagServer = ParityDiagServer(
        context = appContext,
        playbackManager = playbackManager,
        ssdpResponder = ssdpResponder,
        loungeClient = loungeClient,
        onWakePlayerUi = ::wakePlayerUi,
        onUpdateReceived = {
            Toast.makeText(
                appContext,
                "Update received — launching installer...",
                Toast.LENGTH_LONG
            ).show()
        }
    )
    val networkMonitor = NetworkMonitor(appContext) { newIp ->
        if (!newIp.isNullOrBlank()) {
            ssdpResponder.rebind()
            loungeClient.reconnectNow()
        }
    }

    @Volatile
    private var started = false

    @Synchronized
    fun ensureStarted() {
        if (started) return
        started = true
        networkMonitor.start()
        ssdpResponder.start()
        loungeClient.start()
        diagServer.start()
    }

    fun resetPairing() {
        prefs.resetPairingIdentity()
        diagServer.rotatePairingPin()
        loungeClient.resetAndReconnect()
        ssdpResponder.rebind()
    }

    fun wakePlayerUi() {
        val wakeIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        appContext.startActivity(wakeIntent)
    }

    companion object {
        @Volatile
        private var instance: ProjCastRuntime? = null

        fun get(context: Context): ProjCastRuntime {
            return instance ?: synchronized(this) {
                instance ?: ProjCastRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
