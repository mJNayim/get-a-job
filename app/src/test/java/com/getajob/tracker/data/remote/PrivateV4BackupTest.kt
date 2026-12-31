package com.getajob.tracker.data.remote

import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.BackupCredentialRecord
import com.getajob.tracker.domain.BackupDocumentMetadata
import com.getajob.tracker.domain.BackupInboxDocumentRecord
import com.getajob.tracker.domain.BackupJobPostRecord
import com.getajob.tracker.domain.BackupPendingDeletionRecord
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupFormat
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveEnvironmentConfig
import com.getajob.tracker.domain.EncryptedBackupCodec
import com.getajob.tracker.domain.GetAJobBackupPayload
import com.getajob.tracker.domain.PortableFileBackupCodec
import com.getajob.tracker.domain.RecoveredBackupKey
import com.getajob.tracker.domain.RuleDetectionStatus
import com.getajob.tracker.domain.UnifiedBackupCodec
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exhaustive GAJP4 (Option B) verification covering:
 * - Envelope format validation (version, account hash, checksum, truncation, schema, empty, large)
 * - Dedicated `Get a Job Backups` folder lifecycle & isolation (zero duplicates, zero appDataFolder)
 * - Atomic `.tmp` -> verify -> `.prev` -> live -> verify -> cleanup with failure/recovery paths
 * - `.prev` fallback download when live backup is corrupted
 * - Pending-deletion safeguard (`RESTORED_REVIEW`), legacy compatibility, and policy/UI honesty
 */
