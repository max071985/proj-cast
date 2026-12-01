package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareTextExtractorTest {

    @Test
    fun `extractCastTarget extracts Twitch URL from noisy mobile share text`() {
        val text = "Watch shroud with me on Twitch! https://www.twitch.tv/shroud?tt_medium=mobile_web_share"
        assertEquals(
            "https://www.twitch.tv/shroud?tt_medium=mobile_web_share",
            ShareTextExtractor.extractCastTarget(text)
        )
    }

    @Test
    fun `extractCastTarget trims trailing punctuation from URLs`() {
        val text = "Check out https://www.twitch.tv/videos/1234567890."
        assertEquals("https://www.twitch.tv/videos/1234567890", ShareTextExtractor.extractCastTarget(text))
    }

    @Test
    fun `extractCastTarget accepts bare Twitch username with optional @`() {
        assertEquals("shroud", ShareTextExtractor.extractCastTarget("@Shroud"))
        assertEquals("caedrel", ShareTextExtractor.extractCastTarget("caedrel"))
    }

    @Test
    fun `extractCastTarget returns null for blank or plain prose`() {
        assertNull(ShareTextExtractor.extractCastTarget("   "))
        assertNull(ShareTextExtractor.extractCastTarget("hello world how are you"))
        assertNull(ShareTextExtractor.extractCastTarget(null))
    }
}
