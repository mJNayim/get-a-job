package com.getajob.tracker.data.prefs

import com.getajob.tracker.domain.UploadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormFillKitTest {

    @Test
    fun tracksActiveTempPathsForSweeperProtection() {
        val kit = FormFillKit(
            photoUploadState = UploadState.QUEUED,
            photoLocalTempPath = "/cache/pending_uploads/photo.tmp",
            signatureUploadState = UploadState.FAILED,
            signatureLocalTempPath = "/cache/pending_uploads/sig.tmp"
        )
        assertEquals(setOf("/cache/pending_uploads/photo.tmp"), kit.activeTempPaths())

        val uploadingBoth = kit.copy(signatureUploadState = UploadState.UPLOADING)
        assertEquals(
            setOf("/cache/pending_uploads/photo.tmp", "/cache/pending_uploads/sig.tmp"),
            uploadingBoth.activeTempPaths()
        )
    }

    @Test
    fun serializationRoundTripPreservesAllFields() {
        val original = FormFillKit(
            fullName = "Sample Applicant",
            fatherName = "Father Name",
            motherName = "Mother Name",
            nid = "1234567890",
            birthRegNo = "19980101234567890",
            mobile = "01700000000",
            email = "applicant@example.com",
            ssc = AcademicRecord("Dhaka", "123456", "987654", "5.00", "2014", "Science"),
            hsc = AcademicRecord("Dhaka", "223456", "887654", "5.00", "2016", "Science"),
            honours = AcademicRecord("DU", "323456", "787654", "3.75", "2020", "CSE"),
            masters = AcademicRecord(),
            presentAddress = "Mirpur, Dhaka",
            permanentAddress = "Sylhet",
            photoDriveFileId = "drive_photo_id",
            photoWebViewLink = "https://drive.google.com/file/d/drive_photo_id/view",
            signatureDriveFileId = null,
            signatureWebViewLink = null
        )

        val encoded = FormFillKit.encode(original)
        val decoded = FormFillKit.decode(encoded)

        assertEquals(original, decoded)
        assertFalse(decoded.ssc.isEmpty())
        assertTrue(decoded.masters.isEmpty())
    }
}
