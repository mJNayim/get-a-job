package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class DriveFilenameSequencerTest {

    @Test
    fun formatsCleanActiveFilenamesWithoutNumericPrefixesAndIncrementsOther() {
        assertEquals("Circular.pdf", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.CIRCULAR, "pdf"))
        assertEquals("Applicant_Copy.pdf", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.APPLICANT_COPY, ".PDF"))
        assertEquals("Admit_Card.pdf", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.ADMIT_CARD, "pdf"))

        // Legacy stages normalize cleanly to Other
        assertEquals("Other_01.jpg", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.PAYMENT_RECEIPT, "jpg"))
        assertEquals("Other_01.pdf", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.EXAM_NOTICE, "pdf"))
        assertEquals("Other_01.pdf", DriveFilenameSequencer.buildDocumentFileName(DocumentStage.RESULT, "pdf"))

        assertEquals(
            "Other_02.png",
            DriveFilenameSequencer.buildDocumentFileName(DocumentStage.OTHER, "png", listOf("Other_01.pdf"))
        )
        assertEquals(
            "Other_10.pdf",
            DriveFilenameSequencer.buildDocumentFileName(
                DocumentStage.OTHER,
                "pdf",
                listOf("07_Other_01.pdf", "Other_09.jpg")
            )
        )
        assertEquals("Circular", DriveFilenameSequencer.buildDocumentTypeFolderName(DocumentStage.CIRCULAR))
        assertEquals("Applicant Copy", DriveFilenameSequencer.buildDocumentTypeFolderName(DocumentStage.APPLICANT_COPY))
        assertEquals("Admit Card", DriveFilenameSequencer.buildDocumentTypeFolderName(DocumentStage.ADMIT_CARD))
        assertEquals("Other", DriveFilenameSequencer.buildDocumentTypeFolderName(DocumentStage.PAYMENT_RECEIPT))
    }

    @Test
    fun sanitizesJobFolderAndKitAssetNames() {
        val published = Instant.parse("2026-12-22T04:00:00Z").toEpochMilli()
        val orgFolder = DriveFilenameSequencer.buildOrganizationFolderName("  MINLANDIR / Land  ")
        val postFolder = DriveFilenameSequencer.buildJobPostSubfolderName(
            publishedAtEpochMillis = published,
            postTitle = "Assistant Director (General pool)",
            postPrimaryId = "15848"
        )
        assertEquals("MINLANDIR_Land", orgFolder)
        assertEquals("2026-12_Assistant_Director_General_p_15848", postFolder)
        assertEquals("Photo_300x300.jpg", DriveFilenameSequencer.buildKitAssetFileName(true, "jpg"))
        assertEquals("Signature_300x80.png", DriveFilenameSequencer.buildKitAssetFileName(false, ".PNG"))
    }

    @Test
    fun resolvesExtensionsFromFilenameOrMimeType() {
        assertEquals("pdf", DriveFilenameSequencer.resolveExtension("circular.PDF", "application/octet-stream"))
        assertEquals("pdf", DriveFilenameSequencer.resolveExtension(null, "application/pdf"))
        assertEquals("jpg", DriveFilenameSequencer.resolveExtension("photo", "image/jpeg"))
        assertEquals("jpg", DriveFilenameSequencer.resolveExtension("1000012345.bin", "image/jpeg"))
        assertEquals("png", DriveFilenameSequencer.resolveExtension("signature.bin", "image/png"))
        assertEquals("png", DriveFilenameSequencer.resolveExtension(null, "image/png; charset=utf-8"))
        assertEquals("bin", DriveFilenameSequencer.resolveExtension(null, null))
    }
}
