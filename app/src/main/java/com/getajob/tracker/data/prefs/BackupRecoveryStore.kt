package com.getajob.tracker.data.prefs

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import com.getajob.tracker.data.local.CryptoManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

@Serializable
data class BackupRecoveryEnvelope(
    val recoverySecret: String = "",
    val configuredAtEpochMillis: Long = 0L
)

private object BackupRecoverySerializer : Serializer<BackupRecoveryEnvelope> {
    override val defaultValue: BackupRecoveryEnvelope = BackupRecoveryEnvelope()

    override suspend fun readFrom(input: InputStream): BackupRecoveryEnvelope {
        return try {
            val bytes = input.readBytes()
            if (bytes.isEmpty()) defaultValue
            else Json.decodeFromString(BackupRecoveryEnvelope.serializer(), bytes.decodeToString())
        } catch (e: SerializationException) {
            throw CorruptionException("Unable to read encrypted backup recovery envelope", e)
        }
    }

    override suspend fun writeTo(t: BackupRecoveryEnvelope, output: OutputStream) {
        output.write(Json.encodeToString(BackupRecoveryEnvelope.serializer(), t).encodeToByteArray())
    }
}

/**
 * Stores the user-chosen/generated cross-device backup recovery secret inside a fail-closed
 * Tink AEAD-encrypted DataStore (`backup_recovery.enc`) so automatic scheduled backups can
 * produce genuinely cross-device encrypted `GAJB2` archives without storing plaintext.
 *
 * Restoring on a new phone NEVER requires this device's Keystore or `backup_recovery.enc`:
 * the user supplies their externally saved recovery key/passphrase directly.
 */
class BackupRecoveryStore(cryptoManager: CryptoManager) {

    private val dataStore: DataStore<BackupRecoveryEnvelope> =
        cryptoManager.createFailClosedEncryptedDataStore(
            fileName = STORE_FILE,
            serializer = BackupRecoverySerializer,
            associatedData = ASSOCIATED_DATA
        )

    val isConfiguredFlow: Flow<Boolean> = dataStore.data
        .map { it.recoverySecret.isNotBlank() }
        .catch { emit(false) }

    suspend fun getSecretOrNull(): String? =
        runCatching { dataStore.data.first().recoverySecret.takeIf { it.isNotBlank() } }.getOrNull()

    suspend fun saveSecret(secret: String, nowMillis: Long = System.currentTimeMillis()) {
        require(com.getajob.tracker.domain.CompleteBackupCodec.isSecretStrongEnough(secret)) {
            "Recovery key or passphrase must be at least ${com.getajob.tracker.domain.CompleteBackupCodec.MIN_SECRET_LENGTH} characters."
        }
        val normalized = com.getajob.tracker.domain.CompleteBackupCodec.normalizeSecret(secret)
        dataStore.updateData {
            BackupRecoveryEnvelope(recoverySecret = normalized, configuredAtEpochMillis = nowMillis)
        }
    }

    suspend fun clear() {
        dataStore.updateData { BackupRecoveryEnvelope() }
    }

    companion object {
        private const val STORE_FILE = "backup_recovery.enc"
        private val ASSOCIATED_DATA = "com.getajob.tracker.backup_recovery.v1".encodeToByteArray()
    }
}
