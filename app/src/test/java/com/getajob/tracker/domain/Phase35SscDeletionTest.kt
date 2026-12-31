package com.getajob.tracker.domain

import com.getajob.tracker.data.prefs.AcademicRecord
import com.getajob.tracker.data.prefs.FormFillKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3.5 regression tests verifying SSC / legacy qualification deletion never resurrects
 * removed records, stays idempotent under repeated/concurrent updates, preserves unrelated
 * records, survives encode/decode (simulated process recreation), and keeps unrelated fields intact.
 */
class Phase35SscDeletionTest {

    private fun legacySscKit() = FormFillKit(
        fullName = "TEST USER",
        ssc = AcademicRecord(
            boardOrUniversity = "Jashore",
            roll = "100001",
            registration = "200001",
            gpaOrCgpa = "4.80",
            passingYear = "2016",
            groupOrSubject = "Science"
        )
    )

    @Test
    fun deleteOnlyLegacySsc_doesNotResurrect_andSurvivesEncodeDecode() {
        val initial = legacySscKit()
        assertEquals(1, initial.resolvedQualifications().size)
        assertEquals("legacy_ssc", initial.resolvedQualifications().first().id)

        val afterDelete = initial.withDeletedQualification("legacy_ssc")
        assertTrue(afterDelete.qualificationsInitialized)
        assertTrue(afterDelete.resolvedQualifications().isEmpty())

        // Simulate process recreation via full JSON round-trip
        val reloaded = FormFillKit.decode(FormFillKit.encode(afterDelete))
        assertTrue(reloaded.qualificationsInitialized)
        assertTrue(reloaded.resolvedQualifications().isEmpty())
        // Legacy field stays non-destructively preserved on disk without resurrecting UI card
        assertEquals("Jashore", reloaded.ssc.boardOrUniversity)
    }

    @Test
    fun deleteLegacySsc_thenDeleteLegacyHsc_doesNotResurrectEither() {
        val initial = legacySscKit().copy(
            hsc = AcademicRecord(boardOrUniversity = "Dhaka", gpaOrCgpa = "4.50", passingYear = "2018")
        )
        val afterSsc = initial.withDeletedQualification("legacy_ssc")
        assertEquals(listOf("legacy_hsc"), afterSsc.resolvedQualifications().map { it.id })

        val afterBoth = afterSsc.withDeletedQualification("legacy_hsc")
        assertTrue(afterBoth.qualificationsInitialized)
        assertTrue(afterBoth.resolvedQualifications().isEmpty())

        val reloaded = FormFillKit.decode(FormFillKit.encode(afterBoth))
        assertTrue(reloaded.resolvedQualifications().isEmpty())
    }

    @Test
    fun deleteOnlyDynamicSsc_andDeleteSscWithMultipleRecords() {
        val ssc = EducationQualification(id = "dyn_ssc", level = QualificationLevel.SSC, degreeName = "SSC", passingYear = "2016")
        val hsc = EducationQualification(id = "dyn_hsc", level = QualificationLevel.HSC, degreeName = "HSC", passingYear = "2018")

        val single = FormFillKit().withUpsertedQualification(ssc)
        assertEquals(1, single.resolvedQualifications().size)
        val deletedSingle = single.withDeletedQualification("dyn_ssc")
        assertTrue(deletedSingle.resolvedQualifications().isEmpty())

        val multi = single.withUpsertedQualification(hsc)
        assertEquals(2, multi.resolvedQualifications().size)
        val deletedSscOnly = multi.withDeletedQualification("dyn_ssc")
        assertEquals(listOf("dyn_hsc"), deletedSscOnly.resolvedQualifications().map { it.id })
    }

    @Test
    fun deleteNonSscRecord_preservesSscAndUnrelatedProfileFields() {
        val kit = legacySscKit().copy(
            mobile = "01300000000",
            email = "profile-test@example.invalid",
            hsc = AcademicRecord(boardOrUniversity = "Cumilla", gpaOrCgpa = "5.00", passingYear = "2018")
        )
        val after = kit.withDeletedQualification("legacy_hsc")
        assertEquals(listOf("legacy_ssc"), after.resolvedQualifications().map { it.id })
        assertEquals("TEST USER", after.fullName)
        assertEquals("01300000000", after.mobile)
        assertEquals("profile-test@example.invalid", after.email)
    }

    @Test
    fun deletingOnlySsc_leavesUnrelatedProfileFieldsIntact() {
        val full = legacySscKit().copy(
            fatherName = "TEST FATHER",
            motherName = "TEST MOTHER",
            dateOfBirth = "1999-08-21",
            nid = "1000000001",
            mobile = "01300000000",
            email = "profile-test@example.invalid",
            presentAddress = "Demo Road"
        )
        val after = full.withDeletedQualification("legacy_ssc")
        assertTrue(after.resolvedQualifications().isEmpty())
        assertEquals("TEST FATHER", after.fatherName)
        assertEquals("TEST MOTHER", after.motherName)
        assertEquals("1999-08-21", after.dateOfBirth)
        assertEquals("1000000001", after.nid)
        assertEquals("01300000000", after.mobile)
        assertEquals("profile-test@example.invalid", after.email)
        assertEquals("Demo Road", after.presentAddress)
    }

    @Test
    fun repeatedDeletion_andConcurrentProfileUpdate_areIdempotentAndSafe() {
        val initial = legacySscKit()
        val firstDelete = initial.withDeletedQualification("legacy_ssc")
        val secondDelete = firstDelete.withDeletedQualification("legacy_ssc")
        assertEquals(firstDelete, secondDelete)

        // Simulate serialized concurrent DataStore update on another profile field
        val afterOtherUpdate = secondDelete.copy(fullName = "TEST USER UPDATED")
        assertTrue(afterOtherUpdate.qualificationsInitialized)
        assertTrue(afterOtherUpdate.resolvedQualifications().isEmpty())
        assertEquals("TEST USER UPDATED", afterOtherUpdate.fullName)
    }

    @Test
    fun legacyProfileJsonWithoutNewFlag_stillDisplaysLegacySscUntilUserDeletes() {
        val oldJson = """
            {
              "fullName": "Legacy User",
              "ssc": { "boardOrUniversity": "Rajshahi", "passingYear": "2015", "gpaOrCgpa": "5.00" }
            }
        """.trimIndent()
        val decoded = FormFillKit.decode(oldJson)
        assertFalse(decoded.qualificationsInitialized)
        assertEquals(1, decoded.resolvedQualifications().size)
        assertEquals("legacy_ssc", decoded.resolvedQualifications().first().id)

        val deleted = decoded.withDeletedQualification("legacy_ssc")
        assertTrue(FormFillKit.decode(FormFillKit.encode(deleted)).resolvedQualifications().isEmpty())
    }
}