class PrivateV4BackupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var pendingDir: File
    private lateinit var pendingCache: PendingUploadCache
    private lateinit var driveClient: GoogleDriveApiClient

    private data class MockDriveFile(
        var id: String,
        var name: String,
        var mimeType: String,
        var parents: List<String> = emptyList(),
        var trashed: Boolean = false,
        var bytes: ByteArray = ByteArray(0)
    )

    private val driveFiles = linkedMapOf<String, MockDriveFile>()
    private val seq = AtomicInteger(0)
    private val folderCreateCount = AtomicInteger(0)
    private val appDataQueries = AtomicInteger(0)
    private val permissionCalls = AtomicInteger(0)
    private val orgFolderAccesses = AtomicInteger(0)

    private val failTmpUpload = AtomicBoolean(false)
    private val corruptTmpMetadataSize = AtomicBoolean(false)
    private val failPromoteTmp = AtomicBoolean(false)
    private val failCleanupDelete = AtomicBoolean(false)

    @Before
    fun setUp() {
        driveFiles.clear()
        seq.set(0)
        folderCreateCount.set(0)
        appDataQueries.set(0)
        permissionCalls.set(0)
        orgFolderAccesses.set(0)
        failTmpUpload.set(false)
        corruptTmpMetadataSize.set(false)
        failPromoteTmp.set(false)
        failCleanupDelete.set(false)

        pendingDir = tempFolder.newFolder("pending_uploads")
        pendingCache = PendingUploadCache(pendingDir)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val method = request.method
                val spaces = request.url.queryParameter("spaces")
                val alt = request.url.queryParameter("alt")
                if (spaces == "appDataFolder") appDataQueries.incrementAndGet()
                if (path.contains("permissions")) permissionCalls.incrementAndGet()
                if (path.contains("doc_org_")) orgFolderAccesses.incrementAndGet()

                return when {
                    method == "GET" && path == "/files" -> {
                        val q = request.url.queryParameter("q").orEmpty()
                        val matches = driveFiles.values.filter { f ->
                            !f.trashed && matchesQuery(f, q)
                        }
                        val items = matches.joinToString(",") { toFileJson(it) }
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"files":[$items]}""").build()
                    }
                    method == "POST" && path == "/files" -> {
                        val raw = request.body?.utf8().orEmpty()
                        val name = Regex(""""name"\s*:\s*"([^"]+)"""").find(raw)?.groupValues?.get(1).orEmpty()
                        val id = "folder_${seq.incrementAndGet()}"
                        folderCreateCount.incrementAndGet()
                        val f = MockDriveFile(id, name, GoogleDriveApiClient.FOLDER_MIME_TYPE)
                        driveFiles[id] = f
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body(toFileJson(f)).build()
                    }
                    method == "POST" && path == "/upload/files" -> {
                        if (failTmpUpload.get()) {
                            return MockResponse.Builder().code(500).body("""{"error":"upload_failed"}""").build()
                        }
                        val rawBytes = request.body?.toByteArray() ?: ByteArray(0)
                        val rawStr = String(rawBytes, Charsets.UTF_8)
                        val name = Regex(""""name"\s*:\s*"([^"]+)"""").find(rawStr)?.groupValues?.get(1).orEmpty()
                        val parent = Regex(""""parents"\s*:\s*\["([^"]+)"]""").find(rawStr)?.groupValues?.get(1).orEmpty()
                        val payloadBytes = extractGajp4Payload(rawBytes)
                        val id = "file_${seq.incrementAndGet()}"
                        val f = MockDriveFile(id, name, "application/octet-stream", listOf(parent), false, payloadBytes)
                        driveFiles[id] = f
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body(toFileJson(f)).build()
                    }
                    method == "GET" && path.startsWith("/files/") && alt == "media" -> {
                        val id = path.removePrefix("/files/")
                        val f = driveFiles[id] ?: return MockResponse.Builder().code(404).body("{}").build()
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/octet-stream")
                            .body(okio.Buffer().write(f.bytes)).build()
                    }
                    method == "GET" && path.startsWith("/files/") -> {
                        val id = path.removePrefix("/files/")
                        val f = driveFiles[id] ?: return MockResponse.Builder().code(404).body("{}").build()
                        val sizeOverride = if (corruptTmpMetadataSize.get() && f.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_TMP_FILE) {
                            7L
                        } else null
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body(toFileJson(f, sizeOverride)).build()
                    }
                    method == "PATCH" && path.startsWith("/files/") -> {
                        val id = path.removePrefix("/files/")
                        val f = driveFiles[id] ?: return MockResponse.Builder().code(404).body("{}").build()
                        val raw = request.body?.utf8().orEmpty()
                        val newName = Regex(""""name"\s*:\s*"([^"]+)"""").find(raw)?.groupValues?.get(1).orEmpty()
                        if (failPromoteTmp.get() &&
                            f.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_TMP_FILE &&
                            newName == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE
                        ) {
                            return MockResponse.Builder().code(500).body("""{"error":"promote_failed"}""").build()
                        }
                        f.name = newName
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body(toFileJson(f)).build()
                    }
                    method == "DELETE" && path.startsWith("/files/") -> {
                        val id = path.removePrefix("/files/")
                        val f = driveFiles[id]
                        if (failCleanupDelete.get() && f?.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_PREV_FILE) {
                            return MockResponse.Builder().code(500).body("""{"error":"cleanup_failed"}""").build()
                        }
                        driveFiles.remove(id)
                        MockResponse.Builder().code(204).build()
                    }
                    else -> MockResponse.Builder().code(404).body("{}").build()
                }
            }
        }
        server.start()
        val baseUrl = server.url("/").toString().trimEnd('/')
        driveClient = GoogleDriveApiClient(
            httpClient = OkHttpClient(),
            apiBaseUrl = baseUrl,
            uploadBaseUrl = "$baseUrl/upload"
        )
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun toFileJson(f: MockDriveFile, sizeOverride: Long? = null): String {
        val parentsJson = f.parents.joinToString(",") { "\"$it\"" }
        val sz = sizeOverride ?: f.bytes.size.toLong()
        return """{"id":"${f.id}","name":"${f.name}","mimeType":"${f.mimeType}","trashed":${f.trashed},"size":"$sz","parents":[$parentsJson]}"""
    }

    private fun matchesQuery(f: MockDriveFile, q: String): Boolean {
        val nameMatch = Regex("""name = '([^']+)'""").find(q)?.groupValues?.get(1)
        if (nameMatch != null && f.name != nameMatch) return false
        if (q.contains("mimeType = '${GoogleDriveApiClient.FOLDER_MIME_TYPE}'") && f.mimeType != GoogleDriveApiClient.FOLDER_MIME_TYPE) {
            return false
        }
        val parentMatch = Regex("""'([^']+)' in parents""").find(q)?.groupValues?.get(1)
        if (parentMatch != null && !f.parents.contains(parentMatch)) return false
        return true
    }

    private fun extractGajp4Payload(multipart: ByteArray): ByteArray {
        val str = String(multipart, Charsets.UTF_8)
        val idx = str.indexOf("GAJP4\n")
        if (idx < 0) return multipart
        val endBoundary = str.indexOf("\r\n--getajob_drive_boundary", idx)
        val slice = if (endBoundary > idx) str.substring(idx, endBoundary) else str.substring(idx)
        return slice.toByteArray(Charsets.UTF_8)
    }

    private fun samplePayload(jobCount: Int = 2): CompleteBackupPayload {
        val jobs = (1..jobCount).map { i ->
            BackupJobPostRecord(
                postPrimaryId = "$i",
                orgName = "Org $i",
                shortName = "ORG$i",
                postTitle = "Post $i",
                rawVacancyText = "${10 + i}",
                parsedVacancy = 10 + i,
                status = if (i == 1) ApplicationStatus.APPLIED.name else ApplicationStatus.DISCOVERED.name
            )
        }
        return CompleteBackupCodec.withComputedManifest(
            payload = CompleteBackupPayload(
                jobPosts = jobs,
                credentials = listOf(BackupCredentialRecord("1", "org1.teletalk.com.bd", "USER_1", "PASS_1")),
                documents = listOf(
                    BackupDocumentMetadata("1", DocumentStage.APPLICANT_COPY.name, 2, "Applicant_Copy.pdf", "application/pdf", 5000L, "drv_doc_1")
                ),
                inboxDocuments = listOf(
                    BackupInboxDocumentRecord("Inbox.pdf", "application/pdf", 2000L, driveFileId = "drv_inbox_1")
                ),
                pendingDeletionTombstones = listOf("del_active", "del_done"),
                pendingDeletions = listOf(
                    BackupPendingDeletionRecord("del_active", "OrgX", "PostX", "fold_x", "root_doc", """["f1"]""", PendingDeletionEntity.STATUS_PENDING),
                    BackupPendingDeletionRecord("del_done", "OrgY", "PostY", null, null, "[]", PendingDeletionEntity.STATUS_COMPLETED)
                ),
                profileJson = """{"fullName":"Test User","nid":"1234567890"}""",
                settings = CompleteSettingsBackupPayload(
                    themeMode = "AMOLED",
                    scanHour = 10,
                    scanMinute = 30,
                    minVacancyThreshold = 15,
                    markedOrgKeys = listOf("org1"),
                    autoBackupEnabled = true
                ),
                ruleReports = mapOf(
                    "1" to CircularRuleDetectionReport(
                        status = RuleDetectionStatus.NO_MATCH,
                        matches = emptyList(),
                        totalPages = 2,
                        pagesProcessed = 2,
                        coverageComplete = true,
                        analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
                    )
                )
            ),
            appVersionName = "0.3.0",
            appVersionCode = 2L
        )
    }

    @Test
    fun gajp4Format_validatesVersionAccountChecksumTruncationSchemaEmptyAndLargePayload() {
        val email = "owner@example.com"
        val encoded = CompleteBackupCodec.encodePrivateV4(samplePayload(), email, "0.3.0", 2L, 6, 6, 1_767_000_000_000L)
        assertEquals(CompleteBackupFormat.GOOGLE_ACCOUNT_PRIVATE_GAJP4, CompleteBackupCodec.detectFormat(encoded))

        val ok = CompleteBackupCodec.decodePrivateV4(encoded, email)
        assertTrue(ok is CompleteBackupDecodeResult.Success)
        val info = CompleteBackupCodec.readPrivateV4Info(encoded)
        assertNotNull(info)
        assertEquals(2, info!!.jobsCount)
        assertEquals(1, info.credentialsCount)
        assertEquals(2, info.pendingDeletionsCount)

        // Wrong account rejected
        assertTrue(CompleteBackupCodec.decodePrivateV4(encoded, "other@example.com") is CompleteBackupDecodeResult.Failure)

        // Unsupported format version rejected
        val badVer = String(encoded, Charsets.UTF_8).replace("\"formatVersion\":4", "\"formatVersion\":99").toByteArray()
        assertTrue(CompleteBackupCodec.decodePrivateV4(badVer, email) is CompleteBackupDecodeResult.Failure)

        // Invalid schema version rejected
        val badSchema = String(encoded, Charsets.UTF_8).replace("\"roomSchemaVersion\":6", "\"roomSchemaVersion\":99").toByteArray()
        assertTrue(CompleteBackupCodec.decodePrivateV4(badSchema, email) is CompleteBackupDecodeResult.Failure)

        // Missing required fields rejected
        val missingSha = String(encoded, Charsets.UTF_8).replace(Regex(""""payloadSha256":"[0-9a-f]{64}""""), """"payloadSha256":""").toByteArray()
        assertTrue(CompleteBackupCodec.decodePrivateV4(missingSha, email) is CompleteBackupDecodeResult.Failure)

        // Checksum mismatch / corrupted byte rejected
        val corrupted = String(encoded, Charsets.UTF_8).replace("Post 1", "Post X").toByteArray()
        assertTrue(CompleteBackupCodec.decodePrivateV4(corrupted, email) is CompleteBackupDecodeResult.Failure)

        // Truncated backup rejected
        assertTrue(CompleteBackupCodec.decodePrivateV4(encoded.copyOf(encoded.size / 2), email) is CompleteBackupDecodeResult.Failure)

        // Empty bytes & empty payload rejected
        assertTrue(CompleteBackupCodec.decodePrivateV4(ByteArray(0), email) is CompleteBackupDecodeResult.Failure)
        val emptyEncoded = CompleteBackupCodec.encodePrivateV4(CompleteBackupPayload(), email, "0.3.0", 2L)
        assertTrue(CompleteBackupCodec.decodePrivateV4(emptyEncoded, email) is CompleteBackupDecodeResult.Failure)

        // Large payload round-trips cleanly
        val large = CompleteBackupCodec.encodePrivateV4(samplePayload(jobCount = 400), email, "0.3.0", 2L)
        assertTrue(CompleteBackupCodec.decodePrivateV4(large, email) is CompleteBackupDecodeResult.Success)
    }

    @Test
    fun driveLifecycle_folderReuseAtomicSwapPrevRecoveryAndCleanupWarning() = runBlocking {
        val email = "owner@example.com"
        val p1 = samplePayload(jobCount = 2)

        // 1. Creates backup folder once, zero appDataFolder queries, zero permission calls, zero org accesses.
        val r1 = CompleteBackupService.uploadPrivateV4BackupToDrive(
            accessToken = "tok",
            accountEmail = email,
            driveApiClient = driveClient,
            pendingUploadCache = pendingCache,
            cachedBackupFolderId = null,
            documentRootFolderId = "doc_root_1",
            payload = p1,
            lastUploadedContentSha256 = null,
            lastUploadedFormat = null,
            skipIfUnchanged = true,
            expectedBackupRootName = DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            forbiddenBackupRootNames = setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        )
        assertTrue(r1 is DriveFullBackupUploadOutcome.Uploaded)
        val up1 = r1 as DriveFullBackupUploadOutcome.Uploaded
        assertEquals(1, folderCreateCount.get())
        assertEquals(0, appDataQueries.get())
        assertEquals(0, permissionCalls.get())
        assertEquals(0, orgFolderAccesses.get())
        assertEquals(0, pendingDir.listFiles()?.size ?: 0)

        // 2. Unchanged payload skips upload & reuses folder.
        val skip = CompleteBackupService.uploadPrivateV4BackupToDrive(
            accessToken = "tok", accountEmail = email, driveApiClient = driveClient,
            pendingUploadCache = pendingCache, cachedBackupFolderId = up1.backupFolderId,
            documentRootFolderId = "doc_root_1", payload = p1,
            lastUploadedContentSha256 = up1.contentSha256, lastUploadedFormat = "GAJP4",
            skipIfUnchanged = true,
            expectedBackupRootName = DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            forbiddenBackupRootNames = setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        )
        assertTrue(skip is DriveFullBackupUploadOutcome.SkippedUnchanged)
        assertEquals(1, folderCreateCount.get())

        // 3. Failed upload retains previous live backup.
        val p2 = samplePayload(jobCount = 3)
        failTmpUpload.set(true)
        assertTrue(
            runCatching {
                CompleteBackupService.uploadPrivateV4BackupToDrive(
                    "tok", email, driveClient, pendingCache, up1.backupFolderId, "doc_root_1",
                    p2, up1.contentSha256, "GAJP4", true,
                    DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
                    setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
                )
            }.isFailure
        )
        assertTrue(driveFiles.values.any { it.id == up1.fileId && it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE })
        failTmpUpload.set(false)

        // 4. Failed metadata size verification retains live backup.
        corruptTmpMetadataSize.set(true)
        assertTrue(
            runCatching {
                CompleteBackupService.uploadPrivateV4BackupToDrive(
                    "tok", email, driveClient, pendingCache, up1.backupFolderId, "doc_root_1",
                    p2, up1.contentSha256, "GAJP4", true,
                    DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
                    setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
                )
            }.isFailure
        )
        assertTrue(driveFiles.values.any { it.id == up1.fileId && it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE })
        corruptTmpMetadataSize.set(false)

        // 5. Failed promotion recovers `.prev` back to live!
        failPromoteTmp.set(true)
        assertTrue(
            runCatching {
                CompleteBackupService.uploadPrivateV4BackupToDrive(
                    "tok", email, driveClient, pendingCache, up1.backupFolderId, "doc_root_1",
                    p2, up1.contentSha256, "GAJP4", true,
                    DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
                    setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
                )
            }.isFailure
        )
        assertEquals(CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE, driveFiles[up1.fileId]?.name)
        failPromoteTmp.set(false)

        // 6. Successful second upload promotes live and creates `.prev`, then cleanup failure on third upload is non-fatal.
        val up2 = CompleteBackupService.uploadPrivateV4BackupToDrive(
            "tok", email, driveClient, pendingCache, up1.backupFolderId, "doc_root_1",
            p2, up1.contentSha256, "GAJP4", true,
            DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        ) as DriveFullBackupUploadOutcome.Uploaded
        assertEquals(CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_PREV_FILE, driveFiles[up1.fileId]?.name)
        assertEquals(CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE, driveFiles[up2.fileId]?.name)

        failCleanupDelete.set(true)
        val up3 = CompleteBackupService.uploadPrivateV4BackupToDrive(
            "tok", email, driveClient, pendingCache, up1.backupFolderId, "doc_root_1",
            samplePayload(jobCount = 4), up2.contentSha256, "GAJP4", true,
            DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        ) as DriveFullBackupUploadOutcome.Uploaded
        assertNotNull(up3.cleanupWarning)
        failCleanupDelete.set(false)

        // 7. Corrupt live backup -> download automatically falls back to valid `.prev`!
        driveFiles[up3.fileId]?.bytes = "GAJP4\n{corrupted".toByteArray()
        val dl = CompleteBackupService.downloadAndValidatePrivateV4FromDrive(
            accessToken = "tok", accountEmail = email, driveApiClient = driveClient,
            pendingUploadCache = pendingCache, backupFolderId = up1.backupFolderId!!
        )
        assertNotNull(dl)
        assertTrue(dl!!.info.usedPrevFallback)
        assertEquals(3, dl.payload.jobPosts.size)
        // 8. Duplicate `Get a Job Backups` folders or nested inside `Get a Job` must fail closed (`IsolationViolation`).
        driveFiles["folder_dup_1"] = MockDriveFile(
            "folder_dup_1", DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            GoogleDriveApiClient.FOLDER_MIME_TYPE, parents = listOf("doc_root_1")
        )
        assertTrue(
            runCatching {
                driveClient.resolveValidatedBackupRootFolder(
                    "tok", "folder_dup_1", "doc_root_1",
                    DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
                    setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
                )
            }.exceptionOrNull() is GoogleDriveException.IsolationViolation
        )
        driveFiles["folder_dup_1"] = MockDriveFile(
            "folder_dup_1", DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            GoogleDriveApiClient.FOLDER_MIME_TYPE, parents = emptyList()
        )
        assertTrue(
            runCatching {
                driveClient.resolveValidatedBackupRootFolder(
                    "tok", null, "doc_root_1",
                    DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
                    setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
                )
            }.exceptionOrNull() is GoogleDriveException.IsolationViolation
        )
        assertEquals(0, appDataQueries.get())
    }

    @Test
    fun compatibilityAndSafeguards_allLegacyFormats_pendingDeletion_andPolicyDisclosures() {
        val email = "owner@example.com"
        val p = samplePayload()
        assertEquals(CompleteBackupFormat.GOOGLE_ACCOUNT_PRIVATE_GAJP4, CompleteBackupCodec.detectFormat(CompleteBackupCodec.encodePrivateV4(p, email)))
        assertEquals(
            CompleteBackupFormat.GOOGLE_ACCOUNT_GAJA3,
            CompleteBackupCodec.detectFormat(CompleteBackupCodec.encryptWithAccountKey(p, email, "k1", 1, ByteArray(32) { 1 }))
        )
        assertEquals(
            CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2,
            CompleteBackupCodec.detectFormat(CompleteBackupCodec.encrypt(p, CompleteBackupCodec.generateRecoveryKey().toCharArray()))
        )
        assertEquals(
            CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1,
            CompleteBackupCodec.detectFormat(EncryptedBackupCodec.encrypt(GetAJobBackupPayload(), "legacyPass123".toCharArray()))
        )
        assertEquals(
            CompleteBackupFormat.LEGACY_PORTABLE_ZIP_V1,
            CompleteBackupCodec.detectFormat(PortableFileBackupCodec.encode(GetAJobBackupPayload()))
        )
        assertEquals(
            CompleteBackupFormat.LEGACY_UNIFIED_GAJU,
            CompleteBackupCodec.detectFormat(UnifiedBackupCodec.encrypt(GetAJobBackupPayload(), email, RecoveredBackupKey("k1", 1, UnifiedBackupCodec.generateRandomDek())))
        )

        // Pending deletion safeguard: RESTORED_REVIEW is NEVER auto-executable!
        assertTrue(PendingDeletionEntity.isAutoExecutablePending(PendingDeletionEntity.STATUS_PENDING))
        assertTrue(PendingDeletionEntity.isAutoExecutablePending(PendingDeletionEntity.STATUS_PARTIAL))
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(PendingDeletionEntity.STATUS_RESTORED_REVIEW))
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(PendingDeletionEntity.STATUS_COMPLETED))

        // Security: archive contains no OAuth tokens or Keystore references.
        val archiveText = String(CompleteBackupCodec.encodePrivateV4(p, email), Charsets.UTF_8).lowercase()
        assertFalse(archiveText.contains("accesstoken"))
        assertFalse(archiveText.contains("refreshtoken"))
        assertFalse(archiveText.contains("android-keystore"))

        // Guarded call sites: no auto-resume of RESTORED_REVIEW, no drive.appdata in GAJP4 worker/upload.
        val appSrc = File("src/main/java/com/getajob/tracker/GetAJobApp.kt").readText()
        assertTrue(appSrc.contains("isAutoExecutablePending"))
        val containerSrc = File("src/main/java/com/getajob/tracker/di/AppContainer.kt").readText()
        assertTrue(containerSrc.contains("isAutoExecutablePending"))
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/DriveBackupWorker.kt").readText()
        assertTrue(workerSrc.contains("includeAppDataScope = false"))
        assertTrue(workerSrc.contains("uploadPrivateV4BackupToDrive"))
        val repoSrc = File("src/main/java/com/getajob/tracker/data/repository/JobRepository.kt").readText()
        assertTrue(repoSrc.contains("STATUS_RESTORED_REVIEW"))

        // Honest Privacy Policy, README & strings.xml disclosures.
        val privacyFile = File("../website/dist/get-a-job/privacy/index.html")
        if (privacyFile.exists()) {
            val privacyHtml = privacyFile.readText()
            assertTrue(privacyHtml.contains("Get a Job Backups"))
            assertTrue(privacyHtml.contains("are <strong>not</strong> additionally encrypted end-to-end by the app."))
            assertFalse(privacyHtml.contains("never uploaded as plaintext"))
        }
        val readme = File("../README.md").readText()
        assertTrue(readme.contains("Not app-layer encrypted"))
        assertFalse(readme.contains("Android Keystore-backed encryption"))
        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertFalse("Theme label must not contain True black", stringsXml.contains("True black", ignoreCase = true))
        assertFalse("Backup UI must not contain manual and scheduled", stringsXml.contains("manual and scheduled", ignoreCase = true))
        assertFalse("Backup UI must not claim app-layer encryption for GAJP4", stringsXml.contains("encrypted backup to google drive", ignoreCase = true))
    }
}
