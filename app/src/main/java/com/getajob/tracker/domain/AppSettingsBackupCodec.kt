package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Separate non-sensitive App Settings Backup format (Pass I Section 6.2).
 *
 * Security & isolation invariants:
 * - Logically separate from the encrypted `.gajbak` full vault backup.
 * - File marker: `formatType = "getajob_settings_backup"` so it can NEVER be confused with or
 *   overwrite a full vault backup!
 * - Strictly excludes: credentials, passwords, User IDs, OAuth tokens, DB contents, caches,
 *   and Drive file relationships.
 * - Safe forward compatibility: unknown keys are ignored; newer major versions fail cleanly
 *   without corrupting existing preferences.
 */
@Serializable
data class AppSettingsBackupPayload(
    val formatType: String = FORMAT_TYPE,
    val version: Int = CURRENT_VERSION,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val themeMode: String = "SYSTEM",
    val scanEnabled: Boolean = true,
    val scanHour: Int = 11,
    val scanMinute: Int = 0,
    val minVacancyThreshold: Int = 10,
    val includeKeywords: String = "",
    val excludeKeywords: String = "",
    val hideExpiredInFeed: Boolean = true,
    val preloadWifiOnly: Boolean = true,
    val markedOrgKeys: List<String> = emptyList()
) {
    companion object {
        const val FORMAT_TYPE = "getajob_settings_backup"
        const val CURRENT_VERSION = 1
        const val BACKUP_FILE_NAME = "getajob_settings_backup.json"
        const val VAULT_BACKUP_FILE_NAME = "getajob_vault_backup.gajbak"
        const val BACKUPS_FOLDER_NAME = "Backups"
        const val LEGACY_BACKUPS_FOLDER_NAME = "_Backups"
    }
}

sealed class SettingsBackupDecodeResult {
    data class Success(val payload: AppSettingsBackupPayload) : SettingsBackupDecodeResult()
    data class Failure(val reason: String) : SettingsBackupDecodeResult()
}

object AppSettingsBackupCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(payload: AppSettingsBackupPayload): ByteArray {
        val normalized = payload.copy(
            formatType = AppSettingsBackupPayload.FORMAT_TYPE,
            version = AppSettingsBackupPayload.CURRENT_VERSION,
            scanHour = payload.scanHour.coerceIn(0, 23),
            scanMinute = payload.scanMinute.coerceIn(0, 59),
            minVacancyThreshold = payload.minVacancyThreshold.coerceIn(1, 5000)
        )
        return json.encodeToString(AppSettingsBackupPayload.serializer(), normalized)
            .toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): SettingsBackupDecodeResult {
        if (bytes.isEmpty() || bytes.size > 512 * 1024) {
            return SettingsBackupDecodeResult.Failure("Settings backup file is empty or exceeds size limit.")
        }
        val text = String(bytes, Charsets.UTF_8).trim()
        if (!text.startsWith("{")) {
            return SettingsBackupDecodeResult.Failure("Unrecognized settings backup format (expected JSON).")
        }
        return try {
            val decoded = json.decodeFromString(AppSettingsBackupPayload.serializer(), text)
            if (decoded.formatType != AppSettingsBackupPayload.FORMAT_TYPE) {
                return SettingsBackupDecodeResult.Failure("This file is not a Get a Job settings backup.")
            }
            if (decoded.version > AppSettingsBackupPayload.CURRENT_VERSION) {
                return SettingsBackupDecodeResult.Failure(
                    "Settings backup version (${decoded.version}) is newer than this app supports."
                )
            }
            if (decoded.version <= 0) {
                return SettingsBackupDecodeResult.Failure("Invalid settings backup version.")
            }
            SettingsBackupDecodeResult.Success(
                decoded.copy(
                    scanHour = decoded.scanHour.coerceIn(0, 23),
                    scanMinute = decoded.scanMinute.coerceIn(0, 59),
                    minVacancyThreshold = decoded.minVacancyThreshold.coerceIn(1, 5000)
                )
            )
        } catch (_: Exception) {
            SettingsBackupDecodeResult.Failure("Corrupted or invalid settings backup file.")
        }
    }
}
