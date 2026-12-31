package com.getajob.tracker.ui.components

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.remote.FindCorrectPostResult
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.JobMatchCandidate
import com.getajob.tracker.domain.MatchTier
import com.getajob.tracker.ui.detail.FindCorrectPostUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM regression suite proving all 8 SMS MISMATCH safety & layout invariants:
 * 1. MISMATCH: Save is absent.
 * 2. MISMATCH: Save & Download is absent.
 * 3. MISMATCH: Find correct post is visible.
 * 4. MISMATCH: Edit SMS is visible.
 * 5. VALID confirmed match: existing Save actions remain available.
 * 6. Correct match after Find correct post: save actions appear only after confirmation.
 * 7. Returning to mismatch after editing hides both save actions again.
 * 8. No blank footer layout space remains where hidden buttons were.
 */
class SmsMismatchActionPolicyTest {

    private val alphaPost = JobPostEntity(
        postPrimaryId = "101",
        orgName = "Alpha Authority (ALPHA)",
        shortName = "ALPHA",
        postTitle = "Office Assistant cum Computer Typist",
        rawVacancyText = "10",
        parsedVacancy = 10,
        firstSeenAt = 1_000L,
        status = ApplicationStatus.DISCOVERED
    )

    private val betaPost = JobPostEntity(
        postPrimaryId = "202",
        orgName = "Beta Department (BETA)",
        shortName = "BETA",
        postTitle = "Computer Operator",
        rawVacancyText = "5",
        parsedVacancy = 5,
        firstSeenAt = 1_000L,
        status = ApplicationStatus.DISCOVERED
    )

    private fun exactCandidate(post: JobPostEntity) = JobMatchCandidate(
        post = post,
        score = 98,
        matchReason = "Exact Org + Post",
        isExactMatch = true,
        orgConfidencePercent = 100,
        postConfidencePercent = 100,
        matchTier = MatchTier.EXACT_ORG_AND_POST,
        rawRankScore = 5_500,
        hasOrgConflict = false
    )

    @Test
    fun mismatchState_hidesSaveAndSaveDownload_showsFindAndEdit_withZeroFooterSpace() {
        val vis = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = FindCorrectPostUiState.Idle,
            selectedMatchedPostId = null,
            matchConfirmed = false,
            showDownloadApplicantCopy = true
        )

