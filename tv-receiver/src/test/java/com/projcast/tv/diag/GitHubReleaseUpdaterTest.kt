package com.projcast.tv.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseUpdaterTest {

    @Test
    fun `parseSemVer and isRemoteNewer compare version strings accurately`() {
        assertEquals(Triple(0, 5, 0), GitHubReleaseUpdater.parseSemVer("0.5.0-hardened"))
        assertEquals(Triple(0, 6, 0), GitHubReleaseUpdater.parseSemVer("v0.6.0"))
        assertEquals(Triple(1, 2, 0), GitHubReleaseUpdater.parseSemVer("V1.2"))

        assertTrue(GitHubReleaseUpdater.isRemoteNewer("v0.6.0", "0.5.0-hardened"))
        assertTrue(GitHubReleaseUpdater.isRemoteNewer("v0.5.1", "0.5.0-hardened"))
        assertTrue(GitHubReleaseUpdater.isRemoteNewer("v1.0.0", "0.5.0-hardened"))

        assertFalse(GitHubReleaseUpdater.isRemoteNewer("v0.5.0", "0.5.0-hardened"))
        assertFalse(GitHubReleaseUpdater.isRemoteNewer("v0.4.9", "0.5.0-hardened"))
        assertFalse(GitHubReleaseUpdater.isRemoteNewer("invalid-tag", "0.5.0-hardened"))
    }

    @Test
    fun `isAllowedGitHubHost allows GitHub release hosts and rejects lookalikes or IPs`() {
        assertTrue(GitHubReleaseUpdater.isAllowedGitHubHost("api.github.com"))
        assertTrue(GitHubReleaseUpdater.isAllowedGitHubHost("github.com"))
        assertTrue(GitHubReleaseUpdater.isAllowedGitHubHost("objects.githubusercontent.com"))
        assertTrue(GitHubReleaseUpdater.isAllowedGitHubHost("release-assets.githubusercontent.com"))

        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("evil-github.com"))
        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("github.com.attacker.tld"))
        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("raw.githubusercontent.com"))
        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("gist.githubusercontent.com"))
        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("192.168.1.50"))
        assertFalse(GitHubReleaseUpdater.isAllowedGitHubHost("127.0.0.1"))

        assertTrue(
            GitHubReleaseUpdater.isAllowedReleaseAssetUrl(
                "https://github.com/max071985/proj-cast/releases/download/v0.6.0/tv-receiver-release.apk"
            )
        )
        assertFalse(
            GitHubReleaseUpdater.isAllowedReleaseAssetUrl(
                "https://github.com/evil/proj-cast/releases/download/v0.6.0/tv-receiver-release.apk"
            )
        )
    }

    @Test
    fun `selectTvApkAsset picks tv-receiver APK and rejects phone, oversized, or HTTP assets`() {
        val phoneApk = GitHubAsset(
            name = "phone-companion-release.apk",
            size = 5_000_000L,
            browserDownloadUrl = "https://github.com/max071985/proj-cast/releases/download/v0.6.0/phone-companion-release.apk"
        )
        val tvApk = GitHubAsset(
            name = "tv-receiver-release.apk",
            size = 12_000_000L,
            browserDownloadUrl = "https://github.com/max071985/proj-cast/releases/download/v0.6.0/tv-receiver-release.apk"
        )
        val httpTvApk = tvApk.copy(
            name = "tv-receiver-http.apk",
            browserDownloadUrl = "http://github.com/tv.apk"
        )
        val oversizedTvApk = tvApk.copy(
            name = "tv-receiver-huge.apk",
            size = OtaUpdater.MAX_APK_BYTES + 1L
        )

        val selected = GitHubReleaseUpdater.selectTvApkAsset(listOf(phoneApk, httpTvApk, oversizedTvApk, tvApk))
        assertNotNull(selected)
        assertEquals("tv-receiver-release.apk", selected!!.name)

        assertNull(GitHubReleaseUpdater.selectTvApkAsset(listOf(phoneApk, httpTvApk, oversizedTvApk)))
    }

    @Test
    fun `parseSha256Sums and extractDigestFromAsset validate 64-char hex digests`() {
        val validHex = "a".repeat(64)
        val sums = """
            ${"b".repeat(64)}  phone-companion-release.apk
            $validHex  dist/tv-receiver-release.apk
        """.trimIndent()

        assertEquals(validHex, GitHubReleaseUpdater.parseSha256Sums(sums, "tv-receiver-release.apk"))
        assertNull(GitHubReleaseUpdater.parseSha256Sums(sums, "missing.apk"))
        assertNull(GitHubReleaseUpdater.parseSha256Sums("not-a-hex  tv-receiver-release.apk", "tv-receiver-release.apk"))

        assertEquals(
            validHex,
            GitHubReleaseUpdater.extractDigestFromAsset(
                GitHubAsset(name = "tv-receiver-release.apk", digest = "sha256:${validHex.uppercase()}")
            )
        )
        assertNull(
            GitHubReleaseUpdater.extractDigestFromAsset(
                GitHubAsset(name = "tv-receiver-release.apk", digest = "sha256:bad")
            )
        )
    }
}
