package com.projcast.tv.diag

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.provider.Settings
import com.projcast.tv.youtube.PublicLoungeStatus
import kotlinx.serialization.Serializable
import java.net.Inet4Address
import java.net.NetworkInterface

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
    val hardwareVideoDecoders: List<VideoDecoderInfo>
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

    fun collect(
        context: Context,
        ssdpStats: SsdpStats,
        loungeStatus: PublicLoungeStatus? = null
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
            hardwareVideoDecoders = collectHardwareVideoDecoders()
        )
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

    private fun collectHardwareVideoDecoders(): List<VideoDecoderInfo> {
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

    fun collectNetwork(): NetworkSnapshot {
        val candidates = mutableListOf<Pair<String, String>>()
        val summaries = mutableListOf<String>()

        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())

        for (iface in interfaces) {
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
