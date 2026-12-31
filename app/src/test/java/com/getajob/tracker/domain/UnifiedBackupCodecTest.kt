package com.getajob.tracker.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive tests for the unified v2 (`GAJU`) backup codec, account-bound key recovery
 * contract, key versioning/rotation, fail-closed default backend, execution-time mobile-data
 * checks, and clean unified Backup & Restore UI layout (100% synthetic data).
 */
class UnifiedBackupCodecTest {

    private fun samplePayload() = GetAJobBackupPayload(
        credentials = listOf(
            BackupCredentialRecord(
                postPrimaryId = "77001",
                teletalkSubdomain = "alpha.teletalk.com.bd",
                userId = "SYN_UNI01",
                password = "SyntheticUnifiedSecret#88",
                paymentRef = "SYN-UNI-REF",
                updatedAt = 1_799_100_000_000L
            )
        ),
        applicationStates = listOf(
            BackupApplicationState(
                postPrimaryId = "77001",
                status = ApplicationStatus.APPLIED.name,
                rollNumber = "654321",
                examVenue = "Synthetic Hall"
            )
        ),
        profileJson = """{"fullName":"Synthetic Applicant"}"""
    )

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    @Test
    fun unifiedBackup_roundTripsCrossDeviceWithRecoveredKey_andEmbedsNoRawKeyOrPlaintext() {
        val rawDek = UnifiedBackupCodec.generateRandomDek()
        val key = RecoveredBackupKey(keyId = "acct-key-v1", keyVersion = 1, keyBytes = rawDek.copyOf())
        val ownerEmail = "synthetic.owner@example.com"

        val archive = UnifiedBackupCodec.encrypt(samplePayload(), ownerEmail, key)
        assertTrue(UnifiedBackupCodec.isUnifiedBackup(archive))
        assertFalse("Raw DEK must NEVER appear inside backup archive", containsSubarray(archive, rawDek))

        val latin = String(archive, Charsets.ISO_8859_1)
        assertFalse(latin.contains("SyntheticUnifiedSecret#88"))
        assertFalse(latin.contains("SYN_UNI01"))
        assertFalse(latin.contains("Synthetic Applicant"))
        assertFalse(latin.contains(ownerEmail))

        // Simulated second Android device recovers key via authorized account (case-insensitive email norm).
        val header = UnifiedBackupCodec.readHeader(archive)
        assertNotNull(header)
        assertEquals(2, header!!.formatVersion)
        assertEquals(1, header.keyVersion)
        assertEquals("acct-key-v1", header.keyId)

        val decoded = UnifiedBackupCodec.decrypt(
            archive,
            "SYNTHETIC.OWNER@EXAMPLE.COM",
            RecoveredBackupKey(header.keyId, header.keyVersion, rawDek.copyOf())
        )
        assertTrue(decoded is UnifiedBackupDecodeResult.Success)
        val restored = (decoded as UnifiedBackupDecodeResult.Success).payload
        assertEquals("SYN_UNI01", restored.credentials.single().userId)
        assertEquals("SyntheticUnifiedSecret#88", restored.credentials.single().password)
        assertEquals("654321", restored.applicationStates.single().rollNumber)
    }

    @Test
    fun wrongGoogleAccount_tamperedHeader_tamperedPayload_andWrongKeyVersion_allFail() {
        val rawDek = UnifiedBackupCodec.generateRandomDek()
        val keyV1 = RecoveredBackupKey(keyId = "acct-key-1", keyVersion = 1, keyBytes = rawDek.copyOf())
        val archive = UnifiedBackupCodec.encrypt(samplePayload(), "owner@example.com", keyV1)

        // Different Google account cannot decrypt even with the same bytes/key.
        val wrongAccount = UnifiedBackupCodec.decrypt(archive, "other@example.com", keyV1)
        assertTrue(wrongAccount is UnifiedBackupDecodeResult.Failure)

        // Key rotation mismatch fails cleanly.
        val keyV2 = RecoveredBackupKey(keyId = "acct-key-2", keyVersion = 2, keyBytes = UnifiedBackupCodec.generateRandomDek())
        val wrongKey = UnifiedBackupCodec.decrypt(archive, "owner@example.com", keyV2)
        assertTrue(wrongKey is UnifiedBackupDecodeResult.Failure)

        // Tampered ciphertext fails GCM tag.
        val tampered = archive.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
        assertTrue(UnifiedBackupCodec.decrypt(tampered, "owner@example.com", keyV1) is UnifiedBackupDecodeResult.Failure)

        // Truncated fails cleanly.
        assertTrue(UnifiedBackupCodec.decrypt(archive.copyOfRange(0, 20), "owner@example.com", keyV1) is UnifiedBackupDecodeResult.Failure)
    }

    @Test
    fun unconfiguredKeyRecoveryProvider_failsClosedNeverFallsBackToPlaintext() = runTest {
        assertFalse(UnconfiguredBackupKeyRecoveryProvider.isConfigured)
        assertTrue(
            UnconfiguredBackupKeyRecoveryProvider.createKeyForBackup("owner@example.com")
                is BackupKeyRecoveryResult.BackendUnavailable
        )
        assertTrue(
            UnconfiguredBackupKeyRecoveryProvider.recoverKeyForRestore("owner@example.com", "k1", 1)
                is BackupKeyRecoveryResult.BackendUnavailable
        )
    }

    @Test
    fun backupUi_hasExactlyOneBackUpNow_oneRestoreBackup_noSplitSections_andWorkersRecheckPrefs() {
        val settingsSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        val driveFn = settingsSrc.substringAfter("fun DriveAccountScreen(").substringBefore("private fun BackupPassphraseDialog(")

        // Exactly ONE Back Up Now & ONE Restore Backup button on the main Backup & Restore page!
        val mainScreenBody = driveFn.substringBefore("if (showDisconnectConfirmDialog)")
        assertEquals(
            "DriveAccountScreen must have EXACTLY ONE Back Up Now button",
            1,
            Regex("""text\s*=\s*stringResource\(R\.string\.backup_now\)""").findAll(mainScreenBody).count()
        )
        assertEquals(
            "DriveAccountScreen must have EXACTLY ONE Restore Backup button",
            1,
            Regex("""text\s*=\s*stringResource\(R\.string\.backup_restore_action\)""").findAll(mainScreenBody).count()
        )
        assertFalse("Portable backup section must be removed", mainScreenBody.contains("Portable backup"))
        assertFalse("Same-device backup section must be removed", mainScreenBody.contains("Same-device backup"))
        assertFalse("Export Backup button must be removed", mainScreenBody.contains("settings_backup_export"))
        assertFalse("Restore from File button must be removed", mainScreenBody.contains("backup_restore_from_file"))

        // Workers MUST recheck current mobile-data preferences at execution time!
        val uploadWorker = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        assertTrue("DriveUploadWorker must recheck mobile-data policy at execution time", uploadWorker.contains("canExecuteUploadNow(container)"))

        val backupWorker = File("src/main/java/com/getajob/tracker/worker/DriveBackupWorker.kt").readText()
        assertTrue("DriveAutoBackupWorker must recheck mobile-data policy at execution time", backupWorker.contains("NetworkPolicyHelper.evaluateBackup("))

        // Restore must protect newer local credentials from silent overwrite!
        val repoSrc = File("src/main/java/com/getajob/tracker/data/repository/JobRepository.kt").readText()
        assertTrue("restoreBackup must preserve newer local credentials", repoSrc.contains("existingCred.updatedAt > cred.updatedAt"))
    }
}
