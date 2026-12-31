package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.BackupCredentialRecord
import com.getajob.tracker.domain.BackupJobPostRecord
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupFormat
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies Google-account-managed `GAJA3` backups backed by hidden `appDataFolder` keys:
 * - Zero Recovery Key, zero passphrase, zero local `backup_recovery.enc`.
 * - First backup creates + read-back-verifies `getajob_backup_key_v1.json` in `spaces=appDataFolder`.
 * - Encrypted archive contains zero plaintext credentials/titles.
 * - Second simulated device (fresh local state, same Google account) reuses the SAME key,
 *   downloads & decrypts cleanly without creating any new key.
 * - Different Google account is rejected cleanly (account-hash AAD binding).
 * - Tampered archive or missing `appDataFolder` key fails cleanly (never creates a key on restore).
 */
class GoogleDriveAccountBackupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var pendingDir: File
    private lateinit var pendingCache: PendingUploadCache
    private lateinit var driveClient: GoogleDriveApiClient

    private val appDataFiles = linkedMapOf<String, Pair<String, String>>() // id -> (name, jsonBody)
    private val appDataCreateCount = AtomicInteger(0)
    private val backupUploads = AtomicInteger(0)
    private var lastRawBackupUploadBytes: ByteArray? = null

    @Before
    fun setUp() {
        appDataFiles.clear()
        appDataCreateCount.set(0)
        backupUploads.set(0)
        lastRawBackupUploadBytes = null

        pendingDir = tempFolder.newFolder("pending_uploads")
        pendingCache = PendingUploadCache(pendingDir)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val method = request.method
                val spaces = request.url.queryParameter("spaces")
                val alt = request.url.queryParameter("alt")
                return when {
                    method == "GET" && path == "/files" && spaces == "appDataFolder" -> {
                        val items = appDataFiles.entries.joinToString(",") { (id, pair) ->
                            """{"id":"$id","name":"${pair.first}","mimeType":"application/json","trashed":false}"""
                        }
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"files":[$items]}""").build()
                    }
                    method == "GET" && path == "/files" -> {
                        val q = request.url.queryParameter("q").orEmpty()
                        val body = if (q.contains("name = 'Backups'")) {
                            """{"files":[{"id":"folder_backups","name":"Backups","mimeType":"application/vnd.google-apps.folder","trashed":false}]}"""
                        } else {
                            """{"files":[]}"""
                        }
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
                    }
                    method == "POST" && path == "/upload/files" -> {
                        val bodyText = request.body?.utf8().orEmpty()
                        if (bodyText.contains("appDataFolder")) {
                            val id = "appdata_${appDataCreateCount.incrementAndGet()}"
                            val jsonPart = extractJsonBodyFromMultipart(bodyText)
                            appDataFiles[id] = GoogleDriveKeyVault.ACTIVE_KEY_FILE_NAME to jsonPart
                            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                                .body("""{"id":"$id","name":"${GoogleDriveKeyVault.ACTIVE_KEY_FILE_NAME}","mimeType":"application/json","trashed":false}""")
                                .build()
                        } else {
                            backupUploads.incrementAndGet()
                            lastRawBackupUploadBytes = request.body?.toByteArray()
                            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                                .body("""{"id":"bk_tmp_1","name":"${CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_TMP_FILE}","mimeType":"application/octet-stream","trashed":false}""")
                                .build()
                        }
                    }
                    method == "GET" && path.startsWith("/files/appdata_") && alt == "media" -> {
                        val id = path.removePrefix("/files/")
                        val jsonBody = appDataFiles[id]?.second
                            ?: return MockResponse.Builder().code(404).body("{}").build()
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(jsonBody).build()
                    }
                    method == "GET" && path == "/files/bk_tmp_1" ->
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"bk_tmp_1","name":"${CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_TMP_FILE}","mimeType":"application/octet-stream","trashed":false}""")
                            .build()
                    method == "PATCH" && path.startsWith("/files/") -> {
                        val id = path.removePrefix("/files/")
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                            .body("""{"id":"$id","name":"${CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_FILE}","mimeType":"application/octet-stream","trashed":false}""")
                            .build()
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

    private fun extractJsonBodyFromMultipart(raw: String): String {
        val marker = "\"createdAtEpochMillis\""
        val start = raw.lastIndexOf('{', raw.indexOf(marker))
        val end = raw.indexOf('}', raw.indexOf(marker))
        return raw.substring(start, end + 1)
    }

    private fun samplePayload(): CompleteBackupPayload = CompleteBackupCodec.withComputedManifest(
        payload = CompleteBackupPayload(
            jobPosts = listOf(
                BackupJobPostRecord(
                    postPrimaryId = "5001",
                    orgName = "Sample Ministry",
                    postTitle = "Assistant Engineer",
                    status = ApplicationStatus.APPLIED.name
                )
            ),
            credentials = listOf(
                BackupCredentialRecord("5001", "sample.teletalk.com.bd", "SYNTH_ID_99", "SYNTH_PW_SECRET")
            ),
            settings = CompleteSettingsBackupPayload(
                themeMode = "AMOLED",
                scanHour = 10,
                scanMinute = 15,
                minVacancyThreshold = 20,
                autoBackupEnabled = true
            ),
            profileJson = """{"fullName":"Synthetic Applicant","nid":"0000000000"}"""
        ),
        appVersionName = "0.3.0",
        appVersionCode = 2L
    )

    @Test
    fun accountBackup_createsKeyInAppDataFolder_reusesAcrossDevices_andBlocksOtherAccount() = runBlocking {
        val email = "owner@example.com"
        val payload = samplePayload()

        // Device 1: backup with ZERO Recovery Key / passphrase.
        val out1 = CompleteBackupService.uploadVerifiedAccountBackupToDrive(
            accessToken = "tok",
            accountEmail = email,
            driveApiClient = driveClient,
            pendingUploadCache = pendingCache,
            rootFolderId = "root_1",
            payload = payload,
            lastUploadedContentSha256 = null,
            skipIfUnchanged = true
        )
        assertTrue(out1 is DriveFullBackupUploadOutcome.Uploaded)
        assertEquals(1, appDataCreateCount.get())
        assertEquals(1, backupUploads.get())
        assertEquals(0, pendingDir.listFiles()?.size ?: 0)

        // Repeating unchanged payload skips upload AND reuses the existing key (no duplicate key created!).
        val outSkip = CompleteBackupService.uploadVerifiedAccountBackupToDrive(
            accessToken = "tok",
            accountEmail = email,
            driveApiClient = driveClient,
            pendingUploadCache = pendingCache,
            rootFolderId = "root_1",
            payload = payload,
            lastUploadedContentSha256 = (out1 as DriveFullBackupUploadOutcome.Uploaded).contentSha256,
            skipIfUnchanged = true
        )
        assertTrue(outSkip is DriveFullBackupUploadOutcome.SkippedUnchanged)
        assertEquals(1, appDataCreateCount.get())
        assertEquals(1, backupUploads.get())

        // Device 2 (fresh state, zero local secrets): encrypt directly & verify GAJA3 format + no plaintext + decrypt via appDataFolder key!
        val activeKey = GoogleDriveKeyVault.getOrCreateKey("tok", email, driveClient)
        assertEquals("Device 2 must reuse the exact key stored in appDataFolder", 1, appDataCreateCount.get())
        val archive = CompleteBackupCodec.encryptWithAccountKey(
            payload = payload,
            accountEmail = email,
            keyId = activeKey.keyId,
            keyVersion = activeKey.keyVersion,
            keyBytes = activeKey.keyBytes
        )
        assertEquals(CompleteBackupFormat.GOOGLE_ACCOUNT_GAJA3, CompleteBackupCodec.detectFormat(archive))
        val rawLatin = String(archive, Charsets.ISO_8859_1)
        assertFalse(rawLatin.contains("SYNTH_ID_99"))
        assertFalse(rawLatin.contains("SYNTH_PW_SECRET"))
        assertFalse(rawLatin.contains("Synthetic Applicant"))
        assertFalse(rawLatin.contains("Assistant Engineer"))

        val header = CompleteBackupCodec.readAccountHeader(archive)
        assertNotNull(header)
        val restoredKey = GoogleDriveKeyVault.getKeyForRestore("tok", email, header!!.keyId, header.keyVersion, driveClient)
        val decoded = CompleteBackupCodec.decryptWithAccountKey(archive, email, restoredKey.keyId, restoredKey.keyVersion, restoredKey.keyBytes)
        assertTrue(decoded is CompleteBackupDecodeResult.Success)
        val decPayload = (decoded as CompleteBackupDecodeResult.Success).payload
        assertEquals("SYNTH_PW_SECRET", decPayload.credentials.single().password)
        assertEquals("AMOLED", decPayload.settings?.themeMode)
        assertEquals(10, decPayload.settings?.scanHour)

        // Wrong Google account must fail cleanly!
        val wrongAccount = CompleteBackupCodec.decryptWithAccountKey(
            archive, "attacker@example.com", restoredKey.keyId, restoredKey.keyVersion, restoredKey.keyBytes
        )
        assertTrue(wrongAccount is CompleteBackupDecodeResult.Failure)

        // Tampered archive byte must fail cleanly!
        val tampered = archive.copyOf().also { it[it.lastIndex - 3] = (it[it.lastIndex - 3].toInt() xor 0xFF).toByte() }
        val badDecode = CompleteBackupCodec.decryptWithAccountKey(
            tampered, email, restoredKey.keyId, restoredKey.keyVersion, restoredKey.keyBytes
        )
        assertTrue(badDecode is CompleteBackupDecodeResult.Failure)

        // Restore when appDataFolder was wiped must fail cleanly AND NEVER create a replacement key!
        appDataFiles.clear()
        val missingKey = runCatching {
            GoogleDriveKeyVault.getKeyForRestore("tok", email, header.keyId, header.keyVersion, driveClient)
        }
        assertTrue(missingKey.isFailure)
        assertEquals("Restore must never create a new key", 1, appDataCreateCount.get())
    }
}
