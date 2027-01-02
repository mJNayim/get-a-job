package com.getajob.tracker.data.prefs

import com.getajob.tracker.domain.FilterCriteria
import com.getajob.tracker.domain.ScanScheduleCalculator
import com.getajob.tracker.domain.ScanScheduleMode
import com.getajob.tracker.domain.ScanTimeSlot
import com.getajob.tracker.ui.theme.ThemeMode
import com.getajob.tracker.ui.util.AppLanguage
import com.getajob.tracker.worker.DriveBackupFrequency

data class ScanSettings(
    val scanEnabled: Boolean = true,
    val scanHour: Int = 11,
    val scanMinute: Int = 0,
    val scanScheduleMode: ScanScheduleMode = ScanScheduleMode.ONCE_DAILY,
    val scanTimeSlots: List<ScanTimeSlot> = listOf(ScanTimeSlot(11, 0)),
    val exactAlarmPreferred: Boolean = false,
    val notifyNewPosts: Boolean = true,
    val notifyDeadlineExtensions: Boolean = true,
    val notifySavedReminders: Boolean = true,
    val notifyExamReminders: Boolean = true,
    val minVacancyThreshold: Int = 10,
    val includeKeywords: String = "",
    val excludeKeywords: String = "",
    val nextScheduledEpochMillis: Long? = null,
    val usedExactAlarm: Boolean = false,
    val driveConnected: Boolean = false,
    val driveNeedsReconnect: Boolean = false,
    val driveAccountEmail: String? = null,
    val driveAccountDisplayName: String? = null,
    val driveAccountVerified: Boolean = false,
    val driveRootFolderId: String? = null,
    val driveBackupsRootFolderId: String? = null,
    val driveKitFolderId: String? = null,
    val driveInboxFolderId: String? = null,
    val lastAcknowledgedFeedEpochMillis: Long = 0L,
    val lastSourceAvailableCount: Int? = null,
    val lastLivePostIds: Set<String> = emptySet(),
    val lastScanStatus: String? = null,
    val lastScanStartEpochMillis: Long? = null,
    val lastSuccessfulScanEpochMillis: Long? = null,
    val lastSourcesAttempted: Int = 0,
    val lastSourcesSucceeded: Int = 0,
    val lastNotifOutcome: String? = null,
    val lastDriveVaultBackupAt: Long? = null,
    val lastDriveSettingsBackupAt: Long? = null,
    val autoBackupEnabled: Boolean = false,
    val autoBackupUserOptedOut: Boolean = false,
    val autoBackupFrequency: DriveBackupFrequency = DriveBackupFrequency.DAILY,
    val nextAutoBackupAt: Long? = null,
    val lastBackupStatus: String? = null,
    val lastFullBackupContentSha256: String? = null,
    val lastFullBackupFormat: String? = null,
    val lastBackupSummary: com.getajob.tracker.ui.settings.PersistedBackupSummary? = null,
    val lastDriveValidationSummary: String? = null,
    val lastDriveDocCheck: com.getajob.tracker.ui.settings.PersistedDriveDocCheck? = null,
    val markedOrgKeys: Set<String> = emptySet(),
    val preloadWifiOnly: Boolean = true,
    val allowUploadsOverMobileData: Boolean = false,
    val allowBackupsOverMobileData: Boolean = false,
    val lastNotifiedUpdateVersion: String? = null,
    val lastBackgroundUpdateCheckAt: Long? = null,
    val dismissedUpdateVersion: String? = null,
    val notifBannerDismissed: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val appLanguage: AppLanguage = AppLanguage.EN,
    val hideExpiredInFeed: Boolean = true
) {
    fun effectiveScanSlots(): List<ScanTimeSlot> =
        ScanScheduleCalculator.resolveEffectiveSlots(scanScheduleMode, scanHour, scanMinute, scanTimeSlots)

    fun toFilterCriteria(): FilterCriteria = FilterCriteria(
        minVacancyThreshold = minVacancyThreshold,
        includeKeywordsRaw = includeKeywords,
        excludeKeywordsRaw = excludeKeywords
    )
}
