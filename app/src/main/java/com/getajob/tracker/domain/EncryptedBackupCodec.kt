package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class BackupCredentialRecord(
    val postPrimaryId: String,
    val teletalkSubdomain: String? = null,
    val userId: String,
    val password: String,
    val paymentRef: String? = null,
    val updatedAt: Long = 0L
)

@Serializable
data class BackupApplicationState(
    val postPrimaryId: String,
    val status: String = ApplicationStatus.DISCOVERED.name,
    val examDateAt: Long? = null,
    val rollNumber: String? = null,
    val examVenue: String? = null,
    val reportingTimeText: String? = null,
    val examInstructions: String? = null,
    val notes: String? = null,
    val driveFolderId: String? = null
)

@Serializable
data class BackupDocumentMetadata(
    val postPrimaryId: String,
    val stage: String,
    val sequenceNumber: Int,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val driveFileId: String? = null,
    val webViewLink: String? = null,
    val uploadedAt: Long? = null
)

@Serializable
data class GetAJobBackupPayload(
    val version: Int = EncryptedBackupCodec.FORMAT_VERSION,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val credentials: List<BackupCredentialRecord> = emptyList(),
    val applicationStates: List<BackupApplicationState> = emptyList(),
    val documents: List<BackupDocumentMetadata> = emptyList(),
    val profileJson: String? = null
)

sealed class BackupDecodeResult {
    data class Success(val payload: GetAJobBackupPayload) : BackupDecodeResult()
    data class Failure(val reason: String) : BackupDecodeResult()
}

/**
 * Cross-device portable authenticated-encryption codec for Get a Job backups (Pass G).
 *
 * Security properties:
 * - Zero reliance on non-portable Android Keystore keys.
 * - Uses PBKDF2WithHmacSHA256 (210,000 iterations, random 16-byte salt) + AES-256-GCM
 *   (random 12-byte IV, associated header AAD).
 * - Wrong passphrase, truncated file, or tampered byte ALWAYS fails authentication cleanly.
 * - Never writes plaintext credentials to disk or Drive.
 */
object EncryptedBackupCodec {

    const val FORMAT_VERSION = 1
    const val MIN_PASSPHRASE_LENGTH = 8
    private val MAGIC = byteArrayOf('G'.code.toByte(), 'A'.code.toByte(), 'J'.code.toByte(), 'B'.code.toByte())
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val ITERATIONS = 210_000
    private val AAD = "com.getajob.tracker.backup.v1".toByteArray(Charsets.UTF_8)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encrypt(payload: GetAJobBackupPayload, passphrase: CharArray): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "Recovery passphrase must be at least $MIN_PASSPHRASE_LENGTH characters."
        }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val keyBytes = deriveKey(passphrase, salt, ITERATIONS)
        try {
            val plaintext = json.encodeToString(GetAJobBackupPayload.serializer(), payload)
                .toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD)
            val ciphertext = cipher.doFinal(plaintext)
            plaintext.fill(0)

            val buf = ByteBuffer.allocate(MAGIC.size + 4 + 4 + SALT_BYTES + IV_BYTES + ciphertext.size)
            buf.put(MAGIC)
            buf.putInt(FORMAT_VERSION)
            buf.putInt(ITERATIONS)
            buf.put(salt)
            buf.put(iv)
            buf.put(ciphertext)
            return buf.array()
        } finally {
            keyBytes.fill(0)
        }
    }

    fun decrypt(backupBytes: ByteArray, passphrase: CharArray): BackupDecodeResult {
        val minSize = MAGIC.size + 4 + 4 + SALT_BYTES + IV_BYTES + 16
        if (backupBytes.size < minSize) {
            return BackupDecodeResult.Failure("Backup file is empty, truncated, or invalid.")
        }
        val buf = ByteBuffer.wrap(backupBytes)
        val magic = ByteArray(MAGIC.size).also { buf.get(it) }
        if (!magic.contentEquals(MAGIC)) {
            return BackupDecodeResult.Failure("Unrecognized backup file format.")
        }
        val version = buf.int
        if (version != FORMAT_VERSION) {
            return BackupDecodeResult.Failure("Unsupported backup format version ($version).")
        }
        val iterations = buf.int
        if (iterations !in 10_000..1_000_000) {
            return BackupDecodeResult.Failure("Invalid backup key derivation parameters.")
        }
        val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
        val iv = ByteArray(IV_BYTES).also { buf.get(it) }
        val ciphertext = ByteArray(buf.remaining()).also { buf.get(it) }

        val keyBytes = deriveKey(passphrase, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD)
            val plaintext = cipher.doFinal(ciphertext)
            val decoded = json.decodeFromString(GetAJobBackupPayload.serializer(), String(plaintext, Charsets.UTF_8))
            plaintext.fill(0)
            BackupDecodeResult.Success(decoded)
        } catch (_: Exception) {
            BackupDecodeResult.Failure("Wrong recovery passphrase or corrupted backup file.")
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
