package com.getajob.tracker.ui.settings

import com.getajob.tracker.domain.CompleteBackupCategorySummary
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Compact persisted snapshot of the latest verified Google Drive backup's actual serialized
 * contents — never inferred from local Room row counts.
 */
@Serializable
data class PersistedBackupSummary(
    val savedCount: Int,
    val appliedCount: Int,
    val documentsCount: Int,
    val credentialsCount: Int,
    val hasProfile: Boolean,
    val hasSettings: Boolean
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun fromCategorySummary(summary: CompleteBackupCategorySummary): PersistedBackupSummary =
            PersistedBackupSummary(
                savedCount = summary.savedJobsCount,
                appliedCount = summary.appliedJobsCount,
                documentsCount = summary.totalDocumentsCount,
                credentialsCount = summary.credentialsCount,
                hasProfile = summary.hasProfile,
                hasSettings = summary.hasSettings
            )

        fun encode(summary: PersistedBackupSummary): String =
            json.encodeToString(serializer(), summary)

        fun decodeOrNull(raw: String?): PersistedBackupSummary? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), raw) }.getOrNull()
        }
    }
}

@Serializable
data class PersistedDriveDocCheck(
    val accessibleCount: Int,
    val totalReferenced: Int,
    val missingCount: Int,
    val errorCount: Int,
    val checkedAtEpochMillis: Long
) {
    val isHealthy: Boolean
        get() = missingCount == 0 && errorCount == 0 && accessibleCount == totalReferenced

    fun displayText(): String = when {
        totalReferenced == 0 -> "Drive documents: None referenced"
        missingCount == 0 && errorCount == 0 ->
            "Drive documents: $accessibleCount/$totalReferenced accessible"
        else -> buildString {
            append("Drive documents: $accessibleCount/$totalReferenced accessible")
            if (missingCount > 0) append(" · $missingCount missing")
            if (errorCount > 0) append(" · ${com.getajob.tracker.domain.BackupTextFormatter.errors(errorCount)}")
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun encode(check: PersistedDriveDocCheck): String =
            json.encodeToString(serializer(), check)

        fun decodeOrNull(raw: String?): PersistedDriveDocCheck? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), raw) }.getOrNull()
        }
    }
}

enum class BackupResultTone {
    SUCCESS,
    WARNING,
    ERROR,
    NEUTRAL
}

data class BackupResultBadge(
    val label: String,
    val tone: BackupResultTone
)

/**
 * Maps persisted backup status honestly so failed, cancelled, pending, or unchecked states
 * never render as "Successful", and an old backup timestamp alone never implies success.
 */
object BackupStatusFormatter {
    fun resolveBadge(lastBackupAtMillis: Long?, rawStatus: String?): BackupResultBadge? {
        val status = rawStatus?.trim().orEmpty()
        if (status.isEmpty()) {
            return if (lastBackupAtMillis == null) null
            else BackupResultBadge("Unknown", BackupResultTone.NEUTRAL)
        }
        return when {
            status.equals("Success", ignoreCase = true) ||
                status.startsWith("Up to date", ignoreCase = true) -> {
                if (lastBackupAtMillis != null) BackupResultBadge("Successful", BackupResultTone.SUCCESS)
                else BackupResultBadge("Ready", BackupResultTone.NEUTRAL)
            }
            status.startsWith("Old backup cleanup skipped", ignoreCase = true) ->
                BackupResultBadge("Incomplete cleanup", BackupResultTone.WARNING)
            status.contains("cancel", ignoreCase = true) ->
                BackupResultBadge("Cancelled", BackupResultTone.WARNING)
            status.startsWith("Failed", ignoreCase = true) ||
                status.contains("error", ignoreCase = true) ->
                BackupResultBadge("Failed", BackupResultTone.ERROR)
            status.contains("Reconnect", ignoreCase = true) ||
                status.contains("unavailable", ignoreCase = true) ||
                status.contains("not connected", ignoreCase = true) ->
                BackupResultBadge("Needs reconnect", BackupResultTone.ERROR)
            status.startsWith("Waiting", ignoreCase = true) ||
                status.startsWith("Paused", ignoreCase = true) ->
                BackupResultBadge("Pending", BackupResultTone.WARNING)
            else -> BackupResultBadge(status, BackupResultTone.NEUTRAL)
        }
    }
}
