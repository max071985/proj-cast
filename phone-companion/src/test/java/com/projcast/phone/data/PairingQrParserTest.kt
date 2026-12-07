package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrParserTest {

    @Test
    fun `parse accepts valid projcast pair URI with fingerprint`() {
        val fp = "a1b2c3d4".repeat(8)
        val raw = "projcast://pair?ip=10.0.0.33&port=8443&code=ABCD-2345&fp=$fp"
        val parsed = PairingQrParser.parse(raw)
        assertEquals(
            PairingQrPayload(
                ip = "10.0.0.33",
                port = 8443,
                code = "ABCD2345",
                certFingerprint = fp
            ),
            parsed
        )
    }

    @Test
    fun `parse accepts projcast pair URI without port or fingerprint`() {
        val raw = "projcast://pair?ip=192.168.1.50&code=abcd2345"
        val parsed = PairingQrParser.parse(raw)
        assertEquals(
            PairingQrPayload(
                ip = "192.168.1.50",
                port = 8443,
                code = "ABCD2345",
                certFingerprint = null
            ),
            parsed
        )
    }

    @Test
    fun `parse accepts legacy https URL with fragment code and fingerprint`() {
        val fp = "01234567".repeat(8)
        val raw = "https://10.0.0.33:8443/#code=WXYZ-6789&fp=$fp"
        val parsed = PairingQrParser.parse(raw)
        assertEquals(
            PairingQrPayload(
                ip = "10.0.0.33",
                port = 8443,
                code = "WXYZ6789",
                certFingerprint = fp
            ),
            parsed
        )
    }

    @Test
    fun `parse rejects public IPs, bad codes, invalid fingerprints, bad ports, and non-pairing URLs`() {
        val fp = "a".repeat(64)
        assertNull(PairingQrParser.parse(null))
        assertNull(PairingQrParser.parse(""))
        assertNull(PairingQrParser.parse("https://example.com"))
        assertNull(PairingQrParser.parse("projcast://other?ip=10.0.0.33&code=ABCD2345"))
        assertNull(PairingQrParser.parse("projcast://pair?ip=8.8.8.8&port=8443&code=ABCD2345&fp=$fp"))
        assertNull(PairingQrParser.parse("projcast://pair?ip=10.0.0.33&port=8080&code=ABCD2345&fp=$fp"))
        assertNull(PairingQrParser.parse("projcast://pair?ip=10.0.0.33&port=8443&code=SHORT&fp=$fp"))
        assertNull(PairingQrParser.parse("projcast://pair?ip=10.0.0.33&port=8443&code=ABCD2345&fp=not-hex"))
    }
}
