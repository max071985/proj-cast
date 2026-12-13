package com.projcast.tv.player

import android.content.Context
import android.os.SystemClock

object ProjectorPower {
    private const val REQUEST_TTL_MS = 15_000L
    private var expiresAtMs: Long? = null
    private var lastPollMs: Long? = null

    @Synchronized
    fun helperAvailable(): Boolean {
        val lastPoll = lastPollMs ?: return false
        return SystemClock.elapsedRealtime() - lastPoll < REQUEST_TTL_MS
    }

    @Synchronized
    fun requestOff(@Suppress("UNUSED_PARAMETER") context: Context) {
        expiresAtMs = SystemClock.elapsedRealtime() + REQUEST_TTL_MS
    }

    /** Call only after authenticating the HTTPS request. */
    @Synchronized
    fun claim(): Boolean {
        val now = SystemClock.elapsedRealtime()
        lastPollMs = now
        val expiry = expiresAtMs ?: return false
        expiresAtMs = null
        return now < expiry
    }

    @Synchronized
    fun clear() {
        expiresAtMs = null
    }
}
