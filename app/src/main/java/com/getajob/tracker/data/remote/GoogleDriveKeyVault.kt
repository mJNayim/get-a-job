package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.CompleteBackupCodec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

@Serializable
data class AccountBackupKeyEnvelope(
    val keyId: String,
    val keyVersion: Int = 1,
    val accountHashHex: String,
    val keyBase64: String,
    val createdAtEpochMillis: Long
)

data class AccountBackupKey(
    val keyId: String,
    val keyVersion: Int,
    val keyBytes: ByteArray
) {
    fun zeroize() {
        keyBytes.fill(0)
    }
}

/**
 * Manages the per-Google-account 256-bit AES-GCM backup encryption key inside Google Drive's
 * hidden `appDataFolder` (`https://www.googleapis.com/auth/drive.appdata`, non-sensitive scope).
 *
 * Design & honest security model:
 * - Zero Recovery Key, zero custom passphrase, zero custom backend server.
 * - Any compatible Android device authorized with the same Google account can retrieve the key
 *   and decrypt `getajob_backup_v3.gajbak` automatically.
 * - Protection is Google-account-level (TLS in transit, AES-256-GCM in visible Drive folders,
 *   hidden `appDataFolder` scoped to this app only). It is NOT zero-knowledge against Google
 *   or a full compromise of the Google account.
 * - Existing readable document uploads under `drive.file` are completely untouched.
 * - Never logs key material, envelopes, or OAuth tokens.
 */
object GoogleDriveKeyVault {

    const val KEY_FILE_PREFIX = "getajob_backup_key_"
    const val ACTIVE_KEY_FILE_NAME = "getajob_backup_key_v1.json"
    private const val ACTIVE_KEY_VERSION = 1

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun getOrCreateKey(
        accessToken: String,
        accountEmail: String,
        driveApiClient: GoogleDriveApiClient
    ): AccountBackupKey {
        val expectedHash = CompleteBackupCodec.computeAccountHashHex(accountEmail)
        val existing = loadAllValidKeys(accessToken, expectedHash, driveApiClient)
            .sortedWith(compareBy<Pair<String, AccountBackupKeyEnvelope>> { it.second.createdAtEpochMillis }.thenBy { it.first })
            .firstOrNull()
        if (existing != null) {
            return decodeKeyOrThrow(existing.second)
        }

        // No key exists yet for this Google account -> generate CSPRNG 256-bit DEK and persist + read-back verify.
        val rawKey = ByteArray(CompleteBackupCodec.ACCOUNT_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val encoded = Base64.getEncoder().encodeToString(rawKey)
        val envelope = AccountBackupKeyEnvelope(
            keyId = UUID.randomUUID().toString(),
            keyVersion = ACTIVE_KEY_VERSION,
            accountHashHex = expectedHash,
            keyBase64 = encoded,
            createdAtEpochMillis = System.currentTimeMillis()
        )
        val content = json.encodeToString(AccountBackupKeyEnvelope.serializer(), envelope)
        return try {
            val created = driveApiClient.createAppDataJsonFile(
                accessToken = accessToken,
                fileName = ACTIVE_KEY_FILE_NAME,
                jsonContent = content
            )
            // Read-back verification ensures the persisted appData key matches before encrypting any backup.
            val readBackBytes = driveApiClient.downloadAppDataFileBytes(accessToken, created.id)
            val verifiedEnv = json.decodeFromString(AccountBackupKeyEnvelope.serializer(), readBackBytes.decodeToString())
            if (verifiedEnv.keyId != envelope.keyId ||
                verifiedEnv.accountHashHex != expectedHash ||
                verifiedEnv.keyBase64 != encoded
            ) {
                error("Google Drive backup key verification mismatch.")
            }
            AccountBackupKey(
                keyId = envelope.keyId,
                keyVersion = envelope.keyVersion,
                keyBytes = rawKey.copyOf()
            )
        } finally {
            rawKey.fill(0)
        }
    }

    /**
     * Retrieves the exact key matching [keyId] and [keyVersion] for restoring an existing archive.
     * NEVER creates a new key during restore.
     */
    suspend fun getKeyForRestore(
        accessToken: String,
        accountEmail: String,
        keyId: String,
        keyVersion: Int,
        driveApiClient: GoogleDriveApiClient
    ): AccountBackupKey {
        val expectedHash = CompleteBackupCodec.computeAccountHashHex(accountEmail)
        val match = loadAllValidKeys(accessToken, expectedHash, driveApiClient)
            .map { it.second }
            .firstOrNull { it.keyId == keyId && it.keyVersion == keyVersion }
            ?: error("Backup encryption key not found in your Google account's hidden app data.")
        return decodeKeyOrThrow(match)
    }

    private suspend fun loadAllValidKeys(
        accessToken: String,
        expectedHash: String,
        driveApiClient: GoogleDriveApiClient
    ): List<Pair<String, AccountBackupKeyEnvelope>> {
        val files = driveApiClient.findAppDataFilesByNamePrefix(accessToken, KEY_FILE_PREFIX)
        val valid = mutableListOf<Pair<String, AccountBackupKeyEnvelope>>()
        for (f in files) {
            val env = runCatching {
                val bytes = driveApiClient.downloadAppDataFileBytes(accessToken, f.id)
                json.decodeFromString(AccountBackupKeyEnvelope.serializer(), bytes.decodeToString())
            }.getOrNull() ?: continue
            if (!env.accountHashHex.equals(expectedHash, ignoreCase = true)) continue
            if (env.keyId.isBlank() || env.keyVersion < 1) continue
            val lenOk = runCatching { Base64.getDecoder().decode(env.keyBase64).size }.getOrDefault(0) ==
                CompleteBackupCodec.ACCOUNT_KEY_BYTES
            if (lenOk) valid.add(f.id to env)
        }
        return valid
    }

    private fun decodeKeyOrThrow(envelope: AccountBackupKeyEnvelope): AccountBackupKey {
        val bytes = Base64.getDecoder().decode(envelope.keyBase64)
        require(bytes.size == CompleteBackupCodec.ACCOUNT_KEY_BYTES) {
            "Stored backup key has invalid length."
        }
        return AccountBackupKey(
            keyId = envelope.keyId,
            keyVersion = envelope.keyVersion,
            keyBytes = bytes
        )
    }
}
