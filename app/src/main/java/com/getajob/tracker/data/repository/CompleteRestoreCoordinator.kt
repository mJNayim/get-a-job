package com.getajob.tracker.data.repository

import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteRestoreReport
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
import com.getajob.tracker.domain.RestoreMode
import kotlinx.serialization.json.Json

sealed class RestoreFailureStage(val label: String) {
    data object PreValidation : RestoreFailureStage("pre-restore validation")
    data object SnapshotCapture : RestoreFailureStage("pre-restore snapshot")
    data object DatabaseRestore : RestoreFailureStage("database restore")
    data object ProfileRestore : RestoreFailureStage("profile restore")
    data object SettingsRestore : RestoreFailureStage("settings restore")
    data object RuleReportsRestore : RestoreFailureStage("rule reports restore")
    data object PostValidation : RestoreFailureStage("post-restore validation")
}

sealed class CompleteRestoreExecutionResult {
    data class Success(
        val report: CompleteRestoreReport,
        val rulesRestored: Int
    ) : CompleteRestoreExecutionResult()

    data class RolledBack(
        val stage: RestoreFailureStage,
        val reason: String
    ) : CompleteRestoreExecutionResult()

    data class RollbackIncomplete(
        val stage: RestoreFailureStage,
        val reason: String,
        val failedRollbackStores: List<String>
    ) : CompleteRestoreExecutionResult()
}

/**
 * Pure adapter boundary enabling deterministic failure-injection testing across ALL 5
 * multi-store restore stages (pre-DB, during-DB, post-DB/pre-settings, during-settings,
 * and post-restore validation) plus incomplete-rollback verification.
 */
interface CompleteRestoreStoreAdapter<DbSnap> {
    suspend fun captureDatabaseSnapshot(): DbSnap
    suspend fun restoreDatabase(payload: CompleteBackupPayload, mode: RestoreMode): CompleteRestoreReport
    suspend fun restoreDatabaseSnapshot(snapshot: DbSnap)

    suspend fun captureProfileSnapshot(): FormFillKit
    suspend fun restoreProfile(kit: FormFillKit)

    suspend fun captureSettingsSnapshot(): CompleteSettingsBackupPayload
    suspend fun restoreSettings(settings: CompleteSettingsBackupPayload)

    suspend fun captureRuleReportsSnapshot(): Map<String, CircularRuleDetectionReport>
    suspend fun restoreRuleReports(
        reports: Map<String, CircularRuleDetectionReport>,
        replaceExisting: Boolean
    ): Int

    /** Called strictly AFTER post-restore validation succeeds. */
    suspend fun rescheduleBackgroundWork() {}

    /** Optional verification check run after all target stores have been written. */
    suspend fun validateAfterRestore(
        payload: CompleteBackupPayload,
        mode: RestoreMode,
        report: CompleteRestoreReport,
        parsedKit: FormFillKit?
    ) {}
}

/**
 * Coordinated multi-store restore orchestrator for `GAJB2` complete backups.
 *
 * Honest durability guarantee:
 * - Room database writes run inside a single SQLite transaction.
 * - Cross-store coordination across Room, Tink-encrypted `FormFillKit` DataStore,
 *   `scan_settings` DataStore, and `CircularRuleCache` JSON files is NOT two-phase-commit
 *   power-loss atomic; instead, it validates everything upfront, captures pre-restore
 *   snapshots BEFORE mutating any store, executes ordered writes, verifies post-restore
 *   state, and runs reverse-order compensating rollbacks if ANY step fails — honestly
 *   returning [CompleteRestoreExecutionResult.RollbackIncomplete] if a rollback itself fails.
 */
object CompleteRestoreCoordinator {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    data class ValidatedInputs(
        val parsedProfile: FormFillKit?
    )

    fun validatePayload(payload: CompleteBackupPayload): Result<ValidatedInputs> = runCatching {
        for (job in payload.jobPosts) {
            require(job.postPrimaryId.isNotBlank()) { "Backup contains a job post with empty ID." }
            require(job.orgName.isNotBlank()) { "Backup contains a job post with empty organization name." }
            require(job.postTitle.isNotBlank()) { "Backup contains a job post with empty post title." }
        }
        for (cred in payload.credentials) {
            require(cred.postPrimaryId.isNotBlank()) { "Backup contains a credential with empty job ID." }
            require(cred.userId.isNotBlank()) { "Backup contains a credential with empty User ID." }
        }
        for (doc in payload.documents) {
            require(doc.postPrimaryId.isNotBlank()) { "Backup contains a document with empty job ID." }
            require(doc.fileName.isNotBlank()) { "Backup contains a document with empty file name." }
            require(doc.sizeBytes >= 0L) { "Backup contains a document with negative file size." }
        }
        for (inbox in payload.inboxDocuments) {
            require(inbox.fileName.isNotBlank()) { "Backup contains an inbox document with empty file name." }
            require(inbox.sizeBytes >= 0L) { "Backup contains an inbox document with negative file size." }
        }
        for (del in payload.pendingDeletions) {
            require(del.postPrimaryId.isNotBlank()) { "Backup contains a deletion entry with empty ID." }
        }
        payload.settings?.let { s ->
            require(s.scanHour in 0..23) { "Backup settings scanHour out of range (${s.scanHour})." }
            require(s.scanMinute in 0..59) { "Backup settings scanMinute out of range (${s.scanMinute})." }
            require(s.minVacancyThreshold in 1..5000) {
                "Backup settings minVacancyThreshold out of range (${s.minVacancyThreshold})."
            }
        }
        for (key in payload.ruleReports.keys) {
            require(key.isNotBlank()) { "Backup contains a circular rule report with empty key." }
        }
        val parsedKit = payload.profileJson?.takeIf { it.isNotBlank() }?.let { raw ->
            val decoded = json.decodeFromString(FormFillKit.serializer(), raw)
            CompleteBackupCodec.normalizeProfileForTransfer(decoded)
        }
        ValidatedInputs(parsedProfile = parsedKit)
    }

