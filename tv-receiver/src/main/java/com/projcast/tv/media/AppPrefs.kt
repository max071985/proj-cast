package com.projcast.tv.media

import android.content.Context

class AppPrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "projcast_prefs",
        Context.MODE_PRIVATE
    )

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
        const val DEFAULT_TWITCH_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        const val DEFAULT_TWITCH_SHA256 =
            "0828119ded1c13477966434e15800ff57ddacf13ba1911c129dc2200705b0712"

        private const val KEY_MAX_HEIGHT = "max_height"
        private const val KEY_TWITCH_CLIENT_ID = "twitch_client_id"
        private const val KEY_TWITCH_SHA256 = "twitch_sha256"
        private const val KEY_FAVORITES = "favorite_channels"
    }
}
