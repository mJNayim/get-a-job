package com.getajob.tracker.domain

import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Metadata header identifying a unified v2 (`GAJU`) encrypted backup archive.
 *
 * Security invariants:
 * - Raw data-encryption keys (DEKs) are NEVER stored inside the archive or beside it unprotected.
 * - Archive header (`magic`, `formatVersion`, `keyVersion`, `keyId`, `ownerAccountHash`) is
 *   authenticated as AES-256-GCM Associated Data (AAD), so tampering with any field or trying
 *   to restore under a different Google account fails authentication cleanly.
 * - Supports key versioning and rotation without invalidating older archives.
 */
data class UnifiedBackupHeader(
    val formatVersion: Int,
    val keyVersion: Int,
    val keyId: String,
    val ownerAccountHash: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnifiedBackupHeader) return false
        return formatVersion == other.formatVersion &&
            keyVersion == other.keyVersion &&
            keyId == other.keyId &&
            ownerAccountHash.contentEquals(other.ownerAccountHash)
    }

    override fun hashCode(): Int {
        var result = formatVersion
        result = 31 * result + keyVersion
        result = 31 * result + keyId.hashCode()
        result = 31 * result + ownerAccountHash.contentHashCode()
        return result
    }
}

data class RecoveredBackupKey(
    val keyId: String,
    val keyVersion: Int,
    val keyBytes: ByteArray
) {
    fun zeroize() {
        keyBytes.fill(0)
    }
}

sealed class BackupKeyRecoveryResult {
    data class Success(val key: RecoveredBackupKey) : BackupKeyRecoveryResult()
    data class UnauthorizedAccount(val reason: String = "This backup belongs to a different Google account.") : BackupKeyRecoveryResult()
    data class BackendUnavailable(val reason: String = "Cloud key recovery service is not configured yet.") : BackupKeyRecoveryResult()
    data class Failed(val reason: String) : BackupKeyRecoveryResult()
}

/**
 * Account-authorized cross-device key recovery contract.
 *
 * Implementations MUST authenticate the caller's Google identity server-side (e.g., via verified
 * Google ID token + KMS-wrapped per-account DEKs, or opt-in hardware-backed E2EE key escrow) and
 * MUST NEVER derive keys from OAuth access tokens, hardcoded secrets, or plaintext metadata.
 */
interface BackupKeyRecoveryProvider {
    val isConfigured: Boolean
    suspend fun createKeyForBackup(accountEmail: String): BackupKeyRecoveryResult
    suspend fun recoverKeyForRestore(
        accountEmail: String,
        keyId: String,
        keyVersion: Int
    ): BackupKeyRecoveryResult
    suspend fun rotateKey(accountEmail: String): BackupKeyRecoveryResult
}

/** Fail-closed default used until a real remote key-recovery backend is configured. */
object UnconfiguredBackupKeyRecoveryProvider : BackupKeyRecoveryProvider {
    override val isConfigured: Boolean = false

    override suspend fun createKeyForBackup(accountEmail: String): BackupKeyRecoveryResult =
        BackupKeyRecoveryResult.BackendUnavailable()

    override suspend fun recoverKeyForRestore(
        accountEmail: String,
        keyId: String,
        keyVersion: Int
    ): BackupKeyRecoveryResult = BackupKeyRecoveryResult.BackendUnavailable()

    override suspend fun rotateKey(accountEmail: String): BackupKeyRecoveryResult =
        BackupKeyRecoveryResult.BackendUnavailable()
}

sealed class UnifiedBackupDecodeResult {
    data class Success(val payload: GetAJobBackupPayload, val header: UnifiedBackupHeader) : UnifiedBackupDecodeResult()
    data class Failure(val reason: String) : UnifiedBackupDecodeResult()
}

/**
 * Unified v2 (`GAJU`) authenticated-encryption codec for Get a Job backups.
 * Uses AES-256-GCM with random 12-byte IV, full header AAD, key versioning, and account binding.
 */
object UnifiedBackupCodec {
    const val FORMAT_VERSION = 2
    const val UNIFIED_BACKUP_FILE_NAME = "getajob_backup.gaju"
    val MAGIC = byteArrayOf('G'.code.toByte(), 'A'.code.toByte(), 'J'.code.toByte(), 'U'.code.toByte())
    private const val IV_BYTES = 12
    private const val HASH_BYTES = 32
    private const val GCM_TAG_BITS = 128
    const val KEY_BYTES = 32
    private const val MAX_KEY_ID_BYTES = 128
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun generateRandomDek(): ByteArray = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

    fun computeAccountHash(accountEmail: String): ByteArray {
        val normalized = accountEmail.trim().lowercase(Locale.ENGLISH)
        return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
    }

    fun isUnifiedBackup(bytes: ByteArray): Boolean {
        if (bytes.size <= MAGIC.size) return false
        return MAGIC.indices.all { bytes[it] == MAGIC[it] }
    }

