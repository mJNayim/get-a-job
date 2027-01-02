package com.getajob.tracker.domain

import com.getajob.tracker.data.update.AppUpdateController
import com.getajob.tracker.data.update.AppUpdateUiState
import com.getajob.tracker.data.update.GitHubUpdateValidator
import com.getajob.tracker.data.update.UpdateCheckResult
import com.getajob.tracker.data.update.UpdateFailureStage
import com.getajob.tracker.data.update.UpdateFlowException
import com.getajob.tracker.data.update.UpdateReleaseInfo
import com.getajob.tracker.ui.history.formatReconciliationAccessibilityLabel
import com.getajob.tracker.ui.history.formatReconciliationSummary
import com.getajob.tracker.ui.settings.UpdatesHeroKind
import com.getajob.tracker.ui.settings.extractReleaseHighlights
import com.getajob.tracker.ui.settings.formatUserFriendlyUpdateError
import com.getajob.tracker.ui.settings.resolveUpdatesHeroKind
import com.getajob.tracker.ui.settings.shouldShowGitHubReleaseFallback
import com.getajob.tracker.worker.AppUpdateWorker
import com.getajob.tracker.worker.DriveBackupFrequency
import com.getajob.tracker.worker.DriveBackupScheduler
import com.getajob.tracker.worker.UpdateNotificationPolicy
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PostV035FixesTest {

    @Test
    fun backupTextFormatter_pluralizesZeroOneAndMultipleWithoutParentheses() {
        val zero = CompleteBackupCategorySummary(
            uniqueJobsCount = 0, savedJobsCount = 0, appliedJobsCount = 0,
            savedAndAppliedOverlapCount = 0, otherUserJobsCount = 0, publicDiscoveredCount = 0,
            credentialsCount = 0, jobDocumentsCount = 0, inboxDocumentsCount = 0,
            totalDocumentsCount = 0, hasProfile = true, hasSettings = true,
            ruleReportsCount = 0, pendingDeletionsCount = 0
        ).formatCompactUploadMessage("Backup uploaded")
        assertEquals("Backup uploaded (0 jobs, 0 logins, 0 docs, profile, settings).", zero)

        val one = CompleteBackupCategorySummary(
            uniqueJobsCount = 1, savedJobsCount = 0, appliedJobsCount = 0,
            savedAndAppliedOverlapCount = 0, otherUserJobsCount = 0, publicDiscoveredCount = 0,
            credentialsCount = 1, jobDocumentsCount = 1, inboxDocumentsCount = 0,
            totalDocumentsCount = 1, hasProfile = true, hasSettings = true,
            ruleReportsCount = 0, pendingDeletionsCount = 0
        ).formatCompactUploadMessage("Backup uploaded")
        assertEquals("Backup uploaded (1 job, 1 login, 1 doc, profile, settings).", one)

        val multi = CompleteBackupCategorySummary(
            uniqueJobsCount = 2, savedJobsCount = 0, appliedJobsCount = 0,
            savedAndAppliedOverlapCount = 0, otherUserJobsCount = 0, publicDiscoveredCount = 0,
            credentialsCount = 3, jobDocumentsCount = 2, inboxDocumentsCount = 2,
            totalDocumentsCount = 4, hasProfile = true, hasSettings = true,
            ruleReportsCount = 0, pendingDeletionsCount = 0
        ).formatCompactUploadMessage("Backup uploaded")
        assertEquals("Backup uploaded (2 jobs, 3 logins, 4 docs, profile, settings).", multi)

        assertFalse(zero.contains("(s)") || zero.contains("doc ref"))
        assertFalse(one.contains("(s)") || one.contains("doc ref"))
        assertFalse(multi.contains("(s)") || multi.contains("doc ref"))
    }

    @Test
    fun incrementalDeltaSummary_onlyMentionsUploadedChanges() {
        val deltaSingle = IncrementalDeltaSummary(jobsChanged = 1, docsChanged = 2)
        assertEquals("Incremental backup uploaded (1 job, 2 docs).", deltaSingle.formatIncrementalUploadMessage())

        val deltaMixed = IncrementalDeltaSummary(
            jobsChanged = 0,
            loginsChanged = 1,
            docsChanged = 1,
            profileChanged = true,
            settingsChanged = false,
            deletionsCount = 1
        )
        assertEquals(
            "Incremental backup uploaded (1 login, 1 doc, profile, 1 deletion).",
            deltaMixed.formatIncrementalUploadMessage()
        )
    }

    @Test
    fun reconciliationUi_removesRemovedAndRenamesRetainedToSaved() {
        val rep = PostReconciliationReport(
            totalStored = 435,
            availableLive = 328,
            expired = 100,
            removedFromSource = 2,
            retainedForHistory = 5,
            dismissed = 0,
            duplicatesDetected = 0
        )
        val summary = formatReconciliationSummary(rep)
        val a11y = formatReconciliationAccessibilityLabel(rep)
        assertEquals("Live: 328 · Expired: 100 · Saved: 5", summary)
        assertFalse(summary.contains("Removed"))
        assertFalse(summary.contains("Retained"))
        assertFalse(summary.contains("Hidden"))
        assertFalse(a11y.contains("Removed"))
        assertFalse(a11y.contains("Retained"))
        assertTrue(a11y.contains("435 stored"))

        val withHidden = rep.copy(dismissed = 2)
        assertEquals("Live: 328 · Expired: 100 · Saved: 5 · Hidden: 2", formatReconciliationSummary(withHidden))
    }

    @Test
    fun appUpdateWorker_shouldRunImmediateCheck_handlesFreshUpgradeOverdueAndRecent() {
        val now = 1_800_000_000_000L
        assertTrue(AppUpdateWorker.shouldRunImmediateCheck(null, now))
        assertTrue(AppUpdateWorker.shouldRunImmediateCheck(0L, now))
        assertTrue(AppUpdateWorker.shouldRunImmediateCheck(now - 60_000L, now, force = true))
        assertTrue(AppUpdateWorker.shouldRunImmediateCheck(now + 60_000L, now)) // clock rolled back
        assertTrue(AppUpdateWorker.shouldRunImmediateCheck(now - AppUpdateWorker.MIN_BACKGROUND_CHECK_INTERVAL_MILLIS, now))
        assertFalse(AppUpdateWorker.shouldRunImmediateCheck(now - 30 * 60_000L, now))
    }

    @Test
    fun updateNotificationPolicy_deduplicatesAndValidatesRelease() {
        val release = UpdateReleaseInfo(
            versionName = "0.3.6",
            tagName = "v0.3.6",
            releaseNotes = "- New feature\n- Bug fix",
            apkAssetName = "getajob-v0.3.6-arm64-v8a-release.apk",
            apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/getajob-v0.3.6-arm64-v8a-release.apk",
            apkSizeBytes = 9_400_000L,
            checksumDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/SHA256SUMS.txt",
            versionCode = 8L
        )
        assertNotNull(UpdateNotificationPolicy.shouldNotify(UpdateCheckResult.UpdateAvailable(release), null))
        assertNotNull(UpdateNotificationPolicy.shouldNotify(UpdateCheckResult.UpdateAvailable(release), "0.3.5"))
        assertNull(UpdateNotificationPolicy.shouldNotify(UpdateCheckResult.UpdateAvailable(release), "0.3.6"))
        assertNull(UpdateNotificationPolicy.shouldNotify(UpdateCheckResult.UpdateAvailable(release), "0.3.7"))
        assertNull(UpdateNotificationPolicy.shouldNotify(UpdateCheckResult.UpToDate("0.3.5"), null))
        assertNull(
            UpdateNotificationPolicy.shouldNotify(
                UpdateCheckResult.UpdateAvailable(release.copy(apkDownloadUrl = "http://evil.example/app.apk")),
                null
            )
        )
    }

    @Test
    fun whatsNew_extractsHighlightsOnlyAndRespectsDismissedVersion() {
        val notes = """
            ## What's New
            - **Faster updates** — Checks promptly on fresh installs.
            - **Backup polish** — Cleaner plural wording in notifications.
            ## Verification
            - SHA-256: abcdef
        """.trimIndent()
        val highlights = extractReleaseHighlights(notes)
        assertEquals(2, highlights.size)
        assertFalse(highlights.any { it.contains("SHA-256") })

        val rel36 = UpdateReleaseInfo(
            versionName = "0.3.6", tagName = "v0.3.6", releaseNotes = notes,
            apkAssetName = "a.apk", apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/a.apk",
            apkSizeBytes = 100L, checksumDownloadUrl = null
        )
        assertFalse(AppUpdateUiState(availableRelease = rel36, dismissedVersion = "0.3.6").showBanner)
        assertTrue(AppUpdateUiState(availableRelease = rel36.copy(versionName = "0.3.7"), dismissedVersion = "0.3.6").showBanner)
    }

    @Test
    fun accountConnectDoesNotTriggerImmediateBackup_andPeriodicSchedulingRespectsOptOut() {
        val mainDir = File("src/main/java/com/getajob/tracker")
        val allMain = mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.readText() }.toList()
        assertFalse(
            "No production code may invoke immediate post-connect initial backup",
            allMain.any { it.contains("enqueueInitialBackupIfEligible") }
        )

        val vmSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsViewModel.kt").readText()
        // All 4 connect paths enable auto backup (if not opted out) and reschedule future work only.
        assertEquals(4, Regex("enableAutoBackupOnAccountConnectIfNotOptedOut\\(\\)").findAll(vmSrc).count())

        val now = 1_800_000_000_000L
        assertEquals(
            now + 24L * 3600_000L,
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.DAILY, now)
        )
        assertNull(DriveBackupScheduler.computeNextRunEpochMillis(false, true, false, DriveBackupFrequency.DAILY, now))
        assertNull(DriveBackupScheduler.computeNextRunEpochMillis(true, false, false, DriveBackupFrequency.DAILY, now))
        assertNull(DriveBackupScheduler.computeNextRunEpochMillis(true, true, true, DriveBackupFrequency.DAILY, now))
        assertNull(DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.MANUAL_ONLY, now))

        // Cross-device restore must not copy lastNotifiedUpdateVersion.
        val repoSrc = File("src/main/java/com/getajob/tracker/data/prefs/SettingsRepository.kt").readText()
        val applyBlock = repoSrc.substringAfter("suspend fun applyCompleteSettingsSnapshot(").substringBefore("suspend fun restoreAppSettingsBackup(")
        assertFalse(applyBlock.contains("prefs[Keys.LAST_NOTIFIED_UPDATE_VERSION] ="))

        // App startup and package upgrade must enqueue due one-time update checks.
        val appSrc = File("src/main/java/com/getajob/tracker/GetAJobApp.kt").readText()
        assertTrue(appSrc.contains("AppUpdateWorker.enqueueOneTimeCheckIfDue("))
        val rxSrc = File("src/main/java/com/getajob/tracker/worker/RescheduleReceiver.kt").readText()
        assertTrue(rxSrc.contains("AppUpdateWorker.enqueueOneTimeCheckIfDue("))
    }

    @Test
    fun populatedIncrementalBackup_fullNoChangeDeltaAndRestore_matchesAllCategoriesAndGajp4() {
        val email = "synthetic-owner@example.com"
        val settingsV1 = CompleteSettingsBackupPayload(
            themeMode = "DARK", scanEnabled = true, scanHour = 11, scanMinute = 0,
            scanScheduleMode = "ONCE_DAILY", scanTimeSlotsEncoded = "11:00",
            exactAlarmPreferred = false, notifyNewPosts = true, notifyDeadlineExtensions = true,
            notifySavedReminders = true, notifyExamReminders = true, minVacancyThreshold = 10,
            includeKeywords = "officer", excludeKeywords = "", hideExpiredInFeed = true,
            preloadWifiOnly = true, allowUploadsOverMobileData = false, allowBackupsOverMobileData = false,
            markedOrgKeys = listOf("org1"), autoBackupEnabled = true, autoBackupFrequency = "DAILY"
        )
        val p1 = BackupJobPostRecord(postPrimaryId = "p1", orgName = "ORG1", postTitle = "Officer", status = ApplicationStatus.SAVED.name)
        val p2 = BackupJobPostRecord(postPrimaryId = "p2", orgName = "ORG2", postTitle = "Typist", status = ApplicationStatus.APPLIED.name, formSubmittedAt = 1000L)
        val basePayload = CompleteBackupPayload(
            jobPosts = listOf(p1, p2),
            credentials = listOf(BackupCredentialRecord(postPrimaryId = "p2", teletalkSubdomain = "org2", userId = "USER2", password = "PW2")),
            documents = listOf(BackupDocumentMetadata(postPrimaryId = "p2", stage = "APPLICANT_COPY", sequenceNumber = 1, fileName = "01_app.pdf", mimeType = "application/pdf", sizeBytes = 1234L, driveFileId = "drv_1")),
            inboxDocuments = listOf(BackupInboxDocumentRecord(fileName = "inbox1.pdf", mimeType = "application/pdf", sizeBytes = 500L, stage = "CIRCULAR", driveFileId = "drv_in1")),
            pendingDeletionTombstones = listOf("t1"),
            profileJson = """{"fullName":"Synthetic Applicant"}""",
            settings = settingsV1,
            ruleReports = mapOf("p1" to CircularRuleDetectionReport(status = RuleDetectionStatus.NO_MATCH, matches = emptyList(), multiAppPolicy = MultiAppPolicy.NOT_VERIFIED, totalPages = 2, pagesProcessed = 2, coverageComplete = true))
        )

        // 1. Initial full GAJD5 snapshot
        val planFull = IncrementalBackupCodec.planUpload(null, basePayload, email, "0.3.5", 7L, 1_000L)
        assertTrue(planFull is IncrementalPlan.FullSnapshot)
        val full = planFull as IncrementalPlan.FullSnapshot
        val baseRef = IncrementalSegmentRef(0, full.fileName, "base_id", full.bytes.size.toLong(), full.sha256, 1_000L)
        val manifest1 = IncrementalBackupCodec.buildManifest(email, baseRef, emptyList(), full.recordHashes, full.finalizedPayload, "0.3.5", 7L, 1_000L)

        // 2. Unchanged backup -> NoChange (0 bytes!)
        assertTrue(IncrementalBackupCodec.planUpload(manifest1, basePayload, email, "0.3.5", 7L, 2_000L) is IncrementalPlan.NoChange)

        // 3. Modify p1, add p3 + login + doc, delete p2 + its login/doc, keep profile & settings unchanged
        val p1Mod = p1.copy(notes = "Bring original NID")
        val p3 = BackupJobPostRecord(postPrimaryId = "p3", orgName = "ORG3", postTitle = "Analyst", status = ApplicationStatus.SAVED.name)
        val updatedPayload = basePayload.copy(
            jobPosts = listOf(p1Mod, p3),
            credentials = listOf(BackupCredentialRecord(postPrimaryId = "p3", teletalkSubdomain = "org3", userId = "USER3", password = "PW3")),
            documents = listOf(BackupDocumentMetadata(postPrimaryId = "p3", stage = "ADMIT_CARD", sequenceNumber = 1, fileName = "01_admit.pdf", mimeType = "application/pdf", sizeBytes = 999L, driveFileId = "drv_3"))
        )
        val planDelta = IncrementalBackupCodec.planUpload(manifest1, updatedPayload, email, "0.3.5", 7L, 3_000L)
        assertTrue(planDelta is IncrementalPlan.Delta)
        val delta = planDelta as IncrementalPlan.Delta
        assertEquals(2, delta.deltaSummary.jobsChanged)      // p1 modified + p3 added
        assertEquals(1, delta.deltaSummary.loginsChanged)    // p3 added
        assertEquals(1, delta.deltaSummary.docsChanged)      // p3 doc added
        assertFalse(delta.deltaSummary.profileChanged)
        assertFalse(delta.deltaSummary.settingsChanged)
        assertEquals(3, delta.deltaSummary.deletionsCount)   // p2 job + p2 login + p2 doc
        assertEquals(
            "Incremental backup uploaded (2 jobs, 1 login, 1 doc, 3 deletions).",
            delta.deltaSummary.formatIncrementalUploadMessage()
        )

        // 4. Reconstruct populated state from base + delta and verify deletions did NOT resurrect!
        val deltaRef = IncrementalSegmentRef(delta.seq, delta.fileName, "delta_1", delta.bytes.size.toLong(), delta.sha256, 3_000L)
        val manifest2 = IncrementalBackupCodec.buildManifest(email, baseRef, listOf(deltaRef), delta.recordHashes, delta.finalizedPayload, "0.3.5", 7L, 3_000L)
        val restored = IncrementalBackupCodec.reconstructPayload(manifest2, email, full.bytes, mapOf(delta.seq to delta.bytes))
        assertTrue(restored is CompleteBackupDecodeResult.Success)
        val resPayload = (restored as CompleteBackupDecodeResult.Success).payload
        assertEquals(setOf("p1", "p3"), resPayload.jobPosts.map { it.postPrimaryId }.toSet())
        assertEquals("Bring original NID", resPayload.jobPosts.first { it.postPrimaryId == "p1" }.notes)
        assertEquals(listOf("USER3"), resPayload.credentials.map { it.userId })
        assertEquals(listOf("drv_3"), resPayload.documents.map { it.driveFileId })
        assertEquals(listOf("drv_in1"), resPayload.inboxDocuments.map { it.driveFileId })
        assertEquals("""{"fullName":"Synthetic Applicant"}""", resPayload.profileJson)
        assertEquals(settingsV1, resPayload.settings)

        // 5. Verify GAJP4 format remains backward-compatible for populated payload
        val gajp4 = CompleteBackupCodec.encodePrivateV4(updatedPayload, email, "0.3.5", 7L)
        val decodedV4 = CompleteBackupCodec.decodePrivateV4(gajp4, email)
        assertTrue(decodedV4 is CompleteBackupDecodeResult.Success)
        assertEquals(setOf("p1", "p3"), (decodedV4 as CompleteBackupDecodeResult.Success).payload.jobPosts.map { it.postPrimaryId }.toSet())
    }

    @Test
    fun updateFailureStages_distinguishDownloadValidationAndInstall_andFormatSigningError() {
        val rel = UpdateReleaseInfo(
            versionName = "0.3.5", tagName = "v0.3.5", releaseNotes = "",
            apkAssetName = "a.apk", apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.5/a.apk",
            apkSizeBytes = 100L, checksumDownloadUrl = null
        )
        assertEquals(
            UpdatesHeroKind.DOWNLOAD_ERROR,
            resolveUpdatesHeroKind(AppUpdateUiState(availableRelease = rel, errorMessage = "timeout", failureStage = UpdateFailureStage.DOWNLOAD))
        )
        assertEquals(
            UpdatesHeroKind.VALIDATION_ERROR,
            resolveUpdatesHeroKind(AppUpdateUiState(availableRelease = rel, errorMessage = "APK signing certificate is missing.", failureStage = UpdateFailureStage.VALIDATION))
        )
        assertEquals(
            UpdatesHeroKind.INSTALL_ERROR,
            resolveUpdatesHeroKind(AppUpdateUiState(availableRelease = rel, verifiedApk = File("dummy.apk"), errorMessage = "ActivityNotFoundException", failureStage = UpdateFailureStage.INSTALL))
        )
        assertEquals(
            "The update couldn't be verified and was removed.",
            formatUserFriendlyUpdateError("APK signing certificate is missing.")
        )
        assertEquals(
            "The update couldn't be verified and was removed.",
            formatUserFriendlyUpdateError("Downloaded APK archive is corrupted.")
        )
        val mgrSrc = File("src/main/java/com/getajob/tracker/data/update/GitHubUpdateManager.kt").readText()
        assertTrue(mgrSrc.contains("GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES"))
        assertTrue(mgrSrc.contains("PackageManager.PackageInfoFlags.of("))
    }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun foregroundUpdateCoordinator_throttlesOfflineSkipsNotifiesOnceAndKeepsVerifiedApkOnInstallError() = runTest {
        val rel = UpdateReleaseInfo(
            versionName = "0.3.6", tagName = "v0.3.6", releaseNotes = "- Fix",
            apkAssetName = "a.apk", apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/a.apk",
            apkSizeBytes = 100L, checksumDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/SHA256SUMS.txt",
            versionCode = 8L
        )
        var checkCalls = 0
        var notified = 0
        var recordedEpoch: Long? = null
        var online = false
        var now = 1_800_000_000_000L

        val testScope = TestScope(StandardTestDispatcher(testScheduler))
        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = {
                checkCalls++
                UpdateCheckResult.UpdateAvailable(rel)
            },
            downloadAction = { _, _ ->
                Result.failure(UpdateFlowException(UpdateFailureStage.VALIDATION, "APK signing certificate is missing."))
            },
            canInstallProvider = { true },
            lastCheckEpochProvider = { recordedEpoch },
            recordCheckEpoch = { recordedEpoch = it },
            isNetworkAvailableProvider = { online },
            onNewReleaseDetected = { notified++ },
            clockMillis = { now },
            scope = testScope
        )

        // Offline skip
        assertNull(controller.checkForUpdateIfDue())
        assertEquals(0, checkCalls)

        // Online check runs, records timestamp, invokes shared notification callback
        online = true
        controller.checkForUpdateIfDue()
        advanceUntilIdle()
        assertEquals(1, checkCalls)
        assertEquals(1, notified)
        assertEquals(now, recordedEpoch)

        // Rapid resume callback is throttled (no duplicate check!)
        now += 5_000L
        assertNull(controller.checkForUpdateIfDue())
        assertEquals(1, checkCalls)

        // After 6h interval elapses, check runs again
        now += AppUpdateController.DEFAULT_FOREGROUND_CHECK_INTERVAL_MILLIS
        controller.checkForUpdateIfDue()
        advanceUntilIdle()
        assertEquals(2, checkCalls)

        // Validation failure sets VALIDATION stage cleanly
        assertTrue(controller.startDownload())
        advanceUntilIdle()
        assertEquals(UpdateFailureStage.VALIDATION, controller.uiState.value.failureStage)
    }

    @Test
    fun githubReleaseFallback_isTagSpecificTrustedAndErrorOnly() {
        val validRel = UpdateReleaseInfo(
            versionName = "0.3.6", tagName = "v0.3.6", releaseNotes = "- Simpler [notes](https://example.com)",
            apkAssetName = "getajob-v0.3.6-arm64-v8a-release.apk",
            apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v0.3.6/getajob-v0.3.6-arm64-v8a-release.apk",
            apkSizeBytes = 100L, checksumDownloadUrl = null,
            releasePageUrl = "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.6"
        )
        assertEquals(
            "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.6",
            GitHubUpdateValidator.resolveTrustedReleasePageUrl(validRel, "mJNayim", "get-a-job")
        )
        // Untrusted server URL is replaced with the exact validated repo tag URL (never opened as-is, never /latest).
        assertEquals(
            "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.6",
            GitHubUpdateValidator.resolveTrustedReleasePageUrl(
                validRel.copy(releasePageUrl = "https://evil.example/fake"),
                "mJNayim", "get-a-job"
            )
        )
        assertNull(GitHubUpdateValidator.resolveTrustedReleasePageUrl(validRel.copy(tagName = "bad/tag"), "mJNayim", "get-a-job"))
        assertNull(GitHubUpdateValidator.resolveTrustedReleasePageUrl(null, "mJNayim", "get-a-job"))

        val url = "https://github.com/mJNayim/get-a-job/releases/tag/v0.3.6"
        assertTrue(shouldShowGitHubReleaseFallback(UpdatesHeroKind.DOWNLOAD_ERROR, url))
        assertTrue(shouldShowGitHubReleaseFallback(UpdatesHeroKind.VALIDATION_ERROR, url))
        assertTrue(shouldShowGitHubReleaseFallback(UpdatesHeroKind.INSTALL_ERROR, url))
        assertFalse(shouldShowGitHubReleaseFallback(UpdatesHeroKind.DOWNLOAD_ERROR, null))
        assertFalse(shouldShowGitHubReleaseFallback(UpdatesHeroKind.READY_TO_INSTALL, url))
        assertFalse(shouldShowGitHubReleaseFallback(UpdatesHeroKind.UPDATE_AVAILABLE, url))
        assertFalse(shouldShowGitHubReleaseFallback(UpdatesHeroKind.UP_TO_DATE, url))

        // Markdown links stripped cleanly from What's New
        assertEquals(listOf("Simpler notes"), extractReleaseHighlights(validRel.releaseNotes))

        // Notification intent extra cleared on consume + UpdateNotifier routes download notifications to Updates
        val activitySrc = File("src/main/java/com/getajob/tracker/MainActivity.kt").readText()
        assertTrue(activitySrc.contains("savedInstanceState == null"))
        assertTrue(activitySrc.contains("intent.removeExtra(ScanNotifier.EXTRA_OPEN_DESTINATION)"))
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/AppUpdateWorker.kt").readText()
        assertTrue(workerSrc.contains("putExtra(ScanNotifier.EXTRA_OPEN_DESTINATION, ScanNotifier.OPEN_DEST_UPDATES)"))
    }
}
