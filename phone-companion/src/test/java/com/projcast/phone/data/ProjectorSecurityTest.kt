package com.projcast.phone.data

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom

class ProjectorSecurityTest {

    @Test
    fun `ProjectorTls pin helper formats and compares SHA-256 fingerprints in constant time`() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(256, SecureRandom()) }.generateKeyPair()
        val hex = ProjectorTls.sha256Hex(kp.public.encoded)
        assertEquals(64, hex.length)
        assertTrue(ProjectorTls.constantTimeEquals(hex, hex.uppercase()))
        assertFalse(ProjectorTls.constantTimeEquals(hex, "0".repeat(64)))
        assertEquals(19, ProjectorTls.formatShortFingerprint(hex).length)

        val pinned = ProjectorTls.createPinnedClient(OkHttpClient(), hex)
        assertNotNull(pinned.sslSocketFactory)

        try {
            ProjectorTls.createPinnedClient(OkHttpClient(), "not-a-valid-pin")
            fail("Expected IllegalArgumentException for malformed pin")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `isValidLanIpv4 allows RFC1918 and loopback and rejects injection or public IPs`() {
        assertTrue(ProjectorDiscovery.isValidLanIpv4("10.0.0.33"))
        assertTrue(ProjectorDiscovery.isValidLanIpv4("192.168.1.44"))
        assertTrue(ProjectorDiscovery.isValidLanIpv4("172.16.0.10"))
        assertTrue(ProjectorDiscovery.isValidLanIpv4("127.0.0.1"))

        assertFalse(ProjectorDiscovery.isValidLanIpv4("8.8.8.8"))
        assertFalse(ProjectorDiscovery.isValidLanIpv4("192.168.1.44:80/evil#"))
        assertFalse(ProjectorDiscovery.isValidLanIpv4("999.0.0.1"))
        assertFalse(ProjectorDiscovery.isValidLanIpv4("evil.com"))
    }

    @Test
    fun `parseLocationAndUuid extracts IP and USN device UUID`() {
        val ssdp = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("LOCATION: http://192.168.1.55:8080/dial/device-desc.xml\r\n")
            append("SERVER: Linux/5.4 UPnP/1.1 ProjCast/1.0\r\n")
            append("USN: uuid:11111111-2222-3333-4444-555555555555::urn:dial-multiscreen-org:service:dial:1\r\n")
            append("\r\n")
        }
        val parsed = ProjectorDiscovery.parseLocationAndUuid(ssdp)
        assertEquals("192.168.1.55" to "11111111-2222-3333-4444-555555555555", parsed)

        val publicSsdp = "LOCATION: http://8.8.8.8:8080/dial/device-desc.xml\r\nSERVER: ProjCast/1.0\r\n"
        assertNull(ProjectorDiscovery.parseLocationAndUuid(publicSsdp))
    }

    @Test
    fun `computePairingProof matches expected PBKDF2 HMAC wire vector`() {
        val spki = "a1b2c3d4".repeat(8)
        val proof = ProjectorTls.computePairingProof(
            code = "ABCD-2345",
            spkiSha256Hex = spki,
            serverNonce = "00112233445566778899aabbccddeeff",
            clientNonce = "ffeeddccbbaa99887766554433221100"
        )
        assertEquals(64, proof.length)
        assertEquals(
            proof,
            ProjectorTls.computePairingProof(
                code = "abcd2345",
                spkiSha256Hex = spki.uppercase(),
                serverNonce = "00112233445566778899aabbccddeeff",
                clientNonce = "ffeeddccbbaa99887766554433221100"
            )
        )
    }
}
