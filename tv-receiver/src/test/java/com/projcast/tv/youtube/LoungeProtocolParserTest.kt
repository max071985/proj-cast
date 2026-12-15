package com.projcast.tv.youtube

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LoungeProtocolParserTest {

    @Test
    fun `parseLengthPrefixedStream extracts SID and gsessionid handshake`() {
        val raw = """
            42
            [[0,["c","SID_ABC_123","",8,12]]]
            27
            [[1,["S","GSESS_XYZ_999"]]]
        """.trimIndent()

        val events = LoungeProtocolParser.parseLengthPrefixedStream(raw)
        assertEquals(2, events.size)
        val (sid, gsession) = LoungeProtocolParser.extractSessionHandshake(events)
        assertEquals("SID_ABC_123", sid)
        assertEquals("GSESS_XYZ_999", gsession)
    }

    @Test
    fun `parseChunk parses playback commands cleanly`() {
        val chunk = """
            [
              [10, ["setPlaylist", {"videoId": "dQw4w9WgXcQ", "currentTime": "15.5"}]],
              [11, ["seekTo", {"newTime": "90"}]],
              [12, ["setVolume", {"volume": "75"}]],
              [13, ["pause"]],
              [14, ["play"]],
              [15, ["stopVideo"]]
            ]
        """.trimIndent()

        val events = LoungeProtocolParser.parseChunk(chunk)
        assertEquals(6, events.size)
        assertEquals("setPlaylist", events[0].type)
        val setObj = events[0].payload as JsonObject
        assertEquals("dQw4w9WgXcQ", (setObj["videoId"] as JsonPrimitive).contentOrNull)
        assertEquals("15.5", (setObj["currentTime"] as JsonPrimitive).contentOrNull)

        assertEquals("seekTo", events[1].type)
        assertEquals("setVolume", events[2].type)
        assertEquals("pause", events[3].type)
        assertEquals("play", events[4].type)
        assertEquals("stopVideo", events[5].type)
        assertNull(events[3].payload)
    }

    @Test
    fun `countRemoteClients counts only REMOTE_CONTROL devices`() {
        val chunk = """
            [
              [20, ["loungeStatus", {"devices": "[{\"type\":\"LOUNGE_SCREEN\"},{\"type\":\"REMOTE_CONTROL\"},{\"type\":\"REMOTE_CONTROL\"}]"}]]
            ]
        """.trimIndent()

        val events = LoungeProtocolParser.parseChunk(chunk)
        assertEquals(1, events.size)
        assertEquals(2, LoungeProtocolParser.countRemoteClients(events[0].payload))
    }

    @Test
    fun `formatPairingCode formats 12 digits into hyphenated groups`() {
        assertEquals("123-456-789-012", LoungeProtocolParser.formatPairingCode("123456789012"))
        assertEquals("123-456-789-012", LoungeProtocolParser.formatPairingCode("123 456 789 012"))
        assertEquals("9999", LoungeProtocolParser.formatPairingCode("9999"))
    }

    @Test
    fun `parseGeneratedScreenCredentials parses JSON with secret and legacy plain text`() {
        val jsonPayload = """{"screenId":"abc123def456","screenIdSecret":"secRetBase64=="}"""
        val withSecret = LoungeProtocolParser.parseGeneratedScreenCredentials(jsonPayload)
        assertEquals("abc123def456" to "secRetBase64==", withSecret)

        val legacy = LoungeProtocolParser.parseGeneratedScreenCredentials("legacy_screen_id_123\n")
        assertEquals("legacy_screen_id_123" to null, legacy)

        assertNull(LoungeProtocolParser.parseGeneratedScreenCredentials("   "))
        assertNull(LoungeProtocolParser.parseGeneratedScreenCredentials("""{"screenIdSecret":"onlySecret"}"""))
        assertNull(LoungeProtocolParser.parseGeneratedScreenCredentials("{invalid json"))
    }
}
