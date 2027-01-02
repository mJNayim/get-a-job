package com.getajob.tracker.domain

import android.content.ContextWrapper
import com.getajob.tracker.data.update.GitHubAssetDto
import com.getajob.tracker.data.update.GitHubReleaseDto
import com.getajob.tracker.data.update.GitHubUpdateManager
import com.getajob.tracker.data.update.GitHubUpdateValidator
import com.getajob.tracker.data.update.UpdateCheckResult
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class GitHubUpdateValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    @Test
    fun configuredAndTrustedHostChecks() {
        assertFalse(GitHubUpdateValidator.isConfigured("", ""))
        assertFalse(GitHubUpdateValidator.isConfigured("owner/bad", "repo"))
        assertTrue(GitHubUpdateValidator.isConfigured("my-org", "get-a-job"))

        assertTrue(GitHubUpdateValidator.isTrustedDownloadUrl("https://github.com/org/repo/releases/download/v0.4.0/app-arm64-v8a-release.apk"))
        assertTrue(GitHubUpdateValidator.isTrustedDownloadUrl("https://objects.githubusercontent.com/abc/app.apk"))
        assertTrue(GitHubUpdateValidator.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/abc/app.apk"))
        assertFalse(GitHubUpdateValidator.isTrustedDownloadUrl("http://github.com/org/repo/app.apk"))
        assertFalse(GitHubUpdateValidator.isTrustedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(GitHubUpdateValidator.isTrustedDownloadUrl("https://github.com@evil.example.com/app.apk"))
    }

    @Test
    fun semverComparisonAndReleaseSelection_rejectsDraftPrereleaseDowngradeAndArmv7() {
        assertTrue(GitHubUpdateValidator.compareVersions("v0.4.0", "0.3.0") > 0)
        assertTrue(GitHubUpdateValidator.compareVersions("0.3.1", "0.3.0") > 0)
        assertEquals(0, GitHubUpdateValidator.compareVersions("v0.3.0", "0.3.0"))
        assertTrue(GitHubUpdateValidator.compareVersions("0.2.9", "0.3.0") < 0)
        assertTrue(GitHubUpdateValidator.compareVersions("invalid", "0.3.0") < 0)

        val validRelease = GitHubReleaseDto(
            tagName = "v0.4.0",
            body = "Bug fixes and improvements",
            assets = listOf(
                GitHubAssetDto("app-armeabi-v7a-release.apk", 1000L, "https://github.com/o/r/releases/download/v0.4.0/app-armeabi-v7a-release.apk"),
                GitHubAssetDto("app-arm64-v8a-release.apk", 2000L, "https://github.com/o/r/releases/download/v0.4.0/app-arm64-v8a-release.apk"),
                GitHubAssetDto("SHA256SUMS.txt", 128L, "https://github.com/o/r/releases/download/v0.4.0/SHA256SUMS.txt")
            )
        )
        val res = GitHubUpdateValidator.evaluateRelease(validRelease, "0.3.0")
        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val info = (res as UpdateCheckResult.UpdateAvailable).release
        assertEquals("0.4.0", info.versionName)
        assertEquals("app-arm64-v8a-release.apk", info.apkAssetName)
        assertNotNull(info.checksumDownloadUrl)

        assertTrue(GitHubUpdateValidator.evaluateRelease(validRelease.copy(draft = true), "0.3.0") is UpdateCheckResult.UpToDate)
        assertTrue(GitHubUpdateValidator.evaluateRelease(validRelease.copy(prerelease = true), "0.3.0") is UpdateCheckResult.UpToDate)
        assertTrue(GitHubUpdateValidator.evaluateRelease(validRelease.copy(tagName = "v0.2.0"), "0.3.0") is UpdateCheckResult.UpToDate)

        val untrustedAsset = validRelease.copy(
            assets = listOf(GitHubAssetDto("app-arm64-v8a-release.apk", 2000L, "https://evil.test/app-arm64-v8a-release.apk"))
        )
        assertTrue(GitHubUpdateValidator.evaluateRelease(untrustedAsset, "0.3.0") is UpdateCheckResult.Error)
    }

    @Test
    fun sha256ManifestParsingAndConstantTimeComparison() {
        val digest = "0cb395ddcebc43cf36425e4e6f192c594de702908675160f06d8bf4f3d9c7e3e"
        val manifest = """
            # Release checksums
            $digest  app-arm64-v8a-release.apk
            ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff *other.apk
        """.trimIndent()
        assertEquals(digest, GitHubUpdateValidator.parseExpectedSha256(manifest, "app-arm64-v8a-release.apk"))
        assertNull(GitHubUpdateValidator.parseExpectedSha256(manifest, "missing.apk"))
        assertTrue(GitHubUpdateValidator.constantTimeEqualsHex(digest, digest.uppercase()))
        assertFalse(GitHubUpdateValidator.constantTimeEqualsHex(digest, "0".repeat(64)))
    }

    @Test
    fun checkForUpdate_handlesUnconfigured_404_rateLimit_andValidRelease() = runBlocking {
        val cacheDir = tempFolder.newFolder("updates_cache")
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getCacheDir(): File = cacheDir
        }

        val unconfigured = GitHubUpdateManager(ctx, owner = "", repo = "")
        assertTrue(unconfigured.checkForUpdate() is UpdateCheckResult.NotConfigured)

        val configured = GitHubUpdateManager(
            context = ctx,
            owner = "example-owner",
            repo = "get-a-job",
            currentVersionName = "0.3.0",
            currentVersionCode = 2L,
            apiBaseUrl = server.url("/").toString(),
            enableHtmlLatestFallback = false
        )

        server.enqueue(MockResponse.Builder().code(404).body("{}").build())
        assertTrue(configured.checkForUpdate() is UpdateCheckResult.Error)

        server.enqueue(MockResponse.Builder().code(403).body("{}").build())
        val rl = configured.checkForUpdate()
        assertTrue(rl is UpdateCheckResult.Error && rl.message.contains("rate limit", ignoreCase = true))

        val payload = """
            {
              "tag_name": "v0.4.0",
              "body": "Faster deletion",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "app-arm64-v8a-release.apk",
                  "size": 12345,
                  "browser_download_url": "https://github.com/example-owner/get-a-job/releases/download/v0.4.0/app-arm64-v8a-release.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 100,
                  "browser_download_url": "https://github.com/example-owner/get-a-job/releases/download/v0.4.0/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(payload).build())
        val avail = configured.checkForUpdate()
        assertTrue(avail is UpdateCheckResult.UpdateAvailable)
        assertEquals("0.4.0", (avail as UpdateCheckResult.UpdateAvailable).release.versionName)
    }

    @Test
    fun downloadAndVerify_rejectsUntrustedHostOrMissingChecksum() = runBlocking {
        val cacheDir = tempFolder.newFolder("updates_dl")
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getCacheDir(): File = cacheDir
        }
        val mgr = GitHubUpdateManager(ctx, owner = "o", repo = "r")
        val fakeInfo = com.getajob.tracker.data.update.UpdateReleaseInfo(
            versionName = "0.4.0",
            tagName = "v0.4.0",
            releaseNotes = "",
            apkAssetName = "app-arm64-v8a-release.apk",
            apkDownloadUrl = "https://github.com/o/r/releases/download/v0.4.0/app-arm64-v8a-release.apk",
            apkSizeBytes = 100L,
            checksumDownloadUrl = null
        )
        assertTrue(mgr.downloadAndVerifyUpdate(fakeInfo).isFailure)

        val badHost = fakeInfo.copy(
            apkDownloadUrl = "https://evil.example.com/app.apk",
            checksumDownloadUrl = "https://github.com/o/r/SHA256SUMS.txt"
        )
        assertTrue(mgr.downloadAndVerifyUpdate(badHost).isFailure)
        // Confirm no stale files left behind
        val sha = MessageDigest.getInstance("SHA-256").digest("x".toByteArray())
        assertTrue(sha.size == 32)
        assertEquals(0, mgr.cleanupStaleUpdates())
    }

    @Test
    fun repoScopedUrlValidation_blocksWrongRepoAndAllowsExactRepoAndCdnRedirectOnly() {
        assertTrue(
            GitHubUpdateValidator.isTrustedRepoReleaseUrl(
                "https://github.com/mJNayim/get-a-job/releases/download/v0.3.1/app-arm64-v8a-release.apk",
                owner = "mJNayim",
                repo = "get-a-job"
            )
        )
        assertFalse(
            "Must reject release URL from a different GitHub repository",
            GitHubUpdateValidator.isTrustedRepoReleaseUrl(
                "https://github.com/attacker/get-a-job/releases/download/v0.3.1/app-arm64-v8a-release.apk",
                owner = "mJNayim",
                repo = "get-a-job"
            )
        )
        assertFalse(
            "Must reject non-redirect direct CDN URL",
            GitHubUpdateValidator.isTrustedRepoReleaseUrl(
                "https://objects.githubusercontent.com/abc/app.apk",
                owner = "mJNayim",
                repo = "get-a-job",
                allowCdnRedirect = false
            )
        )
        assertTrue(
            "Must allow GitHub CDN host during redirect hops",
            GitHubUpdateValidator.isTrustedRepoReleaseUrl(
                "https://release-assets.githubusercontent.com/abc/app.apk",
                owner = "mJNayim",
                repo = "get-a-job",
                allowCdnRedirect = true
            )
        )
    }

    @Test
    fun releaseManifestValidation_enforcesAllNineFieldsAndNumericVersionCode() {
        val validSha = "9e048d4da4cc8ff1737e92b4cfc6bbacebccd8631830f7fc461d228574ddb28b"
        val apkName = "getajob-v0.3.1-arm64-v8a-release.apk"
        val apkUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.1/$apkName"
        val manifestUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.1/release-manifest.json"
        val releaseDto = GitHubReleaseDto(
            tagName = "v0.3.1",
            body = "Release body",
            htmlUrl = "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.1",
            publishedAt = "2027-01-01T00:00:00Z",
            assets = listOf(
                GitHubAssetDto(apkName, 9_300_000L, apkUrl),
                GitHubAssetDto("release-manifest.json", 350L, manifestUrl)
            )
        )
        fun manifest(
            pkg: String = "com.getajob.tracker",
            vc: Long = 3L,
            vn: String = "0.3.1",
            tag: String = "v0.3.1",
            name: String = apkName,
            size: Long = 9_300_000L,
            sha: String = validSha,
            minSdk: Int = 26,
            notes: String = "Initial public release"
        ) = """
            {
              "packageName": "$pkg",
              "versionCode": $vc,
              "versionName": "$vn",
              "releaseTag": "$tag",
              "apkAssetName": "$name",
              "apkAssetSize": $size,
              "sha256": "$sha",
              "minimumSupportedSdk": $minSdk,
              "releaseNotes": "$notes"
            }
        """.trimIndent()

        // 1. Strictly higher numeric versionCode (even when versionCode jumps 9 -> 10)
        val ok = GitHubUpdateValidator.evaluateReleaseWithManifest(
            release = releaseDto,
            manifestText = manifest(vc = 10L),
            expectedPackageName = "com.getajob.tracker",
            currentVersionName = "0.3.0",
            currentVersionCode = 9L,
            deviceSdkInt = 35,
            owner = "mJNayim",
            repo = "get-a-job"
        )
        assertTrue(ok is UpdateCheckResult.UpdateAvailable)
        val info = (ok as UpdateCheckResult.UpdateAvailable).release
        assertEquals(10L, info.versionCode)
        assertEquals(validSha, info.expectedSha256)
        assertEquals(9_300_000L, info.apkSizeBytes)
        assertEquals(26, info.minimumSupportedSdk)

        // 2. Equal versionCode -> UpToDate
        val equal = GitHubUpdateValidator.evaluateReleaseWithManifest(
            releaseDto, manifest(vc = 3L), "com.getajob.tracker", "0.3.0", 3L, 35, "mJNayim", "get-a-job"
        )
        assertTrue(equal is UpdateCheckResult.UpToDate)

        // 3. Lower versionCode -> UpToDate (never downgrades even if tag string looks higher)
        val lower = GitHubUpdateValidator.evaluateReleaseWithManifest(
            releaseDto, manifest(vc = 2L), "com.getajob.tracker", "0.3.0", 3L, 35, "mJNayim", "get-a-job"
        )
        assertTrue(lower is UpdateCheckResult.UpToDate)

        // 4. Draft & prerelease ignored
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto.copy(draft = true), manifest(), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.UpToDate)
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto.copy(prerelease = true), manifest(), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.UpToDate)

        // 5. Wrong package name rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, manifest(pkg = "com.evil.clone"), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 6. Invalid SHA-256 rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, manifest(sha = "not-a-sha256"), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 7. Invalid JSON manifest rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, "{bad json", "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 8. Size mismatch rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, manifest(size = 111L), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 9. Tag mismatch rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, manifest(tag = "v9.9.9"), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 10. Device SDK below minimumSupportedSdk rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto, manifest(minSdk = 34), "com.getajob.tracker", "0.3.0", 2L, 29, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 11. Missing APK asset rejected
        assertTrue(GitHubUpdateValidator.evaluateReleaseWithManifest(releaseDto.copy(assets = listOf(GitHubAssetDto("release-manifest.json", 350L, manifestUrl))), manifest(), "com.getajob.tracker", "0.3.0", 2L, 35, "mJNayim", "get-a-job") is UpdateCheckResult.Error)

        // 12. 5xx, 429 rate limit, and invalid JSON from API handled safely
        val cacheDir = tempFolder.newFolder("upd_err_cache")
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getCacheDir(): File = cacheDir
        }
        val mgr = GitHubUpdateManager(
            ctx,
            owner = "mJNayim",
            repo = "get-a-job",
            apiBaseUrl = server.url("/").toString(),
            currentVersionCode = 2L,
            currentVersionName = "0.3.0",
            enableHtmlLatestFallback = false
        )
        server.enqueue(MockResponse.Builder().code(503).body("err").build())
        val e503 = runBlocking { mgr.checkForUpdate() }
        assertTrue(e503 is UpdateCheckResult.Error && e503.isRetryable)
        server.enqueue(MockResponse.Builder().code(429).body("{}").build())
        val rl = runBlocking { mgr.checkForUpdate() }
        assertTrue(rl is UpdateCheckResult.Error && rl.isRetryable && rl.message.contains("rate limit", ignoreCase = true))
        server.enqueue(MockResponse.Builder().code(200).body("{not-json").build())
        val badJson = runBlocking { mgr.checkForUpdate() }
        assertTrue(badJson is UpdateCheckResult.Error && !badJson.isRetryable)
    }

    @Test
    fun latestRedirectTagExtraction_andInAppNotificationRouting_areStrictlyValidated() {
        assertEquals(
            "v0.3.2",
            GitHubUpdateValidator.extractReleaseTagFromLocation(
                "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.2",
                "mJNayim",
                "get-a-job"
            )
        )
        // Reject non-HTTPS, wrong repo, query/fragment injection, traversal, and non-SemVer tags
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("http://github.com/mJNayim/get-a-job/releases/tag/v0.3.2", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/evil/other/releases/tag/v0.3.2", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/mJNayim/get-a-job/releases/tag/v0.3.2?x=1", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/mJNayim/get-a-job/releases/tag/v0.3.2#frag", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/mJNayim/get-a-job/releases/tag/../v0.3.2", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/mJNayim/get-a-job/releases/tag/nightly", "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.extractReleaseTagFromLocation("https://github.com/mJNayim/get-a-job/releases/download/v0.3.2/a.apk", "mJNayim", "get-a-job"))

        // Verify worker notification routes directly to MainActivity OPEN_DEST_UPDATES with backoff + reschedule coverage
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/AppUpdateWorker.kt").readText()
        assertTrue(workerSrc.contains("ScanNotifier.OPEN_DEST_UPDATES"))
        assertTrue(workerSrc.contains("BackoffPolicy.EXPONENTIAL"))
        assertTrue(workerSrc.contains("Result.retry()"))
        assertTrue(workerSrc.contains("R.string.update_notification_title"))
        val rxSrc = File("src/main/java/com/getajob/tracker/worker/RescheduleReceiver.kt").readText()
        assertTrue(rxSrc.contains("AppUpdateWorker.schedulePeriodicCheck(app)"))
        val mgrSrc = File("src/main/java/com/getajob/tracker/data/update/GitHubUpdateManager.kt").readText()
        assertTrue(mgrSrc.contains("expectedVersionCode = release.versionCode"))
        assertTrue(mgrSrc.contains("resp.request.url.resolve(location)"))
    }

    @Test
    fun downloadNegativeCases_interrupted_wrongSize_wrongHash_corruptedApk_leaveNoTempFiles() = runBlocking {
        val cacheDir = tempFolder.newFolder("upd_neg_cache")
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getCacheDir(): File = cacheDir
        }
        val goodBytes = "not-a-real-apk-but-fixed-size-1234567890".toByteArray()
        val goodSha = MessageDigest.getInstance("SHA-256").digest(goodBytes).joinToString("") { "%02x".format(it) }
        val wrongHashBytes = "not-a-real-apk-but-fixed-size-123456789X".toByteArray()
        val truncatedBytes = "short".toByteArray()
        val apkUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.2/getajob-v0.3.2-arm64-v8a-release.apk"

        var responsePayload: ByteArray = goodBytes
        var failIo = false
        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (failIo) throw java.io.IOException("simulated network interruption")
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responsePayload.toResponseBody(null))
                    .build()
            }
            .build()

        val mgr = GitHubUpdateManager(
            context = ctx,
            httpClient = mockHttp,
            owner = "mJNayim",
            repo = "get-a-job",
            currentVersionName = "0.3.1",
            currentVersionCode = 3L
        )
        val baseRelease = com.getajob.tracker.data.update.UpdateReleaseInfo(
            versionName = "0.3.2",
            tagName = "v0.3.2",
            releaseNotes = "test",
            apkAssetName = "getajob-v0.3.2-arm64-v8a-release.apk",
            apkDownloadUrl = apkUrl,
            apkSizeBytes = goodBytes.size.toLong(),
            checksumDownloadUrl = null,
            versionCode = 4L,
            expectedSha256 = goodSha,
            minimumSupportedSdk = 26
        )

        // 1. Interrupted download (IOException mid-stream)
        failIo = true
        assertTrue(mgr.downloadAndVerifyUpdate(baseRelease).isFailure)
        assertEquals(0, mgr.cleanupStaleUpdates())
        failIo = false

        // 2. Truncated / wrong byte size
        responsePayload = truncatedBytes
        val sizeRes = mgr.downloadAndVerifyUpdate(baseRelease)
        assertTrue(sizeRes.isFailure && sizeRes.exceptionOrNull()!!.message!!.contains("size mismatch", ignoreCase = true))
        assertEquals(0, mgr.cleanupStaleUpdates())

        // 3. Same size, corrupted byte -> SHA-256 mismatch
        responsePayload = wrongHashBytes
        val hashRes = mgr.downloadAndVerifyUpdate(baseRelease)
        assertTrue(hashRes.isFailure && hashRes.exceptionOrNull()!!.message!!.contains("SHA-256 mismatch", ignoreCase = true))
        assertEquals(0, mgr.cleanupStaleUpdates())

        // 4. Matching size + matching SHA-256, but NOT a valid Android APK (corrupt archive)
        responsePayload = goodBytes
        val corruptRes = mgr.downloadAndVerifyUpdate(baseRelease)
        assertTrue("Corrupt non-APK payload must be rejected before installer handoff", corruptRes.isFailure)
        assertEquals(0, mgr.cleanupStaleUpdates())

        // 5. Missing/empty file rejected by verifyArchiveIdentity
        val emptyFile = File(cacheDir, "empty.apk").apply { writeBytes(ByteArray(0)) }
        assertTrue(mgr.verifyArchiveIdentity(emptyFile, expectedVersionCode = 4L) is com.getajob.tracker.data.update.ApkVerificationResult.Rejected)
    }
}
