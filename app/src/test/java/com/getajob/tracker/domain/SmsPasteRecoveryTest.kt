package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.ui.components.SmsPasteFailureReason
import com.getajob.tracker.ui.components.SmsPasteRecoveryHelper
import com.getajob.tracker.ui.util.ClipboardReadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM verification suite for Part 1 (SMS Paste Failure Recovery).
 * Never contains real personal credentials or mobile numbers.
 */
class SmsPasteRecoveryTest {

    private fun job(id: String, org: String, title: String) = JobPostEntity(
        postPrimaryId = id,
        orgName = org,
        shortName = org,
        postTitle = title,
        postTitleBn = null,
        rawVacancyText = "10",
        parsedVacancy = 10,
        applicationUrl = "https://example.test/$id",
        publishedAt = 1_798_000_000_000L,
        deadlineAt = 1_800_000_000_000L,
        firstSeenAt = 1_798_000_000_000L
    )

    @Test
    fun validBengaliAndEnglishSms_parseCleanlyWithoutRecovery() {
        val bn = "APPLICANT A, এর মাধ্যমে ACC এর Data Entry/Control Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: TESTU123 এবং পাসওয়ার্ড: TESTP456. Powered by Teletalk."
        val (p1, r1) = SmsPasteRecoveryHelper.parseOrRecover(bn)
        assertNotNull(p1)
        assertNull(r1)
        assertEquals("TESTU123", p1!!.userId)
        assertEquals("TESTP456", p1.password)

        val en = "Congrats! APPLICANT B, payment completed for Surveyor of LGED through . User: ABC12345 and Pass: XYZ98765. Powered by Teletalk."
        val (p2, r2) = SmsPasteRecoveryHelper.parseOrRecover(en)
        assertNotNull(p2)
        assertNull(r2)
        assertEquals("ABC12345", p2!!.userId)
        assertEquals("XYZ98765", p2.password)
    }

    @Test
    fun malformedUnsupportedMissingAndEmptySms_triggerAccurateRecoveryReasons() {
        // Empty input
        val (pEmpty, rEmpty) = SmsPasteRecoveryHelper.parseOrRecover("   ")
        assertNull(pEmpty)
        assertEquals(SmsPasteFailureReason.EMPTY_INPUT, rEmpty?.reason)

        // Unsupported unrelated text
        val (pUnsup, rUnsup) = SmsPasteRecoveryHelper.parseOrRecover("Your OTP is 123456 for online shopping.")
        assertNull(pUnsup)
        assertEquals(SmsPasteFailureReason.UNSUPPORTED_FORMAT, rUnsup?.reason)

        // Missing password (mentions user only, no teletalk/16222)
        val (pMissingPass, rMissingPass) = SmsPasteRecoveryHelper.parseOrRecover("User: AB12")
        assertNull(pMissingPass)
        assertEquals(SmsPasteFailureReason.MISSING_FIELDS, rMissingPass?.reason)

        // Missing user ID (mentions pass only)
        val (pMissingUser, rMissingUser) = SmsPasteRecoveryHelper.parseOrRecover("Password: ")
        assertNull(pMissingUser)
        assertEquals(SmsPasteFailureReason.MISSING_FIELDS, rMissingUser?.reason)

        // Malformed mentioning both labels without extractable tokens
        val (pMalformed, rMalformed) = SmsPasteRecoveryHelper.parseOrRecover("User:  and Pass:  Teletalk payment failed")
        assertNull(pMalformed)
        assertEquals(SmsPasteFailureReason.MALFORMED, rMalformed?.reason)
    }

    @Test
    fun clipboardResults_emptyNonTextError_preserveExistingInput_andValidInserts() {
        val existing = "User: EDITME"

        val (tEmpty, mEmpty) = SmsPasteRecoveryHelper.applyClipboardResult(existing, ClipboardReadResult.Empty)
        assertEquals(existing, tEmpty)
        assertNotNull(mEmpty)

        val (tNonText, mNonText) = SmsPasteRecoveryHelper.applyClipboardResult(existing, ClipboardReadResult.NonText)
        assertEquals(existing, tNonText)
        assertNotNull(mNonText)

        val (tErr, mErr) = SmsPasteRecoveryHelper.applyClipboardResult(existing, ClipboardReadResult.AccessError("SecurityException"))
        assertEquals(existing, tErr)
        assertNotNull(mErr)

        val validClip = "16222 User: U9876543 Pass: P1234567"
        val (tOk, mOk) = SmsPasteRecoveryHelper.applyClipboardResult(existing, ClipboardReadResult.Success(validClip))
        assertEquals(validClip, tOk)
        assertNull(mOk)
    }

