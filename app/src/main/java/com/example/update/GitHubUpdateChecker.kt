package com.example.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long?,
    val publishedAt: String?
)

sealed class UpdateCheckResult {
    data object Idle : UpdateCheckResult()
    data object Checking : UpdateCheckResult()
    data class UpToDate(
        val currentVersion: String,
        val latest: GitHubReleaseInfo
    ) : UpdateCheckResult()

    data class UpdateAvailable(
        val currentVersion: String,
        val latest: GitHubReleaseInfo
    ) : UpdateCheckResult()

    data class NoReleases(val repo: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

sealed class UpdateDownloadState {
    data object Idle : UpdateDownloadState()
    data class Downloading(
        val tagName: String,
        val progressPercent: Int?,
        val bytesRead: Long,
        val totalBytes: Long
    ) : UpdateDownloadState()

    data class ReadyToInstall(
        val apkFile: File,
        val tagName: String
    ) : UpdateDownloadState()

    data class NeedsInstallPermission(
        val apkFile: File,
        val tagName: String
    ) : UpdateDownloadState()

    data class InstallerOpened(
        val apkFile: File,
        val tagName: String
    ) : UpdateDownloadState()

    data class Error(val message: String) : UpdateDownloadState()
}

/**
 * Checks a GitHub repository's latest release using the public GitHub Releases API,
 * downloads the APK into app-private cache, and launches the Android package installer.
 */
object GitHubUpdateChecker {

    const val DEFAULT_REPO = "oathzed/CastBeam"

    private val repoPattern = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
    private val versionSegmentPattern = Regex("\\d+")
    private const val MIN_VALID_APK_BYTES = 100L * 1024L
    private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Accepts "owner/repo", "github.com/owner/repo", or "https://github.com/owner/repo.git".
     * Returns normalized "owner/repo" or null if invalid.
     */
    fun normalizeRepo(raw: String): String? {
        var trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        trimmed = trimmed
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .removePrefix("github.com/")
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .removeSuffix(".git")

        val parts = trimmed.split('/').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val candidate = "${parts[0]}/${parts[1]}"
        return candidate.takeIf { repoPattern.matches(it) }
    }

    fun cleanVersionLabel(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    /**
     * Compares two version strings by numeric segments (e.g. "v90.0" > "89.0").
     */
    fun compareVersions(latestRaw: String, currentRaw: String): Int {
        val latestNums = versionSegmentPattern.findAll(latestRaw).mapNotNull { it.value.toIntOrNull() }.toList()
        val currentNums = versionSegmentPattern.findAll(currentRaw).mapNotNull { it.value.toIntOrNull() }.toList()
        if (latestNums.isEmpty() || currentNums.isEmpty()) {
            return cleanVersionLabel(latestRaw).compareTo(cleanVersionLabel(currentRaw), ignoreCase = true)
        }
        val maxLen = maxOf(latestNums.size, currentNums.size)
        for (i in 0 until maxLen) {
            val l = latestNums.getOrElse(i) { 0 }
            val c = currentNums.getOrElse(i) { 0 }
            if (l != c) return l.compareTo(c)
        }
        return 0
    }

    fun formatFileSize(bytes: Long?): String? {
        if (bytes == null || bytes <= 0L) return null
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    suspend fun fetchLatestRelease(
        repoInput: String,
        currentVersion: String = BuildConfig.VERSION_NAME
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val repo = normalizeRepo(repoInput)
            ?: return@withContext UpdateCheckResult.Error("Enter a valid GitHub repo like owner/repo.")

        val latestRequest = Request.Builder()
            .url("https://api.github.com/repos/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "CastBeam-Android/${currentVersion}")
            .build()

        runCatching {
            var latestJson: JSONObject? = null
            client.newCall(latestRequest).execute().use { response ->
                when (response.code) {
                    404 -> Unit // Fall through to /releases list (handles pre-releases, unflagged, or private repos)
                    403 -> {
                        return@withContext UpdateCheckResult.Error(
                            "GitHub API rate limit reached or repo is private. Try again later."
                        )
                    }
                    !in 200..299 -> {
                        return@withContext UpdateCheckResult.Error(
                            "GitHub returned HTTP ${response.code}. Check that $repo is public."
                        )
                    }
                    else -> {
                        latestJson = JSONObject(response.body?.string().orEmpty())
                    }
                }
            }

            if (latestJson == null) {
                val listRequest = Request.Builder()
                    .url("https://api.github.com/repos/$repo/releases?per_page=10")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "CastBeam-Android/${currentVersion}")
                    .build()

                client.newCall(listRequest).execute().use { listResponse ->
                    when (listResponse.code) {
                        404 -> {
                            return@withContext UpdateCheckResult.Error(
                                "GitHub repo '$repo' was not found or is private. Make it public to check updates without a token."
                            )
                        }
                        403 -> {
                            return@withContext UpdateCheckResult.Error(
                                "GitHub API rate limit reached or repo is private. Try again later."
                            )
                        }
                        !in 200..299 -> {
                            return@withContext UpdateCheckResult.Error(
                                "GitHub returned HTTP ${listResponse.code}. Check that $repo is public."
                            )
                        }
                    }

                    val arr = JSONArray(listResponse.body?.string().orEmpty())
                    val candidates = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        if (!obj.optBoolean("draft", false)) {
                            candidates.add(obj)
                        }
                    }
                    if (candidates.isEmpty()) {
                        return@withContext UpdateCheckResult.NoReleases(repo)
                    }
                    // Prefer the newest non-draft release that includes an .apk asset
                    latestJson = candidates.firstOrNull { parseReleaseJson(it, repo).apkDownloadUrl != null }
                        ?: candidates.first()
                }
            }

            val info = parseReleaseJson(latestJson!!, repo)
            val newer = compareVersions(info.tagName, currentVersion) > 0
            if (newer) {
                UpdateCheckResult.UpdateAvailable(currentVersion = currentVersion, latest = info)
            } else {
                UpdateCheckResult.UpToDate(currentVersion = currentVersion, latest = info)
            }
        }.getOrElse { error ->
            UpdateCheckResult.Error(error.message ?: "Unable to reach GitHub.")
        }
    }

    private fun parseReleaseJson(json: JSONObject, repo: String): GitHubReleaseInfo {
        val tagName = json.optString("tag_name").trim()
        val htmlUrl = json.optString("html_url").trim()
            .ifBlank { "https://github.com/$repo/releases" }
        val title = json.optString("name").trim().ifBlank { tagName.ifBlank { "Latest Release" } }
        val notes = json.optString("body").trim()
        val publishedAt = json.optString("published_at").takeIf { it.isNotBlank() }?.take(10)

        var apkUrl: String? = null
        var apkSize: Long? = null
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").lowercase(Locale.US)
                val downloadUrl = asset.optString("browser_download_url").trim()
                if (name.endsWith(".apk") && downloadUrl.isNotBlank()) {
                    apkUrl = downloadUrl
                    apkSize = asset.optLong("size").takeIf { it > 0L }
                    break
                }
            }
        }

        return GitHubReleaseInfo(
            tagName = tagName.ifBlank { "latest" },
            versionName = cleanVersionLabel(tagName.ifBlank { title }),
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = apkSize,
            publishedAt = publishedAt
        )
    }

    suspend fun downloadApk(
        context: Context,
        release: GitHubReleaseInfo,
        onProgress: (UpdateDownloadState.Downloading) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val downloadUrl = release.apkDownloadUrl?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure(IllegalStateException("This release has no .apk asset attached."))

        val updatesDir = File(context.cacheDir, "updates").apply {
            if (exists()) {
                listFiles()?.forEach { runCatching { it.delete() } }
            }
            mkdirs()
        }
        val partFile = File(updatesDir, "castbeam-update.apk.part")
        val targetFile = File(updatesDir, "castbeam-update.apk")

        val request = Request.Builder()
            .url(downloadUrl)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "CastBeam-Android/${BuildConfig.VERSION_NAME}")
            .build()

        runCatching {
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Download failed (HTTP ${response.code}).")
                }
                val body = response.body ?: throw IllegalStateException("Empty download response.")
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: (release.apkSizeBytes ?: -1L)

                var bytesReadTotal = 0L
                var lastReportMs = 0L
                var lastPercent = -1
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            bytesReadTotal += read

                            val now = System.currentTimeMillis()
                            val pct = if (totalBytes > 0L) {
                                ((bytesReadTotal * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                null
                            }
                            if (pct != lastPercent || now - lastReportMs >= 150L) {
                                lastPercent = pct ?: -1
                                lastReportMs = now
                                onProgress(
                                    UpdateDownloadState.Downloading(
                                        tagName = release.tagName,
                                        progressPercent = pct,
                                        bytesRead = bytesReadTotal,
                                        totalBytes = totalBytes
                                    )
                                )
                            }
                        }
                        output.flush()
                    }
                }

