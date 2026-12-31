package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.data.update.GitHubUpdateManager
import com.getajob.tracker.data.update.GitHubUpdateValidator
import com.getajob.tracker.ui.components.SmsPasteRecoveryHelper
import com.getajob.tracker.ui.kit.EducationResultValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 regression tests for DEF-01, DEF-08/09, DEF-12, DEF-14, and exact-format
 * LGED Bengali / CCFFD English Teletalk SMS messages using ONLY dummy credentials.
 */
class Phase3AuditRepairsTest {

    // --- DEF-12: Save/bookmark status-transition policy ---

    @Test
    fun def12_resolveToggleSaveTarget_onlyTogglesDiscoveredAndSaved() {
        assertEquals(ApplicationStatus.SAVED, JobRepository.resolveToggleSaveTarget(ApplicationStatus.DISCOVERED))
        assertEquals(ApplicationStatus.DISCOVERED, JobRepository.resolveToggleSaveTarget(ApplicationStatus.SAVED))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.APPLIED))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.FEE_PENDING))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.ADMIT_CARD))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.WRITTEN))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.VIVA))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.RESULT))
        assertNull(JobRepository.resolveToggleSaveTarget(ApplicationStatus.ARCHIVED))
    }

    // --- DEF-09: Portable encrypted backup (.gajbak) round-trip & failure safety ---

    @Test
    fun def09_portableBackup_roundTrip_wrongPass_corrupt_andNoPlaintext() {
        val dummyUser = "DUMMYUID123"
        val dummyPass = "DUMMYPWD456"
        val payload = GetAJobBackupPayload(
            credentials = listOf(
                BackupCredentialRecord(
                    postPrimaryId = "2001",
                    teletalkSubdomain = "lged.teletalk.com.bd",
                    userId = dummyUser,
                    password = dummyPass,
                    updatedAt = 1_798_000_000_000L
                )
            ),
            applicationStates = listOf(
                BackupApplicationState(
                    postPrimaryId = "2001",
                    status = ApplicationStatus.APPLIED.name,
                    notes = "Submitted cleanly"
                )
            ),
            documents = listOf(
                BackupDocumentMetadata(
                    postPrimaryId = "2001",
                    stage = DocumentStage.APPLICANT_COPY.name,
                    sequenceNumber = 2,
                    fileName = "02_Applicant_Copy.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 1024L,
                    driveFileId = "drv-dummy-1"
                )
            ),
            profileJson = """{"fullName":"Test User"}"""
        )

        val encrypted = EncryptedBackupCodec.encrypt(payload, "CorrectPass#99".toCharArray())
        val rawStr = String(encrypted, Charsets.ISO_8859_1)
        assertFalse("Ciphertext must not leak User ID", rawStr.contains(dummyUser))
        assertFalse("Ciphertext must not leak Password", rawStr.contains(dummyPass))

        // Correct passphrase simulates fresh device without local Android Keystore!
        val ok = EncryptedBackupCodec.decrypt(encrypted, "CorrectPass#99".toCharArray())
        assertTrue(ok is BackupDecodeResult.Success)
        val decoded = (ok as BackupDecodeResult.Success).payload
        assertEquals(1, decoded.credentials.size)
        assertEquals(dummyUser, decoded.credentials.first().userId)
        assertEquals(dummyPass, decoded.credentials.first().password)
        assertEquals(ApplicationStatus.APPLIED.name, decoded.applicationStates.first().status)
        assertEquals("02_Applicant_Copy.pdf", decoded.documents.first().fileName)

        // Wrong passphrase fails cleanly
        val wrong = EncryptedBackupCodec.decrypt(encrypted, "WrongPass#99".toCharArray())
        assertTrue(wrong is BackupDecodeResult.Failure)

        // Corrupted/flipped byte fails cleanly
        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertTrue(EncryptedBackupCodec.decrypt(tampered, "CorrectPass#99".toCharArray()) is BackupDecodeResult.Failure)

        // Truncated bytes fail cleanly
        assertTrue(EncryptedBackupCodec.decrypt(encrypted.copyOf(10), "CorrectPass#99".toCharArray()) is BackupDecodeResult.Failure)
    }

    // --- DEF-01: Updater redirect client config ---

    @Test
    fun def01_defaultUpdaterClient_disablesAutomaticRedirects_andValidatesHosts() {
        val client = GitHubUpdateManager.defaultClient()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(GitHubUpdateValidator.isTrustedDownloadUrl("https://objects.githubusercontent.com/some/path"))
        assertFalse(GitHubUpdateValidator.isTrustedDownloadUrl("https://evil.example.com/update.apk"))
        assertFalse(GitHubUpdateValidator.isTrustedDownloadUrl("http://github.com/owner/repo/releases/download/v1/a.apk"))
    }

    // --- DEF-14: GPA/CGPA numeric & range validation ---

    @Test
    fun def14_educationResultValidator_rejectsNonNumericAndOutOfRange() {
        assertNull(EducationResultValidator.validate("", "5.00"))
        assertNull(EducationResultValidator.validate("4.75", "5.00"))
        assertNull(EducationResultValidator.validate("3.82", "4.00"))
        assertNotNull(EducationResultValidator.validate("5kju", "5.00"))
        assertNotNull(EducationResultValidator.validate("0", "5.00"))
        assertNotNull(EducationResultValidator.validate("-2.5", "5.00"))
        assertNotNull(EducationResultValidator.validate("5.50", "5.00"))
        assertNotNull(EducationResultValidator.validate("4.00", "0"))
        assertEquals("5", EducationResultValidator.filterDecimalInput("5kju"))
        assertEquals("4.75", EducationResultValidator.filterDecimalInput("4.7.5abc"))
    }

    // --- Priority D: Exact original wording/structure for LGED Bengali & CCFFD English SMS (dummy creds!) ---

    @Test
    fun priorityD_exactFormatLgedBengaliAndCcffdEnglish_withDummyCredentials() {
        val catalog = listOf(
            JobPostEntity(
                postPrimaryId = "1001", orgName = "Office of the Chief Conservator of Forests(CCFFD)",
                shortName = "CCFFD", postTitle = "Office Assistant cum Computer Typist",
                postTitleBn = null, rawVacancyText = "10", parsedVacancy = 10,
                applicationUrl = "https://ccffd.teletalk.com.bd/", publishedAt = 1L, deadlineAt = 2L, firstSeenAt = 1L
            ),
            JobPostEntity(
                postPrimaryId = "2001", orgName = "Local Government Engineering Department (LGED)",
                shortName = "LGED", postTitle = "Upper Division Assistant",
                postTitleBn = null, rawVacancyText = "10", parsedVacancy = 10,
                applicationUrl = "https://lged.teletalk.com.bd/", publishedAt = 1L, deadlineAt = 2L, firstSeenAt = 1L
            )
        )

        // Exact LGED Bengali structure (credentials replaced with dummy values!)
        val lgedSms = "DUMMY NAME,  এর মাধ্যমে LGED এর Upper Division Assistant  এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DUMMYLG1 এবং পাসওয়ার্ড: DUMMYPW1. Powered by Teletalk."
        val (lgedParsed, lgedRecovery) = SmsPasteRecoveryHelper.parseOrRecover(lgedSms)
        assertNotNull(lgedParsed)
        assertNull(lgedRecovery)
        assertEquals("LGED", lgedParsed!!.orgHint)
        assertEquals("Upper Division Assistant", lgedParsed.postTitleHint)
        assertEquals("DUMMYLG1", lgedParsed.userId)
        assertEquals("DUMMYPW1", lgedParsed.password)
        val lgedMatch = SmsPasswordParser.matchApplications(lgedParsed, lgedSms, catalog, emptyMap())
        assertEquals("2001", lgedMatch.first().post.postPrimaryId)

        // Exact CCFFD English structure including unusual "through ." (credentials replaced with dummy values!)
        val ccffdSms = "Congrats! DUMMY NAME, payment completed for Office Assistant cum Computer Typist of CCFFD through . User: DUMMYCC1 and Pass: DUMMYPW2. For more jobs, visit http://alljobs.teletalk.com.bd"
        val (ccffdParsed, ccffdRecovery) = SmsPasteRecoveryHelper.parseOrRecover(ccffdSms)
        assertNotNull(ccffdParsed)
        assertNull(ccffdRecovery)
        assertEquals("CCFFD", ccffdParsed!!.orgHint)
        assertEquals("Office Assistant cum Computer Typist", ccffdParsed.postTitleHint)
        assertEquals("DUMMYCC1", ccffdParsed.userId)
        assertEquals("DUMMYPW2", ccffdParsed.password)
        assertFalse(ccffdParsed.userId.orEmpty().contains("alljobs"))
        val ccffdMatch = SmsPasswordParser.matchApplications(ccffdParsed, ccffdSms, catalog, emptyMap())
        assertEquals("1001", ccffdMatch.first().post.postPrimaryId)
    }
}
