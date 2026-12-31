package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class PortableBackupManifest(
    val formatId: String = PortableFileBackupCodec.FORMAT_ID,
    val formatVersion: Int = PortableFileBackupCodec.FORMAT_VERSION,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val appVersionName: String = "",
    val appVersionCode: Long = 0L,
    val hasSettings: Boolean = false,
    val credentialsCount: Int = 0,
    val applicationsCount: Int = 0,
    val documentsCount: Int = 0
)

data class PortableFileBackupBundle(
    val manifest: PortableBackupManifest,
    val payload: GetAJobBackupPayload,
    val settings: AppSettingsBackupPayload? = null
)

enum class BackupFileFormat {
    PORTABLE_FILE_V1,
    LEGACY_PASSPHRASE_GAJB,
    LEGACY_DEVICE_KEY_GAJS1,
    LEGACY_UNIFIED_GAJU,
    UNKNOWN
}

sealed class PortableFileDecodeResult {
    data class Success(val bundle: PortableFileBackupBundle) : PortableFileDecodeResult()
    data class Failure(val reason: String) : PortableFileDecodeResult()
}

/**
 * Simple, unencrypted, passwordless, cross-device portable backup archive (`.gajbackup`).
 *
 * Completely independent from Google Drive backup (`GAJS1`), Android Keystore, OAuth, and
 * `BackupKeyRecoveryProvider`. Uses standard `java.util.zip` with strict allowlist, path-traversal
 * checks, entry-count caps, and streaming byte-size limits to reject malformed or ZIP-bomb files.
 *
 * Never stores Android Keystore keys, device-specific key material, OAuth tokens, temp/cache files,
 * or arbitrary filesystem paths. Preserves portal credentials, applications, document metadata,
 * profile data, and optional app settings as part of the established backup contract.
 */
object PortableFileBackupCodec {
    const val FORMAT_ID = "getajob_portable_backup"
    const val FORMAT_VERSION = 1
    const val FILE_EXTENSION = "gajbackup"

    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_BACKUP_DATA = "backup_data.json"
    const val ENTRY_SETTINGS = "settings.json"

    private val ALLOWED_ENTRIES = setOf(ENTRY_MANIFEST, ENTRY_BACKUP_DATA, ENTRY_SETTINGS)
    const val MAX_ENTRIES = 10
    const val MAX_ENTRY_UNCOMPRESSED_BYTES = 16L * 1024L * 1024L
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 32L * 1024L * 1024L

    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun suggestedFileName(epochMillis: Long = System.currentTimeMillis()): String =
        "Get_a_Job_Backup_${DATE_FMT.format(Instant.ofEpochMilli(epochMillis))}.$FILE_EXTENSION"

