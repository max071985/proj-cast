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

    companion object {
        private const val KEY_PROJECTOR_IP = "projector_ip"
    }
}