                if (partFile.length() < MIN_VALID_APK_BYTES) {
                    partFile.delete()
                    throw IllegalStateException("Downloaded file is too small to be a valid APK.")
                }

                // Verify ZIP/APK local file header (PK\x03\x04)
                val header = ByteArray(4)
                partFile.inputStream().use { it.read(header) }
                val isZip = header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
                if (!isZip) {
                    partFile.delete()
                    throw IllegalStateException("Downloaded file is not a valid APK package.")
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                targetFile
            }
        }.onFailure {
            runCatching { partFile.delete() }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openInstallUnknownAppsSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Checks whether a downloaded APK can be installed over the currently installed app.
     * Returns a user-facing error message if incompatible, or null if compatible/unknown.
     */
    @Suppress("DEPRECATION")
    fun validateApkCompatibility(context: Context, apkFile: File): String? {
        if (!apkFile.exists()) return "Downloaded APK is missing. Tap Download & Install again."
        return runCatching {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                ?: return@runCatching null
            val installedInfo = pm.getPackageInfo(context.packageName, flags)

            val archivePkg = archiveInfo.packageName
            if (!archivePkg.isNullOrBlank() && archivePkg != context.packageName) {
                return@runCatching "Downloaded APK package ($archivePkg) does not match CastBeam."
            }

            val archiveVersionCode = getVersionCodeCompat(archiveInfo)
            val installedVersionCode = getVersionCodeCompat(installedInfo)
            if (archiveVersionCode in 1 until installedVersionCode) {
                return@runCatching "This update (build $archiveVersionCode) is older than your installed app (build $installedVersionCode). Android blocks downgrades."
            }

            val archiveCerts = extractCertSha256Set(archiveInfo)
            val installedCerts = extractCertSha256Set(installedInfo)
            if (archiveCerts.isNotEmpty() && installedCerts.isNotEmpty() &&
                archiveCerts.intersect(installedCerts).isEmpty()
            ) {
                val installedShort = installedCerts.first().replace(":", "").take(8)
                val updateShort = archiveCerts.first().replace(":", "").take(8)
                return@runCatching "Signing key mismatch (installed: $installedShort, update: $updateShort). Uninstall CastBeam once, then install this build from GitHub—after that, updates signed with the same key will install right over top."
            }
            null
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun getVersionCodeCompat(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(info: PackageInfo): Set<String> {
        val rawSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return rawSignatures.mapNotNull { sig ->
            runCatching {
                md.reset()
                md.digest(sig.toByteArray()).joinToString(":") { "%02X".format(it) }
            }.getOrNull()
        }.toSet()
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openExternalUrl(context: Context, rawUrl: String): Boolean {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "https" && scheme != "http") return false
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