    fun detectFormat(bytes: ByteArray): BackupFileFormat {
        if (bytes.size >= 4 &&
            bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'K'.code.toByte() &&
            ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()))
        ) {
            return BackupFileFormat.PORTABLE_FILE_V1
        }
        if (bytes.size >= 5 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'A'.code.toByte() &&
            bytes[2] == 'J'.code.toByte() &&
            bytes[3] == 'S'.code.toByte() &&
            bytes[4] == '1'.code.toByte()
        ) {
            return BackupFileFormat.LEGACY_DEVICE_KEY_GAJS1
        }
        if (bytes.size >= 4 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'A'.code.toByte() &&
            bytes[2] == 'J'.code.toByte() &&
            bytes[3] == 'B'.code.toByte()
        ) {
            return BackupFileFormat.LEGACY_PASSPHRASE_GAJB
        }
        if (UnifiedBackupCodec.isUnifiedBackup(bytes)) {
            return BackupFileFormat.LEGACY_UNIFIED_GAJU
        }
        return BackupFileFormat.UNKNOWN
    }

    fun encode(
        payload: GetAJobBackupPayload,
        settings: AppSettingsBackupPayload? = null,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        val manifest = PortableBackupManifest(
            formatId = FORMAT_ID,
            formatVersion = FORMAT_VERSION,
            createdAtEpochMillis = createdAtEpochMillis,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            hasSettings = settings != null,
            credentialsCount = payload.credentials.size,
            applicationsCount = payload.applicationStates.size,
            documentsCount = payload.documents.size
        )

        val manifestBytes = json.encodeToString(PortableBackupManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val payloadBytes = json.encodeToString(
            GetAJobBackupPayload.serializer(),
            payload.copy(version = FORMAT_VERSION, createdAtEpochMillis = createdAtEpochMillis)
        ).toByteArray(Charsets.UTF_8)
        val settingsBytes = settings?.let { AppSettingsBackupCodec.encode(it) }

        val totalSize = manifestBytes.size.toLong() + payloadBytes.size.toLong() + (settingsBytes?.size?.toLong() ?: 0L)
        require(totalSize <= MAX_TOTAL_UNCOMPRESSED_BYTES) {
            "Backup exceeds maximum supported archive size."
        }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            writeEntry(zos, ENTRY_MANIFEST, manifestBytes)
            writeEntry(zos, ENTRY_BACKUP_DATA, payloadBytes)
            if (settingsBytes != null) {
                writeEntry(zos, ENTRY_SETTINGS, settingsBytes)
            }
        }
        return out.toByteArray()
    }

    fun decode(archiveBytes: ByteArray): PortableFileDecodeResult {
        if (archiveBytes.isEmpty()) {
            return PortableFileDecodeResult.Failure("Backup file is empty.")
        }
        if (detectFormat(archiveBytes) != BackupFileFormat.PORTABLE_FILE_V1) {
            return PortableFileDecodeResult.Failure("Unrecognized or unsupported backup file format.")
        }

        val entries = LinkedHashMap<String, ByteArray>()
        var totalBytesRead = 0L
        var entryCount = 0

        try {
            ZipInputStream(ByteArrayInputStream(archiveBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRIES) {
                        return PortableFileDecodeResult.Failure("Backup archive contains too many entries.")
                    }
                    val rawName = entry.name
                    if (!isSafeEntryName(rawName)) {
                        return PortableFileDecodeResult.Failure("Backup archive contains an unsafe or unexpected path.")
                    }
                    if (entry.isDirectory || rawName !in ALLOWED_ENTRIES) {
                        return PortableFileDecodeResult.Failure("Backup archive contains an unexpected entry.")
                    }
                    if (rawName in entries) {
                        return PortableFileDecodeResult.Failure("Backup archive contains duplicate entries.")
                    }
                    val data = readBoundedEntryBytes(zis, MAX_ENTRY_UNCOMPRESSED_BYTES)
                        ?: return PortableFileDecodeResult.Failure("Backup entry exceeds safe size limit.")
                    totalBytesRead += data.size.toLong()
                    if (totalBytesRead > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        return PortableFileDecodeResult.Failure("Backup archive exceeds safe total size limit.")
                    }
                    entries[rawName] = data
                    zis.closeEntry()
                }
            }
        } catch (_: Exception) {
            return PortableFileDecodeResult.Failure("Backup archive is corrupted or incomplete.")
        }

        val manifestBytes = entries[ENTRY_MANIFEST]
            ?: return PortableFileDecodeResult.Failure("Backup is missing its manifest file.")
        val payloadBytes = entries[ENTRY_BACKUP_DATA]
            ?: return PortableFileDecodeResult.Failure("Backup is missing its application data.")

        val manifest = try {
            json.decodeFromString(PortableBackupManifest.serializer(), String(manifestBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            return PortableFileDecodeResult.Failure("Backup manifest is invalid or corrupted.")
        }

        if (manifest.formatId != FORMAT_ID) {
            return PortableFileDecodeResult.Failure("This file is not a Get a Job portable backup.")
        }
        if (manifest.formatVersion <= 0 || manifest.formatVersion > FORMAT_VERSION) {
            return PortableFileDecodeResult.Failure(
                "Unsupported portable backup version (${manifest.formatVersion})."
            )
        }

        val payload = try {
            json.decodeFromString(GetAJobBackupPayload.serializer(), String(payloadBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            return PortableFileDecodeResult.Failure("Backup data is corrupted or unreadable.")
        }

        val settings = entries[ENTRY_SETTINGS]?.let { bytes ->
            when (val res = AppSettingsBackupCodec.decode(bytes)) {
                is SettingsBackupDecodeResult.Success -> res.payload
                is SettingsBackupDecodeResult.Failure ->
                    return PortableFileDecodeResult.Failure("Backup settings data is corrupted.")
            }
        }

        return PortableFileDecodeResult.Success(
            PortableFileBackupBundle(
                manifest = manifest,
                payload = payload,
                settings = settings
            )
        )
    }

    private fun isSafeEntryName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.contains("..") || name.contains('/') || name.contains('\\')) return false
        if (name.contains('\u0000') || name.contains(':')) return false
        return true
    }

    private fun writeEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun readBoundedEntryBytes(zis: ZipInputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = zis.read(buf)
            if (read < 0) break
            if (read == 0) continue
            total += read.toLong()
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
