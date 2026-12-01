package com.projcast.tv.diag

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareProbeTest {

    @Test
    fun `parseSsdpSearchTarget extracts ST header from M-SEARCH`() {
        val packet = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: 239.255.255.250:1900\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: urn:dial-multiscreen-org:service:dial:1\r\n")
            append("\r\n")
        }
        assertEquals("urn:dial-multiscreen-org:service:dial:1", HardwareProbe.parseSsdpSearchTarget(packet))
    }

    @Test
    fun `parseSsdpSearchTarget ignores non-search SSDP notify packets`() {
        val notify = "NOTIFY * HTTP/1.1\r\nST: ssdp:all\r\n\r\n"
        assertNull(HardwareProbe.parseSsdpSearchTarget(notify))
    }

    @Test
    fun `selectBestLanIpv4 prefers wlan and eth over virtual interfaces`() {
        val candidates = listOf(
            "rmnet0" to "10.0.0.2",
            "dummy0" to "192.0.0.4",
            "wlan0" to "192.168.1.44"
        )
        assertEquals("192.168.1.44", HardwareProbe.selectBestLanIpv4(candidates))
    }

    @Test
    fun `selectBestLanIpv4 ignores loopback and link-local`() {
        val candidates = listOf(
            "lo" to "127.0.0.1",
            "wlan0" to "169.254.10.2"
        )
        assertNull(HardwareProbe.selectBestLanIpv4(candidates))
    }

    @Test
    fun `DeviceDiagnostics serializes and deserializes cleanly`() {
        val sample = DeviceDiagnostics(
            manufacturer = "Thundeal",
            model = "TD-Android13",
            androidRelease = "13",
            sdkInt = 33,
            abis = listOf("arm64-v8a", "armeabi-v7a"),
            memory = MemorySnapshot(totalMb = 1024, availableMb = 340, thresholdMb = 128, isLowMemory = false),
            adbEnabled = false,
            devOptionsEnabled = false,
            canInstallUpdates = true,
            network = NetworkSnapshot(ipv4Address = "192.168.1.50", interfaceSummary = listOf("wlan0: 192.168.1.50")),
            ssdp = SsdpStats(multicastLockHeld = true, socketBound = true, totalPackets = 3, dialSearchCount = 1),
            packages = listOf(InstalledPackageStatus("com.google.android.apps.mediashell", false)),
            hardwareVideoDecoders = listOf(
                VideoDecoderInfo("OMX.rk.video_decoder.avc", "video/avc", 1920, 1080, 60, true)
            )
        )
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(sample)
        val decoded = json.decodeFromString<DeviceDiagnostics>(encoded)
        assertEquals(sample, decoded)
    }

    @Test
    fun `isValidApkHeader checks ZIP magic bytes`() {
        assertTrue(OtaUpdater.isValidApkHeader(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14)))
        assertFalse(OtaUpdater.isValidApkHeader(byteArrayOf(0x50, 0x4B, 0x03)))
        assertFalse(OtaUpdater.isValidApkHeader(byteArrayOf(0x7F, 0x45, 0x4C, 0x46)))
    }
}
