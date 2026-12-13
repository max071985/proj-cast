package com.projcast.phone.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackStateTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun decodesAutoOffPreferenceAndCountdown() {
        val state = json.decodeFromString<PlaybackState>(
            """{"status":"IDLE","autoOffEnabled":true,"autoOffRemainingSeconds":12}"""
        )

        assertEquals(true, state.autoOffEnabled)
        assertEquals(12, state.autoOffRemainingSeconds)
    }

    @Test
    fun distinguishesOptOutFromOlderReceivers() {
        val optedOut = json.decodeFromString<PlaybackState>("""{"autoOffEnabled":false}""")
        val legacy = json.decodeFromString<PlaybackState>("""{"status":"IDLE"}""")

        assertEquals(false, optedOut.autoOffEnabled)
        assertEquals(0, optedOut.autoOffRemainingSeconds)
        assertNull(legacy.autoOffEnabled)
        assertEquals(0, legacy.autoOffRemainingSeconds)
    }
}
