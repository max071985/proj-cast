package com.projcast.phone.data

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class PhoneGitHubAsset(
    val name: String,
    val size: Long = 0L,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val digest: String? = null
)

@Serializable
data class PhoneGitHubRelease(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<PhoneGitHubAsset> = emptyList()
)

sealed class PhoneUpdateCheckResult {
    data class UpToDate(val currentVersion: String, val latestTag: String) : PhoneUpdateCheckResult()
    data class UpdateAvailable(
        val currentVersion: String,
        val latestTag: String,
        val assetName: String,
        val downloadUrl: String,
        val expectedSha256Hex: String,
        val sizeBytes: Long
    ) : PhoneUpdateCheckResult()

    data class Error(val message: String) : PhoneUpdateCheckResult()
}

data class PhoneUpdateDownloadResult(
    val success: Boolean,
    val file: File? = null,
    val error: String? = null
)

object PhoneReleaseUpdater {

    const val GITHUB_OWNER = "max071985"
    const val GITHUB_REPO = "proj-cast"
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val EXPECTED_DOWNLOAD_PREFIX = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/"
    const val MIN_APK_BYTES = 100_000L
    const val MAX_APK_BYTES = 50L * 1024L * 1024L
    private const val MAX_METADATA_BYTES = 256L * 1024L
    private const val MAX_SHA256SUMS_BYTES = 64L * 1024L

