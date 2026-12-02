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
        get() = SecretStore.getSecret(prefs, KEY_AUTH_TOKEN)
        set(value) {
            SecretStore.putSecret(prefs, KEY_AUTH_TOKEN, value?.trim())
        }

    var projectorUuid: String?
        get() = SecretStore.getSecret(prefs, KEY_PROJECTOR_UUID)
        set(value) {
            SecretStore.putSecret(prefs, KEY_PROJECTOR_UUID, value?.trim())
        }

    var certFingerprint: String?
        get() = SecretStore.getSecret(prefs, KEY_CERT_FINGERPRINT)
        set(value) {
            SecretStore.putSecret(prefs, KEY_CERT_FINGERPRINT, value?.trim()?.lowercase())
        }

    companion object {
        private const val KEY_PROJECTOR_IP = "projector_ip"
        private const val KEY_AUTH_TOKEN = "auth_token"
        private const val KEY_PROJECTOR_UUID = "projector_uuid"
        private const val KEY_CERT_FINGERPRINT = "cert_fingerprint"
    }
}
