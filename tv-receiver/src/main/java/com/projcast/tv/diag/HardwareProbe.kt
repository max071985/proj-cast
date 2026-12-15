package com.projcast.tv.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.provider.Settings
import com.projcast.tv.media.AppPrefs
import com.projcast.tv.youtube.PublicLoungeStatus
import kotlinx.serialization.Serializable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class MemorySnapshot(
    val totalMb: Long,
    val availableMb: Long,
    val thresholdMb: Long,
    val isLowMemory: Boolean
)

@Serializable
data class VideoDecoderInfo(
    val name: String,
    val mimeType: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFps: Int,
    val hardwareAccelerated: Boolean
)

@Serializable
data class InstalledPackageStatus(
    val packageName: String,
    val installed: Boolean,
    val versionName: String? = null
)

@Serializable
data class NetworkSnapshot(
    val ipv4Address: String?,
    val interfaceSummary: List<String>
)

data class ActiveLanInterface(
    val name: String,
    val ipv4Address: String,
    val prefixLength: Int
)

@Serializable
data class SsdpStats(
    val multicastLockHeld: Boolean = false,
    val socketBound: Boolean = false,
    val totalPackets: Long = 0,
    val dialSearchCount: Long = 0,
    val responsesSent: Long = 0,
    val rebindCount: Long = 0,
    val lastSenderIp: String? = null,
    val lastSearchTarget: String? = null,
    val error: String? = null
)

@Serializable
data class AutoOffDiagnostics(
    val enabled: Boolean,
    val graceSeconds: Int,
    val powerServiceReady: Boolean,
    val bootCount: Int,
    val lastProcessExit: String? = null,
    val recentEvents: List<String> = emptyList()
)

@Serializable
data class DeviceDiagnostics(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val abis: List<String>,
    val memory: MemorySnapshot,
    val adbEnabled: Boolean,
    val devOptionsEnabled: Boolean,
    val canInstallUpdates: Boolean = false,
    val network: NetworkSnapshot,
    val ssdp: SsdpStats,
    val lounge: PublicLoungeStatus? = null,
    val packages: List<InstalledPackageStatus>,
    val hardwareVideoDecoders: List<VideoDecoderInfo>,
    val autoOff: AutoOffDiagnostics? = null
)

object HardwareProbe {

    private val watchedPackages = listOf(
        "com.google.android.apps.mediashell",
        "com.google.android.gms",
        "com.ionitech.airscreen",
        "com.softmedia.receiver.castapp",
        "com.waxrain.airplaydmr"
    )

    private val targetVideoMimes = setOf(
        "video/avc",
        "video/hevc",
        "video/x-vnd.on2.vp9",
        "video/av01"
    )

    private val cachedHardwareVideoDecoders: List<VideoDecoderInfo> by lazy {
        scanHardwareVideoDecoders()
    }

    fun collect(
        context: Context,
        ssdpStats: SsdpStats,
        loungeStatus: PublicLoungeStatus? = null,
        autoOffDiagnostics: AutoOffDiagnostics? = null
    ): DeviceDiagnostics {
        return DeviceDiagnostics(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            memory = collectMemory(context),
            adbEnabled = readGlobalFlag(context, Settings.Global.ADB_ENABLED),
            devOptionsEnabled = readGlobalFlag(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            canInstallUpdates = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false),
            network = collectNetwork(),
            ssdp = ssdpStats,
            lounge = loungeStatus,
            packages = collectPackages(context.packageManager),
            hardwareVideoDecoders = collectHardwareVideoDecoders(),
            autoOff = autoOffDiagnostics
        )
    }

    fun collectAutoOffDiagnostics(
        context: Context,
        prefs: AppPrefs,
        powerServiceReady: Boolean
    ): AutoOffDiagnostics {
        val formatter = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val events = prefs.getAutoOffHistory().map { entry ->
            "${formatter.format(Date(entry.timestampMs))} ${entry.event}: ${entry.detail}"
        }
        return AutoOffDiagnostics(
            enabled = prefs.autoOffEnabled,
            graceSeconds = prefs.autoOffGraceSeconds,
            powerServiceReady = powerServiceReady,
            bootCount = readBootCount(context),
            lastProcessExit = readLastProcessExitSummary(context),
            recentEvents = events
        )
    }

