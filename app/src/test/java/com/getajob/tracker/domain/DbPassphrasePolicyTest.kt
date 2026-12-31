package com.getajob.tracker.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DbPassphrasePolicyTest {

    @Test
    fun createsNewOnlyOnCleanFirstInstall() {
        val result = DbPassphrasePolicy.resolve(
            secretFileExists = false,
            databaseExists = false,
            decryptionResult = Result.success(null)
        )
        assertTrue(result is DbPassphrasePolicy.Resolution.CreateNew)
    }

    @Test
    fun usesExistingValidPassphrase() {
        val key = ByteArray(32) { it.toByte() }
        val result = DbPassphrasePolicy.resolve(
            secretFileExists = true,
            databaseExists = true,
            decryptionResult = Result.success(key)
        )
        assertTrue(result is DbPassphrasePolicy.Resolution.UseExisting)
        assertArrayEquals(key, (result as DbPassphrasePolicy.Resolution.UseExisting).passphrase)
    }

    @Test
    fun failsClosedOnTransientDecryptionFailureWithExistingDb() {
        val result = DbPassphrasePolicy.resolve(
            secretFileExists = true,
            databaseExists = true,
            decryptionResult = Result.failure(RuntimeException("Keystore temporarily unavailable"))
        )
        assertTrue(result is DbPassphrasePolicy.Resolution.FailClosed)
    }

    @Test
    fun failsClosedWhenExistingDbHasMissingSecretFile() {
        val result = DbPassphrasePolicy.resolve(
            secretFileExists = false,
            databaseExists = true,
            decryptionResult = Result.success(null)
        )
        assertTrue(result is DbPassphrasePolicy.Resolution.FailClosed)
    }

    @Test
    fun failsClosedWhenSecretFileExistsButPayloadIsEmptyOrCorrupted() {
        val emptyResult = DbPassphrasePolicy.resolve(
            secretFileExists = true,
            databaseExists = false,
            decryptionResult = Result.success(null)
        )
        assertTrue(emptyResult is DbPassphrasePolicy.Resolution.FailClosed)

        val corruptResult = DbPassphrasePolicy.resolve(
            secretFileExists = true,
            databaseExists = false,
            decryptionResult = Result.failure(IllegalStateException("Corrupt AEAD ciphertext"))
        )
        assertTrue(corruptResult is DbPassphrasePolicy.Resolution.FailClosed)
    }
}
