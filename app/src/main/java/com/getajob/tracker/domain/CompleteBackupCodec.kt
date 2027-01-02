package com.getajob.tracker.domain

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class RestoreMode {
    MERGE,
    REPLACE
}

enum class CompleteBackupFormat {
    PORTABLE_PLAIN_GAJF5,
    GOOGLE_ACCOUNT_PRIVATE_GAJP4,
    GOOGLE_ACCOUNT_GAJA3,
    PORTABLE_ENCRYPTED_GAJB2,
    LEGACY_PASSPHRASE_GAJB1,
    LEGACY_PORTABLE_ZIP_V1,
    LEGACY_DEVICE_KEY_GAJS1,
    LEGACY_UNIFIED_GAJU,
    UNKNOWN
}

/**
 * Unencrypted, account-free, cross-device portable backup envelope (`GAJF5`).
 *
 * Security & privacy model:
 * - NOT encrypted: anyone with access to this file can read its contents (including saved logins,
 *   profile details, jobs, document references, and settings).
 * - Requires NO Google account, NO password, NO Recovery Key, NO Android Keystore, and NO network.
 * - `payloadSha256` detects accidental corruption or truncation only (NOT tamper-proofing).
 */
@Serializable
data class PortablePlainV5BackupEnvelope(
    val magic: String = "GAJF5",
    val formatId: String = CompleteBackupCodec.FORMAT_ID_PORTABLE_PLAIN_V5,
    val formatVersion: Int = CompleteBackupCodec.FORMAT_VERSION_PORTABLE_PLAIN_V5,
    val encrypted: Boolean = false,
    val createdAtEpochMillis: Long = 0L,
    val appVersionName: String = "",
    val appVersionCode: Long = 0L,
    val roomSchemaVersion: Int = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
    val migrationVersion: Int = CompleteBackupCodec.MIGRATION_VERSION,
    val payloadSha256: String = "",
    val payloadJson: String = ""
)

/**
 * Private Google Drive backup envelope (`GAJP4`).
 * NOT app-layer encrypted: relies on Google's account access controls and TLS/at-rest encryption.
 * SHA-256 detects accidental corruption/truncation only (not cryptographic tamper-proofing).
 */
@Serializable
data class PrivateV4BackupEnvelope(
    val magic: String = "GAJP4",
    val formatId: String = CompleteBackupCodec.FORMAT_ID_PRIVATE_V4,
    val formatVersion: Int = CompleteBackupCodec.FORMAT_VERSION_PRIVATE_V4,
    val createdAtEpochMillis: Long = 0L,
    val appVersionName: String = "",
    val appVersionCode: Long = 0L,
    val roomSchemaVersion: Int = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
    val migrationVersion: Int = CompleteBackupCodec.MIGRATION_VERSION,
    val ownerAccountHashHex: String = "",
    val payloadSha256: String = "",
    val payloadJson: String = ""
)

data class PrivateV4BackupInfo(
    val createdAtEpochMillis: Long,
    val appVersionName: String,
    val appVersionCode: Long,
    val roomSchemaVersion: Int,
    val migrationVersion: Int,
    val jobsCount: Int,
    val credentialsCount: Int,
    val documentsCount: Int,
    val pendingDeletionsCount: Int,
    val sourceFileName: String = CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE,
    val usedPrevFallback: Boolean = false,
    val savedJobsCount: Int = 0,
    val appliedJobsCount: Int = 0,
    val savedAndAppliedOverlapCount: Int = 0,
    val otherUserJobsCount: Int = 0,
    val publicDiscoveredCount: Int = 0,
    val inboxDocumentsCount: Int = 0,
    val hasProfile: Boolean = false,
    val hasSettings: Boolean = false
)

/**
 * Reusable singular/plural wording formatter for backup/restore notifications and status text.
 */
object BackupTextFormatter {
    fun pluralize(count: Int, singular: String, plural: String = "${singular}s"): String =
        if (count == 1) "$count $singular" else "$count $plural"

    fun jobs(count: Int): String = pluralize(count, "job")
    fun logins(count: Int): String = pluralize(count, "login")
    fun docs(count: Int): String = pluralize(count, "doc")
    fun errors(count: Int): String = pluralize(count, "error")
}

/**
 * Accurate user-owned category counts derived directly from a serialized [CompleteBackupPayload].
 * - [uniqueJobsCount] never double-counts a job that is both Saved and Applied.
 * - [savedAndAppliedOverlapCount] reports overlap explicitly when a SAVED job also has submitted/credential evidence.
 * - [publicDiscoveredCount] is strictly 0 for newly created backups; non-zero only when inspecting legacy pre-fix archives.
 */
data class CompleteBackupCategorySummary(
    val uniqueJobsCount: Int,
    val savedJobsCount: Int,
    val appliedJobsCount: Int,
    val savedAndAppliedOverlapCount: Int,
    val otherUserJobsCount: Int,
    val publicDiscoveredCount: Int,
    val credentialsCount: Int,
    val jobDocumentsCount: Int,
    val inboxDocumentsCount: Int,
    val totalDocumentsCount: Int,
    val hasProfile: Boolean,
    val hasSettings: Boolean,
    val ruleReportsCount: Int,
    val pendingDeletionsCount: Int
) {
    fun formatCompactUploadMessage(prefix: String): String {
        val jobDetailParts = buildList {
            if (savedJobsCount > 0) add("$savedJobsCount saved")
            if (appliedJobsCount > 0) add("$appliedJobsCount applied")
            if (savedAndAppliedOverlapCount > 0) add("$savedAndAppliedOverlapCount overlap")
            if (otherUserJobsCount > 0) add("$otherUserJobsCount other")
        }
        val jobsBase = BackupTextFormatter.jobs(uniqueJobsCount)
        val jobsLabel = if (jobDetailParts.isEmpty()) {
            jobsBase
        } else {
            "$jobsBase (${jobDetailParts.joinToString(", ")})"
        }
        val parts = buildList {
            add(jobsLabel)
            add(BackupTextFormatter.logins(credentialsCount))
            add(BackupTextFormatter.docs(totalDocumentsCount))
            if (hasProfile) add("profile")
            if (hasSettings) add("settings")
        }
        return "$prefix (${parts.joinToString(", ")})."
    }
}

