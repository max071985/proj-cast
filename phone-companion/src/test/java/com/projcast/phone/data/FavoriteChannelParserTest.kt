package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FavoriteChannelParserTest {

    @Test
    fun `normalizeTwitchChannel accepts usernames, prefixes, and Twitch URLs`() {
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("shroud"))
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("  @Shroud  "))
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("twitch:Shroud"))
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("https://twitch.tv/Shroud"))
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("https://www.twitch.tv/shroud?referrer=raid"))
        assertEquals("shroud_99", ProjectorClient.normalizeTwitchChannel("https://m.twitch.tv/Shroud_99/videos"))
        assertEquals("shroud", ProjectorClient.normalizeTwitchChannel("twitch.tv/shroud/"))
    }

    @Test
    fun `normalizeTwitchChannel rejects invalid channels and non-Twitch URLs`() {
        assertNull(ProjectorClient.normalizeTwitchChannel(""))
        assertNull(ProjectorClient.normalizeTwitchChannel("   "))
        assertNull(ProjectorClient.normalizeTwitchChannel("a"))
        assertNull(ProjectorClient.normalizeTwitchChannel("bad channel"))
        assertNull(ProjectorClient.normalizeTwitchChannel("https://youtube.com/watch?v=12345"))
        assertNull(ProjectorClient.normalizeTwitchChannel("https://twitch.tv/"))
    }
}
