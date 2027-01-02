package com.getajob.tracker.data.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList()
)

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    @SerialName("content_type") val contentType: String? = null
)

@Serializable
data class ReleaseManifestDto(
    val packageName: String = "",
    val versionCode: Long = 0L,
    val versionName: String = "",
    val releaseTag: String = "",
    val apkAssetName: String = "",
    val apkAssetSize: Long = 0L,
    val sha256: String = "",
    val minimumSupportedSdk: Int = 0,
    val releaseNotes: String = ""
)

data class UpdateReleaseInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val checksumDownloadUrl: String?,
    val publishedAt: String? = null,
    val releasePageUrl: String? = null,
    val versionCode: Long? = null,
    val expectedSha256: String? = null,
    val manifestDownloadUrl: String? = null,
    val minimumSupportedSdk: Int? = null
)

sealed interface UpdateCheckResult {
    data object NotConfigured : UpdateCheckResult
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class UpdateAvailable(val release: UpdateReleaseInfo) : UpdateCheckResult
    data class Error(val message: String, val isRetryable: Boolean = false) : UpdateCheckResult
}

sealed interface ApkVerificationResult {
    data class Valid(val versionName: String, val versionCode: Long, val signerSha256: String) : ApkVerificationResult
    data class Rejected(val reason: String) : ApkVerificationResult
}

/**
 * Pure-JVM validator for GitHub Releases metadata, structured JSON release manifests,
 * numeric versionCode comparison, repository-scoped download URLs, ARM64 asset selection,
 * and SHA-256 verification.
 */
object GitHubUpdateValidator {

    const val RELEASE_MANIFEST_NAME = "release-manifest.json"

