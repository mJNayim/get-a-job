package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 3.4 regression tests for ADDR-UI-01, PROF-VAL-01, and PROF-STR-01.
 * No new test dependencies added; validates pure-JVM validators, string resources,
 * and UI source invariants alongside physical Redmi UIAutomator verification.
 */
class Phase34UiDefectRepairsTest {

    @Test
    fun addrUi01_selectorFieldButton_removesSpacerOverlay_andExposesSingleSemanticButton() {
        val src = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()
        val start = src.indexOf("private fun SelectorFieldButton(")
        val end = src.indexOf("private fun SearchableOptionDialog(")
        assertTrue(start >= 0 && end > start)
        val fn = src.substring(start, end)

        assertFalse("Must not use clickable Spacer overlay", fn.contains("Spacer("))
        assertTrue("Must expose Role.Button semantics", fn.contains("role = Role.Button"))
        assertTrue("Must expose label and selected value", fn.contains("\"\$label: \$value\""))
        assertTrue("Must propagate disabled semantics", fn.contains("if (!enabled) disabled()"))
        assertTrue("Must prevent duplicate announcements from inner field", fn.contains("clearAndSetSemantics"))
        assertTrue("Must keep visual enabled colors while avoiding focus capture", fn.contains("OutlinedTextFieldDefaults.colors("))
    }

    @Test
    fun addrUi01_cascadingLocationRulesAndCustomFilter_remainIntact() {
        val tree = BangladeshLocations.parseJson(File("src/main/assets/bd_locations.json").readText())
        assertEquals(8, BangladeshLocations.divisions(tree).size)
        val dhakaDist = BangladeshLocations.districtsOf(tree, "Dhaka")
        assertTrue(dhakaDist.contains("Gazipur"))
        assertFalse(dhakaDist.contains("Jashore"))
        val khulnaDist = BangladeshLocations.districtsOf(tree, "Khulna")
        assertTrue(khulnaDist.contains("Jashore"))
        assertFalse(khulnaDist.contains("Gazipur"))
        assertTrue(BangladeshLocations.filterOptions(listOf("Jashore Sadar"), "DemoCustom").isEmpty())
    }

    @Test
    fun profVal01_personalDateValidation_pinsErrorAboveScrollAndAssociatesPerField() {
        // Pure validator contracts unchanged
        assertNotNull(ProfileFieldValidators.validateIsoDate("21-08-1999", "Date of birth"))
        assertNull(ProfileFieldValidators.validateIsoDate("1999-08-21", "Date of birth"))
        assertNull(ProfileFieldValidators.validateIsoDate("", "Passport expiry"))
        assertNotNull(ProfileFieldValidators.validateIsoDate("2099-13-40", "License validity"))

        val src = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()
        val start = src.indexOf("private fun PersonalInfoDialog(")
        val end = src.indexOf("private fun ContactInfoDialog(")
        assertTrue(start >= 0 && end > start)
        val fn = src.substring(start, end)

        assertTrue("Must track DOB error per field", fn.contains("var dobError"))
        assertTrue("Must track Passport expiry error per field", fn.contains("var passportExpError"))
        assertTrue("Must track License validity error per field", fn.contains("var dlExpError"))
        assertTrue("Must display pinned error above scroll container", fn.indexOf("activeError?.let") < fn.indexOf("verticalScroll("))
        assertTrue("Must pass per-field error to ProfileDatePickerField", fn.contains("error = dobError"))
        val pickerStart = src.indexOf("private fun ProfileDatePickerField(")
        val pickerEnd = src.indexOf("private fun SelectablePopupField(")
        assertTrue(pickerStart >= 0 && pickerEnd > pickerStart)
        assertTrue(
            "ProfileDatePickerField must show inline supportingText error",
            src.substring(pickerStart, pickerEnd).contains("supportingText = error?.let")
        )
    }

    @Test
    fun profStr01_photoSignatureCopy_isAccurateAndUsesStringResources() {
        val strings = File("src/main/res/values/strings.xml").readText()
        val profileSrc = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()

        assertFalse("Must remove hardcoded _Form_Fill_Kit copy from MyProfileScreen", profileSrc.contains("(_Form_Fill_Kit)"))
        assertTrue("Must keep concise Drive guidance string resource", profileSrc.contains("R.string.profile_drive_required"))
        assertTrue("Must show concise Alljobs Photo requirement", profileSrc.contains("300×300 px · JPG/PNG · max 100 KB"))
        assertTrue("Must show concise Alljobs Signature requirement", profileSrc.contains("300×80 px · JPG/PNG · max 50 KB"))
        assertFalse("Redundant verbose Photo & Signature paragraph should be omitted", profileSrc.contains("R.string.profile_photo_sig_desc"))
        assertTrue(
            "profile_drive_required must point to More → Backup & Restore",
            strings.contains("""name="profile_drive_required">Connect Google Drive in More → Backup &amp; Restore to upload photo or signature.""")
        )
    }
}
