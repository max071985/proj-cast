package com.projcast.tv.youtube

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class LoungeStatus(
    val connected: Boolean = false,
    val screenId: String? = null,
    val loungeToken: String? = null,
    val pairingCode: String? = null,
    val connectedClients: Int = 0,
    val lastEvent: String? = null,
    val lastDialPost: String? = null,
    val lastError: String? = null
)

data class LoungeEvent(
    val aid: Long,
    val type: String,
    val payload: JsonElement? = null
)
