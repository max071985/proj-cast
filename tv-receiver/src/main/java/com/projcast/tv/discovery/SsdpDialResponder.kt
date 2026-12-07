package com.projcast.tv.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.projcast.tv.diag.ActiveLanInterface
import com.projcast.tv.diag.HardwareProbe
import com.projcast.tv.diag.SsdpStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

class SsdpDialResponder(
    context: Context,
    private val deviceUuidProvider: () -> String,
    private val httpPort: Int = 8080,
    private val activeInterfacesProvider: () -> List<ActiveLanInterface> = { HardwareProbe.collectLanInterfaces() },
    private val dialEnabledProvider: () -> Boolean = { true }
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _stats = MutableStateFlow(SsdpStats())
    val stats: StateFlow<SsdpStats> = _stats.asStateFlow()

    private var job: Job? = null
    private var multicastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val globalReplyTimestamps = ArrayDeque<Long>()
    private val perIpReplyTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val ipInsertionOrder = ArrayDeque<String>()

    fun start() {
        if (!dialEnabledProvider()) return
        if (job?.isActive == true) return
        job = scope.launch {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("projcast-ssdp")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
            _stats.update { it.copy(multicastLockHeld = lock?.isHeld == true) }

            try {
                val group = InetAddress.getByName("239.255.255.250")
                val groupAddr = InetSocketAddress(group, 1900)
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(1900))
                    if (!joinLanInterfaces(this, groupAddr, activeInterfacesProvider())) {
                        @Suppress("DEPRECATION")
                        joinGroup(group)
                    }
                }
                multicastSocket = socket
                _stats.update { it.copy(socketBound = true, error = null) }

                val buf = ByteArray(4096)
                var pendingPackets = 0L
                var pendingDialSearches = 0L
                var lastNonReplyStatsMs = 0L
                while (isActive) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val addr = packet.address
                    val senderIp = addr?.hostAddress ?: "unknown"
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val st = HardwareProbe.parseSsdpSearchTarget(text)?.take(128)
                    val isDial = st?.contains("dial", ignoreCase = true) == true
                    var sentReply = false

                    val interfaces = activeInterfacesProvider()
                    if (dialEnabledProvider() &&
                        DialXmlBuilder.shouldRespondToSearchTarget(st) &&
                        isValidSsdpSender(addr, packet.port) &&
                        HardwareProbe.isLocalSubnetOrLoopback(senderIp, interfaces) &&
                        allowRateLimitedReply(senderIp)
                    ) {
                        val localIp = HardwareProbe.selectBestLanIpv4(
                            interfaces.map { it.name to it.ipv4Address }
                        )
                        if (!localIp.isNullOrBlank() && addr != null) {
                            val payload = DialXmlBuilder
                                .buildSsdpResponse(localIp, httpPort, deviceUuidProvider())
                                .toByteArray(Charsets.UTF_8)
                            runCatching {
                                socket.send(DatagramPacket(payload, payload.size, addr, packet.port))
                                sentReply = true
                            }
                        }
                    }

                    pendingPackets++
                    if (isDial) pendingDialSearches++
                    val nowMs = System.currentTimeMillis()
                    if (sentReply || nowMs - lastNonReplyStatsMs >= 1_000L) {
                        val flushPackets = pendingPackets
                        val flushDial = pendingDialSearches
                        pendingPackets = 0L
                        pendingDialSearches = 0L
                        lastNonReplyStatsMs = nowMs
                        _stats.update { current ->
                            current.copy(
                                totalPackets = current.totalPackets + flushPackets,
                                dialSearchCount = current.dialSearchCount + flushDial,
                                responsesSent = current.responsesSent + if (sentReply) 1 else 0,
                                lastSenderIp = addr?.hostAddress,
                                lastSearchTarget = st ?: current.lastSearchTarget
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    _stats.update {
                        it.copy(
                            socketBound = false,
                            error = "${t.javaClass.simpleName}: ${t.message}"
                        )
                    }
                }
            }
        }
    }

    @Synchronized
    private fun allowRateLimitedReply(senderIp: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val windowMs = 2_000L
        while (globalReplyTimestamps.isNotEmpty() && nowMs - globalReplyTimestamps.first() >= windowMs) {
            globalReplyTimestamps.removeFirst()
        }
        if (globalReplyTimestamps.size >= 10) return false

        // Prune expired per-IP entries and enforce map cardinality cap
        val it = perIpReplyTimestamps.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val q = entry.value
            while (q.isNotEmpty() && nowMs - q.first() >= windowMs) {
                q.removeFirst()
            }
            if (q.isEmpty()) {
                it.remove()
                ipInsertionOrder.remove(entry.key)
            }
        }
        if (!perIpReplyTimestamps.containsKey(senderIp)) {
            while (perIpReplyTimestamps.size >= MAX_TRACKED_IPS && ipInsertionOrder.isNotEmpty()) {
                val oldest = ipInsertionOrder.removeFirst()
                perIpReplyTimestamps.remove(oldest)
            }
            ipInsertionOrder.addLast(senderIp)
        }

        val ipQueue = perIpReplyTimestamps.getOrPut(senderIp) { ArrayDeque() }
        while (ipQueue.isNotEmpty() && nowMs - ipQueue.first() >= windowMs) {
            ipQueue.removeFirst()
        }
        if (ipQueue.size >= 2) return false

        globalReplyTimestamps.addLast(nowMs)
        ipQueue.addLast(nowMs)
        return true
    }

    fun rebind() {
        stop()
        _stats.update { it.copy(rebindCount = it.rebindCount + 1) }
        if (dialEnabledProvider()) {
            start()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
        _stats.update { it.copy(socketBound = false, multicastLockHeld = false) }
    }

    companion object {
        private const val MAX_TRACKED_IPS = 512

        private fun joinLanInterfaces(
            socket: MulticastSocket,
            groupAddr: InetSocketAddress,
            interfaces: List<ActiveLanInterface>
        ): Boolean {
            var joinedAny = false
            for (ifaceName in interfaces.map { it.name }.distinct()) {
                val netIf = runCatching { NetworkInterface.getByName(ifaceName) }.getOrNull() ?: continue
                if (runCatching { socket.joinGroup(groupAddr, netIf); true }.getOrDefault(false)) {
                    joinedAny = true
                }
            }
            return joinedAny
        }

        fun isValidSsdpSender(address: InetAddress?, port: Int): Boolean {
            if (address == null) return false
            if (port < 1024 || port == 1900) return false
            return address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress
        }
    }
}
