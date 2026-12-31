package com.getajob.tracker.data.prefs

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import com.getajob.tracker.data.local.CryptoManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import java.io.InputStream
import java.io.OutputStream

private object FormFillKitJsonSerializer : Serializer<FormFillKit> {
    override val defaultValue: FormFillKit = FormFillKit()

    override suspend fun readFrom(input: InputStream): FormFillKit {
        return try {
            val bytes = input.readBytes()
            if (bytes.isEmpty()) defaultValue
            else FormFillKit.decode(bytes.decodeToString())
        } catch (e: SerializationException) {
            throw CorruptionException("Unable to read encrypted Form-Fill Kit", e)
        }
    }

    override suspend fun writeTo(t: FormFillKit, output: OutputStream) {
        output.write(FormFillKit.encode(t).encodeToByteArray())
    }
}

/**
 * Stores NID, academic records, personal contact data, and Kit upload metadata in a
 * fail-closed Tink AEAD-encrypted DataStore backed by the Android Keystore master key.
 * Never silently replaces corrupted encrypted kit data.
 */
class FormFillKitRepository(cryptoManager: CryptoManager) {

    private val dataStore: DataStore<FormFillKit> = cryptoManager.createFailClosedEncryptedDataStore(
        fileName = STORE_FILE,
        serializer = FormFillKitJsonSerializer,
        associatedData = ASSOCIATED_DATA
    )

    val kitFlow: Flow<FormFillKit> = dataStore.data.catch {
        // Fail closed for UI reading without destroying the encrypted file on disk.
        emit(FormFillKit())
    }

    suspend fun getCurrentOrThrow(): FormFillKit = dataStore.data.first()

    suspend fun getActiveTempPaths(): Set<String> =
        runCatching { dataStore.data.first().activeTempPaths() }.getOrDefault(emptySet())

    suspend fun update(transform: (FormFillKit) -> FormFillKit) {
        dataStore.updateData(transform)
    }

    companion object {
        private const val STORE_FILE = "form_fill_kit.enc"
        private val ASSOCIATED_DATA = "com.getajob.tracker.form_fill_kit.v1".encodeToByteArray()
    }
}
