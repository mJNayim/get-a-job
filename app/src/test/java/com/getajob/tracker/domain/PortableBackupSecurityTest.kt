package com.getajob.tracker.domain

import com.getajob.tracker.data.local.CryptoManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security & backward-compatibility regression tests for portable `.gajbak` backups
 * and same-device `GAJS1` backup separation.
 * All credentials are 100% synthetic.
 */
class PortableBackupSecurityTest {

    private fun syntheticPayload() = GetAJobBackupPayload(
        credentials = listOf(
            BackupCredentialRecord(
                postPrimaryId = "90001",
                teletalkSubdomain = "alpha.teletalk.com.bd",
                userId = "SYN_BAK01",
                password = "SyntheticBackupSecret#42",
                paymentRef = "SYN-REF-77",
                updatedAt = 1_799_000_000_000L
            )
        ),
        applicationStates = listOf(
            BackupApplicationState(
                postPrimaryId = "90001",
                status = ApplicationStatus.APPLIED.name,
                rollNumber = "123456",
                examVenue = "Synthetic Venue"
            )
        ),
        documents = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "90001",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "02_Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 42_000L,
                driveFileId = "syn_drive_id_1"
            )
        ),
        profileJson = """{"fullName":"Synthetic Person","mobile":"01700000000"}"""
    )

    @Test
    fun legacyPasswordProtectedBackup_roundTripsAndContainsNoPlaintextOrRawKey() {
        val payload = syntheticPayload()
        val password = "StrongSyntheticPassword!9".toCharArray()
        val encrypted = EncryptedBackupCodec.encrypt(payload, password)

        // Starts with GAJB magic header (distinct from same-device GAJS1).
        assertEquals('G'.code.toByte(), encrypted[0])
        assertEquals('A'.code.toByte(), encrypted[1])
        assertEquals('J'.code.toByte(), encrypted[2])
        assertEquals('B'.code.toByte(), encrypted[3])
        assertFalse(
            encrypted.copyOfRange(0, CryptoManager.STANDARD_BACKUP_MAGIC.size)
                .contentEquals(CryptoManager.STANDARD_BACKUP_MAGIC)
        )

        // No plaintext secrets or JSON markers appear inside ciphertext.
        val rawLatin = String(encrypted, Charsets.ISO_8859_1)
        assertFalse(rawLatin.contains("SyntheticBackupSecret#42"))
        assertFalse(rawLatin.contains("SYN_BAK01"))
        assertFalse(rawLatin.contains("Synthetic Person"))
        assertFalse(rawLatin.contains("StrongSyntheticPassword!9"))

        // Decodes accurately with matching password (simulates fresh install / second device).
        val decoded = EncryptedBackupCodec.decrypt(encrypted, "StrongSyntheticPassword!9".toCharArray())
        assertTrue(decoded is BackupDecodeResult.Success)
        val restored = (decoded as BackupDecodeResult.Success).payload
        assertEquals("SYN_BAK01", restored.credentials.single().userId)
        assertEquals("SyntheticBackupSecret#42", restored.credentials.single().password)
        assertEquals("123456", restored.applicationStates.single().rollNumber)
        assertEquals("02_Applicant_Copy.pdf", restored.documents.single().fileName)
    }

    @Test
    fun wrongPassword_tamperedByte_truncated_andGarbageBytes_areRejectedCleanly() {
        val payload = syntheticPayload()
        val encrypted = EncryptedBackupCodec.encrypt(payload, "CorrectPass#2026".toCharArray())

        val wrongPass = EncryptedBackupCodec.decrypt(encrypted, "WrongPass#2026".toCharArray())
        assertTrue("Wrong password must fail authentication", wrongPass is BackupDecodeResult.Failure)

        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
        assertTrue("Tampered ciphertext must fail GCM tag verification",
            EncryptedBackupCodec.decrypt(tampered, "CorrectPass#2026".toCharArray()) is BackupDecodeResult.Failure
        )

        val truncated = encrypted.copyOfRange(0, 32)
        assertTrue("Truncated backup must be rejected",
            EncryptedBackupCodec.decrypt(truncated, "CorrectPass#2026".toCharArray()) is BackupDecodeResult.Failure
        )

        assertTrue("Random garbage must be rejected",
            EncryptedBackupCodec.decrypt("not-a-backup".toByteArray(), "CorrectPass#2026".toCharArray()) is BackupDecodeResult.Failure
        )
    }

    @Test
    fun shortPassword_isRejected_andTwoEncryptionsUseDistinctSaltsAndIvs() {
        val payload = syntheticPayload()
        var threw = false
        try {
            EncryptedBackupCodec.encrypt(payload, "short".toCharArray())
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Passphrase shorter than minimum must be rejected", threw)

        val first = EncryptedBackupCodec.encrypt(payload, "ValidPass#1234".toCharArray())
        val second = EncryptedBackupCodec.encrypt(payload, "ValidPass#1234".toCharArray())
        assertFalse("Fresh salt/IV must produce unique ciphertexts", first.contentEquals(second))
    }

    @Test
    fun settingsBackup_neverSharesMagicOrContainsCredentials() {
        val encoded = AppSettingsBackupCodec.encode(
            AppSettingsBackupPayload(themeMode = "DARK", scanHour = 11, minVacancyThreshold = 15)
        )
        val text = String(encoded, Charsets.UTF_8)
        assertTrue(text.contains("getajob_settings_backup"))
        assertFalse(text.contains("password"))
        assertFalse(text.contains("userId"))
        assertTrue(
            EncryptedBackupCodec.decrypt(encoded, "ValidPass#1234".toCharArray()) is BackupDecodeResult.Failure
        )
    }
}
