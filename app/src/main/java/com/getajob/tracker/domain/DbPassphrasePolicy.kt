package com.getajob.tracker.domain

/**
 * Pure fail-closed policy governing SQLCipher database passphrase lifecycle.
 * Guarantees an existing encrypted DB passphrase is NEVER silently replaced after
 * a transient Tink/Keystore error, corruption, or missing key file.
 */
object DbPassphrasePolicy {

    sealed interface Resolution {
        data class UseExisting(val passphrase: ByteArray) : Resolution
        data object CreateNew : Resolution
        data class FailClosed(val reason: String) : Resolution
    }

    fun resolve(
        secretFileExists: Boolean,
        databaseExists: Boolean,
        decryptionResult: Result<ByteArray?>
    ): Resolution {
        val error = decryptionResult.exceptionOrNull()
        if (error != null) {
            return Resolution.FailClosed(
                if (databaseExists) {
                    "Encrypted vault key could not be unlocked; existing database preserved untouched."
                } else {
                    "Encrypted vault key could not be read; refusing to overwrite key material."
                }
            )
        }

        val existingBytes = decryptionResult.getOrNull()
        if (existingBytes != null && existingBytes.isNotEmpty()) {
            return Resolution.UseExisting(existingBytes)
        }

        if (databaseExists) {
            return Resolution.FailClosed(
                "Encrypted database exists without a valid stored key; refusing to generate a replacement key."
            )
        }

        if (secretFileExists) {
            return Resolution.FailClosed(
                "Stored vault key file is empty or corrupted; refusing to overwrite it."
            )
        }

        return Resolution.CreateNew
    }
}