    private val json = Json { ignoreUnknownKeys = true }
    private val sha256HexRegex = Regex("^[0-9a-f]{64}$")
    private val allowedExactHosts = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "objects-origin.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val githubHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (!url.isHttps || !isAllowedGitHubHost(url.host)) {
                    throw IOException("Blocked non-GitHub update host: ${url.host}")
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    internal fun isAllowedGitHubHost(host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean.isEmpty()) return false
        return clean in allowedExactHosts
    }

    internal fun isAllowedReleaseAssetUrl(url: String): Boolean {
        return url.trim().startsWith(EXPECTED_DOWNLOAD_PREFIX, ignoreCase = true)
    }

    internal fun isValidSha256Hex(value: String?): Boolean {
        if (value == null) return false
        return sha256HexRegex.matches(value.trim().lowercase())
    }

    internal fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    internal fun parseSemVer(raw: String): Triple<Int, Int, Int>? {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        val core = trimmed.substringBefore('-').substringBefore('+').trim()
        if (core.isEmpty()) return null
        val parts = core.split('.')
        if (parts.size !in 2..3) return null
        val major = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val minor = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val patch = if (parts.size == 3) {
            parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        } else {
            0
        }
        return Triple(major, minor, patch)
    }

    internal fun isRemoteNewer(remoteTag: String, currentVersionName: String): Boolean {
        val remote = parseSemVer(remoteTag) ?: return false
        val current = parseSemVer(currentVersionName) ?: return false
        if (remote.first != current.first) return remote.first > current.first
        if (remote.second != current.second) return remote.second > current.second
        return remote.third > current.third
    }

    internal fun selectPhoneApkAsset(assets: List<PhoneGitHubAsset>): PhoneGitHubAsset? {
        val candidates = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) &&
                (asset.size == 0L || asset.size in MIN_APK_BYTES..MAX_APK_BYTES) &&
                isAllowedReleaseAssetUrl(asset.browserDownloadUrl) &&
                asset.name.contains("phone", ignoreCase = true)
        }
        return candidates.firstOrNull { it.name.equals("phone-companion-release.apk", ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    internal fun extractDigestFromAsset(asset: PhoneGitHubAsset): String? {
        val raw = asset.digest?.trim() ?: return null
        if (!raw.startsWith("sha256:", ignoreCase = true)) return null
        val hex = raw.substringAfter(':').trim().lowercase()
        return hex.takeIf { isValidSha256Hex(it) }
    }

    internal fun parseSha256Sums(content: String, targetAssetName: String): String? {
        val targetBase = targetAssetName.substringAfterLast('/')
        for (line in content.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hex = parts[0].trim().lowercase()
            val fileToken = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (fileToken.equals(targetBase, ignoreCase = true) && isValidSha256Hex(hex)) {
                return hex
            }
        }
        return null
    }

    internal fun verifyCertDigestsMatch(installed: Set<String>, candidate: Set<String>): Boolean {
        return installed.isNotEmpty() && installed == candidate
    }

    private fun isValidApkHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    private fun getUpdateDir(context: Context): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun pruneOldUpdateFiles(context: Context, keepFile: File? = null, maxAgeMs: Long = 10L * 60_000L) {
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

    private fun verifyApkArchive(context: Context, apkFile: File): String? {
        val size = apkFile.length()
        if (size < MIN_APK_BYTES || size > MAX_APK_BYTES) {
            return "Invalid APK size ($size bytes)."
        }
        val header = ByteArray(4)
        val readCount = runCatching { FileInputStream(apkFile).use { it.read(header) } }.getOrDefault(0)
        if (readCount < 4 || !isValidApkHeader(header)) {
            return "Invalid APK payload (bad ZIP magic bytes)."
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
        } ?: return "Unreadable APK archive."

        if (archiveInfo.packageName != context.packageName) {
            return "Package name mismatch (${archiveInfo.packageName})."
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
        }.getOrNull() ?: return "Cannot inspect installed package."

        val candidateVersion = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedVersion = PackageInfoCompat.getLongVersionCode(installedInfo)
        if (candidateVersion <= installedVersion) {
            return "Already installed or older version (candidate=$candidateVersion <= installed=$installedVersion)."
        }

        val installedDigests = extractCertDigests(installedInfo)
        val candidateDigests = extractCertDigests(archiveInfo)
        if (!verifyCertDigestsMatch(installedDigests, candidateDigests)) {
            return "APK signing certificate mismatch."
        }

        return null
    }

    private fun readBoundedUtf8(url: String, userAgent: String, maxBytes: Long, accept: String? = null): Pair<Int, String> {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        if (accept != null) {
            reqBuilder.header("Accept", accept)
        }
        githubHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val src = resp.body?.source() ?: return resp.code to ""
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = src.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Response exceeded $maxBytes byte limit")
                }
                out.write(buf, 0, read)
            }
            return resp.code to out.toString(Charsets.UTF_8.name())
        }
    }

    suspend fun checkLatestRelease(context: Context): PhoneUpdateCheckResult = withContext(Dispatchers.IO) {
        runCatching {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val currentVersionName = pkgInfo.versionName ?: "0.0.0"
            val userAgent = "ProjCastPhone/$currentVersionName"

            val (code, body) = readBoundedUtf8(
                url = LATEST_RELEASE_URL,
                userAgent = userAgent,
                maxBytes = MAX_METADATA_BYTES,
                accept = "application/vnd.github+json"
            )
            if (code == 404) {
                return@runCatching PhoneUpdateCheckResult.Error("No GitHub release published yet")
            }
            if (code !in 200..299) {
                return@runCatching PhoneUpdateCheckResult.Error("GitHub API HTTP $code")
            }

            val release = json.decodeFromString<PhoneGitHubRelease>(body)
            if (release.draft || !isRemoteNewer(release.tagName, currentVersionName)) {
                return@runCatching PhoneUpdateCheckResult.UpToDate(currentVersionName, release.tagName)
            }

            val apkAsset = selectPhoneApkAsset(release.assets)
                ?: return@runCatching PhoneUpdateCheckResult.Error("No phone-companion APK asset in ${release.tagName}")

            var expectedSha = extractDigestFromAsset(apkAsset)
            if (expectedSha == null) {
                val sumsAsset = release.assets.firstOrNull {
                    it.name.equals("SHA256SUMS.txt", ignoreCase = true) &&
                        isAllowedReleaseAssetUrl(it.browserDownloadUrl) &&
                        it.size <= MAX_SHA256SUMS_BYTES
                }
                if (sumsAsset != null) {
                    val (sumsCode, sumsBody) = runCatching {
                        readBoundedUtf8(
                            url = sumsAsset.browserDownloadUrl,
                            userAgent = userAgent,
                            maxBytes = MAX_SHA256SUMS_BYTES
                        )
                    }.getOrDefault(0 to "")
                    if (sumsCode in 200..299) {
                        expectedSha = parseSha256Sums(sumsBody, apkAsset.name)
                    }
                }
            }

            if (expectedSha == null) {
                return@runCatching PhoneUpdateCheckResult.Error(
                    "Release ${release.tagName} is missing SHA-256 verification digest"
                )
            }

            PhoneUpdateCheckResult.UpdateAvailable(
                currentVersion = currentVersionName,
                latestTag = release.tagName,
                assetName = apkAsset.name,
                downloadUrl = apkAsset.browserDownloadUrl,
                expectedSha256Hex = expectedSha,
                sizeBytes = apkAsset.size
            )
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            PhoneUpdateCheckResult.Error("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    suspend fun downloadAndVerifyUpdate(
        context: Context,
        update: PhoneUpdateCheckResult.UpdateAvailable
    ): PhoneUpdateDownloadResult = withContext(Dispatchers.IO) {
        val tempFile = File(getUpdateDir(context), "projcast-phone-update.tmp")
        if (tempFile.exists()) tempFile.delete()

        runCatching {
            if (!isAllowedReleaseAssetUrl(update.downloadUrl)) {
                return@runCatching PhoneUpdateDownloadResult(false, error = "Blocked non-release download URL")
            }
            if (!isValidSha256Hex(update.expectedSha256Hex)) {
                return@runCatching PhoneUpdateDownloadResult(false, error = "Missing or invalid expected SHA-256 digest")
            }
            val req = Request.Builder()
                .url(update.downloadUrl)
                .header("User-Agent", "ProjCastPhone/${update.currentVersion}")
                .get()
                .build()

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L

            githubHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching PhoneUpdateDownloadResult(false, error = "Download HTTP ${resp.code}")
                }
                val src = resp.body?.source()
                    ?: return@runCatching PhoneUpdateDownloadResult(false, error = "Empty download body")

                FileOutputStream(tempFile).use { fos ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val read = src.read(buf)
                        if (read == -1) break
                        if (read > 0) {
                            totalBytes += read
                            if (totalBytes > MAX_APK_BYTES) {
                                throw IOException("APK exceeds maximum allowed size (50 MB)")
                            }
                            digest.update(buf, 0, read)
                            fos.write(buf, 0, read)
                        }
                    }
                }
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!constantTimeEquals(actualSha256, update.expectedSha256Hex)) {
                tempFile.delete()
                return@runCatching PhoneUpdateDownloadResult(false, error = "APK SHA-256 checksum mismatch")
            }

            val verifyError = verifyApkArchive(context, tempFile)
            if (verifyError != null) {
                tempFile.delete()
                return@runCatching PhoneUpdateDownloadResult(false, error = verifyError)
            }

            val targetFile = File(getUpdateDir(context), "projcast-phone-update-${UUID.randomUUID()}.apk")
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            pruneOldUpdateFiles(context, keepFile = targetFile)
            PhoneUpdateDownloadResult(true, file = targetFile)
        }.getOrElse { t ->
            if (tempFile.exists()) tempFile.delete()
            if (t is CancellationException) throw t
            PhoneUpdateDownloadResult(false, error = "${t.javaClass.simpleName}: ${t.message}")
        }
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
        val specific = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(specific)
            true
        } catch (_: ActivityNotFoundException) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
        } catch (_: SecurityException) {
            false
        }
    }
}
