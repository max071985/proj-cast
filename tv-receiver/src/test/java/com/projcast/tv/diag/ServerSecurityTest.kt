package com.projcast.tv.diag

import com.projcast.tv.discovery.SsdpDialResponder
import com.projcast.tv.media.MediaNetworkGuard
import com.projcast.tv.youtube.LoungeProtocolParser
import com.projcast.tv.youtube.LoungeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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
        assertTrue(ServerSecurity.isAllowedOriginHeader(null, "192.168.1.50", 8080))
        assertTrue(ServerSecurity.isAllowedOriginHeader("http://192.168.1.50:8080", "192.168.1.50", 8080))
        assertFalse(ServerSecurity.isAllowedOriginHeader("https://evil.example", "192.168.1.50", 8080))
        assertFalse(ServerSecurity.isAllowedOriginHeader("http://192.168.1.99:8080", "192.168.1.50", 8080))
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
    fun `OtaWindowGate arms, expires, and disarms`() {
        val gate = OtaWindowGate(windowDurationMs = 5_000L)
        assertFalse(gate.isArmed(1000L))
        gate.arm(1000L)
        assertTrue(gate.isArmed(3000L))
        assertFalse(gate.isArmed(6000L))
        gate.arm(10_000L)
        gate.disarm()
        assertFalse(gate.isArmed(10_500L))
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
    fun `MediaNetworkGuard allows LAN and public IPs and blocks loopback link-local multicast`() {
        assertFalse(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("10.0.0.5")))
        assertFalse(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("192.168.1.50")))
        assertFalse(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("93.184.216.34")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("169.254.169.254")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("224.0.0.1")))
        assertTrue(MediaNetworkGuard.isBlockedMediaAddress(InetAddress.getByName("0.0.0.0")))

        assertTrue(MediaNetworkGuard.requiresHttps("www.youtube.com"))
        assertTrue(MediaNetworkGuard.requiresHttps("gql.twitch.tv"))
        assertFalse(MediaNetworkGuard.requiresHttps("192.168.1.50"))
    }

    @Test
    fun `SsdpDialResponder isValidSsdpSender blocks port 1900 and public IPs`() {
        assertTrue(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 54321))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 1900))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("192.168.1.20"), 500))
        assertFalse(SsdpDialResponder.isValidSsdpSender(InetAddress.getByName("8.8.8.8"), 54321))
    }
}
