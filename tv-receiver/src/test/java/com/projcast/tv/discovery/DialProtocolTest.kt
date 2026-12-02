package com.projcast.tv.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialProtocolTest {

    @Test
    fun `shouldRespondToSearchTarget matches DIAL, ssdp all, and upnp rootdevice`() {
        assertTrue(DialXmlBuilder.shouldRespondToSearchTarget("urn:dial-multiscreen-org:service:dial:1"))
        assertTrue(DialXmlBuilder.shouldRespondToSearchTarget("URN:DIAL-MULTISCREEN-ORG:SERVICE:DIAL:1"))
        assertTrue(DialXmlBuilder.shouldRespondToSearchTarget("ssdp:all"))
        assertTrue(DialXmlBuilder.shouldRespondToSearchTarget("upnp:rootdevice"))
        assertFalse(DialXmlBuilder.shouldRespondToSearchTarget("urn:schemas-upnp-org:service:AVTransport:1"))
        assertFalse(DialXmlBuilder.shouldRespondToSearchTarget(null))
    }

    @Test
    fun `buildSsdpResponse contains CRLF headers, LOCATION, ST, and USN`() {
        val resp = DialXmlBuilder.buildSsdpResponse("10.0.0.33", 8080, "abc-123")
        assertTrue(resp.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(resp.contains("LOCATION: http://10.0.0.33:8080/dial/device-desc.xml\r\n"))
        assertTrue(resp.contains("ST: urn:dial-multiscreen-org:service:dial:1\r\n"))
        assertTrue(resp.contains("USN: uuid:abc-123::urn:dial-multiscreen-org:service:dial:1\r\n"))
        assertTrue(resp.endsWith("\r\n\r\n"))
    }

    @Test
    fun `buildDeviceDescription escapes XML characters in friendlyName`() {
        val xml = DialXmlBuilder.buildDeviceDescription("Max & <Projector>", "uuid-1")
        assertTrue(xml.contains("<friendlyName>Max &amp; &lt;Projector&gt;</friendlyName>"))
        assertTrue(xml.contains("<UDN>uuid:uuid-1</UDN>"))
    }

    @Test
    fun `buildYouTubeAppStatus includes screenId and loungeToken when running`() {
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = "dev-uuid",
            screenId = "scr-999",
            loungeToken = "tok-xyz",
            isRunning = true
        )
        assertTrue(xml.contains("<state>running</state>"))
        assertTrue(xml.contains("<screenId>scr-999</screenId>"))
        assertTrue(xml.contains("<loungeToken>tok-xyz</loungeToken>"))
        assertTrue(xml.contains("<deviceId>dev-uuid</deviceId>"))
    }

    @Test
    fun `buildYouTubeAppStatus returns stopped without additionalData when not running`() {
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = "dev-uuid",
            screenId = null,
            loungeToken = null,
            isRunning = false
        )
        assertTrue(xml.contains("<state>stopped</state>"))
        assertFalse(xml.contains("<additionalData>"))
    }

    @Test
    fun `buildYouTubeAppStatus omits screenId and loungeToken when running without screenId`() {
        val xml = DialXmlBuilder.buildYouTubeAppStatus(
            deviceUuid = "dev-uuid",
            screenId = null,
            loungeToken = null,
            isRunning = true
        )
        assertTrue(xml.contains("<state>running</state>"))
        assertFalse(xml.contains("<screenId>"))
        assertFalse(xml.contains("<loungeToken>"))
        assertFalse(xml.contains("<additionalData>"))
    }

    @Test
    fun `parseFormBody decodes urlencoded v, t, and pairingCode`() {
        val parsed = DialXmlBuilder.parseFormBody("v=dQw4w9WgXcQ&t=42.5&pairingCode=123%20456")
        assertEquals("dQw4w9WgXcQ", parsed["v"])
        assertEquals("42.5", parsed["t"])
        assertEquals("123 456", parsed["pairingCode"])
    }

    @Test
    fun `parseFormBody preserves UUID pairingCode intact`() {
        val parsed = DialXmlBuilder.parseFormBody("pairingCode=a1b2c3d4-e5f6-7890-abcd-ef1234567890")
        assertEquals("a1b2c3d4-e5f6-7890-abcd-ef1234567890", parsed["pairingCode"])
    }
}