@Serializable
data class BackupJobPostRecord(
    val postPrimaryId: String,
    val circularId: String? = null,
    val orgName: String,
    val shortName: String? = null,
    val postTitle: String,
    val postTitleBn: String? = null,
    val rawVacancyText: String = "",
    val parsedVacancy: Int? = null,
    val applicationUrl: String? = null,
    val circularPdfUrl: String? = null,
    val admitCardUrl: String? = null,
    val noticeUrl: String? = null,
    val resultUrl: String? = null,
    val publishedAt: Long? = null,
    val deadlineAt: Long? = null,
    val firstSeenAt: Long = 0L,
    val status: String = ApplicationStatus.DISCOVERED.name,
    val formSubmittedAt: Long? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val feeDeadlineAt: Long? = null,
    val examDateAt: Long? = null,
    val driveFolderId: String? = null,
    val isDismissed: Boolean = false,
    val seenAt: Long? = null,
    val rollNumber: String? = null,
    val examVenue: String? = null,
    val notes: String? = null,
    val educationReqJson: String? = null,
    val reportingTimeText: String? = null,
    val examInstructions: String? = null,
    val openingAt: Long? = null,
    val discoveredDateDhaka: String? = null
)

@Serializable
data class BackupInboxDocumentRecord(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val stage: String = DocumentStage.OTHER.name,
    val driveFileId: String? = null,
    val webViewLink: String? = null,
    val detectedOrg: String? = null,
    val detectedPost: String? = null,
    val extractedSummary: String? = null,
    val uploadedAt: Long? = null,
    val createdAt: Long = 0L,
    val processingState: String = "NEEDS_REVIEW",
    val extractedJson: String? = null,
    val confidence: Float = 0f
)

@Serializable
data class CompleteSettingsBackupPayload(
    val themeMode: String = "SYSTEM",
    val scanEnabled: Boolean = true,
    val scanHour: Int = 11,
    val scanMinute: Int = 0,
    val scanScheduleMode: String = ScanScheduleMode.ONCE_DAILY.name,
    val scanTimeSlotsEncoded: String = "11:00",
    val exactAlarmPreferred: Boolean = false,
    val notifyNewPosts: Boolean = true,
    val notifyDeadlineExtensions: Boolean = true,
    val notifySavedReminders: Boolean = true,
    val notifyExamReminders: Boolean = true,
    val minVacancyThreshold: Int = 10,
    val includeKeywords: String = "",
    val excludeKeywords: String = "",
    val hideExpiredInFeed: Boolean = true,
    val preloadWifiOnly: Boolean = true,
    val allowUploadsOverMobileData: Boolean = false,
    val allowBackupsOverMobileData: Boolean = false,
    val markedOrgKeys: List<String> = emptyList(),
    val autoBackupEnabled: Boolean = false,
    val autoBackupFrequency: String = "DAILY",
    val dismissedUpdateVersion: String? = null,
    val lastNotifiedUpdateVersion: String? = null
)

@Serializable
data class CompleteBackupManifest(
    val formatId: String = CompleteBackupCodec.FORMAT_ID,
    val formatVersion: Int = CompleteBackupCodec.FORMAT_VERSION,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val appVersionName: String = "",
    val appVersionCode: Long = 0L,
    val contentSha256: String = "",
    val jobsCount: Int = 0,
    val credentialsCount: Int = 0,
    val documentsCount: Int = 0,
    val inboxDocumentsCount: Int = 0,
    val tombstonesCount: Int = 0,
    val ruleReportsCount: Int = 0,
    val hasProfile: Boolean = false,
    val hasSettings: Boolean = false
)

