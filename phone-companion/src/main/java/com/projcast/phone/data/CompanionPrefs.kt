package com.projcast.phone.data

import android.content.Context

class CompanionPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "projcast_phone_prefs",
        Context.MODE_PRIVATE
    )

    var projectorIp: String?
        get() = prefs.getString(KEY_PROJECTOR_IP, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_PROJECTOR_IP).apply()
            } else {
                prefs.edit().putString(KEY_PROJECTOR_IP, value.trim()).apply()
            }
        }

    var authToken: String?
        get() = prefs.getString(KEY_AUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_AUTH_TOKEN).apply()
            } else {
                prefs.edit().putString(KEY_AUTH_TOKEN, value.trim()).apply()
            }
        }

    var projectorUuid: String?
        get() = prefs.getString(KEY_PROJECTOR_UUID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_PROJECTOR_UUID).apply()
            } else {
                prefs.edit().putString(KEY_PROJECTOR_UUID, value.trim()).apply()
            }
        }

    companion object {
        private const val KEY_PROJECTOR_IP = "projector_ip"
        private const val KEY_AUTH_TOKEN = "auth_token"
        private const val KEY_PROJECTOR_UUID = "projector_uuid"
    }
}
