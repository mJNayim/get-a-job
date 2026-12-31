package com.getajob.tracker.domain

import com.getajob.tracker.data.prefs.AcademicRecord
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.StructuredAddress
import com.getajob.tracker.data.prefs.WorkExperience
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Phase32MyProfileTest {

    @Test
    fun bdLocationsJson_containsAll8DivisionsAnd64Districts_andCascadesCorrectly() {
        val jsonFile = File("src/main/assets/bd_locations.json")
        assertTrue("bd_locations.json must exist", jsonFile.exists())
        val tree = BangladeshLocations.parseJson(jsonFile.readText())
        assertEquals(8, BangladeshLocations.divisions(tree).size)
        val totalDistricts = tree.values.sumOf { it.size }
        assertEquals(64, totalDistricts)

        val dhakaDistricts = BangladeshLocations.districtsOf(tree, "Dhaka")
        assertTrue(dhakaDistricts.contains("Dhaka"))
        assertTrue(dhakaDistricts.contains("Gazipur"))
        assertTrue(BangladeshLocations.upazilasOf(tree, "Chattogram", "Cumilla").contains("Debidwar"))
        assertTrue(BangladeshLocations.upazilasOf(tree, "Khulna", "Jashore").contains("Jashore Sadar"))
        assertEquals(emptyList<String>(), BangladeshLocations.districtsOf(tree, "Unknown"))
    }

    @Test
    fun educationOptions_includeJashoreOpenUniversityAndExact8Quotas() {
        assertTrue(EducationOptions.SSC_BOARDS.contains("Jashore"))
        assertTrue(EducationOptions.SSC_BOARDS.contains("Open University"))
        assertTrue(EducationOptions.SSC_BOARDS.contains("Others"))
        assertEquals(8, EducationOptions.QUOTA_OPTIONS.size)
        assertTrue(EducationOptions.QUOTA_OPTIONS.contains("Ansar-VDP"))
    }

    @Test
    fun legacyProfileJson_decodesNonDestructively_andPreservesBanglaAndAddresses() {
        val legacyJson = """
            {
              "fullName": "Test Applicant",
              "fatherName": "Test Father",
              "motherName": "Test Mother",
              "presentAddress": "Old Plain Address, Dhaka",
              "ssc": {
                "boardOrUniversity": "Cumilla",
                "roll": "123456",
                "registration": "654321",
                "gpaOrCgpa": "5.00",
                "passingYear": "2018",
                "groupOrSubject": "Science"
              }
            }
        """.trimIndent()
        val kit = FormFillKit.decode(legacyJson)
        assertEquals("Test Applicant", kit.fullName)
        assertEquals("Old Plain Address, Dhaka", kit.resolvedPresentAddress().formatSingleLine())
        assertEquals(1, kit.resolvedQualifications().size)
        assertEquals("Cumilla", kit.resolvedQualifications().first().boardOrUniversity)

        // New Bangla + structured + work experience fields round-trip cleanly
        val updated = kit.copy(
            fullNameBn = "টেস্ট আবেদনকারী",
            presentAddressStructured = StructuredAddress(division = "Dhaka", district = "Dhaka", upazila = "Savar", postCode = "1340"),
            sameAsPresentAddress = true,
            workExperiences = listOf(
                WorkExperience(organization = "Demo Org", designation = "Analyst", startDate = "2024-01-01", currentlyWorking = true)
            )
        )
        val decoded = FormFillKit.decode(FormFillKit.encode(updated))
        assertEquals("টেস্ট আবেদনকারী", decoded.fullNameBn)
        assertEquals(decoded.resolvedPresentAddress(), decoded.resolvedPermanentAddress())
        assertTrue(decoded.workExperiences.first().currentlyWorking)
        assertEquals("2024-01-01 – Present", decoded.workExperiences.first().periodLabel())
    }

    @Test
    fun structuredAddress_formatForClipboardExcludesPostCode_whilePreservingStoredDataAndDisplay() {
        val full = StructuredAddress(
            careOf = "Test Guardian",
            addressLine = "House 12, Road 3",
            postOffice = "Demo PO",
            postCode = "1340",
            upazila = "Savar",
            district = "Dhaka",
            division = "Dhaka"
        )
        // Stored field and full display format retain postcode.
        assertEquals("1340", full.postCode)
        assertEquals("C/O: Test Guardian, House 12, Road 3, PO: Demo PO, 1340, Savar, Dhaka, Dhaka", full.formatSingleLine())

        // Clipboard format excludes postcode cleanly without extra commas or trailing separators.
        assertEquals("C/O: Test Guardian, House 12, Road 3, PO: Demo PO, Savar, Dhaka, Dhaka", full.formatForClipboard())
        assertFalse(full.formatForClipboard().contains("1340"))
        assertFalse(full.formatForClipboard().contains(",,"))
        assertFalse(full.formatForClipboard().endsWith(","))

        // Postcode-only address copies blank rather than malformed punctuation.
        val postCodeOnly = StructuredAddress(postCode = "1207")
        assertEquals("1207", postCodeOnly.postCode)
        assertEquals("1207", postCodeOnly.formatSingleLine())
        assertEquals("", postCodeOnly.formatForClipboard())

        // Address with blank postcode matches formatSingleLine cleanly.
        val noPostCode = StructuredAddress(addressLine = "Village Demo", upazila = "Debidwar", district = "Cumilla")
        assertEquals(noPostCode.formatSingleLine(), noPostCode.formatForClipboard())
    }

    @Test
    fun myProfileScreen_removesReadinessAndPrivacyLine_whileKeepingPersonalInfoAndAddressCopy() {
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()
        assertFalse("Profile readiness UI must be removed", screenSrc.contains("Profile readiness"))
        assertFalse("Privacy sentence above readiness must be removed", screenSrc.contains("Encrypted locally on your device. Never submitted automatically."))
        assertFalse("Readiness calculator must be removed", screenSrc.contains("ProfileCompletionCalculator"))
        assertFalse("Readiness missing chip labels must be removed", screenSrc.contains("Add \${item.label}"))
        assertFalse("Additional Information UI must be removed", screenSrc.contains("Additional Information"))
        assertFalse("QuotaPickerDialog must be removed", screenSrc.contains("QuotaPickerDialog"))
        assertTrue("Personal Information section must remain intact", screenSrc.contains("ProfileSectionKey.PERSONAL.title"))
        assertTrue("Addresses must copy only individual Village", screenSrc.contains("CopyableFieldRow(\"Village\", addr.addressLine"))
        assertTrue("Addresses must copy only individual Post Office", screenSrc.contains("CopyableFieldRow(\"Post Office\", addr.postOffice"))
        assertFalse("Addresses must not expose full-address Copy button", screenSrc.contains("presentAddr.formatForClipboard()"))
        assertFalse("Addresses must not expose full-address Copy button", screenSrc.contains("permanentAddr.formatForClipboard()"))
        assertFalse("Removed readiness calculator file must not remain", File("src/main/java/com/getajob/tracker/domain/ProfileCompletionCalculator.kt").exists())
    }

    @Test
    fun profileFieldValidators_validateMobileEmailAndDates() {
        assertNull(ProfileFieldValidators.validateMobile(""))
        assertNull(ProfileFieldValidators.validateMobile("01712345678"))
        assertNotNull(ProfileFieldValidators.validateMobile("12345"))
        assertNull(ProfileFieldValidators.validateEmail("user@example.com"))
        assertNotNull(ProfileFieldValidators.validateEmail("not-an-email"))
        assertNull(ProfileFieldValidators.validateIsoDate("1999-08-21"))
        assertNotNull(ProfileFieldValidators.validateIsoDate("21-08-1999"))
        assertNull(ProfileFieldValidators.validateExperienceDates("2023-01-01", "", currentlyWorking = true))
        assertNotNull(ProfileFieldValidators.validateExperienceDates("2024-05-01", "2023-01-01", currentlyWorking = false))
    }

    @Test
    fun portableBackupCodec_preservesNewProfileFields() {
        val kit = FormFillKit(
            fullName = "Applicant",
            fullNameBn = "আবেদনকারী",
            defaultQuota = "Non Quota",
            workExperiences = listOf(WorkExperience(organization = "Org", designation = "Role", startDate = "2022-01-01", currentlyWorking = true))
        )
        val payload = GetAJobBackupPayload(profileJson = FormFillKit.encode(kit))
        val enc = EncryptedBackupCodec.encrypt(payload, "TestPass#123".toCharArray())
        val res = EncryptedBackupCodec.decrypt(enc, "TestPass#123".toCharArray())
        assertTrue(res is BackupDecodeResult.Success)
        val restoredKit = FormFillKit.decode((res as BackupDecodeResult.Success).payload.profileJson!!)
        assertEquals("আবেদনকারী", restoredKit.fullNameBn)
        assertEquals("Non Quota", restoredKit.defaultQuota)
        assertEquals(1, restoredKit.workExperiences.size)
    }
}