@Serializable
data class BackupPendingDeletionRecord(
    val postPrimaryId: String,
    val orgName: String = "",
    val postTitle: String = "",
    val driveFolderId: String? = null,
    val driveRootFolderId: String? = null,
    val remainingDriveFileIdsJson: String = "[]",
    val status: String = "COMPLETED",
    val lastError: String? = null,
    val retryCount: Int = 0,
    val requestedAt: Long = 0L,
    val completedAt: Long? = null
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class CompleteBackupPayload(
    val manifest: CompleteBackupManifest = CompleteBackupManifest(),
    val jobPosts: List<BackupJobPostRecord> = emptyList(),
    val credentials: List<BackupCredentialRecord> = emptyList(),
    val documents: List<BackupDocumentMetadata> = emptyList(),
    val inboxDocuments: List<BackupInboxDocumentRecord> = emptyList(),
    val pendingDeletionTombstones: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val pendingDeletions: List<BackupPendingDeletionRecord> = emptyList(),
    val profileJson: String? = null,
    val settings: CompleteSettingsBackupPayload? = null,
    val ruleReports: Map<String, CircularRuleDetectionReport> = emptyMap()
)

data class CompleteRestoreReport(
    val jobsRestored: Int,
    val credentialsRestored: Int,
    val documentsRestored: Int,
    val inboxDocumentsRestored: Int,
    val tombstonesRestored: Int,
    val ruleReportsRestored: Int,
    val profileRestored: Boolean,
    val settingsRestored: Boolean
)

data class DriveValidationSummary(
    val totalReferenced: Int,
    val accessibleCount: Int,
    val missingCount: Int,
    val errorCount: Int,
    val missingFileNames: List<String> = emptyList()
)

sealed class CompleteBackupDecodeResult {
    data class Success(val payload: CompleteBackupPayload) : CompleteBackupDecodeResult()
    data class Failure(val reason: String) : CompleteBackupDecodeResult()
}

/**
 * Universal, cross-device, authenticated-encryption backup codec (`GAJB2`).
 *
 * Security design:
 * - ZERO dependency on Android Keystore, device IDs, or external servers.
 * - Established JCA primitives only: PBKDF2WithHmacSHA256 (210,000 iterations, random 16-byte salt)
 *   + AES/GCM/NoPadding (256-bit key, random 12-byte IV, 128-bit auth tag).
 * - Full header (`magic`, `formatVersion`, `kdfId`, `iterations`, `salt`, `iv`) is bound as
 *   GCM Associated Data (AAD) so any bit flip, version downgrade, or truncation fails cleanly.
 * - Enforces >= 12-char user-controlled recovery passphrase or CSPRNG 160-bit recovery key.
 * - Zeroizes passphrase copies, derived keys, and plaintext buffers in `finally`.
 * - Never includes document binaries (PDFs/images stay permanently in Google Drive), OAuth tokens,
 *   Keystore keys, or local temp/cache paths.
 */
object CompleteBackupCodec {

    const val FORMAT_ID = "getajob_complete_backup"
    const val FORMAT_ID_PRIVATE_V4 = "getajob_private_backup"
    const val FORMAT_ID_PORTABLE_PLAIN_V5 = "getajob_portable_plain_backup"
    const val FORMAT_VERSION = 2
    const val FORMAT_VERSION_ACCOUNT_MANAGED = 3
    const val FORMAT_VERSION_PRIVATE_V4 = 4
    const val FORMAT_VERSION_PORTABLE_PLAIN_V5 = 5
    const val ROOM_SCHEMA_VERSION = 7
    const val MIGRATION_VERSION = 7
    const val KDF_PBKDF2_HMAC_SHA256: Byte = 1
    const val MIN_SECRET_LENGTH = 12
    const val ITERATIONS = 210_000
    const val ACCOUNT_KEY_BYTES = 32
    private const val MAX_KEY_ID_BYTES = 128
    private const val ACCOUNT_HASH_BYTES = 32
    const val MAX_ARCHIVE_BYTES = 32L * 1024L * 1024L

    const val DRIVE_PRIVATE_BACKUP_FILE = "getajob_backup_v4.gajbak"
    const val DRIVE_PRIVATE_BACKUP_TMP_FILE = "getajob_backup_v4.tmp"
    const val DRIVE_PRIVATE_BACKUP_PREV_FILE = "getajob_backup_v4.prev.gajbak"
    const val DRIVE_ACCOUNT_BACKUP_FILE = "getajob_backup_v3.gajbak"
    const val DRIVE_ACCOUNT_BACKUP_TMP_FILE = "getajob_backup_v3.gajbak.tmp"
    const val DRIVE_ACCOUNT_BACKUP_PREV_FILE = "getajob_backup_v3.prev.gajbak"
    const val DRIVE_FULL_BACKUP_FILE = "getajob_backup_v2.gajbak"
    const val DRIVE_FULL_BACKUP_TMP_FILE = "getajob_backup_v2.gajbak.tmp"
    const val DRIVE_FULL_BACKUP_PREV_FILE = "getajob_backup_v2.prev.gajbak"
    const val FILE_EXTENSION = "gajbak"
    const val PORTABLE_FILE_EXTENSION = "gajbackup"

    private val MAGIC = byteArrayOf('G'.code.toByte(), 'A'.code.toByte(), 'J'.code.toByte(), 'B'.code.toByte())
    private val ACCOUNT_MAGIC = byteArrayOf('G'.code.toByte(), 'A'.code.toByte(), 'J'.code.toByte(), 'A'.code.toByte())
    private val PRIVATE_V4_PREFIX = "GAJP4\n".toByteArray(Charsets.UTF_8)
    private val PORTABLE_PLAIN_V5_PREFIX = "GAJF5\n".toByteArray(Charsets.UTF_8)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // Crockford-safe (no 0/O/1/I)
    private const val HEADER_SIZE = 4 + 4 + 1 + 4 + SALT_BYTES + IV_BYTES // 41 bytes
    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val canonicalJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun suggestedFileName(epochMillis: Long = System.currentTimeMillis()): String =
        "Get_a_Job_Complete_Backup_${DATE_FMT.format(Instant.ofEpochMilli(epochMillis))}.$FILE_EXTENSION"

    fun suggestedPortableFileName(epochMillis: Long = System.currentTimeMillis()): String =
        "Get_a_Job_Backup_${DATE_FMT.format(Instant.ofEpochMilli(epochMillis))}.$PORTABLE_FILE_EXTENSION"

    /** Generates a strong 160-bit CSPRNG recovery key formatted in 8 readable 4-char groups. */
    fun generateRecoveryKey(): String {
        val rng = SecureRandom()
        val raw = ByteArray(32)
        rng.nextBytes(raw)
        val chars = CharArray(32) { i -> RECOVERY_ALPHABET[(raw[i].toInt() and 0xFF) % RECOVERY_ALPHABET.length] }
        raw.fill(0)
        return chars.concatToString().chunked(4).joinToString("-")
    }

    /** Normalizes a pasted/typed recovery key/passphrase (trims outer whitespace only). */
    fun normalizeSecret(raw: String): String = raw.trim()

    fun isSecretStrongEnough(raw: String): Boolean = normalizeSecret(raw).length >= MIN_SECRET_LENGTH

    /**
     * Scrubs device-local temp paths from FormFillKit and prevents in-flight upload states
     * (`QUEUED`/`UPLOADING`) from remaining permanently stuck after cross-device restore.
     */
    fun normalizeProfileForTransfer(kit: com.getajob.tracker.data.prefs.FormFillKit): com.getajob.tracker.data.prefs.FormFillKit {
        fun normalizeState(state: UploadState?, driveFileId: String?): UploadState? = when {
            !driveFileId.isNullOrBlank() -> UploadState.UPLOADED
            state == UploadState.QUEUED || state == UploadState.UPLOADING -> UploadState.FAILED
            else -> state
        }
        return kit.copy(
            photoLocalTempPath = null,
            signatureLocalTempPath = null,
            photoUploadState = normalizeState(kit.photoUploadState, kit.photoDriveFileId),
            signatureUploadState = normalizeState(kit.signatureUploadState, kit.signatureDriveFileId)
        )
    }

    fun detectFormat(bytes: ByteArray): CompleteBackupFormat {
        if (bytes.size >= PORTABLE_PLAIN_V5_PREFIX.size &&
            PORTABLE_PLAIN_V5_PREFIX.indices.all { bytes[it] == PORTABLE_PLAIN_V5_PREFIX[it] }
        ) {
            return CompleteBackupFormat.PORTABLE_PLAIN_GAJF5
        }
        if (bytes.size >= PRIVATE_V4_PREFIX.size &&
            PRIVATE_V4_PREFIX.indices.all { bytes[it] == PRIVATE_V4_PREFIX[it] }
        ) {
            return CompleteBackupFormat.GOOGLE_ACCOUNT_PRIVATE_GAJP4
        }
        if (bytes.size >= 8 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'A'.code.toByte() &&
            bytes[2] == 'J'.code.toByte() &&
            bytes[3] == 'A'.code.toByte()
        ) {
            val ver = ByteBuffer.wrap(bytes, 4, 4).int
            return if (ver == FORMAT_VERSION_ACCOUNT_MANAGED) {
                CompleteBackupFormat.GOOGLE_ACCOUNT_GAJA3
            } else {
                CompleteBackupFormat.UNKNOWN
            }
        }
        if (bytes.size >= 8 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'A'.code.toByte() &&
            bytes[2] == 'J'.code.toByte() &&
            bytes[3] == 'B'.code.toByte()
        ) {
            val ver = ByteBuffer.wrap(bytes, 4, 4).int
            return when (ver) {
                FORMAT_VERSION -> CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2
                EncryptedBackupCodec.FORMAT_VERSION -> CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1
                else -> CompleteBackupFormat.UNKNOWN
            }
        }
        return when (PortableFileBackupCodec.detectFormat(bytes)) {
            BackupFileFormat.PORTABLE_FILE_V1 -> CompleteBackupFormat.LEGACY_PORTABLE_ZIP_V1
            BackupFileFormat.LEGACY_DEVICE_KEY_GAJS1 -> CompleteBackupFormat.LEGACY_DEVICE_KEY_GAJS1
            BackupFileFormat.LEGACY_UNIFIED_GAJU -> CompleteBackupFormat.LEGACY_UNIFIED_GAJU
            BackupFileFormat.LEGACY_PASSPHRASE_GAJB -> CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1
            BackupFileFormat.UNKNOWN -> CompleteBackupFormat.UNKNOWN
        }
    }

    /** Computes deterministic SHA-256 of payload content excluding volatile manifest timestamp. */
    fun computeContentSha256(payload: CompleteBackupPayload): String {
        val stable = payload.copy(
            manifest = payload.manifest.copy(createdAtEpochMillis = 0L, contentSha256 = "")
        )
        val bytes = canonicalJson.encodeToString(CompleteBackupPayload.serializer(), stable)
            .toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun withComputedManifest(
        payload: CompleteBackupPayload,
        appVersionName: String,
        appVersionCode: Long,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): CompleteBackupPayload {
        val prelim = payload.copy(
            manifest = CompleteBackupManifest(
                formatId = FORMAT_ID,
                formatVersion = FORMAT_VERSION,
                createdAtEpochMillis = createdAtEpochMillis,
                appVersionName = appVersionName,
                appVersionCode = appVersionCode,
                contentSha256 = "",
                jobsCount = payload.jobPosts.size,
                credentialsCount = payload.credentials.size,
                documentsCount = payload.documents.size,
                inboxDocumentsCount = payload.inboxDocuments.size,
                tombstonesCount = (payload.pendingDeletionTombstones + payload.pendingDeletions.map { it.postPrimaryId }).distinct().size,
                ruleReportsCount = payload.ruleReports.size,
                hasProfile = !payload.profileJson.isNullOrBlank(),
                hasSettings = payload.settings != null
            )
        )
        val digest = computeContentSha256(prelim)
        return prelim.copy(manifest = prelim.manifest.copy(contentSha256 = digest))
    }

    fun encrypt(
        payload: CompleteBackupPayload,
        secret: CharArray,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        val trimmedLen = secret.concatToString().trim().length
        require(trimmedLen >= MIN_SECRET_LENGTH) {
            "Recovery key or passphrase must be at least $MIN_SECRET_LENGTH characters."
        }
        val finalized = withComputedManifest(payload, appVersionName, appVersionCode, createdAtEpochMillis)
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val keyBytes = deriveKey(secret, salt, ITERATIONS)
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .put(MAGIC)
            .putInt(FORMAT_VERSION)
            .put(KDF_PBKDF2_HMAC_SHA256)
            .putInt(ITERATIONS)
            .put(salt)
            .put(iv)
            .array()
        val plaintext = json.encodeToString(CompleteBackupPayload.serializer(), finalized)
            .toByteArray(Charsets.UTF_8)
        return try {
            require(plaintext.size.toLong() <= MAX_ARCHIVE_BYTES) {
                "Backup payload exceeds maximum safe archive size."
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)
            ByteBuffer.allocate(header.size + ciphertext.size)
                .put(header)
                .put(ciphertext)
                .array()
        } finally {
            plaintext.fill(0)
            keyBytes.fill(0)
        }
    }

    fun decrypt(archiveBytes: ByteArray, secret: CharArray): CompleteBackupDecodeResult {
        if (archiveBytes.size < HEADER_SIZE + 16) {
            return CompleteBackupDecodeResult.Failure("Backup archive is empty, truncated, or invalid.")
        }
        if (archiveBytes.size.toLong() > MAX_ARCHIVE_BYTES) {
            return CompleteBackupDecodeResult.Failure("Backup archive exceeds safe size limit.")
        }
        val header = archiveBytes.copyOfRange(0, HEADER_SIZE)
        val buf = ByteBuffer.wrap(header)
        val magic = ByteArray(4).also { buf.get(it) }
        if (!magic.contentEquals(MAGIC)) {
            return CompleteBackupDecodeResult.Failure("Unrecognized encrypted backup format.")
        }
        val version = buf.int
        if (version != FORMAT_VERSION) {
            return CompleteBackupDecodeResult.Failure("Unsupported complete backup version ($version).")
        }
        val kdfId = buf.get()
        if (kdfId != KDF_PBKDF2_HMAC_SHA256) {
            return CompleteBackupDecodeResult.Failure("Unsupported backup key derivation algorithm.")
        }
        val iterations = buf.int
        if (iterations !in 50_000..1_000_000) {
            return CompleteBackupDecodeResult.Failure("Invalid backup key derivation parameters.")
        }
        val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
        val iv = ByteArray(IV_BYTES).also { buf.get(it) }
        val ciphertext = archiveBytes.copyOfRange(HEADER_SIZE, archiveBytes.size)

        val keyBytes = deriveKey(secret, salt, iterations)
        var plaintext: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            plaintext = cipher.doFinal(ciphertext)
            val decoded = json.decodeFromString(CompleteBackupPayload.serializer(), String(plaintext, Charsets.UTF_8))
            if (decoded.manifest.formatId != FORMAT_ID || decoded.manifest.formatVersion != FORMAT_VERSION) {
                return CompleteBackupDecodeResult.Failure("Backup manifest is invalid or incompatible.")
            }
            if (decoded.manifest.contentSha256.isNotBlank()) {
                val actualDigest = computeContentSha256(decoded)
                if (!constantTimeEqualsHex(decoded.manifest.contentSha256, actualDigest)) {
                    return CompleteBackupDecodeResult.Failure("Backup content integrity check failed.")
                }
            }
            CompleteBackupDecodeResult.Success(decoded)
        } catch (_: Exception) {
            CompleteBackupDecodeResult.Failure("Wrong recovery key/passphrase or corrupted backup archive.")
        } finally {
            plaintext?.fill(0)
            keyBytes.fill(0)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Encodes an unencrypted, account-free, passwordless portable backup file (`GAJF5`).
     *
     * Anyone with access to the exported file can read its contents. Does not use Google auth,
     * Android Keystore, passwords, recovery keys, or device-bound secrets. `payloadSha256`
     * detects accidental corruption or truncation only.
     */
    fun encodePortablePlainV5(
        payload: CompleteBackupPayload,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        roomSchemaVersion: Int = ROOM_SCHEMA_VERSION,
        migrationVersion: Int = MIGRATION_VERSION,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        val finalized = withComputedManifest(payload, appVersionName, appVersionCode, createdAtEpochMillis)
        val payloadJsonStr = json.encodeToString(CompleteBackupPayload.serializer(), finalized)
        val payloadBytes = payloadJsonStr.toByteArray(Charsets.UTF_8)
        val envelope = PortablePlainV5BackupEnvelope(
            magic = "GAJF5",
            formatId = FORMAT_ID_PORTABLE_PLAIN_V5,
            formatVersion = FORMAT_VERSION_PORTABLE_PLAIN_V5,
            encrypted = false,
            createdAtEpochMillis = createdAtEpochMillis,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            roomSchemaVersion = roomSchemaVersion,
            migrationVersion = migrationVersion,
            payloadSha256 = sha256Hex(payloadBytes),
            payloadJson = payloadJsonStr
        )
        val encodedBody = json.encodeToString(PortablePlainV5BackupEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val out = PORTABLE_PLAIN_V5_PREFIX + encodedBody
        require(out.size.toLong() <= MAX_ARCHIVE_BYTES) {
            "Backup payload exceeds maximum safe archive size (${MAX_ARCHIVE_BYTES / (1024 * 1024)} MB)."
        }
        return out
    }

    /**
     * Decodes and validates an unencrypted portable backup file (`GAJF5`).
     * Never silently interprets encrypted or legacy account-bound formats as unencrypted.
     */
    fun decodePortablePlainV5(
        archiveBytes: ByteArray,
        maxSupportedSchemaVersion: Int = ROOM_SCHEMA_VERSION
    ): CompleteBackupDecodeResult {
        if (archiveBytes.isEmpty()) {
            return CompleteBackupDecodeResult.Failure("Backup file is empty.")
        }
        if (archiveBytes.size.toLong() > MAX_ARCHIVE_BYTES) {
            return CompleteBackupDecodeResult.Failure("Backup file exceeds safe size limit.")
        }
        if (!PORTABLE_PLAIN_V5_PREFIX.indices.all {
                it < archiveBytes.size && archiveBytes[it] == PORTABLE_PLAIN_V5_PREFIX[it]
            }
        ) {
            val detected = detectFormat(archiveBytes)
            val reason = when (detected) {
                CompleteBackupFormat.GOOGLE_ACCOUNT_PRIVATE_GAJP4 ->
                    "This file is a Google Drive account-bound backup (GAJP4), not an unencrypted portable backup."
                CompleteBackupFormat.GOOGLE_ACCOUNT_GAJA3 ->
                    "This file is an older account-encrypted backup (GAJA3), not an unencrypted portable backup."
                CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2,
                CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1 ->
                    "This file is a password- or recovery-key-encrypted backup, not an unencrypted portable backup."
                CompleteBackupFormat.LEGACY_DEVICE_KEY_GAJS1 ->
                    "This file is a device-locked encrypted backup (GAJS1), not an unencrypted portable backup."
                CompleteBackupFormat.LEGACY_UNIFIED_GAJU ->
                    "This file uses an unsupported legacy encrypted backup format (GAJU)."
                CompleteBackupFormat.LEGACY_PORTABLE_ZIP_V1 ->
                    "This file uses the older portable ZIP backup format (v1), not GAJF5."
                CompleteBackupFormat.UNKNOWN,
                CompleteBackupFormat.PORTABLE_PLAIN_GAJF5 ->
                    "Backup file is invalid, truncated, or uses an unrecognized format."
            }
            return CompleteBackupDecodeResult.Failure(reason)
        }
        if (archiveBytes.size <= PORTABLE_PLAIN_V5_PREFIX.size) {
            return CompleteBackupDecodeResult.Failure("Backup file is truncated.")
        }
        return try {
            val bodyStr = String(
                archiveBytes,
                PORTABLE_PLAIN_V5_PREFIX.size,
                archiveBytes.size - PORTABLE_PLAIN_V5_PREFIX.size,
                Charsets.UTF_8
            )
            val env = json.decodeFromString(PortablePlainV5BackupEnvelope.serializer(), bodyStr)
            if (env.magic != "GAJF5" || env.formatId != FORMAT_ID_PORTABLE_PLAIN_V5) {
                return CompleteBackupDecodeResult.Failure("Backup envelope format identifier is invalid.")
            }
            if (env.formatVersion != FORMAT_VERSION_PORTABLE_PLAIN_V5) {
                return CompleteBackupDecodeResult.Failure(
                    "Unsupported portable backup version (${env.formatVersion})."
                )
            }
            if (env.encrypted) {
                return CompleteBackupDecodeResult.Failure(
                    "Encrypted backup payload is not supported by the unencrypted portable format."
                )
            }
            if (env.roomSchemaVersion !in 1..maxSupportedSchemaVersion || env.migrationVersion < 1) {
                return CompleteBackupDecodeResult.Failure(
                    "Backup schema version (${env.roomSchemaVersion}) is incompatible with this app version."
                )
            }
            if (env.payloadSha256.length != 64 ||
                !env.payloadSha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ||
                env.payloadJson.isBlank()
            ) {
                return CompleteBackupDecodeResult.Failure("Backup envelope is missing required metadata.")
            }
            val actualPayloadSha = sha256Hex(env.payloadJson.toByteArray(Charsets.UTF_8))
            if (!constantTimeEqualsHex(env.payloadSha256, actualPayloadSha)) {
                return CompleteBackupDecodeResult.Failure(
                    "Backup checksum mismatch — file may be corrupted or truncated."
                )
            }
            val payload = json.decodeFromString(CompleteBackupPayload.serializer(), env.payloadJson)
            if (payload.manifest.formatId != FORMAT_ID) {
                return CompleteBackupDecodeResult.Failure("Backup payload manifest is invalid.")
            }
            if (payload.manifest.contentSha256.isNotBlank()) {
                val actualContent = computeContentSha256(payload)
                if (!constantTimeEqualsHex(payload.manifest.contentSha256, actualContent)) {
                    return CompleteBackupDecodeResult.Failure("Backup payload content checksum failed.")
                }
            }
            CompleteBackupDecodeResult.Success(payload)
        } catch (_: Exception) {
            CompleteBackupDecodeResult.Failure("Backup file is corrupted, truncated, or unreadable.")
        }
    }

    /**
     * Encodes a private Google Drive `GAJP4` backup envelope (NOT app-layer encrypted).
     * Relies on Google's encryption in transit/at rest and account access controls.
     * SHA-256 detects accidental corruption/truncation only.
     */
    fun encodePrivateV4(
        payload: CompleteBackupPayload,
        accountEmail: String,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        roomSchemaVersion: Int = ROOM_SCHEMA_VERSION,
        migrationVersion: Int = MIGRATION_VERSION,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        require(accountEmail.isNotBlank()) { "Google account email is required for GAJP4 backup." }
        val finalized = withComputedManifest(payload, appVersionName, appVersionCode, createdAtEpochMillis)
        val payloadJsonStr = json.encodeToString(CompleteBackupPayload.serializer(), finalized)
        val payloadBytes = payloadJsonStr.toByteArray(Charsets.UTF_8)
        val envelope = PrivateV4BackupEnvelope(
            magic = "GAJP4",
            formatId = FORMAT_ID_PRIVATE_V4,
            formatVersion = FORMAT_VERSION_PRIVATE_V4,
            createdAtEpochMillis = createdAtEpochMillis,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            roomSchemaVersion = roomSchemaVersion,
            migrationVersion = migrationVersion,
            ownerAccountHashHex = computeAccountHashHex(accountEmail),
            payloadSha256 = sha256Hex(payloadBytes),
            payloadJson = payloadJsonStr
        )
        val encodedBody = json.encodeToString(PrivateV4BackupEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val out = PRIVATE_V4_PREFIX + encodedBody
        require(out.size.toLong() <= MAX_ARCHIVE_BYTES) {
            "Backup payload exceeds maximum safe archive size (${MAX_ARCHIVE_BYTES / (1024 * 1024)} MB)."
        }
        return out
    }

    fun decodePrivateV4(
        archiveBytes: ByteArray,
        expectedAccountEmail: String,
        maxSupportedSchemaVersion: Int = ROOM_SCHEMA_VERSION
    ): CompleteBackupDecodeResult {
        if (archiveBytes.size <= PRIVATE_V4_PREFIX.size) {
            return CompleteBackupDecodeResult.Failure("Backup file is empty or truncated.")
        }
        if (archiveBytes.size.toLong() > MAX_ARCHIVE_BYTES) {
            return CompleteBackupDecodeResult.Failure("Backup file exceeds safe size limit.")
        }
        if (!PRIVATE_V4_PREFIX.indices.all { archiveBytes[it] == PRIVATE_V4_PREFIX[it] }) {
            return CompleteBackupDecodeResult.Failure("Unrecognized GAJP4 backup format.")
        }
        return try {
            val bodyStr = String(archiveBytes, PRIVATE_V4_PREFIX.size, archiveBytes.size - PRIVATE_V4_PREFIX.size, Charsets.UTF_8)
            val env = json.decodeFromString(PrivateV4BackupEnvelope.serializer(), bodyStr)
            if (env.magic != "GAJP4" || env.formatId != FORMAT_ID_PRIVATE_V4) {
                return CompleteBackupDecodeResult.Failure("Backup envelope format identifier is invalid.")
            }
            if (env.formatVersion != FORMAT_VERSION_PRIVATE_V4) {
                return CompleteBackupDecodeResult.Failure("Unsupported GAJP4 backup version (${env.formatVersion}).")
            }
            if (env.roomSchemaVersion !in 1..maxSupportedSchemaVersion || env.migrationVersion < 1) {
                return CompleteBackupDecodeResult.Failure(
                    "Backup schema version (${env.roomSchemaVersion}) is incompatible with this app version."
                )
            }
            if (env.ownerAccountHashHex.length != 64 || env.payloadSha256.length != 64 || env.payloadJson.isBlank()) {
                return CompleteBackupDecodeResult.Failure("Backup envelope is missing required metadata.")
            }
            val expectedHash = computeAccountHashHex(expectedAccountEmail)
            if (!constantTimeEqualsHex(env.ownerAccountHashHex, expectedHash)) {
                return CompleteBackupDecodeResult.Failure("This backup belongs to a different Google account.")
            }
            val actualPayloadSha = sha256Hex(env.payloadJson.toByteArray(Charsets.UTF_8))
            if (!constantTimeEqualsHex(env.payloadSha256, actualPayloadSha)) {
                return CompleteBackupDecodeResult.Failure("Backup checksum mismatch — file may be corrupted or truncated.")
            }
            val payload = json.decodeFromString(CompleteBackupPayload.serializer(), env.payloadJson)
            if (payload.manifest.formatId != FORMAT_ID) {
                return CompleteBackupDecodeResult.Failure("Backup payload manifest is invalid.")
            }
            val isEmptyPayload = payload.jobPosts.isEmpty() &&
                payload.credentials.isEmpty() &&
                payload.documents.isEmpty() &&
                payload.inboxDocuments.isEmpty() &&
                payload.pendingDeletions.isEmpty() &&
                payload.pendingDeletionTombstones.isEmpty() &&
                payload.profileJson.isNullOrBlank() &&
                payload.settings == null &&
                payload.ruleReports.isEmpty()
            if (isEmptyPayload) {
                return CompleteBackupDecodeResult.Failure("Backup payload is empty.")
            }
            if (payload.manifest.contentSha256.isNotBlank()) {
                val actualContent = computeContentSha256(payload)
                if (!constantTimeEqualsHex(payload.manifest.contentSha256, actualContent)) {
                    return CompleteBackupDecodeResult.Failure("Backup payload content checksum failed.")
                }
            }
            CompleteBackupDecodeResult.Success(payload)
        } catch (_: Exception) {
            CompleteBackupDecodeResult.Failure("Backup file is corrupted, truncated, or unreadable.")
        }
    }

    private val APPLIED_PIPELINE_STATUSES = setOf(
        ApplicationStatus.APPLIED,
        ApplicationStatus.ADMIT_CARD,
        ApplicationStatus.WRITTEN,
        ApplicationStatus.VIVA,
        ApplicationStatus.RESULT
    )

    /**
     * Authoritative user-owned job predicate shared by backup creation and payload summarization.
     * Excludes public website `DISCOVERED` listings unless linked to user state, credentials, or documents.
     */
    fun isUserOwnedJobRecord(
        status: ApplicationStatus,
        hasCredential: Boolean,
        hasDocument: Boolean,
        notes: String?,
        examDateAt: Long?,
        rollNumber: String?,
        examVenue: String?,
        reportingTimeText: String?,
        examInstructions: String?,
        driveFolderId: String?
    ): Boolean {
        val normalized = status.normalizedForUi()
        return normalized != ApplicationStatus.DISCOVERED ||
            hasCredential ||
            hasDocument ||
            !notes.isNullOrBlank() ||
            examDateAt != null ||
            !rollNumber.isNullOrBlank() ||
            !examVenue.isNullOrBlank() ||
            !reportingTimeText.isNullOrBlank() ||
            !examInstructions.isNullOrBlank() ||
            !driveFolderId.isNullOrBlank()
    }

    /** Computes exact non-double-counted category summary directly from [payload]. */
    fun summarizePayload(payload: CompleteBackupPayload): CompleteBackupCategorySummary {
        val credIds = payload.credentials.map { it.postPrimaryId }.filter { it.isNotBlank() }.toSet()
        val docIds = payload.documents.map { it.postPrimaryId }.filter { it.isNotBlank() }.toSet()
        val uniqueJobs = payload.jobPosts.distinctBy { it.postPrimaryId }

        var saved = 0
        var applied = 0
        var overlap = 0
        var other = 0
        var publicDiscovered = 0

        for (job in uniqueJobs) {
            val status = runCatching { ApplicationStatus.valueOf(job.status) }
                .getOrDefault(ApplicationStatus.DISCOVERED)
                .normalizedForUi()
            val hasCred = job.postPrimaryId in credIds
            val hasDoc = job.postPrimaryId in docIds
            val isSaved = status == ApplicationStatus.SAVED
            val isApplied = status in APPLIED_PIPELINE_STATUSES || job.formSubmittedAt != null || hasCred

            when {
                isSaved && isApplied -> {
                    saved++
                    applied++
                    overlap++
                }
                isSaved -> saved++
                isApplied -> applied++
                isUserOwnedJobRecord(
                    status = status,
                    hasCredential = hasCred,
                    hasDocument = hasDoc,
                    notes = job.notes,
                    examDateAt = job.examDateAt,
                    rollNumber = job.rollNumber,
                    examVenue = job.examVenue,
                    reportingTimeText = job.reportingTimeText,
                    examInstructions = job.examInstructions,
                    driveFolderId = job.driveFolderId
                ) -> other++
                else -> publicDiscovered++
            }
        }

        val jobDocs = payload.documents.size
        val inboxDocs = payload.inboxDocuments.size
        return CompleteBackupCategorySummary(
            uniqueJobsCount = uniqueJobs.size,
            savedJobsCount = saved,
            appliedJobsCount = applied,
            savedAndAppliedOverlapCount = overlap,
            otherUserJobsCount = other,
            publicDiscoveredCount = publicDiscovered,
            credentialsCount = credIds.size,
            jobDocumentsCount = jobDocs,
            inboxDocumentsCount = inboxDocs,
            totalDocumentsCount = jobDocs + inboxDocs,
            hasProfile = !payload.profileJson.isNullOrBlank(),
            hasSettings = payload.settings != null,
            ruleReportsCount = payload.ruleReports.size,
            pendingDeletionsCount = (payload.pendingDeletions.map { it.postPrimaryId } + payload.pendingDeletionTombstones)
                .filter { it.isNotBlank() }
                .distinct()
                .size
        )
    }

    fun readPrivateV4Info(
        archiveBytes: ByteArray,
        sourceFileName: String = DRIVE_PRIVATE_BACKUP_FILE,
        usedPrevFallback: Boolean = false
    ): PrivateV4BackupInfo? {
        if (archiveBytes.size <= PRIVATE_V4_PREFIX.size || archiveBytes.size.toLong() > MAX_ARCHIVE_BYTES) return null
        if (!PRIVATE_V4_PREFIX.indices.all { archiveBytes[it] == PRIVATE_V4_PREFIX[it] }) return null
        return runCatching {
            val bodyStr = String(archiveBytes, PRIVATE_V4_PREFIX.size, archiveBytes.size - PRIVATE_V4_PREFIX.size, Charsets.UTF_8)
            val env = json.decodeFromString(PrivateV4BackupEnvelope.serializer(), bodyStr)
            val payload = json.decodeFromString(CompleteBackupPayload.serializer(), env.payloadJson)
            val summary = summarizePayload(payload)
            PrivateV4BackupInfo(
                createdAtEpochMillis = env.createdAtEpochMillis,
                appVersionName = env.appVersionName,
                appVersionCode = env.appVersionCode,
                roomSchemaVersion = env.roomSchemaVersion,
                migrationVersion = env.migrationVersion,
                jobsCount = summary.uniqueJobsCount,
                credentialsCount = summary.credentialsCount,
                documentsCount = summary.totalDocumentsCount,
                pendingDeletionsCount = summary.pendingDeletionsCount,
                sourceFileName = sourceFileName,
                usedPrevFallback = usedPrevFallback,
                savedJobsCount = summary.savedJobsCount,
                appliedJobsCount = summary.appliedJobsCount,
                savedAndAppliedOverlapCount = summary.savedAndAppliedOverlapCount,
                otherUserJobsCount = summary.otherUserJobsCount,
                publicDiscoveredCount = summary.publicDiscoveredCount,
                inboxDocumentsCount = summary.inboxDocumentsCount,
                hasProfile = summary.hasProfile,
                hasSettings = summary.hasSettings
            )
        }.getOrNull()
    }

    data class AccountArchiveHeader(
        val formatVersion: Int,
        val keyVersion: Int,
        val keyId: String,
        val ownerAccountHash: ByteArray
    )

    fun computeAccountHash(accountEmail: String): ByteArray {
        val normalized = accountEmail.trim().lowercase(Locale.ENGLISH)
        return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
    }

    fun computeAccountHashHex(accountEmail: String): String =
        computeAccountHash(accountEmail).joinToString("") { "%02x".format(it) }

    fun readAccountHeader(archiveBytes: ByteArray): AccountArchiveHeader? {
        if (archiveBytes.size < 4 + 4 + 4 + 2 + ACCOUNT_HASH_BYTES + IV_BYTES + 16) return null
        if (!ACCOUNT_MAGIC.indices.all { archiveBytes[it] == ACCOUNT_MAGIC[it] }) return null
        return runCatching {
            val buf = ByteBuffer.wrap(archiveBytes)
            buf.position(4)
            val version = buf.int
            val keyVersion = buf.int
            val keyIdLen = buf.short.toInt() and 0xFFFF
            if (keyIdLen !in 1..MAX_KEY_ID_BYTES || buf.remaining() < keyIdLen + ACCOUNT_HASH_BYTES + IV_BYTES + 16) {
                return null
            }
            val keyIdBytes = ByteArray(keyIdLen).also { buf.get(it) }
            val ownerHash = ByteArray(ACCOUNT_HASH_BYTES).also { buf.get(it) }
            AccountArchiveHeader(
                formatVersion = version,
                keyVersion = keyVersion,
                keyId = String(keyIdBytes, Charsets.UTF_8),
                ownerAccountHash = ownerHash
            )
        }.getOrNull()
    }

    /**
     * Encrypts a complete backup payload using a 256-bit random AES-GCM key managed in the
     * user's hidden Google Drive `appDataFolder` (`GAJA3`) — zero Recovery Key or passphrase.
     * Binds formatVersion, keyVersion, keyId, and SHA-256(normalized email) as GCM AAD.
     */
    fun encryptWithAccountKey(
        payload: CompleteBackupPayload,
        accountEmail: String,
        keyId: String,
        keyVersion: Int,
        keyBytes: ByteArray,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        require(accountEmail.isNotBlank()) { "Google account email is required." }
        require(keyBytes.size == ACCOUNT_KEY_BYTES) { "Backup key must be 256 bits." }
        val keyIdBytes = keyId.trim().toByteArray(Charsets.UTF_8)
        require(keyIdBytes.size in 1..MAX_KEY_ID_BYTES) { "Invalid backup key ID." }
        require(keyVersion >= 1) { "Invalid backup key version." }

        val finalized = withComputedManifest(payload, appVersionName, appVersionCode, createdAtEpochMillis)
        val ownerHash = computeAccountHash(accountEmail)
        val header = ByteBuffer.allocate(4 + 4 + 4 + 2 + keyIdBytes.size + ACCOUNT_HASH_BYTES)
            .put(ACCOUNT_MAGIC)
            .putInt(FORMAT_VERSION_ACCOUNT_MANAGED)
            .putInt(keyVersion)
            .putShort(keyIdBytes.size.toShort())
            .put(keyIdBytes)
            .put(ownerHash)
            .array()
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val plaintext = json.encodeToString(CompleteBackupPayload.serializer(), finalized)
            .toByteArray(Charsets.UTF_8)
        return try {
            require(plaintext.size.toLong() <= MAX_ARCHIVE_BYTES) {
                "Backup payload exceeds maximum safe archive size."
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)
            ByteBuffer.allocate(header.size + iv.size + ciphertext.size)
                .put(header)
                .put(iv)
                .put(ciphertext)
                .array()
        } finally {
            plaintext.fill(0)
        }
    }

    fun decryptWithAccountKey(
        archiveBytes: ByteArray,
        expectedAccountEmail: String,
        keyId: String,
        keyVersion: Int,
        keyBytes: ByteArray
    ): CompleteBackupDecodeResult {
        if (archiveBytes.size.toLong() > MAX_ARCHIVE_BYTES) {
            return CompleteBackupDecodeResult.Failure("Backup archive exceeds safe size limit.")
        }
        val header = readAccountHeader(archiveBytes)
            ?: return CompleteBackupDecodeResult.Failure("Backup archive is empty, truncated, or invalid.")
        if (header.formatVersion != FORMAT_VERSION_ACCOUNT_MANAGED) {
            return CompleteBackupDecodeResult.Failure("Unsupported account backup version (${header.formatVersion}).")
        }
        val expectedHash = computeAccountHash(expectedAccountEmail)
        if (!constantTimeEqualsBytes(header.ownerAccountHash, expectedHash)) {
            return CompleteBackupDecodeResult.Failure("This backup belongs to a different Google account.")
        }
        if (header.keyId != keyId || header.keyVersion != keyVersion || keyBytes.size != ACCOUNT_KEY_BYTES) {
            return CompleteBackupDecodeResult.Failure("Google account backup key does not match this archive.")
        }
        val keyIdBytes = header.keyId.toByteArray(Charsets.UTF_8)
        val headerBytes = ByteBuffer.allocate(4 + 4 + 4 + 2 + keyIdBytes.size + ACCOUNT_HASH_BYTES)
            .put(ACCOUNT_MAGIC)
            .putInt(header.formatVersion)
            .putInt(header.keyVersion)
            .putShort(keyIdBytes.size.toShort())
            .put(keyIdBytes)
            .put(header.ownerAccountHash)
            .array()
        val offset = headerBytes.size
        if (archiveBytes.size < offset + IV_BYTES + 16) {
            return CompleteBackupDecodeResult.Failure("Backup archive is truncated.")
        }
        val iv = archiveBytes.copyOfRange(offset, offset + IV_BYTES)
        val ciphertext = archiveBytes.copyOfRange(offset + IV_BYTES, archiveBytes.size)
        var plaintext: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(headerBytes)
            plaintext = cipher.doFinal(ciphertext)
            val decoded = json.decodeFromString(CompleteBackupPayload.serializer(), String(plaintext, Charsets.UTF_8))
            if (decoded.manifest.formatId != FORMAT_ID) {
                return CompleteBackupDecodeResult.Failure("Backup manifest is invalid or incompatible.")
            }
            if (decoded.manifest.contentSha256.isNotBlank()) {
                val actualDigest = computeContentSha256(decoded)
                if (!constantTimeEqualsHex(decoded.manifest.contentSha256, actualDigest)) {
                    return CompleteBackupDecodeResult.Failure("Backup content integrity check failed.")
                }
            }
            CompleteBackupDecodeResult.Success(decoded)
        } catch (_: Exception) {
            CompleteBackupDecodeResult.Failure("Backup integrity check failed or backup is corrupted.")
        } finally {
            plaintext?.fill(0)
        }
    }

    private fun constantTimeEqualsBytes(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun deriveKey(secret: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(secret, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun constantTimeEqualsHex(a: String, b: String): Boolean {
        val ab = a.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        val bb = b.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        if (ab.size != bb.size) return false
        var diff = 0
        for (i in ab.indices) diff = diff or (ab[i].toInt() xor bb[i].toInt())
        return diff == 0
    }
}
