package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.BackupJobPostRecord
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupPayload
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies atomic Google Drive full-backup upload lifecycle against a real MockWebServer:
 * - `.tmp` upload -> read-back metadata check -> `.prev` rotation -> live promote -> old `.prev` cleanup
 * - Interrupted/failed `.tmp` upload NEVER deletes or replaces existing live backup
 * - Unchanged `contentSha256` skips redundant upload
 * - Zero temp files remain in `cache/pending_uploads/`
 */
class CompleteBackupServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var pendingDir: File
    private lateinit var pendingCache: PendingUploadCache
    private lateinit var driveClient: GoogleDriveApiClient

    private val failUpload = AtomicBoolean(false)
    private val returnTrashedTmp = AtomicBoolean(false)
    private val returnWrongSizeTmp = AtomicBoolean(false)
    private val uploadedCount = AtomicInteger(0)
    private val patchedNames = mutableListOf<String>()
    private val deletedIds = mutableListOf<String>()
    private var lastUploadedBytes: ByteArray? = null
    private var lastUploadedSize = 0L

    @Before
    fun setUp() {
        failUpload.set(false)
        returnTrashedTmp.set(false)
        returnWrongSizeTmp.set(false)
        uploadedCount.set(0)
        patchedNames.clear()
        deletedIds.clear()
        lastUploadedBytes = null
        lastUploadedSize = 0L

        pendingDir = tempFolder.newFolder("pending_uploads")
        pendingCache = PendingUploadCache(pendingDir)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val method = request.method
                return when {
                    method == "GET" && path == "/files" -> {
                        val q = request.url.queryParameter("q").orEmpty()
                        val body = when {
                            q.contains("name = 'Backups'") || q.contains("name = '_Backups'") ->
                                if (q.contains("name = 'Backups'")) """{"files":[{"id":"folder_backups","name":"Backups","mimeType":"application/vnd.google-apps.folder","trashed":false}]}"""
                                else """{"files":[]}"""
                            else ->
                                """{"files":[{"id":"live_old_1","name":"getajob_backup_v2.gajbak","mimeType":"application/octet-stream","trashed":false,"size":"512"},{"id":"prev_old_1","name":"getajob_backup_v2.prev.gajbak","mimeType":"application/octet-stream","trashed":false,"size":"512"}]}"""
                        }
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
                    }
                    method == "POST" && path == "/upload/files" -> {
                        if (failUpload.get()) {
                            MockResponse.Builder().code(500).body("""{"error":"boom"}""").build()
                        } else {
                            uploadedCount.incrementAndGet()
                            val rawBytes = request.body?.toByteArray() ?: ByteArray(0)
                            lastUploadedBytes = rawBytes
                            lastUploadedSize = rawBytes.size.toLong()
                            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                                .body("""{"id":"tmp_new_1","name":"getajob_backup_v2.gajbak.tmp","mimeType":"application/octet-stream","trashed":false}""")
                                .build()
                        }
                    }
                    method == "GET" && path == "/files/tmp_new_1" -> {
                        val trashed = returnTrashedTmp.get()
                        val sizeField = if (returnWrongSizeTmp.get()) ""","size":"12"""" else ""
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"tmp_new_1","name":"getajob_backup_v2.gajbak.tmp","mimeType":"application/octet-stream","trashed":$trashed$sizeField}""")
                            .build()
                    }
                    method == "GET" && path == "/files/doc_ok" ->
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"doc_ok","name":"Applicant_Copy.pdf","trashed":false,"size":"1024"}""").build()
                    method == "GET" && path == "/files/doc_trashed" ->
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"doc_trashed","name":"Old.pdf","trashed":true,"size":"1024"}""").build()
                    method == "GET" && path == "/files/doc_missing" ->
                        MockResponse.Builder().code(404).body("""{"error":"not found"}""").build()
                    method == "GET" && path == "/files/doc_500" ->
                        MockResponse.Builder().code(500).body("""{"error":"server error"}""").build()
                    method == "GET" && path == "/files/live_dl_1" -> {
                        val bytes = lastUploadedBytes ?: ByteArray(0)
                        val okioBuf = okio.Buffer().write(bytes)
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/octet-stream").body(okioBuf).build()
                    }
                    method == "PATCH" && path.startsWith("/files/") -> {
                        val raw = request.body?.utf8().orEmpty()
                        patchedNames.add("${path.removePrefix("/files/")}:$raw")
                        val id = path.removePrefix("/files/")
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"$id","name":"updated","mimeType":"application/octet-stream","trashed":false}""")
                            .build()
                    }
                    method == "DELETE" && path.startsWith("/files/") -> {
                        deletedIds.add(path.removePrefix("/files/"))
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

    private fun testPayload(): CompleteBackupPayload = CompleteBackupCodec.withComputedManifest(
        payload = CompleteBackupPayload(
            jobPosts = listOf(BackupJobPostRecord(postPrimaryId = "1", orgName = "Org", postTitle = "Post"))
        ),
        appVersionName = "0.3.0",
        appVersionCode = 2L
    )

    @Test
    fun atomicDriveSwap_rotatesPrev_promotesTmp_cleansLocalStaging() = runBlocking {
        val key = CompleteBackupCodec.generateRecoveryKey()
        val payload = testPayload()
        val outcome = CompleteBackupService.uploadVerifiedFullBackupToDrive(
            accessToken = "tok",
            driveApiClient = driveClient,
            pendingUploadCache = pendingCache,
            rootFolderId = "root_1",
            payload = payload,
            recoverySecret = key,
            lastUploadedContentSha256 = null,
            skipIfUnchanged = true
        )
        assertTrue(outcome is DriveFullBackupUploadOutcome.Uploaded)
        assertEquals(1, uploadedCount.get())
        assertTrue("Previous live backup must be rotated to .prev", patchedNames.any { it.contains("live_old_1") && it.contains(CompleteBackupCodec.DRIVE_FULL_BACKUP_PREV_FILE) })
        assertTrue("Verified .tmp must be promoted to live", patchedNames.any { it.contains("tmp_new_1") && it.contains(CompleteBackupCodec.DRIVE_FULL_BACKUP_FILE) })
        assertTrue("Superseded old .prev must be cleaned only after promote", deletedIds.contains("prev_old_1"))
        assertFalse("Live backup must never be deleted", deletedIds.contains("live_old_1"))
        assertEquals("Zero-local staging must be empty", 0, pendingDir.listFiles()?.size ?: 0)

        // Repeating with unchanged contentSha256 skips upload completely.
        val skipped = CompleteBackupService.uploadVerifiedFullBackupToDrive(
            accessToken = "tok",
            driveApiClient = driveClient,
            pendingUploadCache = pendingCache,
            rootFolderId = "root_1",
            payload = payload,
            recoverySecret = key,
            lastUploadedContentSha256 = (outcome as DriveFullBackupUploadOutcome.Uploaded).contentSha256,
            skipIfUnchanged = true
        )
        assertTrue(skipped is DriveFullBackupUploadOutcome.SkippedUnchanged)
        assertEquals(1, uploadedCount.get())
    }

    @Test
    fun failedTmpUpload_neverTouchesExistingLiveOrPrev_andCleansLocalStaging() = runBlocking {
        failUpload.set(true)
        val key = CompleteBackupCodec.generateRecoveryKey()
        val res = runCatching {
            CompleteBackupService.uploadVerifiedFullBackupToDrive(
                accessToken = "tok",
                driveApiClient = driveClient,
                pendingUploadCache = pendingCache,
                rootFolderId = "root_1",
                payload = testPayload(),
                recoverySecret = key,
                lastUploadedContentSha256 = null,
                skipIfUnchanged = false
            )
        }
        assertTrue(res.isFailure)
        assertTrue("No rename/rotation must occur on failed upload", patchedNames.isEmpty())
        assertTrue("No deletion of live or prev must occur on failed upload", deletedIds.isEmpty())
        assertEquals("Local temp file must be deleted on failure", 0, pendingDir.listFiles()?.size ?: 0)
    }

    @Test
    fun trashedOrSizeMismatchedTmp_abortsSwapAndCleansUpTmpAndLocalStaging() = runBlocking {
        val key = CompleteBackupCodec.generateRecoveryKey()
        returnTrashedTmp.set(true)
        val rTrashed = runCatching {
            CompleteBackupService.uploadVerifiedFullBackupToDrive(
                accessToken = "tok",
                driveApiClient = driveClient,
                pendingUploadCache = pendingCache,
                rootFolderId = "root_1",
                payload = testPayload(),
                recoverySecret = key,
                lastUploadedContentSha256 = null,
                skipIfUnchanged = false
            )
        }
        assertTrue(rTrashed.isFailure)
        assertTrue("Trashed .tmp must NOT trigger rename/swap", patchedNames.isEmpty())
        assertTrue("Failed .tmp should be cleaned up", deletedIds.contains("tmp_new_1"))
        assertFalse("Existing live backup must remain intact", deletedIds.contains("live_old_1"))
        assertEquals(0, pendingDir.listFiles()?.size ?: 0)

        deletedIds.clear()
        returnTrashedTmp.set(false)
        returnWrongSizeTmp.set(true)
        val rSize = runCatching {
            CompleteBackupService.uploadVerifiedFullBackupToDrive(
                accessToken = "tok",
                driveApiClient = driveClient,
                pendingUploadCache = pendingCache,
                rootFolderId = "root_1",
                payload = testPayload(),
                recoverySecret = key,
                lastUploadedContentSha256 = null,
                skipIfUnchanged = false
            )
        }
        assertTrue(rSize.isFailure)
        assertTrue("Size-mismatched .tmp must NOT trigger rename/swap", patchedNames.isEmpty())
        assertTrue(deletedIds.contains("tmp_new_1"))
        assertEquals(0, pendingDir.listFiles()?.size ?: 0)
    }

    @Test
    fun manualUpload_downloadFromDrive_andDecryptWithDisposableKey() = runBlocking {
        val key = CompleteBackupCodec.generateRecoveryKey()
        val payload = testPayload()
        // Upload directly via encrypted bytes to verify exact round-trip download from MockWebServer.
        val encrypted = CompleteBackupCodec.encrypt(payload, key.toCharArray(), "0.3.0", 2L)
        lastUploadedBytes = encrypted
        val dest = pendingCache.newTempFile()
        try {
            driveClient.downloadFileTo("tok", "live_dl_1", dest)
            val downloaded = dest.readBytes()
            val decoded = CompleteBackupCodec.decrypt(downloaded, key.toCharArray())
            assertTrue(decoded is CompleteBackupDecodeResult.Success)
            assertEquals("1", (decoded as CompleteBackupDecodeResult.Success).payload.jobPosts.single().postPrimaryId)
        } finally {
            pendingCache.deleteFile(dest.absolutePath)
        }
        assertEquals(0, pendingDir.listFiles()?.size ?: 0)
    }

    @Test
    fun driveMetadataCheck_distinguishesAccessibleMissingTrashedAndServerError() = runBlocking {
        val okMeta = driveClient.getFileMetadata("tok", "doc_ok")
        assertFalse(okMeta.trashed == true)
        val trashedMeta = driveClient.getFileMetadata("tok", "doc_trashed")
        assertTrue(trashedMeta.trashed == true)
        val missingErr = runCatching { driveClient.getFileMetadata("tok", "doc_missing") }.exceptionOrNull()
        assertTrue(missingErr is GoogleDriveException.HttpError && missingErr.code == 404)
        val srvErr = runCatching { driveClient.getFileMetadata("tok", "doc_500") }.exceptionOrNull()
        assertTrue(srvErr is GoogleDriveException.HttpError && srvErr.code == 500)
    }
}
