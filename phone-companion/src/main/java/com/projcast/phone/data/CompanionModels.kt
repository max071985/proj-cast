package com.projcast.phone.data

import kotlinx.serialization.Serializable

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
    val autoOffGraceSeconds: Int = 60,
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

@Serializable
data class PlayRequest(
    val url: String
)

@Serializable
data class ControlRequest(
    val action: String,
    val value: Long? = null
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

@Serializable
data class HealthResponse(
    val service: String = "",
    val deviceUuid: String = "",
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
    val nonce: String,
    val clientNonce: String,
    val proof: String
)

@Serializable
data class PairResponse(
    val token: String,
    val deviceUuid: String,
    val certFingerprint: String = ""
)

enum class ConnectionStatus {
    SEARCHING,
    CONNECTED,
    OFFLINE
}
