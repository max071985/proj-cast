package com.projcast.tv.diag

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID

object OtaUpdater {

    const val MIN_APK_BYTES = 100_000L
    const val MAX_APK_BYTES = 50L * 1024L * 1024L

    data class ApkVerificationResult(
        val valid: Boolean,
        val error: String? = null
    )

    fun isValidApkHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    fun getUpdateDir(context: Context): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getUpdateFile(context: Context): File {
        return File(getUpdateDir(context), "projcast-update.apk")
    }

    fun createTempUpdateFile(context: Context): File {
        return File(getUpdateDir(context), "projcast-update.tmp")
    }

    fun createTargetUpdateFile(context: Context): File {
        return File(getUpdateDir(context), "projcast-update-${UUID.randomUUID()}.apk")
    }

    fun pruneOldUpdateFiles(context: Context, keepFile: File? = null, maxAgeMs: Long = 10L * 60_000L) {
        val dir = getUpdateDir(context)
        val now = System.currentTimeMillis()
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (keepFile != null && file.absolutePath == keepFile.absolutePath) continue
            if (file.name.endsWith(".tmp") || (now - file.lastModified() > maxAgeMs)) {
                runCatching { file.delete() }
            }
        }
    }

    fun verifyCertDigestsMatch(installed: Set<String>, candidate: Set<String>): Boolean {
        return installed.isNotEmpty() && installed == candidate
    }

    fun verifyApkArchive(
        context: Context,
        apkFile: File,
        requireStrictUpgrade: Boolean = false
    ): ApkVerificationResult {
        val size = apkFile.length()
        if (size < MIN_APK_BYTES || size > MAX_APK_BYTES) {
            return ApkVerificationResult(false, "Invalid APK size ($size bytes).")
        }
        val header = ByteArray(4)
        val readCount = runCatching { FileInputStream(apkFile).use { it.read(header) } }.getOrDefault(0)
        if (readCount < 4 || !isValidApkHeader(header)) {
            return ApkVerificationResult(false, "Invalid APK payload (bad ZIP magic bytes).")
        }

        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val legacyCombinedFlag = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES

        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, legacyCombinedFlag)
        } ?: return ApkVerificationResult(false, "Unreadable APK archive.")

        if (archiveInfo.packageName != context.packageName) {
            return ApkVerificationResult(
                false,
                "Package name mismatch (${archiveInfo.packageName})."
            )
        }

        val installedInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, legacyCombinedFlag)
            }
        }.getOrNull() ?: return ApkVerificationResult(false, "Cannot inspect installed package.")

        val candidateVersion = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedVersion = PackageInfoCompat.getLongVersionCode(installedInfo)
        if (requireStrictUpgrade && candidateVersion <= installedVersion) {
            return ApkVerificationResult(
                false,
                "Already installed or older version (candidate=$candidateVersion <= installed=$installedVersion)."
            )
        }
        if (candidateVersion < installedVersion) {
            return ApkVerificationResult(
                false,
                "Downgrade rejected (candidate=$candidateVersion < installed=$installedVersion)."
            )
        }

        val installedDigests = extractCertDigests(installedInfo)
        val candidateDigests = extractCertDigests(archiveInfo)
        if (!verifyCertDigestsMatch(installedDigests, candidateDigests)) {
            return ApkVerificationResult(false, "APK signing certificate mismatch.")
        }

        return ApkVerificationResult(true)
    }

    private fun extractCertDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo
        val modernSigners: Array<Signature>? = when {
            signingInfo == null -> null
            signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
            else -> signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() }
                ?: signingInfo.signingCertificateHistory?.takeLast(1)?.toTypedArray()
        }
        @Suppress("DEPRECATION")
        val signatures: Array<Signature>? = modernSigners?.takeIf { it.isNotEmpty() } ?: info.signatures

        if (signatures.isNullOrEmpty()) return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun triggerInstall(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openUnknownAppSourcesSettings(context: Context): Boolean {
        val intents = listOf(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        return false
    }
}
