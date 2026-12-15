package com.projcast.tv.media

import android.annotation.SuppressLint
import android.content.Context
import com.projcast.tv.diag.ServerSecurity
import com.projcast.tv.player.ActiveSessionMarker
import com.projcast.tv.player.AutoOffLogEntry
import com.projcast.tv.player.PendingTeardownMarker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class SessionRecord(
    val tokenHash: String,
    val createdAtMs: Long,
    val lastUsedAtMs: Long = createdAtMs
)

class AppPrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "projcast_prefs",
        Context.MODE_PRIVATE
    )

    private val json = Json { ignoreUnknownKeys = true }
    private var cachedSessions: MutableList<SessionRecord>? = null
    private val _pairedClientCount = MutableStateFlow(0)
    val pairedClientCount: StateFlow<Int> = _pairedClientCount.asStateFlow()

    init {
        // Remove any legacy single static plaintext auth token
        if (prefs.contains(KEY_LEGACY_AUTH_TOKEN)) {
            prefs.edit().remove(KEY_LEGACY_AUTH_TOKEN).apply()
        }
        _pairedClientCount.value = loadSessions(System.currentTimeMillis()).size
    }

    val deviceUuid: String
        @Synchronized
        get() {
            val existing = prefs.getString(KEY_DEVICE_UUID, null)?.takeIf { it.isNotBlank() }
            if (existing != null) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_UUID, generated).apply()
            return generated
        }

    var dialEnabled: Boolean
        get() = prefs.getBoolean(KEY_DIAL_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_DIAL_ENABLED, value).apply()
        }

    var autoOffEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_OFF_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_OFF_ENABLED, value).apply()
        }

    var autoOffGraceSeconds: Int
        get() = normalizeAutoOffGraceSeconds(
            prefs.getInt(KEY_AUTO_OFF_GRACE_SECONDS, DEFAULT_AUTO_OFF_GRACE_SECONDS)
        )
        set(value) {
            prefs.edit().putInt(KEY_AUTO_OFF_GRACE_SECONDS, normalizeAutoOffGraceSeconds(value)).apply()
        }

    @Synchronized
    fun getOrCreateTlsKeystorePassword(): CharArray {
        val existing = SecretStore.getSecret(prefs, KEY_TLS_PASSWORD)
        if (!existing.isNullOrBlank()) {
            return existing.toCharArray()
        }
        val generated = ServerSecurity.generateAuthToken()
        SecretStore.putSecret(prefs, KEY_TLS_PASSWORD, generated)
        return generated.toCharArray()
    }

    @Synchronized
    fun addSessionToken(token: String) {
        val clean = token.trim()
        if (clean.isBlank()) return
        val now = System.currentTimeMillis()
        val hash = ServerSecurity.sha256Hex(clean)
        val current = loadSessions(now)
        current.removeAll { ServerSecurity.constantTimeEquals(it.tokenHash, hash) }
        current.add(SessionRecord(tokenHash = hash, createdAtMs = now, lastUsedAtMs = now))
        while (current.size > MAX_SESSION_TOKENS) {
            val lruIdx = current.indices.minByOrNull { current[it].lastUsedAtMs } ?: 0
            current.removeAt(lruIdx)
        }
        cachedSessions = current
        _pairedClientCount.value = current.size
        SecretStore.putSecret(prefs, KEY_SESSION_TOKENS, json.encodeToString(current))
    }

    @Synchronized
    fun isValidSessionToken(candidate: String?): Boolean {
        val clean = candidate?.trim()
        if (clean.isNullOrBlank()) return false
        val now = System.currentTimeMillis()
        val sessions = loadSessions(now)
        if (sessions.isEmpty()) return false
        val candidateHash = ServerSecurity.sha256Hex(clean)
        var matchedIdx = -1
        for (i in sessions.indices) {
            if (ServerSecurity.constantTimeEquals(candidateHash, sessions[i].tokenHash)) {
                matchedIdx = i
            }
        }
        if (matchedIdx >= 0) {
            sessions[matchedIdx] = sessions[matchedIdx].copy(lastUsedAtMs = now)
            return true
        }
        return false
    }

    @Synchronized
    fun clearSessionTokens() {
        cachedSessions = mutableListOf()
        _pairedClientCount.value = 0
        SecretStore.putSecret(prefs, KEY_SESSION_TOKENS, null)
    }

    private fun loadSessions(nowMs: Long): MutableList<SessionRecord> {
        val existing = cachedSessions
        if (existing != null) {
            val removed = existing.removeAll { nowMs - it.createdAtMs > SESSION_TTL_MS }
            if (removed) {
                SecretStore.putSecret(prefs, KEY_SESSION_TOKENS, json.encodeToString(existing))
            }
            _pairedClientCount.value = existing.size
            return existing
        }

        val raw = SecretStore.getSecret(prefs, KEY_SESSION_TOKENS)
        if (raw.isNullOrBlank()) {
            _pairedClientCount.value = 0
            return mutableListOf<SessionRecord>().also { cachedSessions = it }
        }

        var dirty = false
        val parsed = runCatching { json.decodeFromString<List<SessionRecord>>(raw) }.getOrNull()
        val records = if (parsed != null) {
            parsed.filter { it.tokenHash.isNotBlank() }.toMutableList()
        } else {
            val legacy = runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
            dirty = legacy.isNotEmpty()
            legacy.filter { it.isNotBlank() }.map { tok ->
                SessionRecord(tokenHash = ServerSecurity.sha256Hex(tok.trim()), createdAtMs = nowMs, lastUsedAtMs = nowMs)
            }.toMutableList()
        }

        if (records.removeAll { nowMs - it.createdAtMs > SESSION_TTL_MS }) {
            dirty = true
        }
        if (dirty) {
            SecretStore.putSecret(prefs, KEY_SESSION_TOKENS, json.encodeToString(records))
        }
        cachedSessions = records
        _pairedClientCount.value = records.size
        return records
    }

    @Synchronized
    fun resetPairingIdentity() {
        val nextUuid = UUID.randomUUID().toString()
        prefs.edit()
            .putString(KEY_DEVICE_UUID, nextUuid)
            .apply()
        loungeScreenId = null
        loungeScreenIdSecret = null
        clearSessionTokens()
    }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_DEVICE_NAME
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value.trim().ifBlank { DEFAULT_DEVICE_NAME }).apply()
        }

    var loungeScreenId: String?
        get() = SecretStore.getSecret(prefs, KEY_LOUNGE_SCREEN_ID)
        set(value) {
            SecretStore.putSecret(prefs, KEY_LOUNGE_SCREEN_ID, value?.trim())
        }

    var loungeScreenIdSecret: String?
        get() = SecretStore.getSecret(prefs, KEY_LOUNGE_SCREEN_ID_SECRET)
        set(value) {
            SecretStore.putSecret(prefs, KEY_LOUNGE_SCREEN_ID_SECRET, value?.trim())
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

    @Synchronized
    fun getFavoriteChannels(): List<String> {
        val raw = prefs.getString(KEY_FAVORITES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        val parsed = if (raw.trimStart().startsWith("[")) {
            runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        } else {
            // Migrate legacy comma-delimited favorites
            val migrated = raw.split(',')
                .map { it.trim().lowercase().removePrefix("@") }
                .filter { ServerSecurity.isValidTwitchChannel(it) }
                .distinct()
                .take(MAX_FAVORITES)
            saveFavorites(migrated)
            return migrated
        }
        return parsed
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { ServerSecurity.isValidTwitchChannel(it) }
            .distinct()
            .take(MAX_FAVORITES)
    }

    @Synchronized
    fun addFavoriteChannel(channel: String): List<String> {
        val clean = channel.trim().lowercase().removePrefix("@")
        if (!ServerSecurity.isValidTwitchChannel(clean)) return getFavoriteChannels()
        val current = getFavoriteChannels()
        if (clean in current || current.size >= MAX_FAVORITES) return current
        val updated = (current + clean).distinct()
        saveFavorites(updated)
        return updated
    }

    @Synchronized
    fun removeFavoriteChannel(channel: String): List<String> {
        val clean = channel.trim().lowercase().removePrefix("@")
        val updated = getFavoriteChannels().filterNot { it == clean }
        saveFavorites(updated)
        return updated
    }

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun setPendingAutoOffTeardown(marker: PendingTeardownMarker) {
        prefs.edit().putString(KEY_PENDING_AUTO_OFF_TEARDOWN, json.encodeToString(marker)).commit()
    }

    @Synchronized
    fun getPendingAutoOffTeardown(): PendingTeardownMarker? {
        val raw = prefs.getString(KEY_PENDING_AUTO_OFF_TEARDOWN, null) ?: return null
        return runCatching { json.decodeFromString<PendingTeardownMarker>(raw) }.getOrNull()
    }

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun clearPendingAutoOffTeardown() {
        if (prefs.contains(KEY_PENDING_AUTO_OFF_TEARDOWN)) {
            prefs.edit().remove(KEY_PENDING_AUTO_OFF_TEARDOWN).commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun setActivePlaybackSession(marker: ActiveSessionMarker) {
        prefs.edit().putString(KEY_ACTIVE_PLAYBACK_SESSION, json.encodeToString(marker)).commit()
    }

    @Synchronized
    fun getActivePlaybackSession(): ActiveSessionMarker? {
        val raw = prefs.getString(KEY_ACTIVE_PLAYBACK_SESSION, null) ?: return null
        return runCatching { json.decodeFromString<ActiveSessionMarker>(raw) }.getOrNull()
    }

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun clearActivePlaybackSession() {
        if (prefs.contains(KEY_ACTIVE_PLAYBACK_SESSION)) {
            prefs.edit().remove(KEY_ACTIVE_PLAYBACK_SESSION).commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun recordAutoOffEvent(event: String, detail: String, timestampMs: Long = System.currentTimeMillis()) {
        val updated = (getAutoOffHistory() + AutoOffLogEntry(
            timestampMs = timestampMs,
            event = event.trim().take(32),
            detail = detail.trim().take(160)
        )).takeLast(MAX_AUTO_OFF_HISTORY)
        prefs.edit().putString(KEY_AUTO_OFF_HISTORY, json.encodeToString(updated)).commit()
    }

    @Synchronized
    fun getAutoOffHistory(): List<AutoOffLogEntry> {
        val raw = prefs.getString(KEY_AUTO_OFF_HISTORY, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<AutoOffLogEntry>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveFavorites(list: List<String>) {
        prefs.edit().putString(KEY_FAVORITES, json.encodeToString(list)).apply()
    }

    companion object {
        const val DEFAULT_DEVICE_NAME = "ProjCast Projector"
        const val DEFAULT_TWITCH_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        const val DEFAULT_TWITCH_SHA256 =
            "0828119ded1c13477966434e15800ff57ddacf13ba1911c129dc2200705b0712"
        const val MAX_SESSION_TOKENS = 16
        const val SESSION_TTL_MS = 30L * 86_400_000L
        const val MAX_FAVORITES = 50
        const val DEFAULT_AUTO_OFF_GRACE_SECONDS = 60
        val ALLOWED_AUTO_OFF_GRACE_SECONDS = listOf(30, 60, 120, 300)

        fun normalizeAutoOffGraceSeconds(seconds: Int): Int {
            if (seconds in ALLOWED_AUTO_OFF_GRACE_SECONDS) return seconds
            return ALLOWED_AUTO_OFF_GRACE_SECONDS.minByOrNull { kotlin.math.abs(it - seconds) }
                ?: DEFAULT_AUTO_OFF_GRACE_SECONDS
        }

        private const val KEY_DEVICE_UUID = "device_uuid"
        private const val KEY_LEGACY_AUTH_TOKEN = "auth_token"
        private const val KEY_SESSION_TOKENS = "session_tokens_enc"
        private const val KEY_TLS_PASSWORD = "tls_keystore_password_enc"
        private const val KEY_DIAL_ENABLED = "dial_enabled"
        private const val KEY_AUTO_OFF_ENABLED = "auto_off_enabled"
        private const val KEY_AUTO_OFF_GRACE_SECONDS = "auto_off_grace_seconds"
        private const val KEY_PENDING_AUTO_OFF_TEARDOWN = "pending_auto_off_teardown"
        private const val KEY_ACTIVE_PLAYBACK_SESSION = "active_playback_session"
        private const val KEY_AUTO_OFF_HISTORY = "auto_off_history"
        private const val MAX_AUTO_OFF_HISTORY = 6
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_LOUNGE_SCREEN_ID = "lounge_screen_id"
        private const val KEY_LOUNGE_SCREEN_ID_SECRET = "lounge_screen_id_secret"
        private const val KEY_MAX_HEIGHT = "max_height"
        private const val KEY_TWITCH_CLIENT_ID = "twitch_client_id"
        private const val KEY_TWITCH_SHA256 = "twitch_sha256"
        private const val KEY_FAVORITES = "favorite_channels"
    }
}
