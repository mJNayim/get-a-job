package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive tests for the unencrypted, passwordless portable `.gajbackup` file format,
 * security protections (path traversal, ZIP limits, missing/corrupt entries), cross-device
 * compatibility, legacy format detection, and strict isolation from Google Drive backup.
 */
class PortableFileBackupCodecTest {

    private fun samplePayload(credCount: Int = 1) = GetAJobBackupPayload(
        credentials = (1..credCount).map { idx ->
            BackupCredentialRecord(
                postPrimaryId = "${50000 + idx}",
                teletalkSubdomain = "alpha.teletalk.com.bd",
                userId = "SYN_FILE_$idx",
                password = "SyntheticFilePass#$idx",
                paymentRef = "SYN-REF-$idx",
                updatedAt = 1_799_200_000_000L + idx
            )
        },
        applicationStates = listOf(
            BackupApplicationState(
                postPrimaryId = "50001",
                status = ApplicationStatus.APPLIED.name,
                examDateAt = 1_800_000_000_000L,
                rollNumber = "112233",
                examVenue = "Synthetic Hall",
                notes = "Synthetic note"
            )
        ),
        documents = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "50001",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "02_Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 25_000L,
                driveFileId = "syn_drive_ref_1",
                webViewLink = "https://drive.google.com/file/d/syn_drive_ref_1/view"
            )
        ),
        profileJson = """{"fullName":"Synthetic File User","mobile":"01700000000"}"""
    )

    private fun sampleSettings() = AppSettingsBackupPayload(
        themeMode = "AMOLED",
        scanEnabled = true,
        scanHour = 11,
        scanMinute = 0,
        minVacancyThreshold = 15,
        includeKeywords = "engineer",
        excludeKeywords = "driver",
        hideExpiredInFeed = true,
        preloadWifiOnly = true,
        markedOrgKeys = listOf("ALPHA")
    )

    private fun customZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun exportAndImport_passwordlessCrossDevice_preservesAllContractDataAndSettings() {
        val archive = PortableFileBackupCodec.encode(
            payload = samplePayload(),
            settings = sampleSettings(),
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_798_502_400_000L // 2026-12-29 UTC
        )
        assertEquals("Get_a_Job_Backup_2026-12-29.gajbackup", PortableFileBackupCodec.suggestedFileName(1_798_502_400_000L))
        assertEquals(BackupFileFormat.PORTABLE_FILE_V1, PortableFileBackupCodec.detectFormat(archive))

        // Decoded cleanly in pure JVM with ZERO password, ZERO Keystore, ZERO Drive OAuth.
        val decoded = PortableFileBackupCodec.decode(archive)
        assertTrue(decoded is PortableFileDecodeResult.Success)
        val bundle = (decoded as PortableFileDecodeResult.Success).bundle
        assertEquals(PortableFileBackupCodec.FORMAT_ID, bundle.manifest.formatId)
        assertEquals(1, bundle.manifest.formatVersion)
        assertEquals("0.3.0", bundle.manifest.appVersionName)
        assertEquals(2L, bundle.manifest.appVersionCode)
        assertEquals(1, bundle.manifest.credentialsCount)
        assertEquals("SYN_FILE_1", bundle.payload.credentials.single().userId)
        assertEquals("SyntheticFilePass#1", bundle.payload.credentials.single().password)
        assertEquals("112233", bundle.payload.applicationStates.single().rollNumber)
        assertEquals("Synthetic note", bundle.payload.applicationStates.single().notes)
        assertEquals("02_Applicant_Copy.pdf", bundle.payload.documents.single().fileName)
        assertEquals("AMOLED", bundle.settings?.themeMode)
        assertEquals(15, bundle.settings?.minVacancyThreshold)
    }

    @Test
    fun emptyAndLargeDatasets_roundTripCleanly() {
        val emptyArchive = PortableFileBackupCodec.encode(GetAJobBackupPayload())
        val emptyRes = PortableFileBackupCodec.decode(emptyArchive)
        assertTrue(emptyRes is PortableFileDecodeResult.Success)
        assertTrue((emptyRes as PortableFileDecodeResult.Success).bundle.payload.credentials.isEmpty())

        val largeArchive = PortableFileBackupCodec.encode(samplePayload(credCount = 250))
        val largeRes = PortableFileBackupCodec.decode(largeArchive)
        assertTrue(largeRes is PortableFileDecodeResult.Success)
        assertEquals(250, (largeRes as PortableFileDecodeResult.Success).bundle.payload.credentials.size)
    }

    @Test
    fun rejectsCorrupt_truncated_unsupportedVersion_missingEntries_pathTraversal_andExcessEntries() {
        // Corrupt & truncated
        assertTrue(PortableFileBackupCodec.decode(ByteArray(0)) is PortableFileDecodeResult.Failure)
        assertTrue(PortableFileBackupCodec.decode("not-a-zip".toByteArray()) is PortableFileDecodeResult.Failure)
        val valid = PortableFileBackupCodec.encode(samplePayload())
        assertTrue(PortableFileBackupCodec.decode(valid.copyOfRange(0, valid.size / 2)) is PortableFileDecodeResult.Failure)

        // Missing mandatory backup_data.json
        val missingData = customZip(
            listOf(PortableFileBackupCodec.ENTRY_MANIFEST to """{"formatId":"getajob_portable_backup","formatVersion":1}""".toByteArray())
        )
        assertTrue(PortableFileBackupCodec.decode(missingData) is PortableFileDecodeResult.Failure)

        // Unsupported future version
        val futureVer = customZip(
            listOf(
                PortableFileBackupCodec.ENTRY_MANIFEST to """{"formatId":"getajob_portable_backup","formatVersion":99}""".toByteArray(),
                PortableFileBackupCodec.ENTRY_BACKUP_DATA to """{"version":99}""".toByteArray()
            )
        )
        assertTrue(PortableFileBackupCodec.decode(futureVer) is PortableFileDecodeResult.Failure)

        // Malicious path traversal & unexpected entry
        val traversal = customZip(
            listOf("../evil.txt" to "bad".toByteArray())
        )
        assertTrue(PortableFileBackupCodec.decode(traversal) is PortableFileDecodeResult.Failure)

        val nestedPath = customZip(
            listOf("dir/manifest.json" to "{}".toByteArray())
        )
        assertTrue(PortableFileBackupCodec.decode(nestedPath) is PortableFileDecodeResult.Failure)

        // Excessive archive entries
        val tooMany = customZip((1..12).map { "f$it.txt" to "x".toByteArray() })
        assertTrue(PortableFileBackupCodec.decode(tooMany) is PortableFileDecodeResult.Failure)
    }

    @Test
    fun detectFormat_correctlyDistinguishesAllLegacyFormatsFromPortableZip() {
        val zip = PortableFileBackupCodec.encode(samplePayload())
        assertEquals(BackupFileFormat.PORTABLE_FILE_V1, PortableFileBackupCodec.detectFormat(zip))

        val gajb = EncryptedBackupCodec.encrypt(samplePayload(), "LegacyPass#2026".toCharArray())
        assertEquals(BackupFileFormat.LEGACY_PASSPHRASE_GAJB, PortableFileBackupCodec.detectFormat(gajb))

        val gajs1 = "GAJS1".toByteArray() + byteArrayOf(1, 2, 3, 4)
        assertEquals(BackupFileFormat.LEGACY_DEVICE_KEY_GAJS1, PortableFileBackupCodec.detectFormat(gajs1))

        val gaju = UnifiedBackupCodec.encrypt(
            samplePayload(),
            "owner@example.com",
            RecoveredBackupKey("k1", 1, UnifiedBackupCodec.generateRandomDek())
        )
        assertEquals(BackupFileFormat.LEGACY_UNIFIED_GAJU, PortableFileBackupCodec.detectFormat(gaju))

        assertEquals(BackupFileFormat.UNKNOWN, PortableFileBackupCodec.detectFormat("plain text".toByteArray()))
    }

    @Test
    fun strictIsolation_driveUsesPrivateV4_fileBackupUsesUnencryptedPortableGajf5() {
        val vmSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsViewModel.kt").readText()
        assertTrue(
            "Manual Google Drive backup must use GAJP4 uploadPrivateV4BackupToDrive, NOT device-bound GAJS1",
            vmSrc.contains("CompleteBackupService.uploadPrivateV4BackupToDrive")
        )
        assertTrue(
            "File export must use unencrypted, account-free GAJF5 format",
            vmSrc.contains("CompleteBackupCodec.encodePortablePlainV5(") &&
                vmSrc.contains("fun exportPortablePlainBackupToFile(")
        )
        assertFalse(
            "File export must not contain old account-encrypted exportAccountBackupToFile",
            vmSrc.contains("fun exportAccountBackupToFile(")
        )
        assertTrue(
            "File import must detect GAJF5, GAJP4, GAJA3, GAJB2, legacy .gajbackup, legacy .gajbak, and legacy GAJS1",
            vmSrc.contains("PORTABLE_PLAIN_GAJF5") &&
                vmSrc.contains("GOOGLE_ACCOUNT_PRIVATE_GAJP4") &&
                vmSrc.contains("GOOGLE_ACCOUNT_GAJA3") &&
                vmSrc.contains("PORTABLE_ENCRYPTED_GAJB2") &&
                vmSrc.contains("LEGACY_PORTABLE_ZIP_V1") &&
                vmSrc.contains("LEGACY_PASSPHRASE_GAJB1") &&
                vmSrc.contains("LEGACY_DEVICE_KEY_GAJS1")
        )

        val screenSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        val driveFn = screenSrc.substringAfter("fun DriveAccountScreen(").substringBefore("if (showDisconnectConfirmDialog)")
        assertTrue("Backup File card must show Export and Restore buttons", driveFn.contains("R.string.file_backup_export") && driveFn.contains("R.string.file_backup_restore"))
        assertTrue("Backup File card must show concise unencrypted hint", driveFn.contains("R.string.file_backup_unencrypted_hint"))
        assertTrue("Export Backup must open pre-export unencrypted warning dialog without Drive gate", driveFn.contains("showUnencryptedFileExportConfirmDialog = true"))
        assertFalse("Backup & Restore UI must NOT contain a Recovery Key setup card", driveFn.contains("Set up Recovery Key") || driveFn.contains("showRecoverySetupDialog"))
        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertFalse("Theme page must not display True black", stringsXml.contains("True black", ignoreCase = true))
        assertFalse("Backup mobile-data text must not contain manual and scheduled", stringsXml.contains("manual and scheduled", ignoreCase = true))
        assertFalse("Drive backup section must not include verbose description", driveFn.contains("backup_unified_desc"))
        assertFalse("Backup File section must not include verbose description", driveFn.contains("file_backup_desc"))
    }
}
