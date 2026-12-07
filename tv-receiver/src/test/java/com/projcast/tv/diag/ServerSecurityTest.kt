package com.projcast.tv.diag

import com.projcast.tv.discovery.SsdpDialResponder
import com.projcast.tv.media.MediaNetworkGuard
import com.projcast.tv.youtube.LoungeProtocolParser
import com.projcast.tv.youtube.LoungeStatus
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class ServerSecurityTest {

    @Test
    fun `isAllowedHostHeader allows LAN IP and localhost and blocks DNS rebinding`() {
        assertTrue(ServerSecurity.isAllowedHostHeader("192.168.1.50:8080", "192.168.1.50", 8080))
        assertTrue(ServerSecurity.isAllowedHostHeader("127.0.0.1:8080", "192.168.1.50", 8080))
        assertTrue(ServerSecurity.isAllowedHostHeader("localhost:8080", "192.168.1.50", 8080))
        assertFalse(ServerSecurity.isAllowedHostHeader("evil.rebind.attacker:8080", "192.168.1.50", 8080))
        assertFalse(ServerSecurity.isAllowedHostHeader(null, "192.168.1.50", 8080))
    }

    @Test
    fun `isAllowedOriginHeader allows absent or matching origin and blocks cross-origin`() {
        assertTrue(ServerSecurity.isAllowedOriginHeader(null, "192.168.1.50", 8080, "http"))
        assertTrue(ServerSecurity.isAllowedOriginHeader("http://192.168.1.50:8080", "192.168.1.50", 8080, "http"))
        assertTrue(ServerSecurity.isAllowedOriginHeader("https://192.168.1.50:8443", listOf("192.168.1.50"), "https", 8443))
        assertFalse(ServerSecurity.isAllowedOriginHeader("http://192.168.1.50:8443", listOf("192.168.1.50"), "https", 8443))
        assertFalse(ServerSecurity.isAllowedOriginHeader("https://evil.example", "192.168.1.50", 8080, "http"))
        assertFalse(ServerSecurity.isAllowedOriginHeader("http://192.168.1.99:8080", "192.168.1.50", 8080, "http"))
    }

    @Test
    fun `isAllowedDialOriginHeader allows YouTube origins and blocks arbitrary origins`() {
        assertTrue(ServerSecurity.isAllowedDialOriginHeader(null))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader(""))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("package:com.google.android.youtube"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("PACKAGE:COM.GOOGLE.ANDROID.YOUTUBE"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("package:com.google.android.apps.youtube.music"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("package:com.google.android.apps.youtube.kids"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("package:com.google.android.youtube.tv"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("package:com.google.ios.youtube"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("https://www.youtube.com"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("https://m.youtube.com"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("https://music.youtube.com"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("https://tv.youtube.com"))
        assertTrue(ServerSecurity.isAllowedDialOriginHeader("https://youtube.com"))

        assertFalse(ServerSecurity.isAllowedDialOriginHeader("https://evil.example"))
        assertFalse(ServerSecurity.isAllowedDialOriginHeader("http://www.youtube.com"))
        assertFalse(ServerSecurity.isAllowedDialOriginHeader("https://www.youtube.com.evil.example"))
        assertFalse(ServerSecurity.isAllowedDialOriginHeader("package:com.evil.app"))
        assertFalse(ServerSecurity.isAllowedDialOriginHeader("null"))
    }

    @Test
    fun `isAllowedSecFetchSite allows same-origin, none, or absent and blocks cross-site`() {
        assertTrue(ServerSecurity.isAllowedSecFetchSite(null))
        assertTrue(ServerSecurity.isAllowedSecFetchSite(""))
        assertTrue(ServerSecurity.isAllowedSecFetchSite("same-origin"))
        assertTrue(ServerSecurity.isAllowedSecFetchSite("NONE"))
        assertFalse(ServerSecurity.isAllowedSecFetchSite("cross-site"))
        assertFalse(ServerSecurity.isAllowedSecFetchSite("same-site"))
    }

    @Test
    fun `isPrivateOrLoopbackIp validates RFC1918 and loopback literals only`() {
        assertTrue(ServerSecurity.isPrivateOrLoopbackIp("192.168.1.25"))
        assertTrue(ServerSecurity.isPrivateOrLoopbackIp("10.0.0.12"))
        assertTrue(ServerSecurity.isPrivateOrLoopbackIp("172.16.5.4"))
        assertTrue(ServerSecurity.isPrivateOrLoopbackIp("127.0.0.1"))
        assertTrue(ServerSecurity.isPrivateOrLoopbackIp("::ffff:192.168.1.25"))
        assertFalse(ServerSecurity.isPrivateOrLoopbackIp("8.8.8.8"))
        assertFalse(ServerSecurity.isPrivateOrLoopbackIp("not-an-ip"))
    }

    @Test
    fun `constantTimeEquals matches identical non-blank tokens`() {
        assertTrue(ServerSecurity.constantTimeEquals("abc123", "abc123"))
        assertFalse(ServerSecurity.constantTimeEquals("abc123", "abc124"))
        assertFalse(ServerSecurity.constantTimeEquals("", ""))
        assertFalse(ServerSecurity.constantTimeEquals(null, "abc"))
    }

    @Test
    fun `PairRateLimiter blocks after max attempts within window`() {
        val limiter = PairRateLimiter(maxAttempts = 3, windowMs = 60_000L)
        assertTrue(limiter.tryConsume("10.0.0.5", 1000L))
        assertTrue(limiter.tryConsume("10.0.0.5", 2000L))
        assertTrue(limiter.tryConsume("10.0.0.5", 3000L))
        assertFalse(limiter.tryConsume("10.0.0.5", 4000L))
        assertTrue(limiter.tryConsume("10.0.0.5", 62_000L))
    }

    @Test
    fun `OtaWindowGate arms with one-time code, verifies, locks on failures, and disarms`() {
        val gate = OtaWindowGate(windowDurationMs = 5_000L, maxFailedAttempts = 5)
        assertFalse(gate.isArmed(1000L))
        val code = gate.arm(1000L)
        assertTrue(code.isNotBlank())
        assertTrue(gate.isArmed(3000L))
        assertFalse(gate.verifyOtaCode("WRONG-CODE", 3100L))
        assertTrue(gate.verifyOtaCode(code.lowercase().replace("-", ""), 3200L))
        assertFalse(gate.isArmed(6000L))

        gate.arm(10_000L)
        repeat(5) {
            assertFalse(gate.verifyOtaCode("BAD-0000-0000", 10_100L))
        }
        assertFalse(gate.isArmed(10_200L))
    }

    @Test
    fun `PairRateLimiter caps tracked IPs and triggers global PIN rotation on repeated failures`() {
        val limiter = PairRateLimiter(
            maxAttempts = 5,
            windowMs = 60_000L,
            maxTrackedIps = 4,
            maxGlobalFailures = 3,
            globalWindowMs = 60_000L,
            globalLockDurationMs = 30_000L
        )
        for (i in 1..10) {
            limiter.tryConsume("192.168.1.$i", 1000L)
        }
        assertTrue(limiter.trackedIpCount() <= 4)

        assertFalse(limiter.recordFailure(2000L).shouldRotatePin)
        assertFalse(limiter.recordFailure(2100L).shouldRotatePin)
        val third = limiter.recordFailure(2200L)
        assertTrue(third.shouldRotatePin)
        assertTrue(third.globallyLocked)
        assertFalse(limiter.tryConsume("192.168.1.99", 2300L))
        assertTrue(limiter.tryConsume("192.168.1.99", 33_000L))
    }

    @Test
    fun `HardwareProbe isIpInSubnet validates subnet mask accurately`() {
        assertTrue(HardwareProbe.isIpInSubnet("192.168.1.99", "192.168.1.50", 24))
        assertFalse(HardwareProbe.isIpInSubnet("192.168.2.99", "192.168.1.50", 24))
        assertTrue(HardwareProbe.isIpInSubnet("::ffff:10.0.0.5", "10.0.0.1", 8))
        val interfaces = listOf(ActiveLanInterface("wlan0", "192.168.1.50", 24))
        assertTrue(HardwareProbe.isLocalSubnetOrLoopback("127.0.0.1", interfaces))
        assertTrue(HardwareProbe.isLocalSubnetOrLoopback("192.168.1.25", interfaces))
        assertFalse(HardwareProbe.isLocalSubnetOrLoopback("10.0.0.5", interfaces))
    }

    @Test
    fun `isValidTwitchChannel allows valid names and rejects delimiters and URLs`() {
        assertTrue(ServerSecurity.isValidTwitchChannel("shroud"))
        assertTrue(ServerSecurity.isValidTwitchChannel("caedrel_tv"))
        assertFalse(ServerSecurity.isValidTwitchChannel("a,b"))
        assertFalse(ServerSecurity.isValidTwitchChannel("https://evil.com/x"))
        assertFalse(ServerSecurity.isValidTwitchChannel("bad/path"))
    }

    @Test
    fun `verifyCertDigestsMatch requires non-empty identical digest sets`() {
        assertTrue(OtaUpdater.verifyCertDigestsMatch(setOf("aa"), setOf("aa")))
        assertFalse(OtaUpdater.verifyCertDigestsMatch(emptySet(), emptySet()))
        assertFalse(OtaUpdater.verifyCertDigestsMatch(setOf("aa"), setOf("bb")))
    }

    @Test
    fun `LoungeStatus toPublic redacts sensitive fields`() {
        val full = LoungeStatus(
            connected = true,
            screenId = "secret-screen",
            loungeToken = "secret-token",
            pairingCode = "123-456-789-012",
            connectedClients = 2,
            lastEvent = "setPlaylist",
            lastDialPost = "pairingCode=xyz"
        )
        val pub = full.toPublic()
        assertTrue(pub.connected)
        assertTrue(pub.hasScreenId)
        assertEquals(2, pub.connectedClients)
        assertEquals("setPlaylist", pub.lastEvent)
    }

    @Test
    fun `LoungeProtocolParser validates video IDs and caps queue size`() {
        assertTrue(LoungeProtocolParser.isValidVideoId("dQw4w9WgXcQ"))
        assertFalse(LoungeProtocolParser.isValidVideoId("bad/../../id"))
        assertFalse(LoungeProtocolParser.isValidVideoId("short"))

        val list = LoungeProtocolParser.sanitizeVideoIdList("dQw4w9WgXcQ,bad,abcDEF12345", maxSize = 2)
        assertEquals(listOf("dQw4w9WgXcQ", "abcDEF12345"), list)
    }

    @Test
    fun `MediaNetworkGuard blocks all private, CGNAT, ULA, IPv4-mapped, loopback, and allows public IPs`() {
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("192.168.1.50")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("172.16.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("fd00::1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("224.0.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("0.0.0.0")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("::ffff:127.0.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("::ffff:192.168.1.1")))

        assertFalse(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("93.184.216.34")))
        assertTrue(MediaNetworkGuard.requiresHttps("www.youtube.com"))
        assertTrue(MediaNetworkGuard.requiresHttps("gql.twitch.tv"))
        assertFalse(MediaNetworkGuard.requiresHttps("192.168.1.50"))
    }

    @Test
    fun `MediaNetworkGuard strictMediaInterceptor blocks IP literals and HTTP URLs before DNS`() {
        val client = OkHttpClient.Builder()
            .dns(MediaNetworkGuard.safeDns)
            .addInterceptor(MediaNetworkGuard.strictMediaInterceptor)
            .addNetworkInterceptor(MediaNetworkGuard.safeNetworkInterceptor)
            .build()

        for (blocked in listOf(
            "https://127.0.0.1/secret",
            "https://192.168.1.1/admin",
            "https://169.254.169.254/latest/meta-data",
            "https://[::ffff:127.0.0.1]/secret",
            "https://[::ffff:192.168.1.1]/admin",
            "http://example.com/stream.m3u8"
        )) {
            try {
                client.newCall(Request.Builder().url(blocked).build()).execute().close()
                fail("Expected IOException for $blocked")
            } catch (e: IOException) {
                assertNotNull(e.message)
            }
        }
    }

    @Test
    fun `SsdpDialResponder isValidSsdpSender blocks port 1900 and public IPs`() {
        assertTrue(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 54321))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 1900))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 500))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("8.8.8.8"), 54321))
    }

    @Test
    fun `HardwareProbe rejects prefixLength 0, non-LAN interfaces, and CGNAT or public IPs`() {
        assertFalse(HardwareProbe.isIpInSubnet("8.8.8.8", "192.168.1.50", 0))
        assertFalse(HardwareProbe.isIpInSubnet("192.168.1.99", "192.168.1.50", 0))
        assertFalse(HardwareProbe.isIpInSubnet("192.168.1.99", "192.168.1.50", 7))
        assertFalse(HardwareProbe.isIpInSubnet("192.168.1.99", "192.168.1.50", 33))
        assertFalse(HardwareProbe.isIpInSubnet("100.64.0.2", "100.64.0.1", 24))
        assertFalse(HardwareProbe.isIpInSubnet("8.8.8.8", "8.8.8.1", 24))

        assertTrue(HardwareProbe.isAllowedLanInterfaceName("wlan0"))
        assertTrue(HardwareProbe.isAllowedLanInterfaceName("eth0"))
        assertFalse(HardwareProbe.isAllowedLanInterfaceName("tun0"))
        assertFalse(HardwareProbe.isAllowedLanInterfaceName("wg0"))
        assertFalse(HardwareProbe.isAllowedLanInterfaceName("tailscale0"))
        assertFalse(HardwareProbe.isAllowedLanInterfaceName("ppp0"))
        assertFalse(HardwareProbe.isAllowedLanInterfaceName("rmnet_data0"))
    }

    @Test
    fun `computePairingProof binds code to SPKI and nonces and PairChallengeStore is single-use`() {
        val spki = "a1b2c3d4".repeat(8)
        val proof = ServerSecurity.computePairingProof(
            code = "ABCD-2345",
            spkiSha256Hex = spki,
            serverNonce = "00112233445566778899aabbccddeeff",
            clientNonce = "ffeeddccbbaa99887766554433221100"
        )
        assertEquals(64, proof.length)
        assertEquals(
            proof,
            ServerSecurity.computePairingProof(
                code = "abcd2345",
                spkiSha256Hex = spki.uppercase(),
                serverNonce = "00112233445566778899aabbccddeeff",
                clientNonce = "ffeeddccbbaa99887766554433221100"
            )
        )
        val mitmProof = ServerSecurity.computePairingProof(
            code = "ABCD-2345",
            spkiSha256Hex = "f0e1d2c3".repeat(8),
            serverNonce = "00112233445566778899aabbccddeeff",
            clientNonce = "ffeeddccbbaa99887766554433221100"
        )
        assertFalse(ServerSecurity.constantTimeEquals(proof, mitmProof))

        val store = PairChallengeStore(maxChallenges = 4, ttlMs = 10_000L)
        val nonce = store.issueChallenge(1_000L)
        assertTrue(store.consumeChallenge(nonce, 5_000L))
        assertFalse(store.consumeChallenge(nonce, 5_001L))
        val expired = store.issueChallenge(1_000L)
        assertFalse(store.consumeChallenge(expired, 12_000L))
    }

    @Test
    fun `OtaWindowGate consumeOtaCode atomically disarms on first valid match`() {
        val gate = OtaWindowGate(windowDurationMs = 5_000L, maxFailedAttempts = 5)
        val code = gate.arm(1_000L)
        assertTrue(gate.consumeOtaCode(code, 2_000L))
        assertFalse(gate.isArmed(2_001L))
        assertFalse(gate.consumeOtaCode(code, 2_002L))
    }

    @Test
    fun `MediaNetworkGuard blocks IPv6 transition and special ranges while allowing global IPv6`() {
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("::192.168.1.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("64:ff9b:1::1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("2002:c0a8:0101::1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("2001:db8::1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("2001:0::1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("192.88.99.1")))
        assertFalse(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")))
    }
}
