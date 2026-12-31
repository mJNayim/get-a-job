package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CriticalWorkflowRepairTest {

    @Test
    fun onePostRestriction_detectsBengaliAndEnglishVariations_rejectsUnrelated_andPreservesBoxes() {
        val bnPositives = listOf(
            "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।",
            "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।",
            "একজন প্রার্থী শুধুমাত্র একটি পদে আবেদন করতে পারবেন",
            "একজন প্রার্থী একটির বেশি পদে আবেদন করতে পারবেন না।",
            "একাধিক পদে আবেদন করা যাবে না।",
            "একাধিক\u200B  পদের জন্য আবেদন\nগ্রহণযোগ্য নয়।"
        )
        for (phrase in bnPositives) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(2 to phrase),
                ocrAvailable = true
            )
            assertEquals("Expected DETECTED for: '$phrase'", RuleDetectionStatus.DETECTED, report.status)
            assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
            assertEquals(2, report.matches.first().pageNumber)
            assertNotNull(report.matches.first().confidence)
        }

        val enPositives = listOf(
            "Candidates can apply for only one post.",
            "Each applicant may apply for only one position.",
            "Multiple applications are not allowed.",
            "Candidates cannot apply for more than one post."
        )
        for (phrase in enPositives) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(3 to phrase),
                ocrAvailable = true
            )
            assertEquals("Expected DETECTED for EN: '$phrase'", RuleDetectionStatus.DETECTED, report.status)
            assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
            assertEquals(3, report.matches.first().pageNumber)
        }

        // Negative cases (must NOT trigger false PROHIBITED warnings!)
        val negatives = listOf(
            "আবেদন ফি অফেরতযোগ্য। অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।",
            "নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়।",
            "Candidates may apply for multiple posts if eligible."
        )
        for (phrase in negatives) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(1 to phrase),
                ocrAvailable = true
            )
            assertEquals("Expected NO_MATCH for negative: '$phrase'", RuleDetectionStatus.NO_MATCH, report.status)
            assertEquals(MultiAppPolicy.NOT_VERIFIED, report.multiAppPolicy)
        }

        // Real OCR bounding box retention across multiple pages!
        val boxPage2 = NormalizedRect(0.10f, 0.42f, 0.88f, 0.46f)
        val reportWithLines = CircularRuleDetector.detectAcrossPagesWithLines(
            pages = listOf(
                1 to "Recruitment Circular header",
                2 to "শর্তাবলী:\nএকজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।\nফি অফেরতযোগ্য।",
                4 to "Multiple applications are not allowed."
            ),
            lineBoxesByPage = mapOf(
                2 to listOf(
                    CircularLineBox("শর্তাবলী:", NormalizedRect(0.10f, 0.35f, 0.30f, 0.38f)),
                    CircularLineBox("একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।", boxPage2)
                )
            ),
            ocrAvailable = true
        )
        assertEquals(RuleDetectionStatus.DETECTED, reportWithLines.status)
        assertEquals(2, reportWithLines.matches.size)
        val p2Match = reportWithLines.matches.first { it.pageNumber == 2 }
        assertEquals(boxPage2, p2Match.boundingBox)
        assertEquals("একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।", p2Match.matchedLineText)

        // Page 4 has NO OCR boxes -> must leave boundingBox NULL (never fabricate coordinates!).
        val p4Match = reportWithLines.matches.first { it.pageNumber == 4 }
        assertNull(p4Match.boundingBox)
    }

    @Test
    fun universalDeletion_andSharedCard_andCircularUploadContracts() {
        val pipelineSrc = File("src/main/java/com/getajob/tracker/ui/pipeline/PipelineScreen.kt").readText()
        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        val docsVmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        val uploadSvcSrc = File("src/main/java/com/getajob/tracker/data/remote/DocumentUploadService.kt").readText()
        val driveWorkerSrc = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        val detailSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        val cardSrc = File("src/main/java/com/getajob/tracker/ui/components/JobPostCard.kt").readText()
        val pdfSrc = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerScreen.kt").readText()

        // Universal deletion: BOTH Applied and Documents use RecruitmentDeleteConfirmDialog + RecruitmentDeletionService!
        assertTrue(pipelineSrc.contains("RecruitmentDeleteConfirmDialog("))
        assertTrue(docsSrc.contains("RecruitmentDeleteConfirmDialog("))
        assertFalse("Documents recruitment delete must NOT call divergent deleteDocumentsForPost", docsSrc.contains("deleteDocumentsForPost("))
        assertTrue(docsSrc.contains("viewModel.deleteRecruitment(context, postId)"))
        assertTrue(docsVmSrc.contains("recruitmentDeletionService.deleteRecruitment("))
        assertTrue("DriveUploadWorker must abort if recruitment is pending deletion", driveWorkerSrc.contains("pendingDeletionDao().getByPostId"))

        // Shared JobPostCard on Applied exposes Circular PDF action + FlowRow preventing `…` truncation!
        assertTrue("Applied must pass onOpenPdf to JobPostCard", pipelineSrc.contains("onOpenPdf = if (hasCircularAvailable)"))
        assertTrue("Applied must pass ruleReport to JobPostCard", pipelineSrc.contains("ruleReport = postRuleReport"))
        assertTrue("JobPostCard must use FlowRow for Login saved + doc count chips", cardSrc.contains("FlowRow("))

        // One-post restriction navigation & red highlight overlay!
        assertTrue(detailSrc.contains("View restriction in circular"))
        assertTrue(pdfSrc.contains("initialPage: Int? = null"))
        assertTrue(pdfSrc.contains("highlightBoxes: List<NormalizedRect>"))
        assertTrue(pdfSrc.contains("0x3DFF1744"))

        // Circular upload deduplication must NEVER skip FAILED or Drive-ID-less records!
        assertTrue(uploadSvcSrc.contains("existingDoc.uploadState == UploadState.UPLOADED &&"))
        assertTrue(uploadSvcSrc.contains("!existingDoc.driveFileId.isNullOrBlank()"))
    }
}
