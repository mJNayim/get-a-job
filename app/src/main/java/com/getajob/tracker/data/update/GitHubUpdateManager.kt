package com.getajob.tracker.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.getajob.tracker.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class UpdateFailureStage {
    CHECK,
    DOWNLOAD,
    VALIDATION,
    INSTALL
}

class UpdateFlowException(
    val stage: UpdateFailureStage,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Self-contained, encrypted-DB-independent GitHub Releases updater.
 *
 * Security invariants:
 * - Strictly HTTPS against the configured repository's GitHub Releases URLs (and GitHub CDN redirects).
 * - Validates structured `release-manifest.json` (authoritative numeric `versionCode`, package name,
 *   release tag, APK filename, exact byte size, SHA-256, minimum SDK, and release notes).
 * - Falls back to `SHA256SUMS.txt` only when no manifest asset exists on a legacy release.
 * - Verifies package name matches `BuildConfig.APPLICATION_ID`.
 * - Verifies `versionCode` strictly increases (blocks downgrades).
 * - Verifies signing certificate SHA-256 matches `BuildConfig.EXPECTED_SIGNER_SHA256`.
 * - Never silently installs; hands off via `FileProvider` to Android's standard Package Installer.
 * - Deletes failed/corrupt/rejected temp APK files immediately.
 */
class GitHubUpdateManager(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultClient(),
    private val owner: String = BuildConfig.GITHUB_REPO_OWNER,
    private val repo: String = BuildConfig.GITHUB_REPO_NAME,
    private val expectedPackageName: String = BuildConfig.APPLICATION_ID,
    private val expectedSignerSha256: String = BuildConfig.EXPECTED_SIGNER_SHA256,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    private val apiBaseUrl: String = "https://api.github.com",
    private val deviceSdkInt: Int = Build.VERSION.SDK_INT,
    private val enableHtmlLatestFallback: Boolean = true
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val updatesDir: File get() = File(context.applicationContext.cacheDir, UPDATES_DIR_NAME)

    fun isConfigured(): Boolean = GitHubUpdateValidator.isConfigured(owner, repo)

    suspend fun checkForUpdate(): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext UpdateCheckResult.NotConfigured

        val url = "${apiBaseUrl.trimEnd('/')}/repos/${owner.trim()}/${repo.trim()}/releases/latest"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "GetAJob-Android/${currentVersionName}")
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> {
                        val body = resp.body.string()
                        val dto = runCatching {
                            json.decodeFromString(GitHubReleaseDto.serializer(), body)
                        }.getOrElse {
                            return@use UpdateCheckResult.Error(
                                "Invalid release metadata received from GitHub.",
                                isRetryable = false
                            )
                        }
                        if (dto.draft || dto.prerelease) {
                            return@use UpdateCheckResult.UpToDate(currentVersionName)
                        }
                        val manifestAsset = GitHubUpdateValidator.selectManifestAsset(dto, owner, repo)
                        if (manifestAsset != null) {
                            val manifestText = executeTrustedGet(manifestAsset.browserDownloadUrl) { mResp ->
                                if (!mResp.isSuccessful) error("Manifest download failed (HTTP ${mResp.code}).")
                                mResp.body.string()
                            }
                            GitHubUpdateValidator.evaluateReleaseWithManifest(
                                release = dto,
                                manifestText = manifestText,
                                expectedPackageName = expectedPackageName,
                                currentVersionName = currentVersionName,
                                currentVersionCode = currentVersionCode,
                                deviceSdkInt = deviceSdkInt,
                                owner = owner,
                                repo = repo
                            )
                        } else {
                            GitHubUpdateValidator.evaluateRelease(
                                release = dto,
                                currentVersionName = currentVersionName,
                                owner = owner,
                                repo = repo
                            )
                        }
                    }
                    404 -> UpdateCheckResult.Error("No published releases found.")
                    403, 429 -> (if (enableHtmlLatestFallback) checkViaLatestRedirectFallback() else null)
                        ?: UpdateCheckResult.Error("GitHub rate limit reached. Try again later.", isRetryable = true)
                    in 500..599 -> UpdateCheckResult.Error("Update check failed (HTTP ${resp.code}).", isRetryable = true)
                    else -> UpdateCheckResult.Error("Update check failed (HTTP ${resp.code}).")
                }
            }
        }.getOrElse { err ->
            UpdateCheckResult.Error("Unable to reach GitHub (${err.javaClass.simpleName}).", isRetryable = true)
        }
    }

    /**
     * Secure fallback when `api.github.com` returns 403/429 (common on shared CGNAT IPs):
     * resolves the repo's official HTTPS `/releases/latest` redirect (published non-draft,
     * non-prerelease releases only), then downloads and strictly validates `release-manifest.json`
     * with all 9 fields before returning `UpdateAvailable`. Zero security checks are bypassed.
     */
    private fun checkViaLatestRedirectFallback(): UpdateCheckResult? = runCatching {
        val latestUrl = "https://github.com/${owner.trim()}/${repo.trim()}/releases/latest"
        val req = Request.Builder()
            .url(latestUrl)
            .header("User-Agent", "GetAJob-Android/${currentVersionName}")
            .get()
            .build()
        val tag = httpClient.newCall(req).execute().use { resp ->
            if (resp.code !in 301..303 && resp.code != 307 && resp.code != 308) return@runCatching null
            GitHubUpdateValidator.extractReleaseTagFromLocation(resp.header("Location"), owner, repo)
                ?: return@runCatching null
        }
        val baseDownload = "https://github.com/${owner.trim()}/${repo.trim()}/releases/download/$tag"
        val manifestUrl = "$baseDownload/${GitHubUpdateValidator.RELEASE_MANIFEST_NAME}"
        val manifestText = executeTrustedGet(manifestUrl) { mResp ->
            if (!mResp.isSuccessful) return@executeTrustedGet null
            mResp.body.string()
        } ?: return@runCatching null

        val parsedManifest = runCatching {
            json.decodeFromString(ReleaseManifestDto.serializer(), manifestText)
        }.getOrNull() ?: return@runCatching UpdateCheckResult.Error("Release manifest JSON is invalid.")

        val syntheticDto = GitHubReleaseDto(
            tagName = tag,
            draft = false,
            prerelease = false,
            htmlUrl = "https://github.com/${owner.trim()}/${repo.trim()}/releases/tag/$tag",
            body = parsedManifest.releaseNotes,
            assets = listOf(
                GitHubAssetDto(
                    name = parsedManifest.apkAssetName,
                    size = parsedManifest.apkAssetSize,
                    browserDownloadUrl = "$baseDownload/${parsedManifest.apkAssetName}"
                ),
                GitHubAssetDto(
                    name = GitHubUpdateValidator.RELEASE_MANIFEST_NAME,
                    size = manifestText.toByteArray(Charsets.UTF_8).size.toLong(),
                    browserDownloadUrl = manifestUrl
                ),
                GitHubAssetDto(
                    name = "SHA256SUMS.txt",
                    size = 0L,
                    browserDownloadUrl = "$baseDownload/SHA256SUMS.txt"
                )
            )
        )
        GitHubUpdateValidator.evaluateReleaseWithManifest(
            release = syntheticDto,
            manifestText = manifestText,
            expectedPackageName = expectedPackageName,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            deviceSdkInt = deviceSdkInt,
            owner = owner,
            repo = repo
        )
    }.getOrNull()

    suspend fun downloadAndVerifyUpdate(
        release: UpdateReleaseInfo,
        onProgress: (percent: Int) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!GitHubUpdateValidator.isTrustedRepoReleaseUrl(release.apkDownloadUrl, owner, repo, allowCdnRedirect = false)) {
            return@withContext Result.failure(
                UpdateFlowException(UpdateFailureStage.VALIDATION, "Untrusted update download URL.")
            )
        }
        val expectedSha = when {
            !release.expectedSha256.isNullOrBlank() -> release.expectedSha256.trim().lowercase(Locale.ENGLISH)
            release.checksumDownloadUrl != null -> {
                if (!GitHubUpdateValidator.isTrustedRepoReleaseUrl(release.checksumDownloadUrl, owner, repo, allowCdnRedirect = false)) {
                    return@withContext Result.failure(
                        UpdateFlowException(UpdateFailureStage.VALIDATION, "Untrusted checksum manifest URL.")
                    )
                }
                null
            }
            else -> return@withContext Result.failure(
                UpdateFlowException(
                    UpdateFailureStage.VALIDATION,
                    "Release is missing integrity manifest (release-manifest.json or SHA256SUMS.txt)."
                )
            )
        }

        cleanupStaleUpdates()
        updatesDir.mkdirs()
        val destFile = File(updatesDir, "update_${release.versionName}_arm64.apk")
        val partFile = File(updatesDir, "${destFile.name}.part")

        try {
            // 1. Resolve expected SHA-256 (from validated manifest or SHA256SUMS.txt).
            val resolvedExpectedSha = expectedSha ?: executeTrustedGet(release.checksumDownloadUrl!!) { resp ->
                if (!resp.isSuccessful) {
                    throw UpdateFlowException(UpdateFailureStage.DOWNLOAD, "Checksum download failed (HTTP ${resp.code}).")
                }
                val text = resp.body.string()
                GitHubUpdateValidator.parseExpectedSha256(text, release.apkAssetName)
                    ?: throw UpdateFlowException(
                        UpdateFailureStage.VALIDATION,
                        "Checksum entry for ${release.apkAssetName} not found in manifest."
                    )
            }

            // 2. Stream APK to cache/app_updates/ while computing SHA-256 and reporting progress.
            val md = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var httpStatus = 0
            executeTrustedGet(release.apkDownloadUrl) { resp ->
                httpStatus = resp.code
                if (!resp.isSuccessful) {
                    throw UpdateFlowException(UpdateFailureStage.DOWNLOAD, "APK download failed (HTTP ${resp.code}).")
                }
                val totalBytes = resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                    ?: release.apkSizeBytes.takeIf { it > 0L }
                    ?: -1L
                android.util.Log.i(
                    LOG_TAG,
                    "download_start version=${release.versionName} http=$httpStatus expectedBytes=${release.apkSizeBytes} contentLength=$totalBytes"
                )
                val buf = ByteArray(32 * 1024)
                resp.body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            if (r == 0) continue
                            if (written + r > MAX_APK_BYTES) {
                                throw UpdateFlowException(UpdateFailureStage.VALIDATION, "Update APK exceeds maximum allowed size.")
                            }
                            md.update(buf, 0, r)
                            output.write(buf, 0, r)
                            written += r
                            if (totalBytes > 0L) {
                                onProgress(((written * 100L) / totalBytes).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
            }
            android.util.Log.i(LOG_TAG, "download_finished version=${release.versionName} http=$httpStatus writtenBytes=$written")

            // 3. Verify exact byte size when declared in manifest/release metadata.
            if (release.apkSizeBytes > 0L && written != release.apkSizeBytes) {
                android.util.Log.w(LOG_TAG, "validation_size_mismatch expected=${release.apkSizeBytes} actual=$written")
                partFile.delete()
                return@withContext Result.failure(
                    UpdateFlowException(
                        UpdateFailureStage.VALIDATION,
                        "APK size mismatch (expected ${release.apkSizeBytes} B, got $written B)."
                    )
                )
            }

            // 4. Verify SHA-256 digest strictly before moving or inspecting APK.
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (!GitHubUpdateValidator.constantTimeEqualsHex(resolvedExpectedSha, actualSha)) {
                android.util.Log.w(LOG_TAG, "validation_sha_mismatch expectedPrefix=${resolvedExpectedSha.take(8)} actualPrefix=${actualSha.take(8)}")
                partFile.delete()
                return@withContext Result.failure(
                    UpdateFlowException(UpdateFailureStage.VALIDATION, "SHA-256 mismatch — update rejected.")
                )
            }

            // 4b. Verify ZIP structure integrity before asking Android PackageManager to parse it.
            val zipOk = runCatching {
                java.util.zip.ZipFile(partFile).use { zf ->
                    zf.getEntry("AndroidManifest.xml") != null
                }
            }.getOrDefault(false)
            if (!zipOk) {
                android.util.Log.w(LOG_TAG, "validation_zip_invalid bytes=$written")
                partFile.delete()
                return@withContext Result.failure(
                    UpdateFlowException(UpdateFailureStage.VALIDATION, "Downloaded APK archive is corrupted.")
                )
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            // 5. Verify Android package ID, strictly higher versionCode, manifest versionCode match, and production signer SHA-256!
            when (val pkgCheck = verifyArchiveIdentity(destFile, expectedVersionCode = release.versionCode)) {
                is ApkVerificationResult.Valid -> {
                    android.util.Log.i(
                        LOG_TAG,
                        "validation_ok version=${pkgCheck.versionName} vc=${pkgCheck.versionCode} bytes=${destFile.length()}"
                    )
                    onProgress(100)
                    Result.success(destFile)
                }
                is ApkVerificationResult.Rejected -> {
                    android.util.Log.w(LOG_TAG, "validation_rejected reason=${pkgCheck.reason}")
                    destFile.delete()
                    Result.failure(UpdateFlowException(UpdateFailureStage.VALIDATION, pkgCheck.reason))
                }
            }
        } catch (e: UpdateFlowException) {
            android.util.Log.w(LOG_TAG, "flow_error stage=${e.stage} msg=${e.message}")
            partFile.delete()
            destFile.delete()
            Result.failure(e)
        } catch (e: Exception) {
            android.util.Log.w(LOG_TAG, "download_exception type=${e.javaClass.simpleName}")
            partFile.delete()
            destFile.delete()
            Result.failure(
                UpdateFlowException(
                    UpdateFailureStage.DOWNLOAD,
                    e.message ?: "Unable to download update (${e.javaClass.simpleName}).",
                    e
                )
            )
        }
    }

    @Suppress("DEPRECATION")
    fun verifyArchiveIdentity(
        apkFile: File,
        expectedVersionCode: Long? = null
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return ApkVerificationResult.Rejected("Downloaded APK file is missing or empty.")
        }
        val pm = context.packageManager
        val rawFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Request both GET_SIGNING_CERTIFICATES and GET_SIGNATURES: some Android 13 OEM
            // builds (e.g. Realme RMX3516) leave PackageInfo.signingInfo null when only
            // GET_SIGNING_CERTIFICATES is passed to getPackageArchiveInfo().
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(rawFlags.toLong()))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, rawFlags)
        } ?: return ApkVerificationResult.Rejected("Downloaded file is not a valid Android APK.")

        if (info.packageName != expectedPackageName) {
            return ApkVerificationResult.Rejected("Package ID mismatch (${info.packageName}).")
        }
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        if (archiveVersionCode <= currentVersionCode) {
            return ApkVerificationResult.Rejected("Update versionCode ($archiveVersionCode) is not newer than installed ($currentVersionCode).")
        }
        if (expectedVersionCode != null && archiveVersionCode != expectedVersionCode) {
            return ApkVerificationResult.Rejected("APK versionCode ($archiveVersionCode) does not match manifest ($expectedVersionCode).")
        }

        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val sInfo = info.signingInfo
            sInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
                ?: sInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
                ?: info.signatures?.firstOrNull()?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return ApkVerificationResult.Rejected("APK signing certificate is missing.")

        val actualSigner = MessageDigest.getInstance("SHA-256")
            .digest(sigBytes)
            .joinToString("") { "%02x".format(it) }
            .lowercase(Locale.ENGLISH)
        if (!GitHubUpdateValidator.constantTimeEqualsHex(expectedSignerSha256, actualSigner)) {
            return ApkVerificationResult.Rejected("APK signature does not match the installed app.")
        }

        return ApkVerificationResult.Valid(
            versionName = info.versionName.orEmpty(),
            versionCode = archiveVersionCode,
            signerSha256 = actualSigner
        )
    }

    fun canRequestPackageInstalls(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }

    fun createUnknownAppsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun <T> executeTrustedGet(initialUrl: String, block: (okhttp3.Response) -> T): T {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (!GitHubUpdateValidator.isTrustedRepoReleaseUrl(
                    url = currentUrl,
                    owner = owner,
                    repo = repo,
                    allowCdnRedirect = redirects > 0
                )
            ) {
                throw SecurityException("Untrusted update download host.")
            }
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "GetAJob-Android/${currentVersionName}")
                .get()
                .build()
            val resp = httpClient.newCall(req).execute()
            if (resp.code in 301..303 || resp.code == 307 || resp.code == 308) {
                val location = resp.header("Location")?.trim()
                resp.close()
                if (location.isNullOrBlank()) {
                    throw SecurityException("Redirect response missing Location header.")
                }
                if (++redirects > MAX_REDIRECTS) {
                    throw SecurityException("Too many redirects while downloading update.")
                }
                val resolved = resp.request.url.resolve(location)?.toString()
                    ?: throw SecurityException("Redirect Location URL is invalid.")
                currentUrl = resolved
                continue
            }
            return resp.use(block)
        }
    }

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun cleanupStaleUpdates(): Int {
        if (!updatesDir.exists()) return 0
        var removed = 0
        updatesDir.listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) removed++
        }
        return removed
    }

    companion object {
        private const val LOG_TAG = "GitHubUpdate"
        const val UPDATES_DIR_NAME = "app_updates"
        const val MAX_APK_BYTES = 80L * 1024L * 1024L
        const val MAX_REDIRECTS = 5

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
