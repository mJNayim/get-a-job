package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.SharedCircularStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Production validation suite for Bengali & English one-post application restriction detection.
 *
 * Includes a manually labeled 28-fixture corpus measuring precision, recall, false-positive rate,
 * false-negative rate, and negative-classification reliability, plus coverage safeguards,
 * conflict handling, conditional wording, analysisVersion upgrades, and staleness guards.
 */
class OnePostRuleProductionCorpusTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class CorpusCase(
        val id: String,
        val pages: List<Pair<Int, String>>,
        val expected: RuleDetectionStatus,
        val expectedPage: Int? = null,
        val expectConditional: Boolean = false,
        val totalPages: Int = pages.size,
        val unreadablePages: List<Int> = emptyList(),
        val failedPages: List<Int> = emptyList(),
        val ocrAvailable: Boolean = true,
        val ocrFailed: Boolean = false
    )

    private val richFillerBn =
        "বাংলাদেশ সরকারি নিয়োগ বিজ্ঞপ্তি ২০২৬। সকল যোগ্য প্রার্থী অনলাইনের মাধ্যমে নির্ধারিত সময়সীমার মধ্যে আবেদন করতে পারবেন। বিস্তারিত তথ্য ও প্রবেশপত্র সংক্রান্ত বিজ্ঞপ্তি ওয়েবসাইটে প্রকাশ করা হবে।"
    private val richFillerEn =
        "Government recruitment circular 2026. Eligible candidates must submit applications online before the deadline. Admit cards and exam schedules will be published on the official portal."

    private fun buildCorpus(): List<CorpusCase> = listOf(
        // --- TRUE POSITIVES (Bengali exact & semantic variants) ---
        CorpusCase("TP01_bn_exact", listOf(1 to "$richFillerBn একাধিক পদে আবেদন করা যাবে না।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP02_bn_candidate_cannot", listOf(1 to "$richFillerBn একজন প্রার্থী একাধিক পদে আবেদন করতে পারবেন না।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP03_bn_shudhu_ekti", listOf(1 to "$richFillerBn শুধুমাত্র একটি পদে আবেদন করা যাবে।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP04_bn_kebal_ekti", listOf(1 to "$richFillerBn একজন প্রার্থী কেবল একটি পদে আবেদন করতে পারবেন।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP05_bn_hed_real_p2", listOf(1 to richFillerBn, 2 to "শর্তাবলী (জ): একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"), RuleDetectionStatus.DETECTED, 2),
        CorpusCase("TP06_bn_ekti_beshi", listOf(1 to "$richFillerBn একজন প্রার্থী একটির বেশি পদে আবেদন করতে পারবেন না।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP07_bn_ekti_odhik", listOf(1 to "$richFillerBn একটির অধিক পদে আবেদন গ্রহণযোগ্য নয়।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP08_bn_multi_cancelled", listOf(1 to "$richFillerBn একাধিক পদের জন্য আবেদন বাতিল বলে গণ্য হবে।"), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP09_bn_split_lines_ocr", listOf(2 to "নির্দেশনা:\nএকা ধিক পদে\nআবে দন করা\nযাবেনা |"), RuleDetectionStatus.DETECTED, 2),
        CorpusCase("TP10_bn_footnote_p4", listOf(1 to richFillerBn, 2 to richFillerBn, 3 to richFillerBn, 4 to "বি.দ্র.: শুধু মাত্র এক টি পদে ই আবেদন করা যাবে।"), RuleDetectionStatus.DETECTED, 4),
        CorpusCase("TP11_bn_conditional", listOf(2 to "$richFillerBn তবে শর্তসাপেক্ষে একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"), RuleDetectionStatus.DETECTED, 2, expectConditional = true),
        CorpusCase("TP12_bn_zero_width_split_matra", listOf(1 to "\u200Bএকজন প্রার্থী ক\u09C7\u09BEনভাবে\uFEFF শুধুমাত্র একটি পদে আবেদন করা যাবে"), RuleDetectionStatus.DETECTED, 1),

        // --- TRUE POSITIVES (English equivalents) ---
        CorpusCase("TP13_en_may_only_one", listOf(1 to "$richFillerEn A candidate may apply for only one post."), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP14_en_cannot_more_than_one", listOf(1 to "$richFillerEn Applicants cannot apply for more than one post."), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP15_en_only_one_app_permitted", listOf(1 to "$richFillerEn Only one application is permitted per candidate."), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP16_en_only_one_post_permitted", listOf(1 to "$richFillerEn Only one post is permitted per candidate."), RuleDetectionStatus.DETECTED, 1),
        CorpusCase("TP17_en_multiple_not_allowed", listOf(3 to "$richFillerEn Multiple applications are not allowed."), RuleDetectionStatus.DETECTED, 3),
        CorpusCase("TP18_en_conditional", listOf(1 to "$richFillerEn Subject to age limits, applicants cannot apply for more than one post."), RuleDetectionStatus.DETECTED, 1, expectConditional = true),

        // --- TRUE NEGATIVES (No restriction — must NOT false-positive!) ---
        CorpusCase("TN01_bn_clean_no_rule", listOf(1 to richFillerBn, 2 to "আবেদন ফি অফেরতযোগ্য। অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।"), RuleDetectionStatus.NO_MATCH),
        CorpusCase("TN02_bn_mentions_multiple_posts_table", listOf(1 to "$richFillerBn এই বিজ্ঞপ্তিতে একাধিক পদের নাম ও বেতন স্কেল নিচে দেওয়া হলো।"), RuleDetectionStatus.NO_MATCH),
        CorpusCase("TN03_bn_explicit_permission", listOf(1 to "$richFillerBn যোগ্যতা সাপেক্ষে একজন প্রার্থী একাধিক পদে আবেদন করতে পারবেন।"), RuleDetectionStatus.NO_MATCH),
        CorpusCase("TN04_bn_separate_fee_permission", listOf(1 to "$richFillerBn ভিন্ন ভিন্ন পদের জন্য পৃথকভাবে আবেদন করা যাবে।"), RuleDetectionStatus.NO_MATCH),
        CorpusCase("TN05_en_clean_no_rule", listOf(1 to richFillerEn), RuleDetectionStatus.NO_MATCH),
        CorpusCase("TN06_en_explicit_permission", listOf(1 to "$richFillerEn Candidates may apply for multiple posts if eligible."), RuleDetectionStatus.NO_MATCH),

        // --- CONFLICTING & UNABLE TO VERIFY (NEVER collapse to NO_MATCH!) ---
        CorpusCase(
            "CF01_bn_conflict",
            listOf(
                1 to "$richFillerBn একাধিক পদে আবেদন করা যাবে না।",
                2 to "যোগ্যতা সাপেক্ষে একাধিক পদে আবেদন করতে পারবেন।"
            ),
            RuleDetectionStatus.CONFLICTING
        ),
        CorpusCase(
            "CF02_en_conflict",
            listOf(
                1 to "$richFillerEn Applicants cannot apply for more than one post.",
                2 to "Candidates may apply for multiple posts."
            ),
            RuleDetectionStatus.CONFLICTING
        ),
        CorpusCase(
            "UV01_truncated_pages",
            listOf(1 to richFillerBn, 2 to richFillerBn),
            RuleDetectionStatus.UNABLE_TO_VERIFY,
            totalPages = 4
        ),
        CorpusCase(
            "UV02_unreadable_page",
            listOf(1 to richFillerBn, 2 to "###"),
            RuleDetectionStatus.UNABLE_TO_VERIFY,
            totalPages = 2,
            unreadablePages = listOf(2)
        )
    )

    @Test
    fun corpusAccuracyReport_measuresPrecisionRecallFpFnAndNegativeReliability() {
        val corpus = buildCorpus()
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        var conflictCorrect = 0
        var verifyCorrect = 0

        for (case in corpus) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = case.pages,
                ocrAvailable = case.ocrAvailable,
                ocrFailed = case.ocrFailed,
                minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
                totalPages = case.totalPages,
                unreadablePages = case.unreadablePages,
                failedPages = case.failedPages
            )
            assertEquals("Case ${case.id} status mismatch (note=${report.note}, reason=${report.verificationReason})", case.expected, report.status)
            assertEquals(CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION, report.analysisVersion)

            if (case.expected == RuleDetectionStatus.DETECTED) {
                assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
                if (case.expectedPage != null) {
                    assertEquals("Case ${case.id} wrong page", case.expectedPage, report.primaryMultiAppWarning?.pageNumber)
                }
                if (case.expectConditional) {
                    assertTrue("Case ${case.id} should flag conditional", report.hasConditionalRestriction)
                }
                tp++
            } else if (case.expected == RuleDetectionStatus.NO_MATCH) {
                assertEquals(MultiAppPolicy.NOT_VERIFIED, report.multiAppPolicy)
                assertTrue(report.coverageComplete)
                assertEquals(CircularRuleDetectionReport.NO_RESTRICTION_MESSAGE, report.note)
                assertFalse(report.note.contains("not verified", ignoreCase = true))
                assertFalse(report.note.contains("allowed", ignoreCase = true))
                tn++
            } else if (case.expected == RuleDetectionStatus.CONFLICTING) {
                assertTrue(report.hasConflict)
                assertTrue(report.matches.isNotEmpty())
                assertTrue(report.conflictingEvidence.isNotEmpty())
                assertEquals(MultiAppPolicy.NOT_VERIFIED, report.multiAppPolicy)
                conflictCorrect++
            } else if (case.expected == RuleDetectionStatus.UNABLE_TO_VERIFY) {
                assertFalse(report.coverageComplete)
                assertEquals(MultiAppPolicy.NOT_VERIFIED, report.multiAppPolicy)
                assertEquals(CircularRuleDetectionReport.UNABLE_TO_VERIFY_MESSAGE, report.note)
                verifyCorrect++
            }

            if (case.expected != RuleDetectionStatus.DETECTED && report.status == RuleDetectionStatus.DETECTED) fp++
            if (case.expected == RuleDetectionStatus.DETECTED && report.status != RuleDetectionStatus.DETECTED) fn++
        }

        val precision = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 0.0
        val recall = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 0.0
        assertEquals(18, tp)
        assertEquals(6, tn)
        assertEquals(2, conflictCorrect)
        assertEquals(2, verifyCorrect)
        assertEquals(0, fp)
        assertEquals(0, fn)
        assertEquals(1.0, precision, 0.0001)
        assertEquals(1.0, recall, 0.0001)
    }

    @Test
    fun failedPageAndOcrUnavailable_neverReturnNoMatch() {
        val failedPage = CircularRuleDetector.detectAcrossPages(
            pages = listOf(1 to richFillerBn),
            ocrAvailable = true,
            minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
            totalPages = 2,
            failedPages = listOf(2)
        )
        assertEquals(RuleDetectionStatus.UNABLE_TO_VERIFY, failedPage.status)
        assertEquals(listOf(2), failedPage.failedPages)

        val noModel = CircularRuleDetector.detectAcrossPages(
            pages = emptyList(),
            ocrAvailable = false
        )
        assertEquals(RuleDetectionStatus.OCR_UNAVAILABLE, noModel.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, noModel.multiAppPolicy)
    }

    @Test
    fun sharedStore_versionUpgradeTriggersReanalysis_andStalenessGuardProtectsNewerReport() {
        val storeDir = tempFolder.newFolder("shared_store")
        val srcDir = tempFolder.newFolder("src")
        val pdf = File(srcDir, "circ.pdf").apply {
            writeBytes(("%PDF-1.4\n%test-circular\n" + "x".repeat(200)).toByteArray())
        }
        val store = SharedCircularStore(storeDir)
        val entry = store.registerOrReuse(pdf, "post_a", "https://example.teletalk.com.bd/c.pdf", circularId = "CIRC-2026-1")
        // Sibling post shares the exact same circular entry and SHA-256!
        val siblingEntry = store.registerOrReuse(pdf, "post_b", "https://example.teletalk.com.bd/c.pdf", circularId = "CIRC-2026-1")
        assertEquals(entry.sha256, siblingEntry.sha256)

        // Legacy v1 completed report MUST trigger controlled reanalysis after upgrade to v2.
        val legacyV1 = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes,
            analyzedAtEpochMillis = 1_000L,
            analysisVersion = 1
        )
        store.saveOcrReportForHash(entry.sha256, legacyV1)
        val loadedV1 = store.getEntryForHash(entry.sha256)!!
        assertTrue(store.needsOcrAnalysis(loadedV1, store.getFileForHash(entry.sha256)!!))

        // Saving v2 report propagates to BOTH sibling posts.
        val freshV2 = CircularRuleDetectionReport(
            status = RuleDetectionStatus.DETECTED,
            matches = listOf(
                DetectedCircularRule(
                    ruleId = "one_post_kebalmatro_podei",
                    classification = "One position only",
                    phrase = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
                    matchedSnippet = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
                    pageNumber = 2,
                    quality = RuleMatchQuality.EXACT_MATCH
                )
            ),
            multiAppPolicy = MultiAppPolicy.PROHIBITED,
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes,
            analyzedAtEpochMillis = 5_000L,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 4,
            pagesProcessed = 4,
            coverageComplete = true
        )
        store.saveOcrReportForHash(entry.sha256, freshV2)
        val loadedV2 = store.getEntryForHash(entry.sha256)!!
        assertFalse(store.needsOcrAnalysis(loadedV2, store.getFileForHash(entry.sha256)!!))
        val map = store.allOcrReportsByPostId()
        assertEquals(RuleDetectionStatus.DETECTED, map["post_a"]?.status)
        assertEquals(RuleDetectionStatus.DETECTED, map["post_b"]?.status)

        // Stale v1 worker or older v2 worker MUST NOT overwrite newer completed v2 report!
        store.saveOcrReportForHash(entry.sha256, legacyV1.copy(analyzedAtEpochMillis = 99_999L))
        assertEquals(RuleDetectionStatus.DETECTED, store.getEntryForHash(entry.sha256)?.ocrReport?.status)
        store.saveOcrReportForHash(entry.sha256, freshV2.copy(status = RuleDetectionStatus.NO_MATCH, analyzedAtEpochMillis = 4_000L))
        assertEquals(RuleDetectionStatus.DETECTED, store.getEntryForHash(entry.sha256)?.ocrReport?.status)
    }

    @Test
    fun circularRuleDetectionReport_preservesExactCircularWording_neverTemplateOverride() {
        val pageText = "নির্দেশাবলী (জ): একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"
        val report = CircularRuleDetector.detectAcrossPages(
            pages = listOf(2 to pageText),
            ocrAvailable = true,
            totalPages = 2
        )
        assertEquals(RuleDetectionStatus.DETECTED, report.status)
        assertEquals(
            "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
            report.primaryMultiAppWarning?.phrase
        )
        assertEquals(2, report.primaryMultiAppWarning?.pageNumber)
    }

    @Test
    fun pageLimitOver16Pages_withoutRestriction_isUnableToVerifyAndNotRetryable() {
        val pages = (1..16).map { it to richFillerBn }
        val report = CircularRuleDetector.detectAcrossPages(
            pages = pages,
            ocrAvailable = true,
            minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
            totalPages = 20
        )
        assertEquals(RuleDetectionStatus.UNABLE_TO_VERIFY, report.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, report.multiAppPolicy)
        assertEquals(16, report.pagesProcessed)
        assertEquals(20, report.totalPages)
        assertFalse(report.coverageComplete)
        assertTrue(report.isDeterministicPageLimit)
        assertFalse(report.canUserRetry)
        assertEquals(CircularRuleDetectionReport.UNABLE_TO_VERIFY_MESSAGE, report.note)
        assertTrue(report.verificationReason.orEmpty().contains("16 of 20"))
        assertTrue(report.verificationReason.orEmpty().contains("16-page"))
    }

    @Test
    fun pageLimitOver16Pages_withRestrictionOnPage3_stillReportsDetectedWithIncompleteCoverage() {
        val pages = (1..16).map { pageNum ->
            if (pageNum == 3) pageNum to "$richFillerBn একাধিক পদে আবেদন করা যাবে না।"
            else pageNum to richFillerBn
        }
        val report = CircularRuleDetector.detectAcrossPages(
            pages = pages,
            ocrAvailable = true,
            minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
            totalPages = 20
        )
        assertEquals(RuleDetectionStatus.DETECTED, report.status)
        assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
        assertEquals(3, report.primaryMultiAppWarning?.pageNumber)
        assertEquals(16, report.pagesProcessed)
        assertEquals(20, report.totalPages)
        assertFalse(report.coverageComplete)
        assertFalse(report.isDeterministicPageLimit)
        assertFalse(report.canUserRetry)
    }

    @Test
    fun categoryScopedRestrictionAndPermission_reportsConflictingWithScopeNote() {
        val bnReport = CircularRuleDetector.detectAcrossPages(
            pages = listOf(
                1 to "$richFillerBn একজন প্রার্থী কেবলমাত্র একটি পদে আবেদন করতে পারবেন।",
                2 to "বিভাগীয় প্রার্থীদের ক্ষেত্রে একাধিক পদে আবেদন করতে পারবেন।"
            ),
            ocrAvailable = true,
            totalPages = 2
        )
        assertEquals(RuleDetectionStatus.CONFLICTING, bnReport.status)
        assertTrue(bnReport.hasConflict)
        assertTrue(bnReport.hasConditionalRestriction)
        assertTrue(bnReport.note.contains("categories or conditions"))
        assertEquals(MultiAppPolicy.NOT_VERIFIED, bnReport.multiAppPolicy)

        val enReport = CircularRuleDetector.detectAcrossPages(
            pages = listOf(
                1 to "$richFillerEn Applicants cannot apply for more than one post.",
                2 to "Departmental candidates may apply for multiple posts."
            ),
            ocrAvailable = true,
            totalPages = 2
        )
        assertEquals(RuleDetectionStatus.CONFLICTING, enReport.status)
        assertTrue(enReport.hasConflict)
        assertTrue(enReport.hasConditionalRestriction)
        assertTrue(enReport.note.contains("categories or conditions"))
        assertEquals(MultiAppPolicy.NOT_VERIFIED, enReport.multiAppPolicy)
    }

    @Test
    fun similarNonRestrictingWording_doesNotFalsePositive() {
        val cases = listOf(
            "bn_single_form_info" to "$richFillerBn একটি আবেদন ফরমে একাধিক পদের তথ্য পূরণ করার প্রয়োজন নেই।",
            "en_fee_per_post" to "$richFillerEn Candidates pay one exam fee per post when submitting applications.",
            "en_apply_separately" to "$richFillerEn Candidates may apply separately for each post if qualified."
        )
        for ((id, text) in cases) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(1 to text),
                ocrAvailable = true,
                minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
                totalPages = 1
            )
            assertEquals("Case $id should be NO_MATCH", RuleDetectionStatus.NO_MATCH, report.status)
            assertEquals(CircularRuleDetectionReport.NO_RESTRICTION_MESSAGE, report.note)
            assertFalse(report.note.contains("not verified", ignoreCase = true))
        }
    }

    @Test
    fun markOcrPendingWithoutForce_preservesCompletedV2Report() {
        val storeDir = tempFolder.newFolder("shared_store_retry_safe")
        val srcDir = tempFolder.newFolder("src_retry_safe")
        val pdf = File(srcDir, "circ_safe.pdf").apply {
            writeBytes(("%PDF-1.4\n%retry-safe-circular\n" + "y".repeat(200)).toByteArray())
        }
        val store = SharedCircularStore(storeDir)
        val entry = store.registerOrReuse(pdf, "post_1", "https://example.teletalk.com.bd/s.pdf", circularId = "CIRC-SAFE-1")
        val completed = CircularRuleDetectionReport(
            status = RuleDetectionStatus.DETECTED,
            matches = listOf(
                DetectedCircularRule(
                    ruleId = "one_post_multi_not_allowed",
                    classification = "One position only",
                    phrase = "একাধিক পদে আবেদন করা যাবে না",
                    matchedSnippet = "একাধিক পদে আবেদন করা যাবে না",
                    pageNumber = 1,
                    quality = RuleMatchQuality.EXACT_MATCH
                )
            ),
            multiAppPolicy = MultiAppPolicy.PROHIBITED,
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes,
            analyzedAtEpochMillis = 10_000L,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 2,
            pagesProcessed = 2,
            coverageComplete = true
        )
        store.saveOcrReportForHash(entry.sha256, completed)
        // Interrupted/duplicate retry with force=false must NOT overwrite valid v2 report with PENDING.
        store.markOcrPendingForHash(entry.sha256, force = false)
        val after = store.getEntryForHash(entry.sha256)?.ocrReport
        assertEquals(RuleDetectionStatus.DETECTED, after?.status)
        assertEquals(MultiAppPolicy.PROHIBITED, after?.multiAppPolicy)
        assertEquals(10_000L, after?.analyzedAtEpochMillis)
    }

    @Test
    fun attachLineBox_highlightsClauseJ_neverPrecedingClauseChha() {
        val clauseChha = "(ছ) অনলাইন ব্যতীত অন্য কোনো মাধ্যমে আবেদন গ্রহণ করা হবে না।"
        val clauseJa = "(জ) একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"
        val boxChha = NormalizedRect(0.10f, 0.30f, 0.70f, 0.33f)
        val boxJa = NormalizedRect(0.10f, 0.34f, 0.72f, 0.37f)
        val page2Text = "$clauseChha\n$clauseJa"

        val report = CircularRuleDetector.detectAcrossPagesWithLines(
            pages = listOf(1 to richFillerBn, 2 to page2Text),
            lineBoxesByPage = mapOf(
                2 to listOf(
                    CircularLineBox(text = clauseChha, rect = boxChha),
                    CircularLineBox(text = clauseJa, rect = boxJa)
                )
            ),
            ocrAvailable = true,
            totalPages = 2
        )

        assertEquals(RuleDetectionStatus.DETECTED, report.status)
        val match = report.primaryMultiAppWarning!!
        assertEquals(2, match.pageNumber)
        assertEquals(clauseJa, match.matchedLineText)
        assertEquals(boxJa, match.boundingBox)
        assertFalse(match.matchedLineText.orEmpty().contains("অনলাইন ব্যতীত"))
    }

    @Test
    fun legacyOrIncompleteNoMatch_isNeverVerifiedNoRestriction() {
        val legacyV1 = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            analysisVersion = 1,
            totalPages = 0,
            pagesProcessed = 0,
            coverageComplete = false
        )
        assertFalse(legacyV1.isVerifiedNoRestriction)

        val currentIncomplete = legacyV1.copy(
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 3,
            pagesProcessed = 2,
            coverageComplete = false
        )
        assertFalse(currentIncomplete.isVerifiedNoRestriction)

        val verifiedCurrent = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 3,
            pagesProcessed = 3,
            coverageComplete = true
        )
        assertTrue(verifiedCurrent.isVerifiedNoRestriction)

        val lowConfidenceComplete = verifiedCurrent.copy(lowConfidencePages = listOf(2))
        assertFalse(lowConfidenceComplete.isVerifiedNoRestriction)
    }

    @Test
    fun bengaliNormalizer_doesNotDoubleNukta_andStripsJoinersOnlyForMatching() {
        val normalized = BengaliTextNormalizer.normalizeForMatching("এটি গ্রহণযোগ্য নয়।")
        assertFalse("Must never insert double nukta", normalized.contains("নয়\u09BC"))
        assertTrue(normalized.contains("নয়"))

        val withMissingNukta = BengaliTextNormalizer.normalizeForMatching("এটি গ্রহণযোগ্য নয")
        assertTrue(withMissingNukta.contains("নয়"))

        val withJoiners = "একা\u200Cধিক পদে\u200D আবেদন করা যাবে না।"
        val display = BengaliTextNormalizer.normalize(withJoiners)
        assertTrue("Display normalization keeps joiners untouched", display.contains("\u200C"))
        val matchForm = BengaliTextNormalizer.normalizeForMatching(withJoiners)
        assertFalse("Matching form strips joiners", matchForm.contains("\u200C") || matchForm.contains("\u200D"))
        val report = CircularRuleDetector.detectAcrossPages(
            pages = listOf(1 to withJoiners),
            ocrAvailable = true,
            totalPages = 1
        )
        assertEquals(RuleDetectionStatus.DETECTED, report.status)
    }

    @Test
    fun numeralOneAndAllCancelledForms_areDetectedInBengaliAndEnglish() {
        val bnCases = listOf(
            "একজন প্রার্থী কেবল ১টি পদে আবেদন করতে পারবেন।",
            "শুধুমাত্র ১ (এক) টি পদে আবেদন করা যাবে।",
            "একাধিক পদে আবেদন করলে সকল আবেদন বাতিল বলে গণ্য হবে।"
        )
        for (text in bnCases) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(1 to "$richFillerBn $text"),
                ocrAvailable = true,
                totalPages = 1
            )
            assertEquals("Should detect: $text", RuleDetectionStatus.DETECTED, report.status)
        }
        val enCases = listOf(
            "Only 1 post is permitted per candidate.",
            "Applicants shall not apply for more than 1 post.",
            "Multiple applications will be cancelled."
        )
        for (text in enCases) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(1 to "$richFillerEn $text"),
                ocrAvailable = true,
                totalPages = 1
            )
            assertEquals("Should detect EN: $text", RuleDetectionStatus.DETECTED, report.status)
        }
    }

    @Test
    fun semanticScope_separatesDepartmentalVsGeneral_andIgnoresSeparateCircular() {
        // 1. Disjoint scopes (departmental restricted, general permitted) -> NOT a conflict!
        val disjoint = CircularRuleDetector.detectAcrossPages(
            pages = listOf(
                1 to "$richFillerBn সাধারণ প্রার্থীরা একাধিক পদে আবেদন করতে পারবেন।",
                2 to "বিভাগীয় প্রার্থীদের ক্ষেত্রে একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"
            ),
            ocrAvailable = true,
            totalPages = 2
        )
        assertEquals(RuleDetectionStatus.UNABLE_TO_VERIFY, disjoint.status)
        assertFalse(disjoint.hasConflict)
        assertTrue(disjoint.isCategoryScopedRule)
        assertFalse(disjoint.canUserRetry)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, disjoint.multiAppPolicy)
        assertTrue(disjoint.matches.isNotEmpty())
        assertTrue(disjoint.conflictingEvidence.isNotEmpty())

        // 2. Category-specific restriction alone -> NEVER universal PROHIBITED!
        val deptOnly = CircularRuleDetector.detectAcrossPages(
            pages = listOf(1 to "$richFillerBn বিভাগীয় প্রার্থীদের ক্ষেত্রে একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"),
            ocrAvailable = true,
            totalPages = 1
        )
        assertEquals(RuleDetectionStatus.UNABLE_TO_VERIFY, deptOnly.status)
        assertTrue(deptOnly.isCategoryScopedRule)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, deptOnly.multiAppPolicy)
        assertEquals(1, deptOnly.matches.size)

        // 3. Separate circular permission MUST NOT conflict with this circular's restriction!
        val separateCircular = CircularRuleDetector.detectAcrossPages(
            pages = listOf(
                1 to "$richFillerBn একাধিক পদে আবেদন করা যাবে না।",
                2 to "ভিন্ন ভিন্ন বিজ্ঞপ্তিতে একাধিক পদে আবেদন করতে পারবেন।"
            ),
            ocrAvailable = true,
            totalPages = 2
        )
        assertEquals(RuleDetectionStatus.DETECTED, separateCircular.status)
        assertEquals(MultiAppPolicy.PROHIBITED, separateCircular.multiAppPolicy)
        assertFalse(separateCircular.hasConflict)
    }

    @Test
    fun lowConfidencePages_preventVerifiedNegative_andPreserveMetrics() {
        val report = CircularRuleDetector.detectAcrossPages(
            pages = listOf(1 to richFillerBn, 2 to richFillerBn),
            ocrAvailable = true,
            minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
            totalPages = 2,
            lowConfidencePages = listOf(2),
            meanOcrConfidence = 58
        )
        assertEquals(RuleDetectionStatus.UNABLE_TO_VERIFY, report.status)
        assertFalse(report.isVerifiedNoRestriction)
        assertEquals(58, report.meanOcrConfidence)
        assertEquals(listOf(2), report.lowConfidencePages)
        assertTrue(report.verificationReason.orEmpty().contains("low OCR confidence"))
    }

    @Test
    fun cmapDecoder_mixedOneByteAndTwoByte_preservesTwoByteBengaliWidth() {
        val cmap = """
            beginbfchar
            <0001> <0995>
            <0002> <09BE>
            <0003> <09AE>
            <20> <0020>
            endbfchar
        """.trimIndent()
        val table = com.getajob.tracker.data.doc.PdfToUnicodeDecoder.parseCMaps(listOf(cmap))
        assertEquals(2, table.codeByteLength)
        assertEquals("কাম", table.decodeHexString("000100020003"))
    }

    @Test
    fun ocrPreprocessor_flattensShadowedGradient_withoutTouchingUniformScan() {
        val w = 128
        val h = 128
        val uniform = IntArray(w * h) { idx ->
            val y = idx / w
            val x = idx % w
            val v = if (x in 40..50 && y in 40..80) 20 else 250
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val uniformStats = com.getajob.tracker.data.doc.OcrImagePreprocessor.enhancePixels(uniform, w, h)
        assertFalse("Uniform clean scan must skip shadow flattening", uniformStats.appliedIlluminationFlatten)

        val shadowed = IntArray(w * h) { idx ->
            val y = idx / w
            val x = idx % w
            val bg = if (x < w / 2) 125 else 245
            val v = if (x in 20..26 && y in 40..80) (bg - 70).coerceAtLeast(0) else bg
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val shadowStats = com.getajob.tracker.data.doc.OcrImagePreprocessor.enhancePixels(shadowed, w, h)
        assertTrue("Shadowed scan should trigger illumination flattening", shadowStats.appliedIlluminationFlatten)
    }

    @Test
    fun failedRetry_neverOverwritesValidCurrentReport_norCreatesVerifiedNegative() {
        val storeDir = tempFolder.newFolder("shared_store_fail_guard")
        val srcDir = tempFolder.newFolder("src_fail_guard")
        val pdf = File(srcDir, "circ_guard.pdf").apply {
            writeBytes(("%PDF-1.4\n%fail-guard-circular\n" + "z".repeat(200)).toByteArray())
        }
        val store = SharedCircularStore(storeDir)
        val entry = store.registerOrReuse(pdf, "post_guard", "https://example.teletalk.com.bd/g.pdf", circularId = "CIRC-GUARD-1")
        val validNoMatch = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes,
            analyzedAtEpochMillis = 20_000L,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 3,
            pagesProcessed = 3,
            coverageComplete = true
        )
        store.saveOcrReportForHash(entry.sha256, validNoMatch)

        val failedAttempt = CircularRuleDetectionReport(
            status = RuleDetectionStatus.OCR_FAILED,
            matches = emptyList(),
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes,
            analyzedAtEpochMillis = 25_000L,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
        )
        assertFalse(failedAttempt.isVerifiedNoRestriction)
        // Even with allowOverwriteNewer=true, a failed retry MUST preserve the valid v4 report.
        store.saveOcrReportForHash(entry.sha256, failedAttempt, allowOverwriteNewer = true)
        val afterFail = store.getEntryForHash(entry.sha256)?.ocrReport
        assertEquals(RuleDetectionStatus.NO_MATCH, afterFail?.status)
        assertTrue(afterFail?.isVerifiedNoRestriction == true)
        assertEquals(20_000L, afterFail?.analyzedAtEpochMillis)

        // Stale v4 worker MUST NOT overwrite v5 report.
        val staleV4 = validNoMatch.copy(
            status = RuleDetectionStatus.DETECTED,
            analysisVersion = 4,
            analyzedAtEpochMillis = 30_000L
        )
        store.saveOcrReportForHash(entry.sha256, staleV4)
        assertEquals(RuleDetectionStatus.NO_MATCH, store.getEntryForHash(entry.sha256)?.ocrReport?.status)
        assertEquals(CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION, store.getEntryForHash(entry.sha256)?.ocrReport?.analysisVersion)
    }

    @Test
    fun version5Compatibility_invalidatesLegacyV1ToV4Negatives_reusesCacheAndSiblings_andPreservesDetectedHistory() {
        val storeDir = tempFolder.newFolder("shared_store_v5_compat")
        val srcDir = tempFolder.newFolder("src_v5_compat")
        val pdf = File(srcDir, "circ_v5.pdf").apply {
            writeBytes(("%PDF-1.4\n%v5-compat-circular\n" + "q".repeat(220)).toByteArray())
        }
        val store = SharedCircularStore(storeDir)
        val entryA = store.registerOrReuse(pdf, "post_v5_a", "https://example.teletalk.com.bd/v5.pdf", circularId = "CIRC-V5-1")
        val entryB = store.registerOrReuse(pdf, "post_v5_b", "https://example.teletalk.com.bd/v5.pdf", circularId = "CIRC-V5-1")
        assertEquals(entryA.sha256, entryB.sha256)
        val cachedFile = store.getFileForHash(entryA.sha256)!!

        // Legacy v1-v3 AND prior v4 NO_MATCH reports MUST NOT appear verified under v5,
        // and MUST trigger reanalysis from the already-cached PDF.
        for (oldVer in 1..4) {
            val oldNeg = CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                sourceUrlOrHash = entryA.sha256,
                sourceSizeBytes = entryA.sizeBytes,
                analyzedAtEpochMillis = 1_000L * oldVer,
                analysisVersion = oldVer,
                totalPages = 3,
                pagesProcessed = 3,
                coverageComplete = true,
                lowConfidencePages = emptyList()
            )
            assertFalse("v$oldVer NO_MATCH must not be verified under v5", oldNeg.isVerifiedNoRestriction)
            store.saveOcrReportForHash(entryA.sha256, oldNeg, allowOverwriteNewer = true)
            assertTrue("v$oldVer NO_MATCH must trigger reanalysis", store.needsOcrAnalysis(store.getEntryForHash(entryA.sha256)!!, cachedFile))
        }

        // Prior v4 DETECTED remains preserved if a v5 retry fails, and still triggers upgrade to v5.
        val oldV4Detected = CircularRuleDetectionReport(
            status = RuleDetectionStatus.DETECTED,
            matches = listOf(
                DetectedCircularRule(
                    ruleId = "one_post_kebalmatro_podei",
                    classification = "One position only",
                    phrase = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
                    matchedSnippet = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
                    pageNumber = 2,
                    quality = RuleMatchQuality.EXACT_MATCH
                )
            ),
            multiAppPolicy = MultiAppPolicy.PROHIBITED,
            sourceUrlOrHash = entryA.sha256,
            sourceSizeBytes = entryA.sizeBytes,
            analyzedAtEpochMillis = 4_000L,
            analysisVersion = 4,
            totalPages = 4,
            pagesProcessed = 4,
            coverageComplete = true
        )
        store.saveOcrReportForHash(entryA.sha256, oldV4Detected, allowOverwriteNewer = true)
        assertTrue(store.needsOcrAnalysis(store.getEntryForHash(entryA.sha256)!!, cachedFile))
        val failedV5 = CircularRuleDetectionReport(
            status = RuleDetectionStatus.OCR_FAILED,
            matches = emptyList(),
            sourceUrlOrHash = entryA.sha256,
            sourceSizeBytes = entryA.sizeBytes,
            analyzedAtEpochMillis = 5_000L,
            analysisVersion = 5
        )
        store.saveOcrReportForHash(entryA.sha256, failedV5, allowOverwriteNewer = true)
        assertEquals(RuleDetectionStatus.DETECTED, store.getEntryForHash(entryA.sha256)?.ocrReport?.status)
        assertEquals(4, store.getEntryForHash(entryA.sha256)?.ocrReport?.analysisVersion)

        // Fresh v5 NO_MATCH IS verified, satisfies both sibling posts, and skips redundant OCR.
        val freshV5NoMatch = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            sourceUrlOrHash = entryA.sha256,
            sourceSizeBytes = entryA.sizeBytes,
            analyzedAtEpochMillis = 6_000L,
            analysisVersion = 5,
            totalPages = 3,
            pagesProcessed = 3,
            coverageComplete = true
        )
        assertTrue(freshV5NoMatch.isVerifiedNoRestriction)
        store.saveOcrReportForHash(entryA.sha256, freshV5NoMatch)
        assertFalse(store.needsOcrAnalysis(store.getEntryForHash(entryA.sha256)!!, cachedFile))
        assertTrue(store.allOcrReportsByPostId()["post_v5_a"]?.isVerifiedNoRestriction == true)
        assertTrue(store.allOcrReportsByPostId()["post_v5_b"]?.isVerifiedNoRestriction == true)

        // Fresh v5 DETECTED also propagates to both sibling posts and resists stale v4 overwrite.
        val freshV5Detected = oldV4Detected.copy(analysisVersion = 5, analyzedAtEpochMillis = 7_000L)
        store.saveOcrReportForHash(entryA.sha256, freshV5Detected)
        val staleV4Neg = freshV5NoMatch.copy(analysisVersion = 4, analyzedAtEpochMillis = 9_999L)
        store.saveOcrReportForHash(entryA.sha256, staleV4Neg)
        assertEquals(RuleDetectionStatus.DETECTED, store.allOcrReportsByPostId()["post_v5_a"]?.status)
        assertEquals(RuleDetectionStatus.DETECTED, store.allOcrReportsByPostId()["post_v5_b"]?.status)
        assertEquals(5, store.getEntryForHash(entryA.sha256)?.ocrReport?.analysisVersion)
    }
}
