package com.projcast.phone.data

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

object ProjectorDiscovery {

    private val locationIpRegex = Regex("""https?://(\d{1,3}(?:\.\d{1,3}){3})(?::(\d+))?/""")

    fun parseLocationIp(ssdpResponse: String): String? {
        var locationLine: String? = null
        var serverLine: String? = null
        for (line in ssdpResponse.split("\r\n", "\n")) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            when {
                name.equals("LOCATION", ignoreCase = true) -> locationLine = value
                name.equals("SERVER", ignoreCase = true) -> serverLine = value
            }
        }
        val loc = locationLine ?: return null
        val match = locationIpRegex.find(loc) ?: return null
        val ip = match.groupValues[1]
        val port = match.groupValues.getOrNull(2)?.toIntOrNull()
        val isProjCastServer = serverLine?.contains("ProjCast", ignoreCase = true) == true
        return if (isProjCastServer || port == 8080) ip else null
    }

    suspend fun discoverProjectorIp(
        context: Context,
        lastKnownIp: String?,
        httpClient: OkHttpClient
    ): String? = withContext(Dispatchers.IO) {
        val probeClient = httpClient.newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()

        if (!lastKnownIp.isNullOrBlank() && isProjCastAlive(lastKnownIp, probeClient)) {
            return@withContext lastKnownIp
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
                        val candidateIp = parseLocationIp(text)
                        if (!candidateIp.isNullOrBlank() && isProjCastAlive(candidateIp, probeClient)) {
                            return@withContext candidateIp
                        }
                    } catch (_: SocketTimeoutException) {
                        // Keep waiting until deadline
                    }
                }
            }
        } catch (_: Throwable) {
            // Fall through to null
        } finally {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        }

        null
    }

    fun isProjCastAlive(ip: String, client: OkHttpClient): Boolean {
        val req = Request.Builder()
            .url("http://$ip:8080/api/state")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }
}
