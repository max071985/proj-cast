package com.projcast.tv.diag

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

@Serializable
data class GitHubAsset(
    val name: String,
    val size: Long = 0L,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val digest: String? = null
)

@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList()
)

sealed class UpdateCheckResult {
    data class UpToDate(val currentVersion: String, val latestTag: String) : UpdateCheckResult()
    data class UpdateAvailable(
        val currentVersion: String,
        val latestTag: String,
        val assetName: String,
        val downloadUrl: String,
        val expectedSha256Hex: String,
        val sizeBytes: Long
    ) : UpdateCheckResult()

    data class Error(val message: String) : UpdateCheckResult()
}

data class UpdateDownloadResult(
    val success: Boolean,
    val file: File? = null,
    val error: String? = null
)

object GitHubReleaseUpdater {

    const val GITHUB_OWNER = "max071985"
    const val GITHUB_REPO = "proj-cast"
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val EXPECTED_DOWNLOAD_PREFIX = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/"
    private const val MAX_METADATA_BYTES = 256L * 1024L
    private const val MAX_SHA256SUMS_BYTES = 64L * 1024L

    private val json = Json { ignoreUnknownKeys = true }
    private val allowedExactHosts = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "objects-origin.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    internal fun isAllowedGitHubHost(host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean.isEmpty()) return false
        return clean in allowedExactHosts
    }

    internal fun isAllowedReleaseAssetUrl(url: String): Boolean {
        return url.trim().startsWith(EXPECTED_DOWNLOAD_PREFIX, ignoreCase = true)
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

    internal fun selectTvApkAsset(assets: List<GitHubAsset>): GitHubAsset? {
        val candidates = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) &&
                (asset.size == 0L || asset.size in OtaUpdater.MIN_APK_BYTES..OtaUpdater.MAX_APK_BYTES) &&
                isAllowedReleaseAssetUrl(asset.browserDownloadUrl) &&
                asset.name.contains("tv", ignoreCase = true)
        }
        return candidates.firstOrNull { it.name.equals("tv-receiver-release.apk", ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    internal fun extractDigestFromAsset(asset: GitHubAsset): String? {
        val raw = asset.digest?.trim() ?: return null
        if (!raw.startsWith("sha256:", ignoreCase = true)) return null
        val hex = raw.substringAfter(':').trim().lowercase()
        return hex.takeIf { ServerSecurity.isValidSha256Hex(it) }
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
            if (fileToken.equals(targetBase, ignoreCase = true) && ServerSecurity.isValidSha256Hex(hex)) {
                return hex
            }
        }
        return null
    }

    private fun buildPinnedGitHubClient(baseClient: OkHttpClient): OkHttpClient {
        return baseClient.newBuilder()
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (!url.isHttps || !isAllowedGitHubHost(url.host)) {
                    throw IOException("Blocked non-GitHub update host: ${url.host}")
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    private fun readBoundedUtf8(client: OkHttpClient, url: String, userAgent: String, maxBytes: Long, accept: String? = null): Pair<Int, String> {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        if (accept != null) {
            reqBuilder.header("Accept", accept)
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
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

    suspend fun checkLatestRelease(context: Context, baseClient: OkHttpClient): UpdateCheckResult = withContext(Dispatchers.IO) {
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
            val userAgent = "ProjCast/$currentVersionName"
            val client = buildPinnedGitHubClient(baseClient)

            val (code, body) = readBoundedUtf8(
                client = client,
                url = LATEST_RELEASE_URL,
                userAgent = userAgent,
                maxBytes = MAX_METADATA_BYTES,
                accept = "application/vnd.github+json"
            )
            if (code == 404) {
                return@runCatching UpdateCheckResult.Error("No GitHub release published yet")
            }
            if (code !in 200..299) {
                return@runCatching UpdateCheckResult.Error("GitHub API HTTP $code")
            }

            val release = json.decodeFromString<GitHubRelease>(body)
            if (release.draft) {
                return@runCatching UpdateCheckResult.UpToDate(currentVersionName, release.tagName)
            }
            if (!isRemoteNewer(release.tagName, currentVersionName)) {
                return@runCatching UpdateCheckResult.UpToDate(currentVersionName, release.tagName)
            }

            val apkAsset = selectTvApkAsset(release.assets)
                ?: return@runCatching UpdateCheckResult.Error("No tv-receiver APK asset in ${release.tagName}")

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
                            client = client,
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
                return@runCatching UpdateCheckResult.Error(
                    "Release ${release.tagName} is missing SHA-256 verification digest"
                )
            }

            UpdateCheckResult.UpdateAvailable(
                currentVersion = currentVersionName,
                latestTag = release.tagName,
                assetName = apkAsset.name,
                downloadUrl = apkAsset.browserDownloadUrl,
                expectedSha256Hex = expectedSha,
                sizeBytes = apkAsset.size
            )
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            UpdateCheckResult.Error("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    suspend fun downloadAndVerifyUpdate(
        context: Context,
        baseClient: OkHttpClient,
        update: UpdateCheckResult.UpdateAvailable
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        val tempFile = OtaUpdater.createTempUpdateFile(context)
        if (tempFile.exists()) tempFile.delete()

        runCatching {
            if (!isAllowedReleaseAssetUrl(update.downloadUrl)) {
                return@runCatching UpdateDownloadResult(false, error = "Blocked non-release download URL")
            }
            if (!ServerSecurity.isValidSha256Hex(update.expectedSha256Hex)) {
                return@runCatching UpdateDownloadResult(false, error = "Missing or invalid expected SHA-256 digest")
            }
            val client = buildPinnedGitHubClient(baseClient)
            val req = Request.Builder()
                .url(update.downloadUrl)
                .header("User-Agent", "ProjCast/${update.currentVersion}")
                .get()
                .build()

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching UpdateDownloadResult(false, error = "Download HTTP ${resp.code}")
                }
                val src = resp.body?.source()
                    ?: return@runCatching UpdateDownloadResult(false, error = "Empty download body")

                FileOutputStream(tempFile).use { fos ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val read = src.read(buf)
                        if (read == -1) break
                        if (read > 0) {
                            totalBytes += read
                            if (totalBytes > OtaUpdater.MAX_APK_BYTES) {
                                throw IOException("APK exceeds maximum allowed size (50 MB)")
                            }
                            digest.update(buf, 0, read)
                            fos.write(buf, 0, read)
                        }
                    }
                }
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!ServerSecurity.constantTimeEquals(actualSha256, update.expectedSha256Hex)) {
                tempFile.delete()
                return@runCatching UpdateDownloadResult(false, error = "APK SHA-256 checksum mismatch")
            }

            val verification = OtaUpdater.verifyApkArchive(context, tempFile, requireStrictUpgrade = true)
            if (!verification.valid) {
                tempFile.delete()
                return@runCatching UpdateDownloadResult(false, error = verification.error ?: "APK verification failed")
            }

            val targetFile = OtaUpdater.createTargetUpdateFile(context)
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            OtaUpdater.pruneOldUpdateFiles(context, keepFile = targetFile)
            UpdateDownloadResult(true, file = targetFile)
        }.getOrElse { t ->
            if (tempFile.exists()) tempFile.delete()
            if (t is CancellationException) throw t
            UpdateDownloadResult(false, error = "${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
