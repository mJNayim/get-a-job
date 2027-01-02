package com.getajob.tracker.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.getajob.tracker.ui.theme.ThemeMode
import com.getajob.tracker.ui.util.AppLanguage
import com.getajob.tracker.worker.DriveBackupFrequency
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.scanSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "scan_settings"
)

class SettingsRepository(private val context: Context) {

    private val dataStore = context.applicationContext.scanSettingsDataStore

    val settingsFlow: Flow<ScanSettings> = dataStore.data.map { prefs ->
        val hour = prefs[Keys.SCAN_HOUR] ?: DEFAULT_SCAN_HOUR
        val minute = prefs[Keys.SCAN_MINUTE] ?: DEFAULT_SCAN_MINUTE
        val scheduleMode = com.getajob.tracker.domain.ScanScheduleMode.fromStored(prefs[Keys.SCAN_SCHEDULE_MODE])
        val slots = com.getajob.tracker.domain.ScanScheduleCalculator.parseSlots(
            raw = prefs[Keys.SCAN_TIME_SLOTS],
            fallbackHour = hour,
            fallbackMinute = minute
        )
        ScanSettings(
            scanEnabled = prefs[Keys.SCAN_ENABLED] ?: true,
            scanHour = hour,
            scanMinute = minute,
            scanScheduleMode = scheduleMode,
            scanTimeSlots = slots,
            exactAlarmPreferred = prefs[Keys.EXACT_ALARM_PREFERRED] ?: false,
            notifyNewPosts = prefs[Keys.NOTIFY_NEW_POSTS] ?: true,
            notifyDeadlineExtensions = prefs[Keys.NOTIFY_DEADLINE_EXTENSIONS] ?: true,
            notifySavedReminders = prefs[Keys.NOTIFY_SAVED_REMINDERS] ?: true,
            notifyExamReminders = prefs[Keys.NOTIFY_EXAM_REMINDERS] ?: true,
            minVacancyThreshold = prefs[Keys.MIN_VACANCY_THRESHOLD] ?: DEFAULT_MIN_VACANCY,
            includeKeywords = prefs[Keys.INCLUDE_KEYWORDS].orEmpty(),
            excludeKeywords = prefs[Keys.EXCLUDE_KEYWORDS].orEmpty(),
            nextScheduledEpochMillis = prefs[Keys.NEXT_SCHEDULED_AT],
            usedExactAlarm = prefs[Keys.USED_EXACT_ALARM] ?: false,
            driveConnected = prefs[Keys.DRIVE_CONNECTED] ?: false,
            driveNeedsReconnect = prefs[Keys.DRIVE_NEEDS_RECONNECT] ?: false,
            driveAccountEmail = prefs[Keys.DRIVE_ACCOUNT_EMAIL],
            driveAccountDisplayName = prefs[Keys.DRIVE_ACCOUNT_DISPLAY_NAME],
            driveAccountVerified = prefs[Keys.DRIVE_ACCOUNT_VERIFIED] ?: false,
            driveRootFolderId = prefs[Keys.DRIVE_ROOT_FOLDER_ID],
            driveBackupsRootFolderId = prefs[Keys.DRIVE_BACKUPS_ROOT_FOLDER_ID],
            driveKitFolderId = prefs[Keys.DRIVE_KIT_FOLDER_ID],
            driveInboxFolderId = prefs[Keys.DRIVE_INBOX_FOLDER_ID],
            lastAcknowledgedFeedEpochMillis = prefs[Keys.LAST_ACKNOWLEDGED_FEED_AT] ?: 0L,
            lastSourceAvailableCount = prefs[Keys.LAST_SOURCE_AVAILABLE_COUNT],
            lastLivePostIds = prefs[Keys.LAST_LIVE_POST_IDS].orEmpty(),
            lastScanStatus = prefs[Keys.LAST_SCAN_STATUS],
            lastScanStartEpochMillis = prefs[Keys.LAST_SCAN_START_AT],
            lastSuccessfulScanEpochMillis = prefs[Keys.LAST_SUCCESSFUL_SCAN_AT],
            lastSourcesAttempted = prefs[Keys.LAST_SOURCES_ATTEMPTED] ?: 0,
            lastSourcesSucceeded = prefs[Keys.LAST_SOURCES_SUCCEEDED] ?: 0,
            lastNotifOutcome = prefs[Keys.LAST_NOTIF_OUTCOME],
            lastDriveVaultBackupAt = prefs[Keys.LAST_DRIVE_VAULT_BACKUP_AT],
            lastDriveSettingsBackupAt = prefs[Keys.LAST_DRIVE_SETTINGS_BACKUP_AT],
            autoBackupEnabled = prefs[Keys.AUTO_BACKUP_ENABLED] ?: false,
            autoBackupUserOptedOut = prefs[Keys.AUTO_BACKUP_USER_OPTED_OUT] ?: false,
            autoBackupFrequency = DriveBackupFrequency.fromStored(prefs[Keys.AUTO_BACKUP_FREQUENCY]),
            nextAutoBackupAt = prefs[Keys.NEXT_AUTO_BACKUP_AT],
            lastBackupStatus = prefs[Keys.LAST_BACKUP_STATUS],
            lastFullBackupContentSha256 = prefs[Keys.LAST_FULL_BACKUP_CONTENT_SHA256],
            lastFullBackupFormat = prefs[Keys.LAST_FULL_BACKUP_FORMAT],
            lastBackupSummary = com.getajob.tracker.ui.settings.PersistedBackupSummary.decodeOrNull(
                prefs[Keys.LAST_FULL_BACKUP_SUMMARY_JSON]
            ),
            lastDriveValidationSummary = prefs[Keys.LAST_DRIVE_VALIDATION_SUMMARY],
            lastDriveDocCheck = com.getajob.tracker.ui.settings.PersistedDriveDocCheck.decodeOrNull(
                prefs[Keys.LAST_DRIVE_DOC_CHECK_JSON]
            ),
            markedOrgKeys = prefs[Keys.MARKED_ORG_KEYS].orEmpty(),
            preloadWifiOnly = prefs[Keys.PRELOAD_WIFI_ONLY] ?: true,
            allowUploadsOverMobileData = prefs[Keys.ALLOW_UPLOADS_MOBILE_DATA] ?: false,
            allowBackupsOverMobileData = prefs[Keys.ALLOW_BACKUPS_MOBILE_DATA] ?: false,
            lastNotifiedUpdateVersion = prefs[Keys.LAST_NOTIFIED_UPDATE_VERSION],
            lastBackgroundUpdateCheckAt = prefs[Keys.LAST_BACKGROUND_UPDATE_CHECK_AT],
            dismissedUpdateVersion = prefs[Keys.DISMISSED_UPDATE_VERSION],
            notifBannerDismissed = prefs[Keys.NOTIF_BANNER_DISMISSED] ?: false,
            themeMode = runCatching { ThemeMode.valueOf(prefs[Keys.THEME_MODE] ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
            appLanguage = AppLanguage.EN,
            hideExpiredInFeed = prefs[Keys.HIDE_EXPIRED_IN_FEED] ?: true
        )
    }

    suspend fun getSettings(): ScanSettings = settingsFlow.first()

    suspend fun setScanEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.SCAN_ENABLED] = enabled }
    }

    suspend fun setScanTime(hour: Int, minute: Int) {
        dataStore.edit {
            val h = hour.coerceIn(0, 23)
            val m = minute.coerceIn(0, 59)
            it[Keys.SCAN_HOUR] = h
            it[Keys.SCAN_MINUTE] = m
            it[Keys.SCAN_TIME_SLOTS] = com.getajob.tracker.domain.ScanScheduleCalculator.encodeSlots(
                listOf(com.getajob.tracker.domain.ScanTimeSlot(h, m))
            )
        }
    }

    suspend fun setScanSchedule(
        mode: com.getajob.tracker.domain.ScanScheduleMode,
        slots: List<com.getajob.tracker.domain.ScanTimeSlot>
    ) {
        val resolved = com.getajob.tracker.domain.ScanScheduleCalculator.resolveEffectiveSlots(
            mode = mode,
            scanHour = slots.firstOrNull()?.hour ?: DEFAULT_SCAN_HOUR,
            scanMinute = slots.firstOrNull()?.minute ?: DEFAULT_SCAN_MINUTE,
            customSlots = slots
        )
        dataStore.edit {
            it[Keys.SCAN_SCHEDULE_MODE] = mode.name
            it[Keys.SCAN_TIME_SLOTS] = com.getajob.tracker.domain.ScanScheduleCalculator.encodeSlots(resolved)
            it[Keys.SCAN_HOUR] = resolved.first().hour
            it[Keys.SCAN_MINUTE] = resolved.first().minute
        }
    }

    suspend fun setNotificationPreferences(
        notifyNewPosts: Boolean? = null,
        notifyDeadlineExtensions: Boolean? = null,
        notifySavedReminders: Boolean? = null,
        notifyExamReminders: Boolean? = null
    ) {
        dataStore.edit { prefs ->
            notifyNewPosts?.let { prefs[Keys.NOTIFY_NEW_POSTS] = it }
            notifyDeadlineExtensions?.let { prefs[Keys.NOTIFY_DEADLINE_EXTENSIONS] = it }
            notifySavedReminders?.let { prefs[Keys.NOTIFY_SAVED_REMINDERS] = it }
            notifyExamReminders?.let { prefs[Keys.NOTIFY_EXAM_REMINDERS] = it }
        }
    }

    suspend fun setExactAlarmPreferred(preferred: Boolean) {
        dataStore.edit { it[Keys.EXACT_ALARM_PREFERRED] = preferred }
    }

    suspend fun setMinVacancyThreshold(threshold: Int) {
        dataStore.edit { it[Keys.MIN_VACANCY_THRESHOLD] = threshold.coerceIn(1, 5000) }
    }

    suspend fun setKeywords(include: String, exclude: String) {
        dataStore.edit {
            it[Keys.INCLUDE_KEYWORDS] = include.trim()
            it[Keys.EXCLUDE_KEYWORDS] = exclude.trim()
        }
    }

    suspend fun setScheduleMetadata(nextEpochMillis: Long?, usedExactAlarm: Boolean) {
        dataStore.edit {
            if (nextEpochMillis == null) {
                it.remove(Keys.NEXT_SCHEDULED_AT)
            } else {
                it[Keys.NEXT_SCHEDULED_AT] = nextEpochMillis
            }
            it[Keys.USED_EXACT_ALARM] = usedExactAlarm
        }
    }

    suspend fun setLastSourceScanMeta(
        availableCount: Int?,
        status: String,
        livePostIds: Set<String>? = null
    ) {
        dataStore.edit {
            if (availableCount != null && availableCount >= 0) {
                it[Keys.LAST_SOURCE_AVAILABLE_COUNT] = availableCount
            }
            if (livePostIds != null) {
                it[Keys.LAST_LIVE_POST_IDS] = livePostIds
            }
            it[Keys.LAST_SCAN_STATUS] = status
        }
    }

    suspend fun setLastDriveVaultBackupAt(epochMillis: Long) {
        dataStore.edit { it[Keys.LAST_DRIVE_VAULT_BACKUP_AT] = epochMillis }
    }

    suspend fun setLastDriveSettingsBackupAt(epochMillis: Long) {
        dataStore.edit { it[Keys.LAST_DRIVE_SETTINGS_BACKUP_AT] = epochMillis }
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean) {
        dataStore.edit {
            it[Keys.AUTO_BACKUP_ENABLED] = enabled
            it[Keys.AUTO_BACKUP_USER_OPTED_OUT] = !enabled
        }
    }

    /**
     * Automatically enables scheduled Drive backups on successful Google account connection
     * unless the user previously opted out explicitly. Returns true if enabled.
     */
    suspend fun enableAutoBackupOnAccountConnectIfNotOptedOut(): Boolean {
        var enabledNow = false
        dataStore.edit { prefs ->
            val optedOut = prefs[Keys.AUTO_BACKUP_USER_OPTED_OUT] ?: false
            if (!optedOut) {
                prefs[Keys.AUTO_BACKUP_ENABLED] = true
                enabledNow = true
            }
        }
        return enabledNow
    }

    suspend fun setNotifBannerDismissed(dismissed: Boolean) {
        dataStore.edit { it[Keys.NOTIF_BANNER_DISMISSED] = dismissed }
    }

    suspend fun setAutoBackupFrequency(frequency: DriveBackupFrequency) {
        dataStore.edit { it[Keys.AUTO_BACKUP_FREQUENCY] = frequency.name }
    }

    suspend fun setNextAutoBackupAt(epochMillis: Long?) {
        dataStore.edit {
            if (epochMillis == null) it.remove(Keys.NEXT_AUTO_BACKUP_AT)
            else it[Keys.NEXT_AUTO_BACKUP_AT] = epochMillis
        }
    }

    suspend fun setLastBackupStatus(status: String) {
        dataStore.edit { it[Keys.LAST_BACKUP_STATUS] = status }
    }

    suspend fun setLastFullBackupMeta(
        contentSha256: String,
        format: String,
        summary: com.getajob.tracker.ui.settings.PersistedBackupSummary? = null
    ) {
        dataStore.edit {
            it[Keys.LAST_FULL_BACKUP_CONTENT_SHA256] = contentSha256
            it[Keys.LAST_FULL_BACKUP_FORMAT] = format
            if (summary != null) {
                it[Keys.LAST_FULL_BACKUP_SUMMARY_JSON] = com.getajob.tracker.ui.settings.PersistedBackupSummary.encode(summary)
            }
        }
    }

    suspend fun setLastBackupSummary(summary: com.getajob.tracker.ui.settings.PersistedBackupSummary) {
        dataStore.edit {
            it[Keys.LAST_FULL_BACKUP_SUMMARY_JSON] = com.getajob.tracker.ui.settings.PersistedBackupSummary.encode(summary)
        }
    }

    suspend fun setLastDriveValidationResult(
        summary: String?,
        docCheck: com.getajob.tracker.ui.settings.PersistedDriveDocCheck?
    ) {
        dataStore.edit {
            if (summary.isNullOrBlank()) it.remove(Keys.LAST_DRIVE_VALIDATION_SUMMARY)
            else it[Keys.LAST_DRIVE_VALIDATION_SUMMARY] = summary
            if (docCheck == null) it.remove(Keys.LAST_DRIVE_DOC_CHECK_JSON)
            else it[Keys.LAST_DRIVE_DOC_CHECK_JSON] = com.getajob.tracker.ui.settings.PersistedDriveDocCheck.encode(docCheck)
        }
    }

    suspend fun setLastDriveValidationSummary(summary: String?) {
        dataStore.edit {
            if (summary.isNullOrBlank()) it.remove(Keys.LAST_DRIVE_VALIDATION_SUMMARY)
            else it[Keys.LAST_DRIVE_VALIDATION_SUMMARY] = summary
        }
    }

    fun toCompleteSettingsPayload(s: ScanSettings): com.getajob.tracker.domain.CompleteSettingsBackupPayload =
        com.getajob.tracker.domain.CompleteSettingsBackupPayload(
            themeMode = s.themeMode.name,
            scanEnabled = s.scanEnabled,
            scanHour = s.scanHour,
            scanMinute = s.scanMinute,
            scanScheduleMode = s.scanScheduleMode.name,
            scanTimeSlotsEncoded = com.getajob.tracker.domain.ScanScheduleCalculator.encodeSlots(s.effectiveScanSlots()),
            exactAlarmPreferred = s.exactAlarmPreferred,
            notifyNewPosts = s.notifyNewPosts,
            notifyDeadlineExtensions = s.notifyDeadlineExtensions,
            notifySavedReminders = s.notifySavedReminders,
            notifyExamReminders = s.notifyExamReminders,
            minVacancyThreshold = s.minVacancyThreshold,
            includeKeywords = s.includeKeywords,
            excludeKeywords = s.excludeKeywords,
            hideExpiredInFeed = s.hideExpiredInFeed,
            preloadWifiOnly = s.preloadWifiOnly,
            allowUploadsOverMobileData = s.allowUploadsOverMobileData,
            allowBackupsOverMobileData = s.allowBackupsOverMobileData,
            markedOrgKeys = s.markedOrgKeys.sorted(),
            autoBackupEnabled = s.autoBackupEnabled,
            autoBackupFrequency = s.autoBackupFrequency.name,
            dismissedUpdateVersion = s.dismissedUpdateVersion,
            lastNotifiedUpdateVersion = s.lastNotifiedUpdateVersion
        )

    suspend fun captureCompleteSettingsSnapshot(): com.getajob.tracker.domain.CompleteSettingsBackupPayload =
        toCompleteSettingsPayload(getSettings())

    suspend fun restoreCompleteSettingsBackup(payload: com.getajob.tracker.domain.CompleteSettingsBackupPayload) {
        val mode = com.getajob.tracker.domain.ScanScheduleMode.fromStored(payload.scanScheduleMode)
        val slots = com.getajob.tracker.domain.ScanScheduleCalculator.parseSlots(
            raw = payload.scanTimeSlotsEncoded,
            fallbackHour = payload.scanHour,
            fallbackMinute = payload.scanMinute
        )
        dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = runCatching { ThemeMode.valueOf(payload.themeMode) }.getOrDefault(ThemeMode.SYSTEM).name
            prefs[Keys.SCAN_ENABLED] = payload.scanEnabled
            prefs[Keys.SCAN_HOUR] = payload.scanHour.coerceIn(0, 23)
            prefs[Keys.SCAN_MINUTE] = payload.scanMinute.coerceIn(0, 59)
            prefs[Keys.SCAN_SCHEDULE_MODE] = mode.name
            prefs[Keys.SCAN_TIME_SLOTS] = com.getajob.tracker.domain.ScanScheduleCalculator.encodeSlots(slots)
            prefs[Keys.EXACT_ALARM_PREFERRED] = payload.exactAlarmPreferred
            prefs[Keys.NOTIFY_NEW_POSTS] = payload.notifyNewPosts
            prefs[Keys.NOTIFY_DEADLINE_EXTENSIONS] = payload.notifyDeadlineExtensions
            prefs[Keys.NOTIFY_SAVED_REMINDERS] = payload.notifySavedReminders
            prefs[Keys.NOTIFY_EXAM_REMINDERS] = payload.notifyExamReminders
            prefs[Keys.MIN_VACANCY_THRESHOLD] = payload.minVacancyThreshold.coerceIn(1, 5000)
            prefs[Keys.INCLUDE_KEYWORDS] = payload.includeKeywords.trim()
            prefs[Keys.EXCLUDE_KEYWORDS] = payload.excludeKeywords.trim()
            prefs[Keys.HIDE_EXPIRED_IN_FEED] = payload.hideExpiredInFeed
            prefs[Keys.PRELOAD_WIFI_ONLY] = payload.preloadWifiOnly
            prefs[Keys.ALLOW_UPLOADS_MOBILE_DATA] = payload.allowUploadsOverMobileData
            prefs[Keys.ALLOW_BACKUPS_MOBILE_DATA] = payload.allowBackupsOverMobileData
            prefs[Keys.MARKED_ORG_KEYS] = payload.markedOrgKeys.toSet()
            prefs[Keys.AUTO_BACKUP_ENABLED] = payload.autoBackupEnabled
            prefs[Keys.AUTO_BACKUP_FREQUENCY] = DriveBackupFrequency.fromStored(payload.autoBackupFrequency).name
            if (payload.dismissedUpdateVersion.isNullOrBlank()) prefs.remove(Keys.DISMISSED_UPDATE_VERSION)
            else prefs[Keys.DISMISSED_UPDATE_VERSION] = payload.dismissedUpdateVersion
            // Intentionally do NOT restore lastNotifiedUpdateVersion from another device's backup;
            // notification deduplication is strictly per-device so updates are never silently suppressed.
        }
    }

    suspend fun restoreAppSettingsBackup(payload: com.getajob.tracker.domain.AppSettingsBackupPayload) {
        dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = payload.themeMode
            prefs[Keys.SCAN_ENABLED] = payload.scanEnabled
            prefs[Keys.SCAN_HOUR] = payload.scanHour.coerceIn(0, 23)
            prefs[Keys.SCAN_MINUTE] = payload.scanMinute.coerceIn(0, 59)
            prefs[Keys.MIN_VACANCY_THRESHOLD] = payload.minVacancyThreshold.coerceIn(1, 5000)
            prefs[Keys.INCLUDE_KEYWORDS] = payload.includeKeywords.trim()
            prefs[Keys.EXCLUDE_KEYWORDS] = payload.excludeKeywords.trim()
            prefs[Keys.HIDE_EXPIRED_IN_FEED] = payload.hideExpiredInFeed
            prefs[Keys.PRELOAD_WIFI_ONLY] = payload.preloadWifiOnly
            prefs[Keys.MARKED_ORG_KEYS] = payload.markedOrgKeys.toSet()
        }
    }

    suspend fun toggleMarkedOrg(orgKey: String): Boolean {
        var nowMarked = false
        dataStore.edit { prefs ->
            val current = prefs[Keys.MARKED_ORG_KEYS].orEmpty().toMutableSet()
            if (orgKey in current) {
                current.remove(orgKey)
                nowMarked = false
            } else {
                current.add(orgKey)
                nowMarked = true
            }
            prefs[Keys.MARKED_ORG_KEYS] = current
        }
        return nowMarked
    }

    suspend fun setPreloadWifiOnly(wifiOnly: Boolean) {
        dataStore.edit { it[Keys.PRELOAD_WIFI_ONLY] = wifiOnly }
    }

    suspend fun setAllowUploadsOverMobileData(allowed: Boolean) {
        dataStore.edit { it[Keys.ALLOW_UPLOADS_MOBILE_DATA] = allowed }
    }

    suspend fun setAllowBackupsOverMobileData(allowed: Boolean) {
        dataStore.edit { it[Keys.ALLOW_BACKUPS_MOBILE_DATA] = allowed }
    }

    suspend fun setLastNotifiedUpdateVersion(versionName: String?) {
        dataStore.edit {
            if (versionName.isNullOrBlank()) it.remove(Keys.LAST_NOTIFIED_UPDATE_VERSION)
            else it[Keys.LAST_NOTIFIED_UPDATE_VERSION] = versionName.trim()
        }
    }

    suspend fun setLastBackgroundUpdateCheckAt(epochMillis: Long) {
        dataStore.edit { it[Keys.LAST_BACKGROUND_UPDATE_CHECK_AT] = epochMillis }
    }

    suspend fun setDriveAuthState(
        connected: Boolean,
        needsReconnect: Boolean,
        accountEmail: String? = null,
        displayName: String? = null,
        verified: Boolean? = null
    ) {
        dataStore.edit {
            it[Keys.DRIVE_CONNECTED] = connected
            it[Keys.DRIVE_NEEDS_RECONNECT] = needsReconnect
            if (accountEmail != null) {
                it[Keys.DRIVE_ACCOUNT_EMAIL] = accountEmail
            }
            if (displayName != null) {
                it[Keys.DRIVE_ACCOUNT_DISPLAY_NAME] = displayName
            }
            if (verified != null) {
                it[Keys.DRIVE_ACCOUNT_VERIFIED] = verified
            }
        }
    }

    suspend fun setDriveFolderIds(
        rootFolderId: String?,
        kitFolderId: String?,
        inboxFolderId: String? = null
    ) {
        dataStore.edit {
            if (rootFolderId == null) it.remove(Keys.DRIVE_ROOT_FOLDER_ID)
            else it[Keys.DRIVE_ROOT_FOLDER_ID] = rootFolderId
            if (kitFolderId == null) it.remove(Keys.DRIVE_KIT_FOLDER_ID)
            else it[Keys.DRIVE_KIT_FOLDER_ID] = kitFolderId
            if (inboxFolderId != null) {
                it[Keys.DRIVE_INBOX_FOLDER_ID] = inboxFolderId
            }
        }
    }

    suspend fun setDriveBackupsRootFolderId(folderId: String?) {
        dataStore.edit {
            if (folderId.isNullOrBlank()) it.remove(Keys.DRIVE_BACKUPS_ROOT_FOLDER_ID)
            else it[Keys.DRIVE_BACKUPS_ROOT_FOLDER_ID] = folderId
        }
    }

    suspend fun clearDriveBackupAccountMetadata() {
        dataStore.edit {
            it.remove(Keys.DRIVE_ROOT_FOLDER_ID)
            it.remove(Keys.DRIVE_BACKUPS_ROOT_FOLDER_ID)
            it.remove(Keys.DRIVE_KIT_FOLDER_ID)
            it.remove(Keys.DRIVE_INBOX_FOLDER_ID)
            it.remove(Keys.LAST_DRIVE_VAULT_BACKUP_AT)
            it.remove(Keys.LAST_DRIVE_SETTINGS_BACKUP_AT)
            it.remove(Keys.LAST_BACKUP_STATUS)
            it.remove(Keys.LAST_FULL_BACKUP_CONTENT_SHA256)
            it.remove(Keys.LAST_FULL_BACKUP_FORMAT)
            it.remove(Keys.LAST_FULL_BACKUP_SUMMARY_JSON)
            it.remove(Keys.LAST_DRIVE_VALIDATION_SUMMARY)
            it.remove(Keys.LAST_DRIVE_DOC_CHECK_JSON)
            it.remove(Keys.NEXT_AUTO_BACKUP_AT)
        }
    }

    suspend fun clearDriveState() {
        dataStore.edit {
            it[Keys.DRIVE_CONNECTED] = false
            it[Keys.DRIVE_NEEDS_RECONNECT] = false
            it.remove(Keys.DRIVE_ACCOUNT_EMAIL)
            it.remove(Keys.DRIVE_ACCOUNT_DISPLAY_NAME)
            it.remove(Keys.DRIVE_ACCOUNT_VERIFIED)
            it.remove(Keys.DRIVE_ROOT_FOLDER_ID)
            it.remove(Keys.DRIVE_BACKUPS_ROOT_FOLDER_ID)
            it.remove(Keys.DRIVE_KIT_FOLDER_ID)
            it.remove(Keys.DRIVE_INBOX_FOLDER_ID)
        }
    }

    suspend fun setLastAcknowledgedFeedEpochMillis(epochMillis: Long) {
        dataStore.edit { it[Keys.LAST_ACKNOWLEDGED_FEED_AT] = epochMillis }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setHideExpiredInFeed(hide: Boolean) {
        dataStore.edit { it[Keys.HIDE_EXPIRED_IN_FEED] = hide }
    }

    suspend fun setDismissedUpdateVersion(version: String?) {
        dataStore.edit {
            if (version.isNullOrBlank()) it.remove(Keys.DISMISSED_UPDATE_VERSION)
            else it[Keys.DISMISSED_UPDATE_VERSION] = version
        }
    }

    suspend fun recordScanDiagnostics(
        startedAtEpochMillis: Long? = null,
        succeededAtEpochMillis: Long? = null,
        sourcesAttempted: Int? = null,
        sourcesSucceeded: Int? = null,
        notifOutcome: String? = null
    ) {
        dataStore.edit {
            if (startedAtEpochMillis != null) it[Keys.LAST_SCAN_START_AT] = startedAtEpochMillis
            if (succeededAtEpochMillis != null) it[Keys.LAST_SUCCESSFUL_SCAN_AT] = succeededAtEpochMillis
            if (sourcesAttempted != null) it[Keys.LAST_SOURCES_ATTEMPTED] = sourcesAttempted
            if (sourcesSucceeded != null) it[Keys.LAST_SOURCES_SUCCEEDED] = sourcesSucceeded
            if (notifOutcome != null) it[Keys.LAST_NOTIF_OUTCOME] = notifOutcome
        }
    }

    suspend fun appendScanDiagnosticEvent(event: com.getajob.tracker.domain.ScanDiagnosticEvent) {
        dataStore.edit { prefs ->
            prefs[Keys.SCAN_DIAGNOSTIC_EVENTS] = com.getajob.tracker.domain.ScanDiagnosticLogCodec.appendAndEncode(
                existingRaw = prefs[Keys.SCAN_DIAGNOSTIC_EVENTS],
                newEvent = event
            )
        }
    }

    suspend fun getScanDiagnosticEvents(): List<com.getajob.tracker.domain.ScanDiagnosticEvent> {
        val prefs = dataStore.data.first()
        return com.getajob.tracker.domain.ScanDiagnosticLogCodec.decode(prefs[Keys.SCAN_DIAGNOSTIC_EVENTS])
    }

    private object Keys {
        val SCAN_ENABLED = booleanPreferencesKey("scan_enabled")
        val SCAN_HOUR = intPreferencesKey("scan_hour")
        val SCAN_MINUTE = intPreferencesKey("scan_minute")
        val SCAN_SCHEDULE_MODE = stringPreferencesKey("scan_schedule_mode")
        val SCAN_TIME_SLOTS = stringPreferencesKey("scan_time_slots")
        val EXACT_ALARM_PREFERRED = booleanPreferencesKey("exact_alarm_preferred")
        val NOTIFY_NEW_POSTS = booleanPreferencesKey("notify_new_posts")
        val NOTIFY_DEADLINE_EXTENSIONS = booleanPreferencesKey("notify_deadline_extensions")
        val NOTIFY_SAVED_REMINDERS = booleanPreferencesKey("notify_saved_reminders")
        val NOTIFY_EXAM_REMINDERS = booleanPreferencesKey("notify_exam_reminders")
        val MIN_VACANCY_THRESHOLD = intPreferencesKey("min_vacancy_threshold")
        val INCLUDE_KEYWORDS = stringPreferencesKey("include_keywords")
        val EXCLUDE_KEYWORDS = stringPreferencesKey("exclude_keywords")
        val NEXT_SCHEDULED_AT = longPreferencesKey("next_scheduled_at")
        val USED_EXACT_ALARM = booleanPreferencesKey("used_exact_alarm")
        val LAST_SOURCE_AVAILABLE_COUNT = intPreferencesKey("last_source_available_count")
        val LAST_LIVE_POST_IDS = stringSetPreferencesKey("last_live_post_ids")
        val LAST_SCAN_STATUS = stringPreferencesKey("last_scan_status")
        val LAST_SCAN_START_AT = longPreferencesKey("last_scan_start_at")
        val LAST_SUCCESSFUL_SCAN_AT = longPreferencesKey("last_successful_scan_at")
        val LAST_SOURCES_ATTEMPTED = intPreferencesKey("last_sources_attempted")
        val LAST_SOURCES_SUCCEEDED = intPreferencesKey("last_sources_succeeded")
        val LAST_NOTIF_OUTCOME = stringPreferencesKey("last_notif_outcome")
        val SCAN_DIAGNOSTIC_EVENTS = stringPreferencesKey("scan_diagnostic_events")
        val LAST_DRIVE_VAULT_BACKUP_AT = longPreferencesKey("last_drive_vault_backup_at")
        val LAST_DRIVE_SETTINGS_BACKUP_AT = longPreferencesKey("last_drive_settings_backup_at")
        val AUTO_BACKUP_ENABLED = booleanPreferencesKey("auto_backup_enabled")
        val AUTO_BACKUP_USER_OPTED_OUT = booleanPreferencesKey("auto_backup_user_opted_out")
        val AUTO_BACKUP_FREQUENCY = stringPreferencesKey("auto_backup_frequency")
        val NEXT_AUTO_BACKUP_AT = longPreferencesKey("next_auto_backup_at")
        val LAST_BACKUP_STATUS = stringPreferencesKey("last_backup_status")
        val LAST_FULL_BACKUP_CONTENT_SHA256 = stringPreferencesKey("last_full_backup_content_sha256")
        val LAST_FULL_BACKUP_FORMAT = stringPreferencesKey("last_full_backup_format")
        val LAST_FULL_BACKUP_SUMMARY_JSON = stringPreferencesKey("last_full_backup_summary_json")
        val LAST_DRIVE_VALIDATION_SUMMARY = stringPreferencesKey("last_drive_validation_summary")
        val LAST_DRIVE_DOC_CHECK_JSON = stringPreferencesKey("last_drive_doc_check_json")
        val MARKED_ORG_KEYS = stringSetPreferencesKey("marked_org_keys")
        val PRELOAD_WIFI_ONLY = booleanPreferencesKey("preload_wifi_only")
        val ALLOW_UPLOADS_MOBILE_DATA = booleanPreferencesKey("allow_uploads_mobile_data")
        val ALLOW_BACKUPS_MOBILE_DATA = booleanPreferencesKey("allow_backups_mobile_data")
        val LAST_NOTIFIED_UPDATE_VERSION = stringPreferencesKey("last_notified_update_version")
        val LAST_BACKGROUND_UPDATE_CHECK_AT = longPreferencesKey("last_background_update_check_at")
        val DISMISSED_UPDATE_VERSION = stringPreferencesKey("dismissed_update_version")
        val NOTIF_BANNER_DISMISSED = booleanPreferencesKey("notif_banner_dismissed")
        val DRIVE_CONNECTED = booleanPreferencesKey("drive_connected")
        val DRIVE_NEEDS_RECONNECT = booleanPreferencesKey("drive_needs_reconnect")
        val DRIVE_ACCOUNT_EMAIL = stringPreferencesKey("drive_account_email")
        val DRIVE_ACCOUNT_DISPLAY_NAME = stringPreferencesKey("drive_account_display_name")
        val DRIVE_ACCOUNT_VERIFIED = booleanPreferencesKey("drive_account_verified")
        val DRIVE_ROOT_FOLDER_ID = stringPreferencesKey("drive_root_folder_id")
        val DRIVE_BACKUPS_ROOT_FOLDER_ID = stringPreferencesKey("drive_backups_root_folder_id")
        val DRIVE_KIT_FOLDER_ID = stringPreferencesKey("drive_kit_folder_id")
        val DRIVE_INBOX_FOLDER_ID = stringPreferencesKey("drive_inbox_folder_id")
        val LAST_ACKNOWLEDGED_FEED_AT = longPreferencesKey("last_acknowledged_feed_at")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val HIDE_EXPIRED_IN_FEED = booleanPreferencesKey("hide_expired_in_feed")
    }

    companion object {
        const val DEFAULT_SCAN_HOUR = 11
        const val DEFAULT_SCAN_MINUTE = 0
        const val DEFAULT_MIN_VACANCY = 10
    }
}
