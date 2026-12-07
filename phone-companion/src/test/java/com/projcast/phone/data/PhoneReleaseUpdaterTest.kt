package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneReleaseUpdaterTest {

    @Test
    fun `parseSemVer handles tag prefixes and suffixes`() {
        assertEquals(Triple(0, 5, 3), PhoneReleaseUpdater.parseSemVer("v0.5.3"))
        assertEquals(Triple(0, 5, 3), PhoneReleaseUpdater.parseSemVer("0.5.3-hardened"))
        assertEquals(Triple(1, 2, 0), PhoneReleaseUpdater.parseSemVer("v1.2"))
        assertNull(PhoneReleaseUpdater.parseSemVer("invalid"))
    }

    @Test
    fun `isRemoteNewer compares semver correctly`() {
        assertTrue(PhoneReleaseUpdater.isRemoteNewer("v0.5.3", "0.5.2"))
        assertTrue(PhoneReleaseUpdater.isRemoteNewer("v0.6.0", "0.5.2"))
        assertFalse(PhoneReleaseUpdater.isRemoteNewer("v0.5.2", "0.5.2"))
        assertFalse(PhoneReleaseUpdater.isRemoteNewer("v0.5.1", "0.5.2"))
    }

    @Test
    fun `selectPhoneApkAsset prefers phone-companion-release and ignores tv apk`() {
        val assets = listOf(
            PhoneGitHubAsset(
                name = "tv-receiver-release.apk",
                size = 5_000_000L,
                browserDownloadUrl = "https://github.com/max071985/proj-cast/releases/download/v0.5.3/tv-receiver-release.apk"
            ),
            PhoneGitHubAsset(
                name = "phone-companion-release.apk",
                size = 3_500_000L,
                browserDownloadUrl = "https://github.com/max071985/proj-cast/releases/download/v0.5.3/phone-companion-release.apk"
            )
        )
        val selected = PhoneReleaseUpdater.selectPhoneApkAsset(assets)
        assertEquals("phone-companion-release.apk", selected?.name)
    }

    @Test
    fun `parseSha256Sums extracts matching hash`() {
        val hex = "25601acab99e1d18b461569a41282a74972291b3ae89e909b13f72ec3969d3f7"
        val sums = """
            $hex  phone-companion-release.apk
            edfaec9a86609dcf540ee251eed8b505a54592ace33fe43ecf82d87cd2f1cea1  tv-receiver-release.apk
        """.trimIndent()
        assertEquals(hex, PhoneReleaseUpdater.parseSha256Sums(sums, "phone-companion-release.apk"))
        assertNull(PhoneReleaseUpdater.parseSha256Sums(sums, "missing.apk"))
    }

    @Test
    fun `isAllowedGitHubHost allows GitHub release hosts only`() {
        assertTrue(PhoneReleaseUpdater.isAllowedGitHubHost("api.github.com"))
        assertTrue(PhoneReleaseUpdater.isAllowedGitHubHost("github.com"))
        assertTrue(PhoneReleaseUpdater.isAllowedGitHubHost("objects.githubusercontent.com"))
        assertFalse(PhoneReleaseUpdater.isAllowedGitHubHost("raw.githubusercontent.com"))
        assertFalse(PhoneReleaseUpdater.isAllowedGitHubHost("evil.com"))

        assertTrue(
            PhoneReleaseUpdater.isAllowedReleaseAssetUrl(
                "https://github.com/max071985/proj-cast/releases/download/v0.5.6/phone-companion-release.apk"
            )
        )
        assertFalse(
            PhoneReleaseUpdater.isAllowedReleaseAssetUrl(
                "https://github.com/evil/proj-cast/releases/download/v0.5.6/phone-companion-release.apk"
            )
        )
    }

    @Test
    fun `verifyCertDigestsMatch requires non-empty identical sets`() {
        val digest = "00e449a5515ee902b6d3ea46b1d1fd321134b4a9fbd0c9f4b0b1db61750f1cb9"
        assertTrue(PhoneReleaseUpdater.verifyCertDigestsMatch(setOf(digest), setOf(digest)))
        assertFalse(PhoneReleaseUpdater.verifyCertDigestsMatch(emptySet(), emptySet()))
        assertFalse(PhoneReleaseUpdater.verifyCertDigestsMatch(setOf(digest), setOf("other")))
    }
}
