package com.getajob.tracker.domain

import com.getajob.tracker.BuildConfig

/**
 * Single authoritative source of truth for environment-specific Google Drive root separation
 * (NEW-ISO-01).
 *
 * Security invariants:
 * - Production (release) builds resolve ONLY `"Get a Job"`.
 * - Debug builds resolve ONLY `"Get a Job (Debug)"`.
 * - Selection is compile-time deterministic (`BuildConfig.DEBUG`) and cannot be overridden
 *   by mutable UI preferences or fallback logic.
 */
object DriveEnvironmentConfig {
    const val PRODUCTION_ROOT_FOLDER_NAME = "Get a Job"
    const val DEBUG_ROOT_FOLDER_NAME = "Get a Job (Debug)"
    const val PRODUCTION_BACKUP_ROOT_FOLDER_NAME = "Get a Job Backups"
    const val DEBUG_BACKUP_ROOT_FOLDER_NAME = "Get a Job Backups (Debug)"
    const val MAX_ANCESTRY_DEPTH = 10

    val isDebugEnvironment: Boolean
        get() = BuildConfig.DEBUG

    val rootFolderName: String
        get() = resolveRootFolderName(BuildConfig.DEBUG)

    val forbiddenRootNames: Set<String>
        get() = forbiddenRootNamesFor(BuildConfig.DEBUG)

    val backupRootFolderName: String
        get() = resolveBackupRootFolderName(BuildConfig.DEBUG)

    val forbiddenBackupRootNames: Set<String>
        get() = forbiddenBackupRootNamesFor(BuildConfig.DEBUG)

    fun resolveRootFolderName(isDebug: Boolean): String =
        if (isDebug) DEBUG_ROOT_FOLDER_NAME else PRODUCTION_ROOT_FOLDER_NAME

    fun forbiddenRootNamesFor(isDebug: Boolean): Set<String> =
        if (isDebug) setOf(PRODUCTION_ROOT_FOLDER_NAME) else setOf(DEBUG_ROOT_FOLDER_NAME)

    fun resolveBackupRootFolderName(isDebug: Boolean): String =
        if (isDebug) DEBUG_BACKUP_ROOT_FOLDER_NAME else PRODUCTION_BACKUP_ROOT_FOLDER_NAME

    fun forbiddenBackupRootNamesFor(isDebug: Boolean): Set<String> =
        if (isDebug) {
            setOf(PRODUCTION_ROOT_FOLDER_NAME, DEBUG_ROOT_FOLDER_NAME, PRODUCTION_BACKUP_ROOT_FOLDER_NAME)
        } else {
            setOf(PRODUCTION_ROOT_FOLDER_NAME, DEBUG_ROOT_FOLDER_NAME, DEBUG_BACKUP_ROOT_FOLDER_NAME)
        }

    fun isProtectedRootName(name: String): Boolean =
        name == PRODUCTION_ROOT_FOLDER_NAME ||
            name == DEBUG_ROOT_FOLDER_NAME ||
            name == PRODUCTION_BACKUP_ROOT_FOLDER_NAME ||
            name == DEBUG_BACKUP_ROOT_FOLDER_NAME
}