    fun readHeader(backupBytes: ByteArray): UnifiedBackupHeader? {
        if (backupBytes.size < MAGIC.size + 4 + 4 + 2 + HASH_BYTES + IV_BYTES + 16) return null
        if (!isUnifiedBackup(backupBytes)) return null
        return runCatching {
            val buf = ByteBuffer.wrap(backupBytes)
            buf.position(MAGIC.size)
            val version = buf.int
            val keyVersion = buf.int
            val keyIdLen = buf.short.toInt() and 0xFFFF
            if (keyIdLen !in 1..MAX_KEY_ID_BYTES || buf.remaining() < keyIdLen + HASH_BYTES + IV_BYTES + 16) {
                return null
            }
            val keyIdBytes = ByteArray(keyIdLen).also { buf.get(it) }
            val ownerHash = ByteArray(HASH_BYTES).also { buf.get(it) }
            UnifiedBackupHeader(
                formatVersion = version,
                keyVersion = keyVersion,
                keyId = String(keyIdBytes, Charsets.UTF_8),
                ownerAccountHash = ownerHash
            )
        }.getOrNull()
    }

    fun encrypt(
        payload: GetAJobBackupPayload,
        accountEmail: String,
        key: RecoveredBackupKey
    ): ByteArray {
        require(key.keyBytes.size == KEY_BYTES) { "Backup encryption key must be 256 bits." }
        require(key.keyId.isNotBlank() && key.keyId.toByteArray(Charsets.UTF_8).size <= MAX_KEY_ID_BYTES) {
            "Invalid backup key ID."
        }
        require(key.keyVersion >= 1) { "Invalid backup key version." }
        require(accountEmail.isNotBlank()) { "Google account email is required to bind backup." }

        val keyIdBytes = key.keyId.toByteArray(Charsets.UTF_8)
        val ownerHash = computeAccountHash(accountEmail)
        val headerBytes = buildHeaderBytes(FORMAT_VERSION, key.keyVersion, keyIdBytes, ownerHash)
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val plaintext = json.encodeToString(
            GetAJobBackupPayload.serializer(),
            payload.copy(version = FORMAT_VERSION)
        ).toByteArray(Charsets.UTF_8)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(headerBytes)
            val ciphertext = cipher.doFinal(plaintext)

            ByteBuffer.allocate(headerBytes.size + iv.size + ciphertext.size)
                .put(headerBytes)
                .put(iv)
                .put(ciphertext)
                .array()
        } finally {
            plaintext.fill(0)
        }
    }

    fun decrypt(
        backupBytes: ByteArray,
        expectedAccountEmail: String,
        key: RecoveredBackupKey
    ): UnifiedBackupDecodeResult {
        val header = readHeader(backupBytes)
            ?: return UnifiedBackupDecodeResult.Failure("Backup file is invalid or truncated.")
        if (header.formatVersion != FORMAT_VERSION) {
            return UnifiedBackupDecodeResult.Failure("Unsupported backup format version (${header.formatVersion}).")
        }
        val expectedHash = computeAccountHash(expectedAccountEmail)
        if (!constantTimeEquals(header.ownerAccountHash, expectedHash)) {
            return UnifiedBackupDecodeResult.Failure("This backup belongs to a different Google account.")
        }
        if (header.keyId != key.keyId || header.keyVersion != key.keyVersion || key.keyBytes.size != KEY_BYTES) {
            return UnifiedBackupDecodeResult.Failure("Backup key does not match this archive.")
        }

        val keyIdBytes = header.keyId.toByteArray(Charsets.UTF_8)
        val headerBytes = buildHeaderBytes(header.formatVersion, header.keyVersion, keyIdBytes, header.ownerAccountHash)
        val offset = headerBytes.size
        if (backupBytes.size < offset + IV_BYTES + 16) {
            return UnifiedBackupDecodeResult.Failure("Backup file is truncated.")
        }
        val iv = backupBytes.copyOfRange(offset, offset + IV_BYTES)
        val ciphertext = backupBytes.copyOfRange(offset + IV_BYTES, backupBytes.size)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(headerBytes)
            val plaintext = cipher.doFinal(ciphertext)
            val decoded = json.decodeFromString(GetAJobBackupPayload.serializer(), String(plaintext, Charsets.UTF_8))
            plaintext.fill(0)
            UnifiedBackupDecodeResult.Success(decoded, header)
        } catch (_: Exception) {
            UnifiedBackupDecodeResult.Failure("Backup integrity check failed or file is corrupted.")
        }
    }

    private fun buildHeaderBytes(
        formatVersion: Int,
        keyVersion: Int,
        keyIdBytes: ByteArray,
        ownerHash: ByteArray
    ): ByteArray = ByteBuffer.allocate(MAGIC.size + 4 + 4 + 2 + keyIdBytes.size + HASH_BYTES)
        .put(MAGIC)
        .putInt(formatVersion)
        .putInt(keyVersion)
        .putShort(keyIdBytes.size.toShort())
        .put(keyIdBytes)
        .put(ownerHash)
        .array()

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
}
