package com.projcast.phone.data

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

object ProjectorDiscovery {

    data class DiscoveredProjector(
        val ip: String,
        val deviceUuid: String,
        val certFingerprint: String,
        val httpsPort: Int = 8443
    )

    private val ipv4Regex = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
    private val locationIpRegex = Regex("""https?://(\d{1,3}(?:\.\d{1,3}){3})(?::(\d+))?/""")
    private val json = Json { ignoreUnknownKeys = true }

    fun isValidLanIpv4(input: String): Boolean {
        val trimmed = input.trim()
        if (!ipv4Regex.matches(trimmed)) return false
        val octets = trimmed.split('.').map { it.toIntOrNull() ?: return false }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        val d = octets[3]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 127 && b == 0 && c == 0 && d == 1)
    }

    fun parseLocationIp(ssdpResponse: String): String? {
        return parseLocationAndUuid(ssdpResponse)?.first
    }

    fun parseLocationAndUuid(ssdpResponse: String): Pair<String, String?>? {
        var locationLine: String? = null
        var serverLine: String? = null
        var usnLine: String? = null
        for (line in ssdpResponse.split("\r\n", "\n")) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            when {
                name.equals("LOCATION", ignoreCase = true) -> locationLine = value
                name.equals("SERVER", ignoreCase = true) -> serverLine = value
                name.equals("USN", ignoreCase = true) -> usnLine = value
            }
        }
        val loc = locationLine ?: return null
        val match = locationIpRegex.find(loc) ?: return null
        val ip = match.groupValues[1]
        if (!isValidLanIpv4(ip)) return null
        val port = match.groupValues.getOrNull(2)?.toIntOrNull()
        val isProjCastServer = serverLine?.contains("ProjCast", ignoreCase = true) == true
        if (!isProjCastServer && port != 8080) return null

        val uuid = usnLine
            ?.takeIf { it.startsWith("uuid:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.substringBefore("::")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return ip to uuid
    }

    suspend fun discoverProjector(
        context: Context,
        lastKnownIp: String?,
        httpClient: OkHttpClient,
        expectedUuid: String? = null,
        pinnedCertSha256Hex: String? = null
    ): DiscoveredProjector? = withContext(Dispatchers.IO) {
        val probeClient = httpClient.newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()

        if (!lastKnownIp.isNullOrBlank()) {
            val direct = probeCandidate(lastKnownIp, probeClient, expectedUuid, pinnedCertSha256Hex)
            if (direct != null) return@withContext direct
        }

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifiManager?.createMulticastLock("projcast-phone-ssdp")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        try {
            val socket = DatagramSocket().apply {
                soTimeout = 600
            }
            socket.use { sock ->
                val search = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: urn:dial-multiscreen-org:service:dial:1\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)

                val group = InetAddress.getByName("239.255.255.250")
                sock.send(DatagramPacket(search, search.size, group, 1900))

                val deadline = System.currentTimeMillis() + 2500L
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val (candidateIp, candidateUuid) = parseLocationAndUuid(text) ?: continue
                        if (!expectedUuid.isNullOrBlank() && candidateUuid != null && candidateUuid != expectedUuid) {
                            continue
                        }
                        val probed = probeCandidate(candidateIp, probeClient, expectedUuid, pinnedCertSha256Hex)
                        if (probed != null) return@withContext probed
                    } catch (_: SocketTimeoutException) {
                        // Keep waiting until deadline
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Fall through to null
        } finally {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        }

        null
    }

    fun probeCandidate(
        ip: String,
        client: OkHttpClient,
        expectedUuid: String? = null,
        pinnedCertSha256Hex: String? = null,
        httpsPort: Int = 8443
    ): DiscoveredProjector? {
        if (!isValidLanIpv4(ip)) return null
        if (!pinnedCertSha256Hex.isNullOrBlank()) {
            val pinnedClient = ProjectorTls.createPinnedClient(client, pinnedCertSha256Hex)
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(ip.trim())
                .port(httpsPort)
                .addPathSegments("api/health")
                .build()
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                pinnedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = ProjectorTls.readBoundedUtf8(resp)
                    val health = json.decodeFromString<HealthResponse>(body)
                    if (health.service == "projcast" &&
                        (expectedUuid.isNullOrBlank() || health.deviceUuid == expectedUuid)
                    ) {
                        DiscoveredProjector(
                            ip = ip.trim(),
                            deviceUuid = health.deviceUuid,
                            certFingerprint = pinnedCertSha256Hex.trim().lowercase(),
                            httpsPort = health.httpsPort
                        )
                    } else {
                        null
                    }
                }
            }.getOrNull()
        }

        val (health, observedFp) = ProjectorTls.probeUnpairedHealth(
            ip = ip,
            baseClient = client,
            expectedUuid = expectedUuid,
            httpsPort = httpsPort
        ) ?: return null
        return DiscoveredProjector(
            ip = ip.trim(),
            deviceUuid = health.deviceUuid,
            certFingerprint = observedFp,
            httpsPort = health.httpsPort
        )
    }

    fun isProjCastAlive(
        ip: String,
        client: OkHttpClient,
        expectedUuid: String? = null,
        pinnedCertSha256Hex: String? = null
    ): Boolean {
        return probeCandidate(ip, client, expectedUuid, pinnedCertSha256Hex) != null
    }
}