    fun readBootCount(context: Context): Int {
        return runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
    }

    fun readLastInvoluntaryExitReason(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching null
            val latest = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                ?: return@runCatching null
            when (latest.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                else -> null
            }
        }.getOrNull()
    }

    fun readLastProcessExitSummary(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching null
            val latest = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                ?: return@runCatching null
            val reasonLabel = when (latest.reason) {
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                ApplicationExitInfo.REASON_OTHER -> "OTHER"
                else -> "REASON_${latest.reason}"
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(latest.timestamp))
            "$reasonLabel @ $stamp"
        }.getOrNull()
    }

    private fun collectMemory(context: Context): MemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val mb = 1024L * 1024L
        return MemorySnapshot(
            totalMb = info.totalMem / mb,
            availableMb = info.availMem / mb,
            thresholdMb = info.threshold / mb,
            isLowMemory = info.lowMemory
        )
    }

    private fun readGlobalFlag(context: Context, key: String): Boolean {
        return runCatching {
            Settings.Global.getInt(context.contentResolver, key, 0) == 1
        }.getOrDefault(false)
    }

    private fun collectPackages(pm: PackageManager): List<InstalledPackageStatus> {
        return watchedPackages.map { pkg ->
            try {
                @Suppress("DEPRECATION")
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    pm.getPackageInfo(pkg, 0)
                }
                InstalledPackageStatus(
                    packageName = pkg,
                    installed = true,
                    versionName = info.versionName
                )
            } catch (_: PackageManager.NameNotFoundException) {
                InstalledPackageStatus(packageName = pkg, installed = false)
            } catch (_: Throwable) {
                InstalledPackageStatus(packageName = pkg, installed = false)
            }
        }
    }

    private fun collectHardwareVideoDecoders(): List<VideoDecoderInfo> = cachedHardwareVideoDecoders

    private fun scanHardwareVideoDecoders(): List<VideoDecoderInfo> {
        val result = mutableListOf<VideoDecoderInfo>()
        val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        for (codec in codecs) {
            if (codec.isEncoder) continue
            val isHw = isHardwareCodec(codec)
            if (!isHw) continue

            for (mime in codec.supportedTypes) {
                if (mime.lowercase() !in targetVideoMimes) continue
                val caps = runCatching { codec.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val videoCaps = caps.videoCapabilities ?: continue
                val maxWidth = videoCaps.supportedWidths.upper
                val maxHeight = videoCaps.supportedHeights.upper
                val maxFps = runCatching {
                    videoCaps.getSupportedFrameRatesFor(
                        minOf(1920, maxWidth),
                        minOf(1080, maxHeight)
                    ).upper.toInt()
                }.getOrDefault(videoCaps.supportedFrameRates.upper.toInt())

                result += VideoDecoderInfo(
                    name = codec.name,
                    mimeType = mime.lowercase(),
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                    maxFps = maxFps,
                    hardwareAccelerated = true
                )
            }
        }
        return result.sortedWith(compareBy({ it.mimeType }, { it.name }))
    }

    private fun isHardwareCodec(codec: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return codec.isHardwareAccelerated && !codec.isSoftwareOnly
        }
        val lower = codec.name.lowercase()
        return !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
    }

    internal fun isAllowedLanInterfaceName(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty()) return false
        val blockedPrefixes = listOf(
            "tun", "tap", "ppp", "wg", "tailscale", "utun",
            "rmnet", "ccmni", "pdp", "clat", "v4-", "dummy", "sit", "ip6tnl", "lo"
        )
        if (blockedPrefixes.any { lower.startsWith(it) }) return false
        val allowedPrefixes = listOf("wlan", "eth", "en", "ap", "swlan", "rndis", "usb")
        return allowedPrefixes.any { lower.startsWith(it) }
    }

    fun collectLanInterfaces(): List<ActiveLanInterface> {
        val result = mutableListOf<ActiveLanInterface>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())

        for (iface in interfaces) {
            if (!isAllowedLanInterfaceName(iface.name)) continue
            val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!up) continue
            for (ifAddr in iface.interfaceAddresses) {
                val addr = ifAddr.address as? Inet4Address ?: continue
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                val ip = addr.hostAddress ?: continue
                if (!ServerSecurity.isPrivateOrLoopbackIp(ip)) continue
                val prefix = ifAddr.networkPrefixLength.toInt()
                if (prefix !in 8..32) continue
                result += ActiveLanInterface(
                    name = iface.name,
                    ipv4Address = ip,
                    prefixLength = prefix
                )
            }
        }
        return result
    }

    fun isIpInSubnet(remoteIp: String?, interfaceIp: String, prefixLength: Int): Boolean {
        if (prefixLength !in 8..32) return false
        val cleanRemote = normalizeIpLiteral(remoteIp) ?: return false
        if (!ServerSecurity.isPrivateOrLoopbackIp(cleanRemote) ||
            !ServerSecurity.isPrivateOrLoopbackIp(interfaceIp)
        ) {
            return false
        }
        val remoteAddr = runCatching { InetAddress.getByName(cleanRemote) as? Inet4Address }.getOrNull()
            ?: return false
        val ifaceAddr = runCatching { InetAddress.getByName(interfaceIp) as? Inet4Address }.getOrNull()
            ?: return false
        val mask = -1 shl (32 - prefixLength)
        return (ipv4ToInt(remoteAddr) and mask) == (ipv4ToInt(ifaceAddr) and mask)
    }

    fun isLocalSubnetOrLoopback(remoteIp: String?, interfaces: List<ActiveLanInterface>): Boolean {
        val cleanRemote = normalizeIpLiteral(remoteIp) ?: return false
        if (!ServerSecurity.isPrivateOrLoopbackIp(cleanRemote)) return false
        val addr = runCatching { InetAddress.getByName(cleanRemote) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress) return true
        if (addr !is Inet4Address) return false
        return interfaces.any { iface ->
            isIpInSubnet(cleanRemote, iface.ipv4Address, iface.prefixLength)
        }
    }

    fun isLoopbackAddressLiteral(rawIp: String?): Boolean {
        val clean = normalizeIpLiteral(rawIp) ?: return false
        if (!ServerSecurity.isPrivateOrLoopbackIp(clean)) return false
        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
        return addr.isLoopbackAddress
    }

    private fun normalizeIpLiteral(rawIp: String?): String? {
        var clean = rawIp?.trim()?.lowercase() ?: return null
        if (clean.isEmpty()) return null
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length - 1)
        }
        val zoneIdx = clean.indexOf('%')
        if (zoneIdx >= 0) {
            clean = clean.substring(0, zoneIdx)
        }
        if (clean.startsWith("::ffff:")) {
            clean = clean.removePrefix("::ffff:")
        }
        return clean.takeIf { it.isNotEmpty() }
    }

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    fun collectNetwork(): NetworkSnapshot {
        val candidates = mutableListOf<Pair<String, String>>()
        val summaries = mutableListOf<String>()

        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())

        for (iface in interfaces) {
            if (!isAllowedLanInterfaceName(iface.name)) continue
            val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!up) continue
            val ipv4s = iface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress }

            for (ip in ipv4s) {
                candidates += iface.name to ip
                summaries += "${iface.name}: $ip"
            }
        }

        return NetworkSnapshot(
            ipv4Address = selectBestLanIpv4(candidates),
            interfaceSummary = summaries
        )
    }

    internal fun selectBestLanIpv4(candidates: List<Pair<String, String>>): String? {
        val filtered = candidates.filter { (_, ip) ->
            !ip.startsWith("127.") && !ip.startsWith("169.254.")
        }
        if (filtered.isEmpty()) return null

        val preferred = filtered.firstOrNull { (iface, _) ->
            val lower = iface.lowercase()
            lower.startsWith("wlan") || lower.startsWith("eth")
        }
        return (preferred ?: filtered.first()).second
    }

    internal fun parseSsdpSearchTarget(packetText: String): String? {
        val lines = packetText.split("\r\n", "\n")
        val firstLine = lines.firstOrNull()?.trim() ?: return null
        if (!firstLine.startsWith("M-SEARCH", ignoreCase = true)) return null

        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val headerName = line.substring(0, idx).trim()
            if (headerName.equals("ST", ignoreCase = true)) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }
}
