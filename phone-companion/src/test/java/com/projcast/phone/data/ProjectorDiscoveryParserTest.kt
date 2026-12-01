package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectorDiscoveryParserTest {

    @Test
    fun `parseLocationIp extracts IPv4 from ProjCast SSDP response`() {
        val ssdp = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("LOCATION: http://10.0.0.33:8080/dial/device-desc.xml\r\n")
            append("SERVER: Linux/5.4 UPnP/1.1 ProjCast/1.0\r\n")
            append("ST: urn:dial-multiscreen-org:service:dial:1\r\n")
            append("\r\n")
        }
        assertEquals("10.0.0.33", ProjectorDiscovery.parseLocationIp(ssdp))
    }

    @Test
    fun `parseLocationIp ignores non-ProjCast UPnP devices`() {
        val other = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("LOCATION: http://10.0.0.1:1900/igd.xml\r\n")
            append("SERVER: Router/1.0 UPnP/1.0\r\n")
            append("\r\n")
        }
        assertNull(ProjectorDiscovery.parseLocationIp(other))
    }
}