        assertEquals(SmsDialogMatchState.MISMATCH, vis.matchState)
        assertFalse("1. Save must be absent on MISMATCH", vis.showSave)
        assertFalse("2. Save & Download must be absent on MISMATCH", vis.showSaveAndDownload)
        assertTrue("3. Find correct post must be visible on MISMATCH", vis.showFindCorrectPost)
        assertTrue("4. Edit SMS must be visible on MISMATCH", vis.showEditSms)
        assertFalse("8. Must not reserve footer space when Save buttons are hidden", vis.reserveFooterSpace)
    }

    @Test
    fun validConfirmedCurrentPost_preservesExistingSaveActions() {
        val vis = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = false,
            findCorrectPostState = FindCorrectPostUiState.Idle,
            selectedMatchedPostId = null,
            matchConfirmed = false,
            showDownloadApplicantCopy = true
        )

        assertEquals(SmsDialogMatchState.VALID_CONFIRMED, vis.matchState)
        assertTrue("5. Save must stay available on valid match", vis.showSave)
        assertTrue("5. Save & Download must stay available on valid match", vis.showSaveAndDownload)
        assertFalse(vis.showFindCorrectPost)
        assertTrue(vis.showEditSms)
        assertTrue(vis.reserveFooterSpace)
    }

    @Test
    fun matchFoundViaFindCorrectPost_requiresExplicitConfirmationBeforeShowingSaveActions() {
        val matchedState = FindCorrectPostUiState.Matched(
            FindCorrectPostResult.ExactMatch(
                candidate = exactCandidate(alphaPost),
                allCandidates = listOf(exactCandidate(alphaPost)),
                existingCredential = null,
                recoveredFromAlljobs = true
            )
        )

        // Before confirmation: Save & Save & Download are completely absent!
        val beforeConfirm = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = matchedState,
            selectedMatchedPostId = alphaPost.postPrimaryId,
            matchConfirmed = false,
            showDownloadApplicantCopy = true
        )
        assertEquals(SmsDialogMatchState.MATCH_AWAITING_CONFIRMATION, beforeConfirm.matchState)
        assertFalse("6. Save must stay hidden until confirmed", beforeConfirm.showSave)
        assertFalse("6. Save & Download must stay hidden until confirmed", beforeConfirm.showSaveAndDownload)
        assertTrue("Confirm match button must be shown", beforeConfirm.showConfirmMatch)
        assertFalse(beforeConfirm.reserveFooterSpace)

        // After explicit confirmation: Save & Save & Download appear!
        val afterConfirm = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = matchedState,
            selectedMatchedPostId = alphaPost.postPrimaryId,
            matchConfirmed = true,
            showDownloadApplicantCopy = true
        )
        assertEquals(SmsDialogMatchState.VALID_CONFIRMED, afterConfirm.matchState)
        assertTrue("6. Save appears after confirmation", afterConfirm.showSave)
        assertTrue("6. Save & Download appears after confirmation", afterConfirm.showSaveAndDownload)
        assertFalse(afterConfirm.showConfirmMatch)
        assertTrue(afterConfirm.reserveFooterSpace)
    }

    @Test
    fun loadingFailedNotFoundBlockedAndMultipleUnconfirmed_neverExposeSaveActions() {
        val multipleState = FindCorrectPostUiState.Multiple(
            FindCorrectPostResult.MultipleMatches(
                candidates = listOf(exactCandidate(alphaPost), exactCandidate(betaPost)),
                existingCredentialsByPostId = emptyMap(),
                reason = "Multiple matches found",
                recoveredFromAlljobs = false
            )
        )

        val unsafeStates = listOf(
            FindCorrectPostUiState.Searching to null,
            FindCorrectPostUiState.NotFound("Not found") to null,
            FindCorrectPostUiState.Blocked("Pending Drive cleanup") to null,
            FindCorrectPostUiState.Error("Offline") to null,
            multipleState to null
        )

        unsafeStates.forEach { (state, selectedId) ->
            val vis = SmsDialogActionPolicy.resolveForJobDetail(
                hasParsedSms = true,
                hasCurrentPost = true,
                isMismatchWithCurrentPost = true,
                findCorrectPostState = state,
                selectedMatchedPostId = selectedId,
                matchConfirmed = false,
                showDownloadApplicantCopy = true
            )
            assertFalse("Save must be hidden for $state", vis.showSave)
            assertFalse("Save & Download must be hidden for $state", vis.showSaveAndDownload)
            assertFalse("Footer space must NOT be reserved for $state", vis.reserveFooterSpace)
        }
    }

    @Test
    fun returningToMismatchAfterEditing_hidesBothSaveActionsAgain() {
        // Step 1: Valid confirmed state after match
        val matchedState = FindCorrectPostUiState.Matched(
            FindCorrectPostResult.ExactMatch(
                candidate = exactCandidate(alphaPost),
                allCandidates = listOf(exactCandidate(alphaPost)),
                existingCredential = null,
                recoveredFromAlljobs = false
            )
        )
        val confirmed = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = matchedState,
            selectedMatchedPostId = alphaPost.postPrimaryId,
            matchConfirmed = true,
            showDownloadApplicantCopy = true
        )
        assertTrue(confirmed.showSave && confirmed.showSaveAndDownload)

        // Step 2: Edit SMS resets state to Idle with a conflicting extraction
        val editedMismatch = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = FindCorrectPostUiState.Idle,
            selectedMatchedPostId = null,
            matchConfirmed = false,
            showDownloadApplicantCopy = true
        )
        assertEquals(SmsDialogMatchState.MISMATCH, editedMismatch.matchState)
        assertFalse("7. Save must be hidden again after editing into mismatch", editedMismatch.showSave)
        assertFalse("7. Save & Download must be hidden again after editing into mismatch", editedMismatch.showSaveAndDownload)
        assertTrue(editedMismatch.showFindCorrectPost)
        assertTrue(editedMismatch.showEditSms)
        assertFalse(editedMismatch.reserveFooterSpace)
    }

    @Test
    fun documentsReview_hidesSaveOnConflictAndUncertainMatches_untilConfirmed() {
        // Conflict hides Save & Save & Download completely
        val conflict = SmsDialogActionPolicy.resolveForDocumentsReview(
            isSearching = false,
            hasSelectedPost = true,
            selectedPostConflicts = true,
            isExactReliableMatch = false,
            selectionConfirmed = true
        )
        assertFalse(conflict.showSave)
        assertFalse(conflict.showSaveAndDownload)
        assertTrue(conflict.showFindCorrectPost)
        assertFalse(conflict.reserveFooterSpace)

        // Unselected hides Save & Save & Download completely
        val unselected = SmsDialogActionPolicy.resolveForDocumentsReview(
            isSearching = false,
            hasSelectedPost = false,
            selectedPostConflicts = false,
            isExactReliableMatch = false,
            selectionConfirmed = false
        )
        assertFalse(unselected.showSave)
        assertFalse(unselected.showSaveAndDownload)
        assertTrue(unselected.showFindCorrectPost)

        // Partial non-conflicting match requires confirmation before showing Save
        val partialUnconfirmed = SmsDialogActionPolicy.resolveForDocumentsReview(
            isSearching = false,
            hasSelectedPost = true,
            selectedPostConflicts = false,
            isExactReliableMatch = false,
            selectionConfirmed = false
        )
        assertFalse(partialUnconfirmed.showSave)
        assertFalse(partialUnconfirmed.showSaveAndDownload)
        assertTrue(partialUnconfirmed.showConfirmMatch)

        // Exact reliable match keeps Save & Save & Download available
        val exact = SmsDialogActionPolicy.resolveForDocumentsReview(
            isSearching = false,
            hasSelectedPost = true,
            selectedPostConflicts = false,
            isExactReliableMatch = true,
            selectionConfirmed = false
        )
        assertTrue(exact.showSave)
        assertTrue(exact.showSaveAndDownload)
        assertTrue(exact.reserveFooterSpace)
    }

    @Test
    fun dialogSources_useCompactDialogSurfaceWithNoAlertDialogFooterSpace() {
        val pasteSrc = File("src/main/java/com/getajob/tracker/ui/components/SmsPasteRecoveryDialog.kt").readText()
        assertTrue("Must use compact Dialog wrapper instead of AlertDialog reserved footer", pasteSrc.contains("Dialog(onDismissRequest = clearAndDismiss)"))
        assertTrue("Must use unified AppPrimaryActionButton for Find correct post", pasteSrc.contains("if (isSearching) \"Finding correct post…\" else \"Find correct post\""))
        assertTrue("Mismatch branch must not render Save or Save & Download", pasteSrc.substringAfter("SmsDialogMatchState.MISMATCH ->").substringBefore("SmsDialogMatchState.MATCH_AWAITING_CONFIRMATION").let { branch ->
            !branch.contains("Save & Download") && !branch.contains("action_save") && !branch.contains("Save User ID")
        })
        assertTrue("Must preserve credential Edit reset logic", pasteSrc.contains("matchConfirmed = false"))

        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        val reviewFn = docsSrc.substringAfter("private fun SmsCredentialReviewDialog(").substringBefore("fun SmartImportReviewDialog(")
        assertTrue("Documents SMS dialog must use compact Dialog wrapper", reviewFn.contains("Dialog(onDismissRequest = onCancel)"))
        assertTrue("Documents SMS dialog must use SmsDialogActionPolicy", reviewFn.contains("SmsDialogActionPolicy.resolveForDocumentsReview"))
        val validSection = reviewFn.substringAfter("SmsDialogMatchState.VALID_CONFIRMED) {")
        assertTrue("Documents Save actions must render ONLY inside VALID_CONFIRMED branch", validSection.substringAfter("} else {\n                    Column(").let { nonValidBranch ->
            !nonValidBranch.contains("Save & Download") && !nonValidBranch.contains("action_save")
        })
    }
}