    private val TRUSTED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )
    private val CDN_REDIRECT_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )
    private val SEMVER_REGEX = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")
    private val SHA256_HEX_REGEX = Regex("""^[A-Fa-f0-9]{64}$""")
    private val SHA256_LINE_REGEX = Regex("""^([A-Fa-f0-9]{64})\s+\*?(.+)$""")
    private val REPO_SEGMENT_REGEX = Regex("""^[A-Za-z0-9._\-]{1,100}$""")
    private val manifestJson = Json { ignoreUnknownKeys = true }

    fun isConfigured(owner: String, repo: String): Boolean =
        REPO_SEGMENT_REGEX.matches(owner.trim()) && REPO_SEGMENT_REGEX.matches(repo.trim())

    fun isTrustedDownloadUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val afterScheme = trimmed.substring(8)
        val hostPart = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (hostPart.contains('@') || hostPart.contains(':')) return false
        return hostPart.lowercase(Locale.ENGLISH) in TRUSTED_HOSTS
    }

    /**
     * Strictly validates that a download URL is HTTPS and either belongs to the exact
     * configured repository's GitHub Releases download path or (during CDN redirects)
     * points to GitHub's signed release-asset CDN host.
     */
    fun isTrustedRepoReleaseUrl(
        url: String,
        owner: String,
        repo: String,
        allowCdnRedirect: Boolean = false
    ): Boolean {
        if (!isTrustedDownloadUrl(url)) return false
        if (!isConfigured(owner, repo)) return false
        val trimmed = url.trim()
        val afterScheme = trimmed.substring(8)
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').lowercase(Locale.ENGLISH)
        val path = "/" + afterScheme.substringAfter('/', missingDelimiterValue = "")
            .substringBefore('?')
            .substringBefore('#')
        if (host == "github.com") {
            val expectedDownloadPrefix = "/${owner.trim()}/${repo.trim()}/releases/download/"
            val expectedTagPrefix = "/${owner.trim()}/${repo.trim()}/releases/tag/"
            return path.startsWith(expectedDownloadPrefix, ignoreCase = true) ||
                path.startsWith(expectedTagPrefix, ignoreCase = true)
        }
        return allowCdnRedirect && host in CDN_REDIRECT_HOSTS
    }

    /**
     * Extracts a release tag strictly from an HTTPS GitHub `Location` redirect pointing at
     * `https://github.com/{owner}/{repo}/releases/tag/<tag>`. Rejects query/fragment/userinfo
     * injection, non-HTTPS schemes, and any other repository.
     */
    fun extractReleaseTagFromLocation(location: String?, owner: String, repo: String): String? {
        val raw = location?.trim().orEmpty()
        if (raw.isEmpty() || !isConfigured(owner, repo)) return null
        if (!raw.startsWith("https://", ignoreCase = true)) return null
        if (raw.contains('?') || raw.contains('#')) return null
        val afterScheme = raw.substring(8)
        val host = afterScheme.substringBefore('/')
        if (!host.equals("github.com", ignoreCase = true)) return null
        val path = "/" + afterScheme.substringAfter('/', missingDelimiterValue = "")
        val prefix = "/${owner.trim()}/${repo.trim()}/releases/tag/"
        if (!path.startsWith(prefix, ignoreCase = true)) return null
        val tag = path.substring(prefix.length).trim()
        if (tag.isEmpty() || tag.contains('/') || tag.contains('\\') || tag.contains("..")) return null
        return if (parseSemVer(tag) != null) tag else null
    }

    /**
     * Resolves a safe, tag-specific GitHub Releases URL for [release] strictly under the
     * configured repository (`https://github.com/{owner}/{repo}/releases/tag/{tag}`).
     * Never falls back to an unrelated `/releases/latest` URL or untrusted host.
     */
    fun resolveTrustedReleasePageUrl(
        release: UpdateReleaseInfo?,
        owner: String,
        repo: String
    ): String? {
        if (release == null || !isConfigured(owner, repo)) return null
        val tag = release.tagName.trim()
        if (tag.isEmpty() || parseSemVer(tag) == null) return null
        val expected = "https://github.com/${owner.trim()}/${repo.trim()}/releases/tag/$tag"
        val candidate = release.releasePageUrl?.trim()
        if (!candidate.isNullOrEmpty() &&
            isTrustedRepoReleaseUrl(candidate, owner, repo, allowCdnRedirect = false) &&
            candidate.equals(expected, ignoreCase = true)
        ) {
            return expected
        }
        return expected
    }

    /** Parses `v1.2.3` or `1.2.3` into `(major, minor, patch)`, or null if malformed. */
    fun parseSemVer(raw: String): Triple<Int, Int, Int>? {
        val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
        val maj = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        val pat = m.groupValues[3].toIntOrNull() ?: return null
        return Triple(maj, min, pat)
    }

    /** Returns `> 0` if `candidate` is strictly newer than `current`, `0` if equal, `< 0` if older or invalid. */
    fun compareVersions(candidate: String, current: String): Int {
        val c = parseSemVer(candidate) ?: return -1
        val cur = parseSemVer(current) ?: return -1
        return when {
            c.first != cur.first -> c.first.compareTo(cur.first)
            c.second != cur.second -> c.second.compareTo(cur.second)
            else -> c.third.compareTo(cur.third)
        }
    }

    fun selectArm64ApkAsset(
        release: GitHubReleaseDto,
        owner: String? = null,
        repo: String? = null
    ): GitHubAssetDto? = release.assets.firstOrNull { asset ->
        val lower = asset.name.lowercase(Locale.ENGLISH)
        val urlOk = if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) {
            isTrustedRepoReleaseUrl(asset.browserDownloadUrl, owner, repo, allowCdnRedirect = false)
        } else {
            isTrustedDownloadUrl(asset.browserDownloadUrl)
        }
        lower.endsWith(".apk") &&
            (lower.contains("arm64-v8a") || lower.contains("arm64")) &&
            !lower.contains("armeabi") &&
            !lower.contains("debug") &&
            urlOk
    }

    fun selectManifestAsset(
        release: GitHubReleaseDto,
        owner: String,
        repo: String
    ): GitHubAssetDto? = release.assets.firstOrNull { asset ->
        asset.name.equals(RELEASE_MANIFEST_NAME, ignoreCase = true) &&
            isTrustedRepoReleaseUrl(asset.browserDownloadUrl, owner, repo, allowCdnRedirect = false)
    }

    fun selectChecksumAsset(
        release: GitHubReleaseDto,
        owner: String? = null,
        repo: String? = null
    ): GitHubAssetDto? = release.assets.firstOrNull { asset ->
        val lower = asset.name.lowercase(Locale.ENGLISH)
        val urlOk = if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) {
            isTrustedRepoReleaseUrl(asset.browserDownloadUrl, owner, repo, allowCdnRedirect = false)
        } else {
            isTrustedDownloadUrl(asset.browserDownloadUrl)
        }
        (lower == "sha256sums.txt" || lower.endsWith(".sha256")) && urlOk
    }

    /**
     * Parses and validates every field of a structured `release-manifest.json` against the
     * GitHub Release DTO, package identity, installed numeric `versionCode`, and device SDK.
     * Uses numeric `versionCode` as the authoritative comparison.
     */
    fun evaluateReleaseWithManifest(
        release: GitHubReleaseDto,
        manifestText: String,
        expectedPackageName: String,
        currentVersionName: String,
        currentVersionCode: Long,
        deviceSdkInt: Int,
        owner: String,
        repo: String
    ): UpdateCheckResult {
        if (release.draft || release.prerelease) {
            return UpdateCheckResult.UpToDate(currentVersionName)
        }
        val manifest = runCatching {
            manifestJson.decodeFromString(ReleaseManifestDto.serializer(), manifestText)
        }.getOrElse {
            return UpdateCheckResult.Error("Release manifest JSON is invalid.")
        }

        if (manifest.packageName != expectedPackageName) {
            return UpdateCheckResult.Error("Release manifest package name mismatch.")
        }
        if (manifest.versionCode <= 0L) {
            return UpdateCheckResult.Error("Release manifest versionCode is invalid.")
        }
        val parsedVer = parseSemVer(manifest.versionName)
            ?: return UpdateCheckResult.Error("Release manifest versionName is invalid.")
        val normalizedVersion = "${parsedVer.first}.${parsedVer.second}.${parsedVer.third}"
        if (manifest.releaseTag.isBlank() || manifest.releaseTag.trim() != release.tagName.trim()) {
            return UpdateCheckResult.Error("Release manifest tag does not match GitHub release tag.")
        }
        if (manifest.minimumSupportedSdk !in 21..36) {
            return UpdateCheckResult.Error("Release manifest minimumSupportedSdk is invalid.")
        }
        if (!SHA256_HEX_REGEX.matches(manifest.sha256.trim())) {
            return UpdateCheckResult.Error("Release manifest SHA-256 checksum is invalid.")
        }
        if (manifest.apkAssetName.isBlank() || manifest.apkAssetSize <= 0L) {
            return UpdateCheckResult.Error("Release manifest APK metadata is incomplete.")
        }
        if (manifest.apkAssetName.contains('/') || manifest.apkAssetName.contains('\\')) {
            return UpdateCheckResult.Error("Release manifest APK filename is invalid.")
        }

        // Authoritative numeric versionCode comparison (never lexicographic strings!).
        if (manifest.versionCode <= currentVersionCode) {
            return UpdateCheckResult.UpToDate(currentVersionName)
        }
        if (deviceSdkInt < manifest.minimumSupportedSdk) {
            return UpdateCheckResult.Error(
                "Update v$normalizedVersion requires Android API ${manifest.minimumSupportedSdk}+."
            )
        }

        val apkAsset = release.assets.firstOrNull {
            it.name == manifest.apkAssetName &&
                !it.name.lowercase(Locale.ENGLISH).contains("debug") &&
                !it.name.lowercase(Locale.ENGLISH).contains("armeabi") &&
                isTrustedRepoReleaseUrl(it.browserDownloadUrl, owner, repo, allowCdnRedirect = false)
        } ?: return UpdateCheckResult.Error("Manifest APK asset not found in trusted release assets.")

        if (apkAsset.size > 0L && apkAsset.size != manifest.apkAssetSize) {
            return UpdateCheckResult.Error("Release manifest APK size mismatch.")
        }

        val checksumAsset = selectChecksumAsset(release, owner, repo)
        val manifestAsset = selectManifestAsset(release, owner, repo)
        val safeNotes = manifest.releaseNotes.ifBlank { release.body.orEmpty() }.trim().take(1500)
        val safePageUrl = release.htmlUrl?.trim()?.takeIf {
            isTrustedRepoReleaseUrl(it, owner, repo, allowCdnRedirect = false)
        }
        val cleanPublishedDate = release.publishedAt?.trim()?.take(10)?.takeIf {
            it.matches(Regex("""\d{4}-\d{2}-\d{2}"""))
        }

        return UpdateCheckResult.UpdateAvailable(
            UpdateReleaseInfo(
                versionName = normalizedVersion,
                tagName = release.tagName.trim(),
                releaseNotes = safeNotes,
                apkAssetName = apkAsset.name,
                apkDownloadUrl = apkAsset.browserDownloadUrl.trim(),
                apkSizeBytes = manifest.apkAssetSize,
                checksumDownloadUrl = checksumAsset?.browserDownloadUrl?.trim(),
                publishedAt = cleanPublishedDate,
                releasePageUrl = safePageUrl,
                versionCode = manifest.versionCode,
                expectedSha256 = manifest.sha256.trim().lowercase(Locale.ENGLISH),
                manifestDownloadUrl = manifestAsset?.browserDownloadUrl?.trim(),
                minimumSupportedSdk = manifest.minimumSupportedSdk
            )
        )
    }

    /**
     * Fallback SemVer evaluation when checking a release DTO without fetching `release-manifest.json`.
     * Preserved for unit tests and legacy SHA256SUMS-only releases.
     */
    fun evaluateRelease(
        release: GitHubReleaseDto,
        currentVersionName: String,
        owner: String? = null,
        repo: String? = null
    ): UpdateCheckResult {
        if (release.draft || release.prerelease) {
            return UpdateCheckResult.UpToDate(currentVersionName)
        }
        val parsedVer = parseSemVer(release.tagName)
            ?: return UpdateCheckResult.Error("Latest release tag is invalid.")
        val normalizedVersion = "${parsedVer.first}.${parsedVer.second}.${parsedVer.third}"
        if (compareVersions(normalizedVersion, currentVersionName) <= 0) {
            return UpdateCheckResult.UpToDate(currentVersionName)
        }

        val arm64Apk = selectArm64ApkAsset(release, owner, repo)
            ?: return UpdateCheckResult.Error("No trusted ARM64 APK asset found in release v$normalizedVersion.")

        val checksumAsset = selectChecksumAsset(release, owner, repo)
        val notes = release.body?.trim().orEmpty().take(1500)
        val safePageUrl = release.htmlUrl?.trim()?.takeIf {
            if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) {
                isTrustedRepoReleaseUrl(it, owner, repo, allowCdnRedirect = false)
            } else {
                isTrustedDownloadUrl(it)
            }
        }
        val cleanPublishedDate = release.publishedAt?.trim()?.take(10)?.takeIf {
            it.matches(Regex("""\d{4}-\d{2}-\d{2}"""))
        }
        return UpdateCheckResult.UpdateAvailable(
            UpdateReleaseInfo(
                versionName = normalizedVersion,
                tagName = release.tagName.trim(),
                releaseNotes = notes,
                apkAssetName = arm64Apk.name,
                apkDownloadUrl = arm64Apk.browserDownloadUrl.trim(),
                apkSizeBytes = arm64Apk.size,
                checksumDownloadUrl = checksumAsset?.browserDownloadUrl?.trim(),
                publishedAt = cleanPublishedDate,
                releasePageUrl = safePageUrl
            )
        )
    }

    /** Extracts the expected SHA-256 hex digest for [targetFileName] from `SHA256SUMS.txt`. */
    fun parseExpectedSha256(manifestText: String, targetFileName: String): String? {
        val targetBase = targetFileName.trim().substringAfterLast('/')
        for (line in manifestText.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val m = SHA256_LINE_REGEX.matchEntire(trimmed) ?: continue
            val digest = m.groupValues[1].lowercase(Locale.ENGLISH)
            val fileName = m.groupValues[2].trim().substringAfterLast('/')
            if (fileName.equals(targetBase, ignoreCase = true)) {
                return digest
            }
        }
        return null
    }

    fun constantTimeEqualsHex(expected: String, actual: String): Boolean {
        val a = expected.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        val b = actual.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
}
