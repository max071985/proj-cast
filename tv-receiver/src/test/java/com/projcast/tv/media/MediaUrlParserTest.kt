package com.projcast.tv.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaUrlParserTest {

    @Test
    fun `parses standard and short YouTube URLs`() {
        assertEquals(
            ParsedMediaTarget.YouTubeVideo("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            MediaUrlParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12s")
        )
        assertEquals(
            ParsedMediaTarget.YouTubeVideo("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            MediaUrlParser.parse("https://youtu.be/dQw4w9WgXcQ?si=abc")
        )
        assertEquals(
            ParsedMediaTarget.YouTubeVideo("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            MediaUrlParser.parse("https://youtube.com/shorts/dQw4w9WgXcQ")
        )
        assertEquals(
            ParsedMediaTarget.YouTubeVideo("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            MediaUrlParser.parse("https://m.youtube.com/live/dQw4w9WgXcQ")
        )
    }

    @Test
    fun `parses Twitch live channels, bare names, and VODs`() {
        assertEquals(
            ParsedMediaTarget.TwitchLive("shroud"),
            MediaUrlParser.parse("https://www.twitch.tv/Shroud")
        )
        assertEquals(
            ParsedMediaTarget.TwitchLive("caedrel"),
            MediaUrlParser.parse("twitch:Caedrel")
        )
        assertEquals(
            ParsedMediaTarget.TwitchLive("tarik"),
            MediaUrlParser.parse("tarik")
        )
        assertEquals(
            ParsedMediaTarget.TwitchVod("2345678901"),
            MediaUrlParser.parse("https://www.twitch.tv/videos/2345678901")
        )
    }

    @Test
    fun `parses direct HTTPS HLS and MP4 URLs and rejects HTTP or userInfo URLs`() {
        assertEquals(
            ParsedMediaTarget.DirectUrl("https://example.com/live/stream.m3u8", isHls = true),
            MediaUrlParser.parse("https://example.com/live/stream.m3u8")
        )
        assertEquals(
            ParsedMediaTarget.DirectUrl("https://cdn.example.com/video.mp4", isHls = false),
            MediaUrlParser.parse("https://cdn.example.com/video.mp4")
        )
        assertNull(MediaUrlParser.parse("http://10.0.0.5/video.mp4"))
        assertNull(MediaUrlParser.parse("https://youtube.com@evil.example/video.mp4"))
        assertNull(MediaUrlParser.parse("ftp://youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(MediaUrlParser.parse("file:///etc/passwd"))
        assertNull(MediaUrlParser.parse("https://www.twitch.tv/videos/" + "1".repeat(21)))
        assertNull(MediaUrlParser.parse("   "))
    }

    @Test
    fun `isAmlogicHardwareCodec accepts avc1 vp9 hevc and rejects av01`() {
        assertTrue(YouTubeStreamResolver.isAmlogicHardwareCodec("avc1.64002a"))
        assertTrue(YouTubeStreamResolver.isAmlogicHardwareCodec("vp09.00.51.08"))
        assertTrue(YouTubeStreamResolver.isAmlogicHardwareCodec("hev1.1.6.L153"))
        assertFalse(YouTubeStreamResolver.isAmlogicHardwareCodec("av01.0.08M.08"))
    }
}
