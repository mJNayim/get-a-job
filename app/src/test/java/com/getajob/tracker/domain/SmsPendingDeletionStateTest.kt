package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.ui.components.SmsDialogActionPolicy
import com.getajob.tracker.ui.components.SmsDialogMatchState
import com.getajob.tracker.ui.detail.FindCorrectPostUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests covering SMS matching when the target recruitment is pending Google Drive cleanup,
 * stable-ID matching, acronym boundary safety, and strict blocking of Save / Save & Download
 * and conflicting candidates (100% synthetic data).
 */
class SmsPendingDeletionStateTest {

    private val accOrg = "Anti Corruption Commission (ACC)"
    private val accessOrg = "Access Technology Authority (ACCESS)"
    private val otherOrg = "District Office Beta (BETA)"

    private val accSms =
        "Congrats! SYNTHETIC PERSON, payment completed for Data Entry Control Operator of ACC through . " +
            "User: SYN_ACC01 and Pass: SynAcc#01. For more jobs, visit http://alljobs.teletalk.com.bd"

    private fun post(id: String, org: String, short: String, title: String) = JobPostEntity(
        postPrimaryId = id,
        orgName = org,
        shortName = short,
        postTitle = title,
        rawVacancyText = "20",
        parsedVacancy = 20,
        applicationUrl = "https://${short.lowercase()}.teletalk.com.bd/",
        firstSeenAt = 1_000L,
        status = ApplicationStatus.DISCOVERED
    )

    @Test
    fun pendingDeletion_matchedByStablePostIdAndOrgPost_blocksWithExactMessageAndNoSelectedCandidate() {
        val parsed = SmsPasswordParser.parse(accSms)!!
        val conflicting = post("300", otherOrg, "BETA", "Data Entry Control Operator")
        val pendingEntry = PendingDeletionEntity(
            postPrimaryId = "15000",
            orgName = accOrg,
            postTitle = "Data Entry Control Operator",
            driveFolderId = "syn_folder",
            status = PendingDeletionEntity.STATUS_PENDING
        )
        val matches = SmsPasswordParser.matchApplications(parsed, accSms, listOf(conflicting), emptyMap())
        assertTrue("BETA candidate must be flagged as org conflict", matches.first().hasOrgConflict)

        // Match via org+post when record already removed locally
        val byOrgPost = SmsAutoMatchPolicy.resolve(parsed, matches, listOf(pendingEntry))
        assertTrue(byOrgPost.isBlockedByPendingDeletion)
        assertEquals("15000", byOrgPost.blockedPendingPostId)
        assertNull(byOrgPost.selectedPostId)
        assertEquals(SmsAutoMatchPolicy.PENDING_DELETION_BLOCK_MESSAGE, byOrgPost.missingExactMatchHint)

        // Match via stable postPrimaryId even when title differs slightly
        val byId = SmsAutoMatchPolicy.resolve(
            parsed = parsed,
            matches = matches,
            activePendingDeletions = listOf(pendingEntry.copy(postTitle = "Different Title")),
            targetPostIdHint = "15000"
        )
        assertTrue(byId.isBlockedByPendingDeletion)
        assertEquals("15000", byId.blockedPendingPostId)
        assertNull(byId.selectedPostId)
    }

    @Test
    fun acronymBoundary_preventsAccFromMatchingAccessPendingDeletion() {
        val parsed = SmsPasswordParser.parse(accSms)!!
        val accessPending = PendingDeletionEntity(
            postPrimaryId = "99999",
            orgName = accessOrg,
            postTitle = "Data Entry Control Operator",
            driveFolderId = "syn_access_folder",
            status = PendingDeletionEntity.STATUS_PENDING
        )

        val resolved = SmsAutoMatchPolicy.resolve(parsed, emptyList(), listOf(accessPending))
        assertFalse("ACC SMS must NOT be blocked by ACCESS pending deletion", resolved.isBlockedByPendingDeletion)
        assertNull(resolved.blockedPendingPostId)
    }

    @Test
    fun completedPendingDeletion_doesNotBlockMatchingOrRecovery() {
        val parsed = SmsPasswordParser.parse(accSms)!!
        val restoredJob = post("15000", accOrg, "ACC", "Data Entry Control Operator")
        val completedPending = PendingDeletionEntity(
            postPrimaryId = "15000",
            orgName = accOrg,
            postTitle = "Data Entry Control Operator",
            driveFolderId = null,
            status = PendingDeletionEntity.STATUS_COMPLETED
        )

        val matches = SmsPasswordParser.matchApplications(parsed, accSms, listOf(restoredJob), emptyMap())
        val resolved = SmsAutoMatchPolicy.resolve(parsed, matches, listOf(completedPending))
        assertFalse(resolved.isBlockedByPendingDeletion)
        assertEquals("15000", resolved.selectedPostId)
    }

    @Test
    fun blockedPendingDeletionState_hidesSaveSaveDownloadAndFindCorrectPost() {
        val blockedVis = SmsDialogActionPolicy.resolveForJobDetail(
            hasParsedSms = true,
            hasCurrentPost = true,
            isMismatchWithCurrentPost = true,
            findCorrectPostState = FindCorrectPostUiState.Blocked(SmsAutoMatchPolicy.PENDING_DELETION_BLOCK_MESSAGE),
            selectedMatchedPostId = null,
            matchConfirmed = false,
            showDownloadApplicantCopy = true
        )
        assertEquals(SmsDialogMatchState.MISMATCH, blockedVis.matchState)
        assertFalse("Save must be hidden when blocked", blockedVis.showSave)
        assertFalse("Save & Download must be hidden when blocked", blockedVis.showSaveAndDownload)
        assertFalse("Find correct post must be hidden when blocked by pending deletion", blockedVis.showFindCorrectPost)
        assertTrue("Edit SMS must remain visible", blockedVis.showEditSms)
        assertFalse("No blank footer space may remain", blockedVis.reserveFooterSpace)
    }

    @Test
    fun similarityScore_neverOverridesOrgConflictOrSelectsOrgOnlyPartial() {
        val parsed = SmsPasswordParser.parse(accSms)!!
        val conflictPost = post("301", otherOrg, "BETA", "Data Entry Control Operator")
        val orgOnlyPost = post("302", accOrg, "ACC", "Driver")

        val conflictMatches = SmsPasswordParser.matchApplications(parsed, accSms, listOf(conflictPost), emptyMap())
        assertTrue(conflictMatches.single().hasOrgConflict)
        assertNull(SmsAutoMatchPolicy.resolve(parsed, conflictMatches).selectedPostId)

        val partialParsed = parsed.copy(postTitleHint = null)
        val orgOnlyMatches = SmsPasswordParser.matchApplications(partialParsed, "ACC payment", listOf(orgOnlyPost), emptyMap())
        assertNotNull(orgOnlyMatches.firstOrNull())
        assertEquals(MatchTier.ORG_ONLY, orgOnlyMatches.first().matchTier)
        assertNull("Org-only match must never auto-select for credentials", SmsAutoMatchPolicy.resolve(partialParsed, orgOnlyMatches).selectedPostId)
    }
}