    suspend fun <DbSnap> execute(
        payload: CompleteBackupPayload,
        mode: RestoreMode,
        adapter: CompleteRestoreStoreAdapter<DbSnap>
    ): CompleteRestoreExecutionResult {
        // Stage 0: Pure pre-restore validation BEFORE touching or snapshotting any store.
        val validated = validatePayload(payload).getOrElse { err ->
            return CompleteRestoreExecutionResult.RolledBack(
                stage = RestoreFailureStage.PreValidation,
                reason = err.message ?: "Backup validation failed."
            )
        }

        // Stage 1: Capture pre-restore snapshots across ALL mutable stores (fail-closed!).
        val dbSnapshot: DbSnap
        val profileSnapshot: FormFillKit?
        val settingsSnapshot: CompleteSettingsBackupPayload?
        val rulesSnapshot: Map<String, CircularRuleDetectionReport>
        try {
            dbSnapshot = adapter.captureDatabaseSnapshot()
            profileSnapshot = if (validated.parsedProfile != null) adapter.captureProfileSnapshot() else null
            settingsSnapshot = if (payload.settings != null) adapter.captureSettingsSnapshot() else null
            rulesSnapshot = adapter.captureRuleReportsSnapshot()
        } catch (err: Exception) {
            return CompleteRestoreExecutionResult.RolledBack(
                stage = RestoreFailureStage.SnapshotCapture,
                reason = err.message ?: "Could not capture pre-restore snapshot."
            )
        }

        var dbMutated = false
        var profileMutated = false
        var settingsMutated = false
        var rulesMutated = false

        suspend fun rollback(stage: RestoreFailureStage, cause: Exception): CompleteRestoreExecutionResult {
            val failedRollbacks = mutableListOf<String>()
            if (rulesMutated) {
                runCatching { adapter.restoreRuleReports(rulesSnapshot, replaceExisting = true) }
                    .onFailure { failedRollbacks.add("rule reports") }
            }
            if (settingsMutated && settingsSnapshot != null) {
                runCatching { adapter.restoreSettings(settingsSnapshot) }
                    .onFailure { failedRollbacks.add("settings") }
            }
            if (profileMutated && profileSnapshot != null) {
                runCatching { adapter.restoreProfile(profileSnapshot) }
                    .onFailure { failedRollbacks.add("profile") }
            }
            if (dbMutated) {
                runCatching { adapter.restoreDatabaseSnapshot(dbSnapshot) }
                    .onFailure { failedRollbacks.add("database") }
            }
            val msg = cause.message ?: cause.javaClass.simpleName
            return if (failedRollbacks.isEmpty()) {
                CompleteRestoreExecutionResult.RolledBack(stage = stage, reason = msg)
            } else {
                CompleteRestoreExecutionResult.RollbackIncomplete(
                    stage = stage,
                    reason = msg,
                    failedRollbackStores = failedRollbacks
                )
            }
        }

        // Stage 2: Room database restore (single SQLite transaction).
        val dbReport = try {
            dbMutated = true
            adapter.restoreDatabase(payload, mode)
        } catch (err: Exception) {
            return rollback(RestoreFailureStage.DatabaseRestore, err)
        }

        // Stage 3: Profile restore (encrypted FormFillKit DataStore).
        if (validated.parsedProfile != null) {
            try {
                profileMutated = true
                adapter.restoreProfile(validated.parsedProfile)
            } catch (err: Exception) {
                return rollback(RestoreFailureStage.ProfileRestore, err)
            }
        }

        // Stage 4: Settings restore (scan_settings DataStore).
        if (payload.settings != null) {
            try {
                settingsMutated = true
                adapter.restoreSettings(payload.settings)
            } catch (err: Exception) {
                return rollback(RestoreFailureStage.SettingsRestore, err)
            }
        }

        // Stage 5: Rule reports cache restore.
        val rulesRestored = try {
            rulesMutated = true
            adapter.restoreRuleReports(
                reports = payload.ruleReports,
                replaceExisting = (mode == RestoreMode.REPLACE)
            )
        } catch (err: Exception) {
            return rollback(RestoreFailureStage.RuleReportsRestore, err)
        }

        // Stage 6: Post-restore validation BEFORE committing schedulers/alarms.
        try {
            adapter.validateAfterRestore(payload, mode, dbReport, validated.parsedProfile)
        } catch (err: Exception) {
            return rollback(RestoreFailureStage.PostValidation, err)
        }

        // Best-effort scheduler refresh strictly AFTER all stores validated cleanly.
        runCatching { adapter.rescheduleBackgroundWork() }

        return CompleteRestoreExecutionResult.Success(
            report = dbReport.copy(
                ruleReportsRestored = rulesRestored,
                profileRestored = validated.parsedProfile != null,
                settingsRestored = payload.settings != null
            ),
            rulesRestored = rulesRestored
        )
    }
}