    @Test
    fun editAndRetryFlow_failedRetryKeepsRecovery_successfulRetryExtractsCleanly() {
        // Initial malformed text
        val broken = "16222 payment completed. User: U999888"
        val (firstAttempt, rec1) = SmsPasteRecoveryHelper.parseOrRecover(broken)
        assertNotNull(firstAttempt) // partial 16222 + User ID is recoverable — check missing password scenario!
        assertNull(firstAttempt!!.password)
        assertNull(rec1)

        // Totally broken text -> recovery
        val badRetry = "broken sms text without fields"
        val (failedRetry, rec2) = SmsPasteRecoveryHelper.parseOrRecover(badRetry)
        assertNull(failedRetry)
        assertNotNull(rec2)

        // User edits text & retries -> succeeds!
        val edited = "16222 payment completed. User: U999888 Pass: P777666"
        val (okRetry, rec3) = SmsPasteRecoveryHelper.parseOrRecover(edited)
        assertNotNull(okRetry)
        assertNull(rec3)
        assertEquals("U999888", okRetry!!.userId)
        assertEquals("P777666", okRetry.password)
    }

    @Test
    fun unrelatedPostConflictDetection_andNoSilentClipboardReadContracts() {
        val accJob = job("1", "ACC", "Data Entry/Control Operator")
        val lgedJob = job("2", "LGED", "Surveyor")
        val (parsed, _) = SmsPasteRecoveryHelper.parseOrRecover(
            "APPLICANT, এর মাধ্যমে ACC এর Data Entry/Control Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DYXSW7G5 এবং পাসওয়ার্ড: E546967K. Powered by Teletalk."
        )
        assertNotNull(parsed)
        assertFalse(parsed!!.conflictsWithJob(accJob))
        assertTrue(parsed.conflictsWithJob(lgedJob))

        // Verify recovery dialog opens EMPTY with placeholder only, "Paste" button (NOT "Extract"),
        // automatic focus/keyboard, and ZERO silent clipboard reads during initialization!
        val dialogSrc = File("src/main/java/com/getajob/tracker/ui/components/SmsPasteRecoveryDialog.kt").readText()
        assertTrue(dialogSrc.contains("var rawSms by remember { mutableStateOf(\"\") }"))
        assertTrue(dialogSrc.contains("placeholder = { Text(\"Paste Teletalk SMS here\") }"))
        assertTrue(dialogSrc.contains("text = \"Paste\","))
        assertFalse("Recovery button must be named Paste, not Extract", dialogSrc.contains("text = \"Extract\""))
        assertTrue(dialogSrc.contains("focusRequester.requestFocus()"))
        assertTrue(dialogSrc.contains("keyboardController?.show()"))
        assertTrue(dialogSrc.contains("initialParsed"))
        assertTrue("Duplicate submission guard required on Save", dialogSrc.contains("isSubmitting"))
        assertFalse("LaunchedEffect must NEVER silently read clipboard!", dialogSrc.substringBefore("AlertDialog").contains("ClipboardHelper"))

        // Verify parseOrRecover NEVER pre-fills failed text into recovery initialText
        val (_, rec) = SmsPasteRecoveryHelper.parseOrRecover("unsupported random clipboard text")
        assertNotNull(rec)
        assertEquals("", rec!!.initialText)

        // Verify RESTORED one-tap explicit Paste SMS workflow + fallback recovery in BOTH screens!
        val detailSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        assertTrue("JobDetail Paste SMS must read clipboard on explicit tap", detailSrc.contains("ClipboardHelper.readTextResult(context)"))
        assertTrue("JobDetail must open review directly via initialParsed", detailSrc.contains("pasteSmsInitialParsed = autoParsed"))
        assertTrue("JobDetail must fall back to recovery on parse error", detailSrc.contains("pasteSmsInitialError = recovery?.message"))
        assertFalse("JobDetail must NOT pass failed clipboard text into recovery field", detailSrc.contains("pasteSmsInitialText"))

        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue("Documents Paste SMS must read clipboard on explicit tap", docsSrc.contains("ClipboardHelper.readTextResult(context)"))
        assertTrue("Documents must jump straight to startSharedSmsImport on valid SMS", docsSrc.contains("viewModel.startSharedSmsImport(clipRes.text)"))
        assertTrue("Documents must fall back to recovery on parse error", docsSrc.contains("manualPasteInitialError = recovery?.message"))
        assertFalse("Documents must NOT pass failed clipboard text into recovery field", docsSrc.contains("manualPasteInitialText"))

        // Verify duplicate submission guard in DocumentsViewModel.confirmSmsCredential
        val vmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(vmSrc.contains("isConfirmingSms.compareAndSet(false, true)"))
    }

