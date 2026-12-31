package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.ui.theme.AmoledBg
import com.getajob.tracker.ui.theme.BrandPhthalo
import com.getajob.tracker.ui.theme.ThemeMode
import com.getajob.tracker.worker.PendingUploadCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PassGAcceptanceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- Drive Simplified Hierarchy ---

    @Test
    fun `pass g drive hierarchy creates no redundant document-type subfolders`() {
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.CIRCULAR))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.APPLICANT_COPY))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.ADMIT_CARD))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.OTHER))
        assertEquals("Office Sohayok", DriveFilenameSequencer.buildPostFolderName("Office Sohayok"))
        assertEquals("Circular.pdf", DriveFilenameSequencer.buildOrganizationCircularFileName("pdf"))
    }

    // --- Paste SMS Exact Real Portal Pattern ---

    @Test
    fun `sms parser handles exact payment completed pattern without confusing user and pass`() {
        val sms = "Congrats! DEMO USER, payment completed for Surveyor of MINLANDIR through . " +
            "User: DEMO5566 and Pass: DummyKey99. For more jobs, visit http://alljobs.teletalk.com.bd"
        val parsed = SmsPasswordParser.parse(sms)
        assertNotNull(parsed)
        assertTrue(parsed!!.isFrom16222)
        assertEquals("DEMO USER", parsed.applicantName)
        assertEquals("Surveyor", parsed.postTitleHint)
        assertEquals("MINLANDIR", parsed.orgHint)
        assertEquals("DEMO5566", parsed.userId)
        assertEquals("DummyKey99", parsed.password)

        val matchingJob = JobPostEntity(
            postPrimaryId = "15684",
            orgName = "Ministry Of Land (MINLANDIR)",
            shortName = "MINLANDIR",
            postTitle = "Surveyor",
            rawVacancyText = "302",
            parsedVacancy = 302,
            applicationUrl = "https://minlandir.teletalk.com.bd/",
            firstSeenAt = 1000L,
            status = ApplicationStatus.APPLIED
        )
        val unrelatedJob = matchingJob.copy(
            postPrimaryId = "99999",
            orgName = "BIWTA",
            shortName = "BIWTA",
            postTitle = "Topas"
        )
        assertFalse(parsed.conflictsWithJob(matchingJob))
        assertTrue(parsed.conflictsWithJob(unrelatedJob))
    }

    @Test
    fun `sms parser rejects incomplete or malformed messages`() {
        assertNull(SmsPasswordParser.parse("Hello, how are you?"))
        assertNull(SmsPasswordParser.parse("Congrats! payment completed without creds."))
        assertNull(SmsPasswordParser.parse("User: ONLYUSER"))
    }

    // --- Portable Encrypted Credential Backup & Restore ---

    @Test
    fun `encrypted backup round-trips credentials profile and states without plaintext leakage`() {
        val payload = GetAJobBackupPayload(
            credentials = listOf(
                BackupCredentialRecord(
                    postPrimaryId = "15684",
                    teletalkSubdomain = "minlandir.teletalk.com.bd",
                    userId = "DUMMY_UID_1",
                    password = "DummySecretPassword!9",
                    paymentRef = "TXN-12345",
                    updatedAt = 123456L
                )
            ),
            applicationStates = listOf(
                BackupApplicationState(
                    postPrimaryId = "15684",
                    status = ApplicationStatus.APPLIED.name,
                    rollNumber = "445566",
                    examVenue = "Dhaka College"
                )
            ),
            profileJson = """{"fullName":"Test User"}"""
        )

        val passphrase = "StrongRecoveryPass!2026".toCharArray()
        val encrypted = EncryptedBackupCodec.encrypt(payload, passphrase)

        // Ensure raw password and user ID NEVER appear in encrypted backup bytes.
        val rawLatin = String(encrypted, Charsets.ISO_8859_1)
        assertFalse(rawLatin.contains("DummySecretPassword!9"))
        assertFalse(rawLatin.contains("DUMMY_UID_1"))

        val ok = EncryptedBackupCodec.decrypt(encrypted, "StrongRecoveryPass!2026".toCharArray())
        assertTrue(ok is BackupDecodeResult.Success)
        val restored = (ok as BackupDecodeResult.Success).payload
        assertEquals(1, restored.credentials.size)
        assertEquals("DUMMY_UID_1", restored.credentials.first().userId)
        assertEquals("DummySecretPassword!9", restored.credentials.first().password)
        assertEquals("445566", restored.applicationStates.first().rollNumber)
        assertEquals("""{"fullName":"Test User"}""", restored.profileJson)
    }

    @Test
    fun `encrypted backup rejects wrong passphrase tampered bytes and truncated files`() {
        val payload = GetAJobBackupPayload(
            credentials = listOf(
                BackupCredentialRecord("1", null, "UID1", "DummyPw123")
            )
        )
        val encrypted = EncryptedBackupCodec.encrypt(payload, "CorrectPass123!".toCharArray())

        val wrongPw = EncryptedBackupCodec.decrypt(encrypted, "WrongPass999!".toCharArray())
        assertTrue(wrongPw is BackupDecodeResult.Failure)

        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
        assertTrue(EncryptedBackupCodec.decrypt(tampered, "CorrectPass123!".toCharArray()) is BackupDecodeResult.Failure)

        assertTrue(EncryptedBackupCodec.decrypt(byteArrayOf(1, 2, 3), "CorrectPass123!".toCharArray()) is BackupDecodeResult.Failure)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `encrypted backup enforces minimum passphrase length`() {
        EncryptedBackupCodec.encrypt(GetAJobBackupPayload(), "short".toCharArray())
    }

    // --- Staging Diagnostics Counters ---

    @Test
    fun `staging cache diagnostics accurately track active bytes and cleaned count`() {
        val dir = tempFolder.newFolder("pending_uploads")
        val cache = PendingUploadCache(dir)
        assertEquals(0, cache.diagnostics().activeTempFiles)
        assertEquals(0L, cache.diagnostics().stagingBytes)
        assertEquals(0, cache.diagnostics().cleanedFilesTotal)

        val f1: File = cache.newTempFile().apply { writeBytes(ByteArray(128)) }
        val diagActive = cache.diagnostics()
        assertEquals(1, diagActive.activeTempFiles)
        assertEquals(128L, diagActive.stagingBytes)

        assertTrue(cache.deleteFile(f1.absolutePath))
        val diagAfter = cache.diagnostics()
        assertEquals(0, diagAfter.activeTempFiles)
        assertEquals(0L, diagAfter.stagingBytes)
        assertEquals(1, diagAfter.cleanedFilesTotal)
    }

    // --- AMOLED Theme & Brand Identity ---

    @Test
    fun `amoled mode is true black with permanent phthalo green brand identity`() {
        assertEquals(ThemeMode.AMOLED, ThemeMode.valueOf("AMOLED"))
        assertEquals(0xFF000000.toULong(), AmoledBg.value shr 32)
        assertEquals(0xFF065949.toULong(), BrandPhthalo.value shr 32)
    }
}
