package com.projcast.phone.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStateAutoOffTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun decodesLegacyPlaybackStateJsonWithSafeAutoOffDefaults() {
        val legacyJson = """
            {
              "status": "IDLE",
              "title": "",
              "subtitle": "",
              "sourceType": "",
              "isLive": false,
              "positionMs": 0,
              "durationMs": 0,
              "volumePercent": 80,
              "maxHeight": 1080
            }
        """.trimIndent()

        val decoded = json.decodeFromString<PlaybackState>(legacyJson)
        assertEquals(PlaybackState.STATUS_IDLE, decoded.status)
        assertEquals(80, decoded.volumePercent)
        assertFalse(decoded.autoOffEnabled)
        assertEquals(60, decoded.autoOffGraceSeconds)
        assertFalse(decoded.autoOffReady)
        assertEquals(0, decoded.autoOffRemainingSeconds)
        assertEquals(0, decoded.autoOffTotalSeconds)
        assertNull(decoded.autoOffReason)
        assertNull(decoded.autoOffError)
        assertFalse(decoded.autoOffPoweringOff)
    }

    @Test
    fun decodesFullPlaybackStateJsonWithActiveCountdown() {
        val fullJson = """
            {
              "status": "IDLE",
              "volumePercent": 50,
              "maxHeight": 720,
              "autoOffEnabled": true,
              "autoOffGraceSeconds": 120,
              "autoOffReady": true,
              "autoOffRemainingSeconds": 45,
              "autoOffTotalSeconds": 120,
              "autoOffReason": "Stream went offline",
              "autoOffError": null,
              "autoOffPoweringOff": true
            }
        """.trimIndent()

        val decoded = json.decodeFromString<PlaybackState>(fullJson)
        assertTrue(decoded.autoOffEnabled)
        assertEquals(120, decoded.autoOffGraceSeconds)
        assertTrue(decoded.autoOffReady)
        assertEquals(45, decoded.autoOffRemainingSeconds)
        assertEquals(120, decoded.autoOffTotalSeconds)
        assertEquals("Stream went offline", decoded.autoOffReason)
        assertNull(decoded.autoOffError)
        assertTrue(decoded.autoOffPoweringOff)
    }
}