    @Test
    fun pasteButton_readsClipboardWhenEmpty_autoExtracts_andNeverOverwritesManualInput() {
        var clipReads = 0
        val validSms = "16222 Payment completed for ACC. User: U1122334 Pass: P9988776."

        // 1. Empty field + valid clipboard -> reads clipboard once & immediately extracts!
        val ok = SmsPasteRecoveryHelper.handlePasteAction("") {
            clipReads++
            ClipboardReadResult.Success(validSms)
        }
        assertEquals(1, clipReads)
        assertNotNull(ok.parsed)
        assertEquals("U1122334", ok.parsed!!.userId)
        assertEquals("P9988776", ok.parsed!!.password)
        assertNull(ok.errorMessage)

        // 2. Empty field + invalid clipboard -> returns error, no parsed credentials
        val badClip = SmsPasteRecoveryHelper.handlePasteAction("") {
            ClipboardReadResult.Success("random shopping OTP 4455")
        }
        assertNull(badClip.parsed)
        assertNotNull(badClip.errorMessage)

        // 3. Empty field + empty/non-text/access-error clipboard -> preserves empty field + error
        val emptyClip = SmsPasteRecoveryHelper.handlePasteAction("") { ClipboardReadResult.Empty }
        assertEquals("", emptyClip.nextInput)
        assertNull(emptyClip.parsed)
        assertNotNull(emptyClip.errorMessage)

        // 4. Manually entered/pasted VALID SMS -> parses directly WITHOUT reading unrelated clipboard!
        clipReads = 0
        val manualOk = SmsPasteRecoveryHelper.handlePasteAction(validSms) {
            clipReads++
            ClipboardReadResult.Success("unrelated clipboard")
        }
        assertEquals("Must NOT read clipboard when user already typed/pasted text", 0, clipReads)
        assertNotNull(manualOk.parsed)
        assertEquals("U1122334", manualOk.parsed!!.userId)

        // 5. Manually entered INVALID SMS -> preserves exact manual text untouched WITHOUT overwriting!
        clipReads = 0
        val manualText = "my partial manual sms draft"
        val manualBad = SmsPasteRecoveryHelper.handlePasteAction(manualText) {
            clipReads++
            ClipboardReadResult.Success("unrelated clipboard")
        }
        assertEquals(0, clipReads)
        assertEquals(manualText, manualBad.nextInput)
        assertNull(manualBad.parsed)
        assertNotNull(manualBad.errorMessage)
    }

    @Test
    fun mobileNumberIsNeverExtractedAsUserIdOrPassword() {
        val smsWithPhone = "16222 Mobile: 01700000000. Payment completed for ACC. User: U4567890 Pass: P9876543. Contact 01800000000."
        val (parsed, recovery) = SmsPasteRecoveryHelper.parseOrRecover(smsWithPhone)
        assertNotNull(parsed)
        assertNull(recovery)
        assertEquals("U4567890", parsed!!.userId)
        assertEquals("P9876543", parsed.password)
        assertFalse(parsed.toString().contains("01700000000"))
        assertFalse(parsed.toString().contains("01800000000"))
    }
}
