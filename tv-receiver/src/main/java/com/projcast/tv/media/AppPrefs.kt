package com.projcast.tv.media

import android.content.Context
import com.projcast.tv.diag.ServerSecurity
import java.util.UUID

class AppPrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "projcast_prefs",
        Context.MODE_PRIVATE
    )

    val deviceUuid: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_UUID, null)?.takeIf { it.isNotBlank() }
            if (existing != null) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_UUID, generated).apply()
            return generated
        }

    val authToken: String
        get() {
            val existing = prefs.getString(KEY_AUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
            if (existing != null) return existing
            val generated = ServerSecurity.generateAuthToken()
            prefs.edit().putString(KEY_AUTH_TOKEN, generated).apply()
            return generated
        }

    fun rotateAuthToken(): String {
        val next = ServerSecurity.generateAuthToken()
        prefs.edit().putString(KEY_AUTH_TOKEN, next).apply()
        return next
    }

    fun resetPairingIdentity(): String {
        val nextUuid = UUID.randomUUID().toString()
        val nextToken = ServerSecurity.generateAuthToken()
        prefs.edit()
            .putString(KEY_DEVICE_UUID, nextUuid)
            .remove(KEY_LOUNGE_SCREEN_ID)
            .putString(KEY_AUTH_TOKEN, nextToken)
            .apply()
        return nextToken
    }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_DEVICE_NAME
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value.trim().ifBlank { DEFAULT_DEVICE_NAME }).apply()
        }

    var loungeScreenId: String?
        get() = prefs.getString(KEY_LOUNGE_SCREEN_ID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_LOUNGE_SCREEN_ID).apply()
            } else {
                prefs.edit().putString(KEY_LOUNGE_SCREEN_ID, value.trim()).apply()
            }
        }

    var maxHeight: Int
        get() = prefs.getInt(KEY_MAX_HEIGHT, 1080)
        set(value) {
            val clamped = if (value <= 720) 720 else 1080
            prefs.edit().putInt(KEY_MAX_HEIGHT, clamped).apply()
        }

    var twitchClientId: String
        get() = prefs.getString(KEY_TWITCH_CLIENT_ID, DEFAULT_TWITCH_CLIENT_ID)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_TWITCH_CLIENT_ID
        set(value) {
            prefs.edit().putString(KEY_TWITCH_CLIENT_ID, value.trim()).apply()
        }

    var twitchSha256Hash: String
        get() = prefs.getString(KEY_TWITCH_SHA256, DEFAULT_TWITCH_SHA256)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_TWITCH_SHA256
        set(value) {
            prefs.edit().putString(KEY_TWITCH_SHA256, value.trim()).apply()
        }

    fun getFavoriteChannels(): List<String> {
        val raw = prefs.getString(KEY_FAVORITES, "") ?: ""
        return raw.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun addFavoriteChannel(channel: String): List<String> {
        val clean = channel.trim().lowercase().removePrefix("@")
        if (clean.isBlank()) return getFavoriteChannels()
        val updated = (getFavoriteChannels() + clean).distinct()
        saveFavorites(updated)
        return updated
    }

    fun removeFavoriteChannel(channel: String): List<String> {
        val clean = channel.trim().lowercase().removePrefix("@")
        val updated = getFavoriteChannels().filterNot { it == clean }
        saveFavorites(updated)
        return updated
    }

    private fun saveFavorites(list: List<String>) {
        prefs.edit().putString(KEY_FAVORITES, list.joinToString(",")).apply()
    }

    companion object {
        const val DEFAULT_DEVICE_NAME = "ProjCast Projector"
        const val DEFAULT_TWITCH_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        const val DEFAULT_TWITCH_SHA256 =
            "0828119ded1c13477966434e15800ff57ddacf13ba1911c129dc2200705b0712"

        private const val KEY_DEVICE_UUID = "device_uuid"
        private const val KEY_AUTH_TOKEN = "auth_token"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_LOUNGE_SCREEN_ID = "lounge_screen_id"
        private const val KEY_MAX_HEIGHT = "max_height"
        private const val KEY_TWITCH_CLIENT_ID = "twitch_client_id"
        private const val KEY_TWITCH_SHA256 = "twitch_sha256"
        private const val KEY_FAVORITES = "favorite_channels"
    }
}
