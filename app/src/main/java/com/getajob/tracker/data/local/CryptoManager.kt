package com.getajob.tracker.data.local

import android.content.Context
import android.util.Base64
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.dataStoreFile
import androidx.datastore.tink.AeadSerializer
import com.getajob.tracker.domain.DbPassphrasePolicy
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

class VaultKeyException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

@Serializable
data class DbSecretPayload(
    val passphraseBase64: String = ""
)

private object DbSecretJsonSerializer : Serializer<DbSecretPayload> {
    override val defaultValue: DbSecretPayload = DbSecretPayload()

    override suspend fun readFrom(input: InputStream): DbSecretPayload {
        return try {
            val bytes = input.readBytes()
            if (bytes.isEmpty()) defaultValue
            else Json.decodeFromString(DbSecretPayload.serializer(), bytes.decodeToString())
        } catch (e: SerializationException) {
            throw CorruptionException("Unable to read encrypted DB secret payload", e)
        }
    }

    override suspend fun writeTo(t: DbSecretPayload, output: OutputStream) {
        output.write(Json.encodeToString(DbSecretPayload.serializer(), t).encodeToByteArray())
    }
}

/**
 * Generates, stores, and retrieves the SQLCipher passphrase using Tink AEAD backed by
 * Android Keystore via androidx.datastore:datastore-tink.
 *
 * Fail-closed guarantee (S1): never uses a silent ReplaceFileCorruptionHandler that could
 * replace an existing database passphrase after transient decryption failures or corruption.
 * Never logs any key material.
 */
class CryptoManager(context: Context) {

    private val appContext = context.applicationContext

    private val _vaultKeyError = MutableStateFlow<String?>(null)
    val vaultKeyError: StateFlow<String?> = _vaultKeyError.asStateFlow()

    private val aead: Aead by lazy {
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREF_FILE)
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
        keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private val secretDataStore: DataStore<DbSecretPayload> by lazy {
        createFailClosedEncryptedDataStore(
            fileName = SECRET_STORE_FILE,
            serializer = DbSecretJsonSerializer,
            associatedData = ASSOCIATED_DATA
        )
    }

    fun <T> createFailClosedEncryptedDataStore(
        fileName: String,
        serializer: Serializer<T>,
        associatedData: ByteArray
    ): DataStore<T> {
        return DataStoreFactory.create(
            serializer = AeadSerializer(
                aead = aead,
                wrappedSerializer = serializer,
                associatedData = associatedData
            ),
            produceFile = { appContext.dataStoreFile(fileName) }
        )
    }

    suspend fun getOrCreateDbPassphrase(): ByteArray {
        val secretFile = appContext.dataStoreFile(SECRET_STORE_FILE)
        val dbFile = appContext.getDatabasePath(AppDatabase.DB_NAME)

        val readResult: Result<ByteArray?> = runCatching {
            if (!secretFile.exists()) {
                null
            } else {
                val encoded = secretDataStore.data.first().passphraseBase64
                if (encoded.isBlank()) null else Base64.decode(encoded, Base64.NO_WRAP)
            }
        }

        val resolution = DbPassphrasePolicy.resolve(
            secretFileExists = secretFile.exists(),
            databaseExists = dbFile.exists(),
            decryptionResult = readResult
        )

        return when (resolution) {
            is DbPassphrasePolicy.Resolution.UseExisting -> {
                _vaultKeyError.value = null
                resolution.passphrase
            }
            is DbPassphrasePolicy.Resolution.FailClosed -> {
                _vaultKeyError.value = resolution.reason
                throw VaultKeyException(resolution.reason, readResult.exceptionOrNull())
            }
            is DbPassphrasePolicy.Resolution.CreateNew -> {
                val generated = ByteArray(PASSPHRASE_BYTES)
                SecureRandom().nextBytes(generated)
                val encoded = Base64.encodeToString(generated, Base64.NO_WRAP)

                var resolved = generated
                secretDataStore.updateData { current ->
                    if (current.passphraseBase64.isNotBlank()) {
                        resolved = Base64.decode(current.passphraseBase64, Base64.NO_WRAP)
                        current
                    } else {
                        DbSecretPayload(passphraseBase64 = encoded)
                    }
                }
                _vaultKeyError.value = null
                resolved
            }
        }
    }

    /**
     * Passphrase-free hardware-Keystore-backed Tink AEAD encryption for standard Google Drive backups.
     * Uses magic header `GAJS1` so standard backups are unambiguously distinct from legacy `.gajbak`
     * passphrase-encrypted archives. Never writes plaintext credentials to Google Drive!
     */
    fun encryptStandardDriveBackup(plaintext: ByteArray): ByteArray {
        val ciphertext = aead.encrypt(plaintext, DRIVE_BACKUP_AAD)
        return STANDARD_BACKUP_MAGIC + ciphertext
    }

    fun decryptStandardDriveBackup(envelope: ByteArray): ByteArray {
        require(isStandardDriveBackup(envelope)) { "Not a standard device-key backup." }
        val ciphertext = envelope.copyOfRange(STANDARD_BACKUP_MAGIC.size, envelope.size)
        return aead.decrypt(ciphertext, DRIVE_BACKUP_AAD)
    }

    fun isStandardDriveBackup(bytes: ByteArray): Boolean {
        if (bytes.size <= STANDARD_BACKUP_MAGIC.size) return false
        return STANDARD_BACKUP_MAGIC.indices.all { bytes[it] == STANDARD_BACKUP_MAGIC[it] }
    }

    companion object {
        private const val KEYSET_NAME = "get_a_job_tink_keyset"
        private const val KEYSET_PREF_FILE = "get_a_job_tink_prefs"
        private const val MASTER_KEY_URI = "android-keystore://get_a_job_master_key"
        private const val SECRET_STORE_FILE = "db_secret.enc"
        private const val PASSPHRASE_BYTES = 32
        private val ASSOCIATED_DATA = "com.getajob.tracker.db_secret.v1".encodeToByteArray()
        private val DRIVE_BACKUP_AAD = "com.getajob.tracker.drive_backup.v1".encodeToByteArray()
        val STANDARD_BACKUP_MAGIC = "GAJS1".encodeToByteArray()
        const val STANDARD_DRIVE_BACKUP_FILE = "getajob_standard_backup.gajstd"
    }
}
