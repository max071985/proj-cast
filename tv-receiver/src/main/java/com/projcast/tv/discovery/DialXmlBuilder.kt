package com.projcast.tv.discovery

import java.net.URLDecoder

object DialXmlBuilder {

    const val DIAL_SEARCH_TARGET = "urn:dial-multiscreen-org:service:dial:1"

    fun shouldRespondToSearchTarget(st: String?): Boolean {
        val trimmed = st?.trim() ?: return false
        return trimmed.equals(DIAL_SEARCH_TARGET, ignoreCase = true) ||
            trimmed.equals("ssdp:all", ignoreCase = true) ||
            trimmed.equals("upnp:rootdevice", ignoreCase = true)
    }

    fun buildSsdpResponse(localIp: String, port: Int, deviceUuid: String): String {
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("LOCATION: http://$localIp:$port/dial/device-desc.xml\r\n")
            append("CACHE-CONTROL: max-age=1800\r\n")
            append("EXT:\r\n")
            append("BOOTID.UPNP.ORG: 1\r\n")
            append("SERVER: Linux/5.4 UPnP/1.1 ProjCast/1.0\r\n")
            append("ST: $DIAL_SEARCH_TARGET\r\n")
            append("USN: uuid:$deviceUuid::$DIAL_SEARCH_TARGET\r\n")
            append("\r\n")
        }
    }

    fun buildDeviceDescription(friendlyName: String, deviceUuid: String): String {
        val safeName = escapeXml(friendlyName)
        val safeUuid = escapeXml(deviceUuid)
        return """<?xml version="1.0" encoding="UTF-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>urn:dial-multiscreen-org:device:dial:1</deviceType>
    <friendlyName>$safeName</friendlyName>
    <manufacturer>ProjCast</manufacturer>
    <modelName>ProjCast Receiver</modelName>
    <UDN>uuid:$safeUuid</UDN>
  </device>
</root>"""
    }

    fun buildYouTubeAppStatus(
        deviceUuid: String,
        screenId: String?,
        loungeToken: String?,
        isRunning: Boolean
    ): String {
        if (isRunning && !screenId.isNullOrBlank()) {
            val safeScreenId = escapeXml(screenId)
            val safeUuid = escapeXml(deviceUuid)
            val tokenLine = if (!loungeToken.isNullOrBlank()) {
                "\n    <loungeToken>${escapeXml(loungeToken)}</loungeToken>\n" +
                    "    <loungeTokenRefreshIntervalMs>1500000</loungeTokenRefreshIntervalMs>"
            } else {
                ""
            }
            return """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="2.1">
  <name>YouTube</name>
  <options allowStop="true"/>
  <state>running</state>
  <link rel="run" href="run"/>
  <additionalData>
    <screenId>$safeScreenId</screenId>$tokenLine
    <deviceId>$safeUuid</deviceId>
    <theme>cl</theme>
  </additionalData>
</service>"""
        }

        if (isRunning) {
            return """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="2.1">
  <name>YouTube</name>
  <options allowStop="true"/>
  <state>running</state>
  <link rel="run" href="run"/>
</service>"""
        }

        return """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="2.1">
  <name>YouTube</name>
  <options allowStop="true"/>
  <state>stopped</state>
</service>"""
    }

    fun parseFormBody(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in body.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun escapeXml(input: String): String {
        return buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
    }
}
