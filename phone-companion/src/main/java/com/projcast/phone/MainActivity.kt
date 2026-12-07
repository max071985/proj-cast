package com.projcast.phone

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.projcast.phone.data.PairingQrParser
import com.projcast.phone.data.ProjectorClient
import com.projcast.phone.data.ShareTextExtractor
import com.projcast.phone.ui.CompanionScreen
import com.projcast.phone.ui.ProjCastPhoneTheme

class MainActivity : ComponentActivity() {

    private lateinit var client: ProjectorClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        client = ProjectorClient(this)
        client.discoverAndConnect()
        handleIncomingIntent(intent)

        setContent {
            ProjCastPhoneTheme {
                CompanionScreen(client = client)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (client.adjustVolumeBy(+5)) return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (client.adjustVolumeBy(-5)) return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        client.close()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                intent.removeExtra(Intent.EXTRA_TEXT)
                intent.action = null
                val target = ShareTextExtractor.extractCastTarget(sharedText) ?: return
                client.stageSharedTarget(target)
            }
            Intent.ACTION_VIEW -> {
                val dataString = intent.dataString
                intent.data = null
                intent.action = null
                val payload = PairingQrParser.parse(dataString) ?: return
                client.stageExternalPairPayload(payload)
            }
        }
    }
}
