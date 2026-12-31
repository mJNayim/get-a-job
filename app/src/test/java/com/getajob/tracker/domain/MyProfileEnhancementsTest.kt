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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class MyProfileEnhancementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- 1. Collapsible sections & default-collapsed Personal Information ---

    @Test
    fun collapsibleSections_toggleIndependentlyAndAllowMultipleExpanded() {
        var expanded = emptySet<ProfileSectionKey>()
        expanded = ProfileFieldPolicy.toggleSection(expanded, ProfileSectionKey.PERSONAL)
        expanded = ProfileFieldPolicy.toggleSection(expanded, ProfileSectionKey.ADDRESSES)
        assertTrue(ProfileSectionKey.PERSONAL in expanded)
        assertTrue(ProfileSectionKey.ADDRESSES in expanded)

        expanded = ProfileFieldPolicy.toggleSection(expanded, ProfileSectionKey.EDUCATION)
        assertEquals(3, expanded.size)

        expanded = ProfileFieldPolicy.toggleSection(expanded, ProfileSectionKey.PERSONAL)
        assertFalse(ProfileSectionKey.PERSONAL in expanded)
        assertTrue(ProfileSectionKey.ADDRESSES in expanded)
        assertTrue(ProfileSectionKey.EDUCATION in expanded)
    }

    // --- 2. Chronological education-level ordering, headings & independent deletion ---

    @Test
    fun educationOrdering_sortsChronologicallyWithOtherLast_andAvoidsGenericHeadings() {
        val masters = EducationQualification(id = "q_msc", level = QualificationLevel.MASTERS, degreeName = "M.Sc", passingYear = "2024")
        val other = EducationQualification(id = "q_oth", level = QualificationLevel.OTHER, degreeName = "Short Course", passingYear = "2025")
        val ssc = EducationQualification(id = "q_ssc", level = QualificationLevel.SSC, degreeName = "SSC", passingYear = "2016")
        val bsc = EducationQualification(id = "q_bsc", level = QualificationLevel.BACHELOR, degreeName = "B.Sc (Honours)", passingYear = "2022")
        val phd = EducationQualification(id = "q_phd", level = QualificationLevel.PHD, degreeName = "PhD", passingYear = "2026")
        val hsc = EducationQualification(id = "q_hsc", level = QualificationLevel.HSC, degreeName = "HSC", passingYear = "2018")
        val dip = EducationQualification(id = "q_dip", level = QualificationLevel.DIPLOMA, degreeName = "Diploma in CSE", passingYear = "2020")

        val sorted = ProfileFieldPolicy.sortQualificationsChronologically(
            listOf(other, masters, bsc, phd, ssc, dip, hsc)
        )
        assertEquals(
            listOf(
                QualificationLevel.SSC,
                QualificationLevel.HSC,
                QualificationLevel.DIPLOMA,
                QualificationLevel.BACHELOR,
                QualificationLevel.MASTERS,
                QualificationLevel.PHD,
                QualificationLevel.OTHER
            ),
            sorted.map { it.level }
        )

        // Single record per level uses exact level label
        assertEquals("SSC / Equivalent", ProfileFieldPolicy.qualificationHeading(ssc, sorted))
        assertEquals("HSC / Equivalent", ProfileFieldPolicy.qualificationHeading(hsc, sorted))
        assertEquals("Bachelor's / Honours", ProfileFieldPolicy.qualificationHeading(bsc, sorted))

        // Duplicate records at the same level remain clearly distinguishable without generic Qualification 1/2
        val bsc2 = EducationQualification(id = "q_bba", level = QualificationLevel.BACHELOR, degreeName = "BBA", passingYear = "2023")
        val withDup = ProfileFieldPolicy.sortQualificationsChronologically(listOf(bsc, bsc2, ssc))
        val h1 = ProfileFieldPolicy.qualificationHeading(bsc, withDup)
        val h2 = ProfileFieldPolicy.qualificationHeading(bsc2, withDup)
        assertFalse(h1.equals(h2, ignoreCase = true))
        assertFalse(h1.contains("Qualification 1"))
        assertFalse(h2.contains("Qualification 2"))
        assertTrue(h1.contains("B.Sc (Honours)"))
        assertTrue(h2.contains("BBA"))

        // Deleting one qualification preserves every other qualification
        val kit = FormFillKit(qualifications = sorted, qualificationsInitialized = true)
        val afterDeleteSsc = kit.withDeletedQualification("q_ssc")
        assertEquals(6, afterDeleteSsc.qualifications.size)
        assertTrue(afterDeleteSsc.qualifications.none { it.id == "q_ssc" })
        assertTrue(afterDeleteSsc.qualifications.any { it.id == "q_hsc" })
        assertTrue(afterDeleteSsc.qualifications.any { it.id == "q_bsc" })
    }

    @Test
    fun legacyQualificationDisplayExtractor_promotesRollRegWithoutMutatingStoredDetails() {
        val legacy = EducationQualification(
            id = "legacy_ssc",
            level = QualificationLevel.SSC,
            details = "Roll: 123456, Reg: 987654, Merit note"
        )
        val display = ProfileFieldPolicy.resolveQualificationDisplayFields(legacy)
        assertEquals("123456", display.roll)
        assertEquals("987654", display.registration)
        assertEquals("Merit note", display.notes)
        assertEquals("", legacy.roll)
        assertEquals("Roll: 123456, Reg: 987654, Merit note", legacy.details)
    }

    // --- 3. Scoped section deletions ---

    @Test
    fun scopedSectionDeletes_clearOnlyTargetSectionAndPreserveAllOtherDataAndDriveRefs() {
        val ssc = EducationQualification(id = "ssc1", level = QualificationLevel.SSC, degreeName = "SSC", roll = "112233")
        val full = FormFillKit(
            fullName = "Synthetic User",
            fullNameBn = "সিনথেটিক",
            dateOfBirth = "1999-08-21",
            gender = "Male",
            nid = "1234567890",
            mobile = "01712345678",
            email = "test@example.com",
            defaultQuota = "Non Quota",
            presentAddress = "Demo Village, Dhaka",
            presentAddressStructured = StructuredAddress(addressLine = "Demo Village", postOffice = "Demo PO", postCode = "1207", division = "Dhaka"),
            sameAsPresentAddress = true,
            qualifications = listOf(ssc),
            qualificationsInitialized = true,
            workExperiences = listOf(WorkExperience(id = "w1", organization = "Demo Org", designation = "Analyst")),
            photoDriveFileId = "drive_photo_123",
            photoWebViewLink = "https://drive.google.com/file/d/drive_photo_123/view",
            photoUploadState = UploadState.UPLOADED,
            signatureDriveFileId = "drive_sig_456",
            signatureWebViewLink = "https://drive.google.com/file/d/drive_sig_456/view",
            signatureUploadState = UploadState.UPLOADED
        )

        val noPersonal = full.withoutPersonalInfo()
        assertFalse(noPersonal.hasPersonalInfo())
        assertTrue(noPersonal.hasContactInfo())
        assertTrue(noPersonal.hasAddresses())
        assertEquals(1, noPersonal.qualifications.size)
        assertEquals(1, noPersonal.workExperiences.size)
        assertEquals("Non Quota", noPersonal.defaultQuota)
        assertEquals("drive_photo_123", noPersonal.photoDriveFileId)
        assertEquals("drive_sig_456", noPersonal.signatureDriveFileId)

        val noContact = full.withoutContactInfo()
        assertTrue(noContact.hasPersonalInfo())
        assertFalse(noContact.hasContactInfo())
        assertTrue(noContact.hasAddresses())
        assertEquals(1, noContact.qualifications.size)
        assertEquals(1, noContact.workExperiences.size)

        val noAddr = full.withoutAddresses()
        assertTrue(noAddr.hasPersonalInfo())
        assertTrue(noAddr.hasContactInfo())
        assertFalse(noAddr.hasAddresses())
        assertFalse(noAddr.sameAsPresentAddress)
        assertEquals("", noAddr.presentAddress)
        assertEquals("", noAddr.permanentAddress)
        assertEquals(1, noAddr.qualifications.size)

        val noExp = full.withoutWorkExperiences()
        assertTrue(noExp.hasPersonalInfo())
        assertTrue(noExp.hasContactInfo())
        assertTrue(noExp.hasAddresses())
        assertEquals(1, noExp.qualifications.size)
        assertTrue(noExp.workExperiences.isEmpty())
        assertEquals("drive_photo_123", noExp.photoDriveFileId)
    }

    // --- 4. UI source contracts ---

    @Test
    fun myProfileScreen_enforcesCollapsedDefaultCopyOnlyNoViewLevelOrderAndPhotoControls() {
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()
        // Default collapsed (Personal Information NOT auto-expanded)
        assertTrue(screenSrc.contains("mutableStateOf(emptySet<ProfileSectionKey>())"))
        assertFalse(screenSrc.contains("setOf(ProfileSectionKey.PERSONAL)"))
        // Zero View buttons, zero eye icons, zero masking, zero Additional Information
        assertFalse(screenSrc.contains("ViewableFieldRow"))
        assertFalse(screenSrc.contains("revealedFields"))
        assertFalse(screenSrc.contains("ic_visibility"))
        assertFalse(screenSrc.contains("MASKED_PLACEHOLDER"))
        assertFalse(screenSrc.contains("Additional Information"))
        assertFalse(screenSrc.contains("QuotaPickerDialog"))
        assertFalse(File("src/main/res/drawable/ic_visibility.xml").exists())
        assertFalse(File("src/main/res/drawable/ic_visibility_off.xml").exists())
        assertFalse(File("src/main/res/drawable/ic_cloud_check.xml").exists())
        assertFalse(File("src/main/res/drawable/ic_lock.xml").exists())

        // All 6 sections collapsible
        ProfileSectionKey.entries.forEach {
            assertTrue("Missing section ${it.name}", screenSrc.contains("ProfileSectionKey.${it.name}"))
        }
        // Personal Info: every field CopyableFieldRow (no View)
        val personalBlock = screenSrc.substringAfter("ProfileSectionKey.PERSONAL.title").substringBefore("ProfileSectionKey.CONTACT.title")
        listOf("Date of Birth", "Gender", "Religion", "Marital Status", "Blood Group", "Passport Expiry", "License Validity").forEach { lbl ->
            assertTrue("$lbl must be CopyableFieldRow", personalBlock.contains("CopyableFieldRow(\"$lbl\""))
        }
        // Addresses: individual CopyableFieldRow per field, zero full-address copy
        val addrBlock = screenSrc.substringAfter("private fun AddressDetailsBlock(").substringBefore("private fun EmptyHint(")
        listOf("Care Of", "Village", "Post Office", "Post Code", "Upazila / Thana", "District", "Division").forEach { lbl ->
            assertTrue("$lbl must be CopyableFieldRow", addrBlock.contains("CopyableFieldRow(\"$lbl\""))
        }
        assertFalse(screenSrc.contains("presentAddr.formatForClipboard()"))
        assertFalse(screenSrc.contains("permanentAddr.formatForClipboard()"))

        // Education: sorted chronologically, level headings (no Qualification 1/2/3), no section-wide delete
        assertTrue(screenSrc.contains("ProfileFieldPolicy.sortQualificationsChronologically("))
        assertTrue(screenSrc.contains("ProfileFieldPolicy.qualificationHeading("))
        assertFalse(screenSrc.contains("\"Qualification \${idx + 1}\""))
        val eduSection = screenSrc.substringAfter("ProfileSectionKey.EDUCATION in expandedSections")
            .substringBefore("ProfileSectionKey.EXPERIENCE in expandedSections")
        val eduHeader = eduSection.substringBefore("AnimatedVisibility(")
        assertFalse("Education header must NOT have section-wide delete", eduHeader.contains("deletingSection"))

        // Profile section header contracts: unified SectionHeaderRow, collapsed hides actions, expanded order Delete -> Edit/Add
        assertFalse("Duplicate CollapsibleActionSectionHeader must be removed", screenSrc.contains("fun CollapsibleActionSectionHeader("))
        val headerFn = screenSrc.substringAfter("private fun SectionHeaderRow(")
            .substringBefore("private fun AddressDetailsBlock(")
        assertTrue("Actions must be gated inside if (expanded)", headerFn.contains("if (expanded) {"))
        val beforeExpandedGate = headerFn.substringBefore("if (expanded) {")
        assertFalse("Delete must not be composed while collapsed", beforeExpandedGate.contains("ic_delete"))
        assertFalse("Edit must not be composed while collapsed", beforeExpandedGate.contains("ic_edit"))
        assertFalse("Action button must not be composed while collapsed", beforeExpandedGate.contains("AppPrimaryActionButton"))
        assertFalse("Edit/Delete must not be alpha-hidden", headerFn.contains("alpha = if (expanded)"))

        val expandedBlock = headerFn.substringAfter("if (expanded) {")
        val deleteIdx = expandedBlock.indexOf("if (onDelete != null)")
        val editIdx = expandedBlock.indexOf("if (onEdit != null)")
        val actionIdx = expandedBlock.indexOf("if (actionLabel != null && onAction != null)")
        assertTrue("Delete block must exist inside if (expanded)", deleteIdx >= 0)
        assertTrue("Edit block must exist inside if (expanded)", editIdx >= 0)
        assertTrue("Action block must exist inside if (expanded)", actionIdx >= 0)
        assertTrue("Delete must appear BEFORE Edit", deleteIdx < editIdx)
        assertTrue("Delete must appear BEFORE Add action", deleteIdx < actionIdx)
        assertTrue("Delete must use destructive error token", expandedBlock.substring(deleteIdx, editIdx).contains("tint = MaterialTheme.colorScheme.error"))
        assertTrue("Edit must use existing green primary token", expandedBlock.substring(editIdx, actionIdx).contains("tint = MaterialTheme.colorScheme.primary"))
        assertTrue("Add action must reuse AppPrimaryActionButton", expandedBlock.substring(actionIdx).contains("AppPrimaryActionButton("))
        assertFalse("SectionHeaderRow must not hardcode a new Color(...) green", headerFn.contains("Color(0x"))

        // Verify all 4 applicable sections wire SectionHeaderRow with delete, and Education has NO section-wide delete
        val personalCall = screenSrc.substringAfter("ProfileSectionKey.PERSONAL in expandedSections").substringBefore("AnimatedVisibility(")
        val contactCall = screenSrc.substringAfter("ProfileSectionKey.CONTACT in expandedSections").substringBefore("AnimatedVisibility(")
        val addressesCall = screenSrc.substringAfter("ProfileSectionKey.ADDRESSES in expandedSections").substringBefore("AnimatedVisibility(")
        val expCall = screenSrc.substringAfter("ProfileSectionKey.EXPERIENCE in expandedSections").substringBefore("AnimatedVisibility(")
        val eduCall = screenSrc.substringAfter("ProfileSectionKey.EDUCATION in expandedSections").substringBefore("AnimatedVisibility(")
        listOf(personalCall, contactCall, addressesCall).forEach { call ->
            assertTrue(call.contains("SectionHeaderRow("))
            assertTrue(call.contains("onEdit ="))
            assertTrue(call.contains("onDelete ="))
        }
        assertTrue(expCall.contains("SectionHeaderRow("))
        assertTrue(expCall.contains("actionLabel = \"Add\""))
        assertTrue(expCall.contains("onDelete ="))
        assertTrue(eduCall.contains("SectionHeaderRow("))
        assertTrue(eduCall.contains("actionLabel = \"Add\""))
        assertFalse("Education header must NOT have section-wide delete", eduCall.contains("onDelete ="))
        assertFalse("Education header must NOT trigger deletingSection", eduCall.contains("deletingSection"))

        // Delete confirmation dialog Cancel preserves data (does not invoke clear*)
        val deleteSectionDialog = screenSrc.substringAfter("deletingSection?.let { section ->")
            .substringBefore("deletingImageIsPhoto?.let {")
        val dismissBranch = deleteSectionDialog.substringAfter("dismissButton = {")
        assertTrue(dismissBranch.contains("deletingSection = null"))
        assertFalse(dismissBranch.contains("clearPersonalInfo"))
        assertFalse(dismissBranch.contains("clearContactInfo"))
        assertFalse(dismissBranch.contains("clearAddresses"))
        assertFalse(dismissBranch.contains("clearWorkExperiences"))

        // Photo & Signature: icon-only Upload before upload; icon-only Open, Upload, Delete after upload; tooltips
        val imgRow = screenSrc.substringAfter("private fun ProfileImageRow(").substringBefore("private fun TooltipIconAction(")
        assertTrue(imgRow.contains("if (isUploaded)"))
        assertTrue(imgRow.contains("R.drawable.ic_open_browser"))
        assertTrue(imgRow.contains("R.drawable.ic_upload"))
        assertTrue(imgRow.contains("R.drawable.ic_delete"))
        assertTrue(screenSrc.contains("PlainTooltip"))
        assertTrue(screenSrc.contains("title = { Text(\"Delete \$label?\") }"))
        // Validation dialog includes preview bitmap for user review before upload
        assertTrue(screenSrc.contains("asImageBitmap()"))

        // Independent delete & strict retry validation in KitViewModel
        val vmSrc = File("src/main/java/com/getajob/tracker/ui/kit/KitViewModel.kt").readText()
        val delFn = vmSrc.substringAfter("fun deleteKitImage(").substringBefore("fun retryKitImage(")
        val updateBlock = delFn.substringAfter("repository.update {")
        val photoBranch = updateBlock.substringAfter("if (isPhoto) {").substringBefore("} else {")
        val sigBranch = updateBlock.substringAfter("} else {").substringBefore("statusMessage.value")
        assertTrue(photoBranch.contains("photoDriveFileId = null"))
        assertFalse(photoBranch.contains("signatureDriveFileId"))
        assertTrue(sigBranch.contains("signatureDriveFileId = null"))
        assertFalse(sigBranch.contains("photoDriveFileId"))
        val retryFn = vmSrc.substringAfter("fun retryKitImage(").substringBefore("fun cancelPendingKitImage(")
        assertTrue("retryKitImage must enforce Alljobs validation", retryFn.contains("PortalImageValidator.validate("))
        assertTrue("retryKitImage must enforce ALLJOBS_PROFILE", retryFn.contains("PortalImagePreset.ALLJOBS_PROFILE"))
        assertFalse("retryKitImage must not use TELETALK_RECRUITMENT", retryFn.contains("TELETALK_RECRUITMENT"))

        // Alljobs-only upload workflow: no Teletalk/Other portal choices, no portal-selection dialog, re-validation before enqueue
        val imgDialog = screenSrc.substringAfter("private fun KitImageValidationDialog(")
        assertFalse("Must remove onSelectPreset parameter", imgDialog.contains("onSelectPreset"))
        assertFalse("Must remove Portal requirements selector", imgDialog.contains("Portal requirements"))
        assertFalse("Must remove Teletalk option from upload dialog", imgDialog.contains("\"Teletalk\""))
        assertFalse("Must remove Other option from upload dialog", imgDialog.contains("\"Other\""))
        assertFalse("Must remove Upload (Unverified)", imgDialog.contains("Upload (Unverified)"))
        assertTrue("Must display Alljobs requirement label", imgDialog.contains("Required (Alljobs):"))
        assertTrue("Upload button must require VALID status", imgDialog.contains("enabled = validation.status == PortalImageValidationStatus.VALID && !review.isResizing"))
        assertFalse("Photo & Signature screen must not import PortalImagePreset", screenSrc.contains("import com.getajob.tracker.domain.PortalImagePreset"))
        assertTrue("Photo row must show Alljobs hint", screenSrc.contains("300×300 px · JPG/PNG · max 100 KB"))
        assertTrue("Signature row must show Alljobs 50 KB hint", screenSrc.contains("300×80 px · JPG/PNG · max 50 KB"))

        assertFalse("KitViewModel must remove changeReviewPreset", vmSrc.contains("fun changeReviewPreset("))
        assertFalse("KitViewModel must not use TELETALK_RECRUITMENT", vmSrc.contains("TELETALK_RECRUITMENT"))
        assertFalse("KitViewModel must not use UNVERIFIED_OTHER", vmSrc.contains("UNVERIFIED_OTHER"))
        val stageFn = vmSrc.substringAfter("fun stageKitImageForReview(").substringBefore("fun resizeStagedImageToJpeg(")
        assertTrue("stageKitImageForReview must use ALLJOBS_PROFILE automatically", stageFn.contains("PortalImagePreset.ALLJOBS_PROFILE"))
        val confirmFn = vmSrc.substringAfter("fun confirmUploadReviewedImage(").substringBefore("fun cancelPendingImageReview(")
        assertTrue("confirmUploadReviewedImage must re-inspect final image bytes before queuing", confirmFn.contains("KitImageProcessor.inspectFile("))
        assertTrue("confirmUploadReviewedImage must re-validate against ALLJOBS_PROFILE before queuing", confirmFn.contains("PortalImagePreset.ALLJOBS_PROFILE"))
        assertTrue("confirmUploadReviewedImage must block enqueue unless VALID", confirmFn.contains("finalValidation.status != PortalImageValidationStatus.VALID"))
        assertTrue("confirmUploadReviewedImage must keep MIME-first .bin extension resolution", confirmFn.contains("DriveFilenameSequencer.resolveExtension(null, finalInspection.mimeType)"))
        val resizeFn = vmSrc.substringAfter("fun resizeStagedImageToJpeg(").substringBefore("fun confirmUploadReviewedImage(")
        assertTrue("resizeStagedImageToJpeg must enforce ALLJOBS_PROFILE spec", resizeFn.contains("PortalImagePreset.ALLJOBS_PROFILE"))
        assertTrue("resizeStagedImageToJpeg must re-validate resized image", resizeFn.contains("PortalImageValidator.validate(newInspection, spec)"))

        // DriveUploadWorker must preserve existing Drive file ID on failure paths
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        val kitWorkerFn = workerSrc.substringAfter("private suspend fun uploadKitAsset(").substringBefore("private suspend fun verifyUploadedDriveFile(")
        assertTrue("uploadKitAsset must keep existing Drive ID when fileId arg is null", kitWorkerFn.contains("fileId ?: current.photoDriveFileId"))
        assertTrue("uploadKitAsset must keep existing Signature Drive ID when fileId arg is null", kitWorkerFn.contains("fileId ?: current.signatureDriveFileId"))
    }

    @Test
    fun dropdownSelectors_preventCursorAndFocusLeak_whileKeepingEditableFieldsIntact() {
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/kit/MyProfileScreen.kt").readText()

        // No global cursor-hiding or focus-disabling hacks anywhere in MyProfileScreen
        assertFalse("Must not hide cursors globally via cursorBrush", screenSrc.contains("cursorBrush"))
        assertFalse("Must not disable focus globally via canFocus = false", screenSrc.contains("canFocus = false"))

        // SelectablePopupField (Education Level, Passing Year, Out of, Religion, Blood Group)
        // must use non-focusable enabled=false OutlinedTextField + DropdownMenu (no PrimaryNotEditable TextField focus)
        val popupFn = screenSrc.substringAfter("private fun SelectablePopupField(")
            .substringBefore("private fun ContextualDropdownField(")
        assertFalse("SelectablePopupField must not use focusable PrimaryNotEditable anchor", popupFn.contains("PrimaryNotEditable"))
        assertTrue("SelectablePopupField must render non-focusable enabled = false field", popupFn.contains("enabled = false"))
        assertTrue("SelectablePopupField must keep readOnly = true", popupFn.contains("readOnly = true"))
        assertTrue("SelectablePopupField must use theme-aware disabled colors", popupFn.contains("disabledTextColor = MaterialTheme.colorScheme.onSurface"))
        assertTrue("SelectablePopupField must keep error border/label styling for Out of", popupFn.contains("if (isError) MaterialTheme.colorScheme.error"))
        assertTrue("SelectablePopupField must expose DropdownList semantics", popupFn.contains("role = Role.DropdownList"))
        assertTrue("SelectablePopupField must use DropdownMenu", popupFn.contains("DropdownMenu("))
        assertTrue("SelectablePopupField must clear focus when opening", popupFn.substringBefore("DropdownMenu(").contains("focusManager.clearFocus()"))
        assertTrue("SelectablePopupField must clear focus on option select", popupFn.substringAfter("DropdownMenuItem(").substringAfter("onClick = {").substringBefore("}").contains("focusManager.clearFocus()"))
        assertTrue("SelectablePopupField must not clear focus on dismiss", popupFn.substringAfter("onDismissRequest = {").substringBefore("}").trim() == "expanded = false")
        assertTrue("SelectablePopupField must preserve optional clear button", popupFn.contains("if (onClear != null && selectedValue.isNotBlank())"))

        // ContextualDropdownField (Exam/Degree, Group/Subject, Board/University)
        // must stay editable with TextFieldValue, clearing focus + hiding keyboard only on menu option click
        val contextualFn = screenSrc.substringAfter("private fun ContextualDropdownField(")
            .substringBefore("private fun CopyableFieldRow(")
        assertTrue("ContextualDropdownField must stay PrimaryEditable for typing", contextualFn.contains("ExposedDropdownMenuAnchorType.PrimaryEditable"))
        assertTrue("ContextualDropdownField must track TextFieldValue to avoid cursor reset to index 0", contextualFn.contains("TextFieldValue("))
        val menuClick = contextualFn.substringAfter("DropdownMenuItem(").substringAfter("onClick = {").substringBefore("}")
        assertTrue("ContextualDropdownField menu click must place cursor at end", menuClick.contains("TextRange(opt.length)"))
        assertTrue("ContextualDropdownField menu click must persist exact option", menuClick.contains("onValueChange(opt)"))
        assertTrue("ContextualDropdownField menu click must clear focus", menuClick.contains("focusManager.clearFocus(force = true)"))
        assertTrue("ContextualDropdownField menu click must hide keyboard", menuClick.contains("keyboardController?.hide()"))
        assertTrue("ContextualDropdownField dismiss must not move focus", contextualFn.substringAfter("onDismissRequest = {").substringBefore("}").trim() == "expanded = false")

        // Verify all profile dropdown callers remain intact
        val qualDialog = screenSrc.substringAfter("private fun QualificationEditorDialog(")
            .substringBefore("object EducationResultValidator")
        assertTrue(qualDialog.contains("label = \"Education Level\""))
        assertTrue(qualDialog.contains("label = \"Passing Year\""))
        assertTrue(qualDialog.contains("label = \"Out of\""))
        assertTrue(qualDialog.contains("ContextualDropdownField(\"Exam / Degree\""))
        assertTrue(qualDialog.contains("ContextualDropdownField(\"Group / Subject\""))
        assertTrue(qualDialog.contains("ContextualDropdownField(boardLabel"))
        // Normal editable text fields inside QualificationEditorDialog remain plain OutlinedTextField
        assertTrue(qualDialog.contains("label = { Text(\"School / College / Institute\") }"))
        assertTrue(qualDialog.contains("label = { Text(\"Roll (optional)\") }"))
        assertTrue(qualDialog.contains("label = { Text(\"Reg (optional)\") }"))
        assertTrue(qualDialog.contains("label = { Text(\"Notes (optional)\") }"))

        val personalDialog = screenSrc.substringAfter("private fun PersonalInfoDialog(")
            .substringBefore("private fun ContactInfoDialog(")
        assertTrue(personalDialog.contains("label = \"Religion (optional)\""))
        assertTrue(personalDialog.contains("label = \"Blood Group (optional)\""))
    }

    @Test
    fun togglingSectionsAndEditingExistingQualification_preserveAllStoredValues() {
        val existing = EducationQualification(
            id = "q_hsc_1",
            level = QualificationLevel.HSC,
            degreeName = "HSC",
            subject = "Science",
            boardOrUniversity = "Dhaka",
            institution = "Demo College",
            roll = "123456",
            registration = "654321",
            passingYear = "2020",
            resultType = ResultType.GPA,
            resultValue = "5.00",
            scale = "5.00",
            details = "Merit"
        )
        val kit = FormFillKit(
            fullName = "Synthetic User",
            mobile = "01712345678",
            presentAddressStructured = StructuredAddress(addressLine = "Demo Village"),
            qualifications = listOf(existing),
            qualificationsInitialized = true,
            workExperiences = listOf(WorkExperience(id = "w1", organization = "Demo Org", designation = "Clerk"))
        )

        // Expand and collapse all sections repeatedly — stored kit data stays 100% identical
        var expanded = emptySet<ProfileSectionKey>()
        ProfileSectionKey.entries.forEach { expanded = ProfileFieldPolicy.toggleSection(expanded, it) }
        assertEquals(ProfileSectionKey.entries.size, expanded.size)
        ProfileSectionKey.entries.forEach { expanded = ProfileFieldPolicy.toggleSection(expanded, it) }
        assertTrue(expanded.isEmpty())

        val roundTripped = FormFillKit.decode(FormFillKit.encode(kit))
        assertEquals(kit.fullName, roundTripped.fullName)
        assertEquals(kit.mobile, roundTripped.mobile)
        assertEquals(kit.presentAddressStructured.addressLine, roundTripped.presentAddressStructured.addressLine)
        assertEquals(kit.workExperiences, roundTripped.workExperiences)
        assertEquals(existing, roundTripped.qualifications.single())
        assertEquals(
            EducationOptions.allowedResultTypesFor(QualificationLevel.SSC),
            EducationOptions.allowedResultTypesFor(QualificationLevel.HSC)
        )
    }

    // --- 5. Actual image format detection (ignores .bin extension!) & corrupt handling ---

    @Test
    fun imageFormatDetector_detectsActualFormatRegardlessOfBinExtension() {
        val jpegFile = tempFolder.newFile("photo_asset.bin").apply {
            writeBytes(buildMinimalJpeg(width = 300, height = 300, targetSize = 12_000))
        }
        val jpegInfo = ImageFormatDetector.inspectFile(jpegFile)
        assertEquals(ImageFormat.JPEG, jpegInfo.format)
        assertTrue(jpegInfo.isGenuineJpeg)
        assertEquals(300, jpegInfo.width)
        assertEquals(300, jpegInfo.height)
        assertNull(jpegInfo.failureReason)

        val pngFile = tempFolder.newFile("signature_asset.bin").apply {
            writeBytes(buildMinimalPng(width = 300, height = 80))
        }
        val pngInfo = ImageFormatDetector.inspectFile(pngFile)
        assertEquals(ImageFormat.PNG, pngInfo.format)
        assertFalse(pngInfo.isGenuineJpeg)
        assertTrue(pngInfo.isDecodable)
        assertEquals(300, pngInfo.width)
        assertEquals(80, pngInfo.height)

        val webpFile = tempFolder.newFile("misnamed.jpg").apply {
            writeBytes(buildMinimalWebpVp8x(width = 300, height = 300))
        }
        val webpInfo = ImageFormatDetector.inspectFile(webpFile)
        assertEquals(ImageFormat.WEBP, webpInfo.format)
        assertFalse(webpInfo.isGenuineJpeg)
        assertEquals(300, webpInfo.width)
        assertEquals(300, webpInfo.height)
    }

    @Test
    fun imageFormatDetector_rejectsEmptyTruncatedCorruptAndUnsupportedFiles() {
        val empty = tempFolder.newFile("empty.bin")
        assertTrue(ImageFormatDetector.inspectFile(empty).isTruncatedOrCorrupt)

        val truncatedJpeg = tempFolder.newFile("trunc.jpg").apply {
            val full = buildMinimalJpeg(300, 300, 200)
            writeBytes(full.copyOfRange(0, full.size - 2))
        }
        val truncRes = ImageFormatDetector.inspectFile(truncatedJpeg)
        assertEquals(ImageFormat.JPEG, truncRes.format)
        assertTrue(truncRes.isTruncatedOrCorrupt)
        assertFalse(truncRes.isGenuineJpeg)

        val truncatedPng = tempFolder.newFile("trunc.png").apply {
            val full = buildMinimalPng(300, 80)
            writeBytes(full.copyOfRange(0, full.size - 8))
        }
        assertTrue(ImageFormatDetector.inspectFile(truncatedPng).isTruncatedOrCorrupt)

        val garbage = tempFolder.newFile("garbage.jpg").apply { writeText("not an image at all") }
        val garbageRes = ImageFormatDetector.inspectFile(garbage)
        assertEquals(ImageFormat.UNKNOWN, garbageRes.format)
        assertTrue(garbageRes.isTruncatedOrCorrupt)

        val gif = tempFolder.newFile("anim.gif").apply {
            writeBytes("GIF89a".encodeToByteArray() + ByteArray(20))
        }
        assertFalse(ImageFormatDetector.inspectFile(gif).isSupportedImage)

        val pdf = tempFolder.newFile("fake.jpg").apply {
            writeBytes("%PDF-1.7\nhello".encodeToByteArray())
        }
        assertFalse(ImageFormatDetector.inspectFile(pdf).isSupportedImage)
    }

    // --- 6. Strict Teletalk Photo & Signature validation ---

    @Test
    fun alljobsProfileValidation_enforcesExactPhoto100KbAndSignature50KbForJpegAndPng() {
        val alljobsPhotoSpec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, isPhoto = true)!!
        val alljobsSigSpec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, isPhoto = false)!!

        // Photo: 300x300 JPEG and PNG up to exact 100 KB accepted; 100 KB + 1 byte rejected
        val photoJpg100k = ImageFormatDetector.inspectBytes(buildMinimalJpeg(300, 300, 100 * 1024))
        assertEquals(PortalImageValidationStatus.VALID, PortalImageValidator.validate(photoJpg100k, alljobsPhotoSpec).status)

        val photoPng100k = ImageFormatDetector.inspectBytes(buildMinimalPng(300, 300, targetSize = 100 * 1024))
        assertEquals(PortalImageValidationStatus.VALID, PortalImageValidator.validate(photoPng100k, alljobsPhotoSpec).status)

        val photoJpgOver = ImageFormatDetector.inspectBytes(buildMinimalJpeg(300, 300, 100 * 1024 + 1))
        val photoJpgOverRes = PortalImageValidator.validate(photoJpgOver, alljobsPhotoSpec)
        assertEquals(PortalImageValidationStatus.INVALID, photoJpgOverRes.status)
        assertTrue(photoJpgOverRes.failures.any { it.contains("File size") && it.contains("100.0 KB") })

        val photoPngOver = ImageFormatDetector.inspectBytes(buildMinimalPng(300, 300, targetSize = 100 * 1024 + 1))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(photoPngOver, alljobsPhotoSpec).status)

        // Signature: 300x80 JPEG and PNG up to exact 50 KB accepted; 50 KB + 1 byte AND 60 KB rejected!
        val sigJpg50k = ImageFormatDetector.inspectBytes(buildMinimalJpeg(300, 80, 50 * 1024))
        assertEquals(PortalImageValidationStatus.VALID, PortalImageValidator.validate(sigJpg50k, alljobsSigSpec).status)

        val sigPng50k = ImageFormatDetector.inspectBytes(buildMinimalPng(300, 80, targetSize = 50 * 1024))
        assertEquals(PortalImageValidationStatus.VALID, PortalImageValidator.validate(sigPng50k, alljobsSigSpec).status)

        val sigJpgOver50k = ImageFormatDetector.inspectBytes(buildMinimalJpeg(300, 80, 50 * 1024 + 1))
        val sigOverRes = PortalImageValidator.validate(sigJpgOver50k, alljobsSigSpec)
        assertEquals(PortalImageValidationStatus.INVALID, sigOverRes.status)
        assertTrue(sigOverRes.failures.any { it.contains("File size") && it.contains("50.0 KB") })

        val sigJpg60k = ImageFormatDetector.inspectBytes(buildMinimalJpeg(300, 80, 60 * 1024))
        assertEquals("Alljobs must reject 60 KB signature", PortalImageValidationStatus.INVALID, PortalImageValidator.validate(sigJpg60k, alljobsSigSpec).status)

        val sigPngOver50k = ImageFormatDetector.inspectBytes(buildMinimalPng(300, 80, targetSize = 50 * 1024 + 1))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(sigPngOver50k, alljobsSigSpec).status)

        // Wrong dimensions, corrupt, truncated, unsupported formats rejected
        val photoWrongDims = ImageFormatDetector.inspectBytes(buildMinimalJpeg(600, 300, 20 * 1024))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(photoWrongDims, alljobsPhotoSpec).status)
        val sigWrongDims = ImageFormatDetector.inspectBytes(buildMinimalPng(300, 100))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(sigWrongDims, alljobsSigSpec).status)
        val corruptBytes = ImageFormatDetector.inspectBytes("not an image".encodeToByteArray())
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(corruptBytes, alljobsPhotoSpec).status)
        val webpSig = ImageFormatDetector.inspectBytes(buildMinimalWebpVp8x(300, 80))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(webpSig, alljobsSigSpec).status)
        val gifPhoto = ImageFormatDetector.inspectBytes("GIF89a".encodeToByteArray() + ByteArray(20))
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(gifPhoto, alljobsPhotoSpec).status)
        val pdfPhoto = ImageFormatDetector.inspectBytes("%PDF-1.7\nhello".encodeToByteArray())
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(pdfPhoto, alljobsPhotoSpec).status)
        val truncatedJpeg = buildMinimalJpeg(300, 300, 1024).let { ImageFormatDetector.inspectBytes(it.copyOfRange(0, it.size - 2)) }
        assertEquals(PortalImageValidationStatus.INVALID, PortalImageValidator.validate(truncatedJpeg, alljobsPhotoSpec).status)

        // Unrelated portal URL resolution helper remains intact elsewhere in domain layer
        assertEquals(PortalImagePreset.UNVERIFIED_OTHER, PortalImageSpecs.presetForPortalUrl("https://example.gov.bd/apply"))
        assertEquals(PortalImagePreset.ALLJOBS_PROFILE, PortalImageSpecs.presetForPortalUrl("https://alljobs.teletalk.com.bd/jobs"))
        assertEquals(PortalImagePreset.TELETALK_RECRUITMENT, PortalImageSpecs.presetForPortalUrl("https://bepza.teletalk.com.bd/bepza202611"))
    }

    // --- 7. Data preservation, Drive refs, and backup compatibility ---

    @Test
    fun profileDataAndDriveRefs_preservedAcrossRoundTripAndIndependentDelete() {
        val original = FormFillKit(
            fullName = "Synthetic User",
            defaultQuota = "Non Quota",
            dateOfBirth = "1999-08-21",
            presentAddressStructured = StructuredAddress(addressLine = "Demo Village", postOffice = "Demo PO", postCode = "1207"),
            ssc = AcademicRecord(boardOrUniversity = "Dhaka", roll = "112233", registration = "445566", gpaOrCgpa = "5.00"),
            photoDriveFileId = "drive_photo_123",
            photoWebViewLink = "https://drive.google.com/file/d/drive_photo_123/view",
            photoUploadState = UploadState.UPLOADED,
            signatureDriveFileId = "drive_sig_456",
            signatureWebViewLink = "https://drive.google.com/file/d/drive_sig_456/view",
            signatureUploadState = UploadState.UPLOADED
        )
        val decoded = FormFillKit.decode(FormFillKit.encode(original))
        assertEquals("Non Quota", decoded.defaultQuota)
        assertEquals("drive_photo_123", decoded.photoDriveFileId)
        assertEquals("drive_sig_456", decoded.signatureDriveFileId)

        val afterPhotoDelete = decoded.copy(
            photoDriveFileId = null,
            photoWebViewLink = null,
            photoUploadState = null,
            photoLocalTempPath = null
        )
        val roundTripped = FormFillKit.decode(FormFillKit.encode(afterPhotoDelete))
        assertNull(roundTripped.photoDriveFileId)
        assertEquals("drive_sig_456", roundTripped.signatureDriveFileId)
        assertEquals("Non Quota", roundTripped.defaultQuota)
        assertEquals("1207", roundTripped.presentAddressStructured.postCode)
        assertNotNull(roundTripped.ssc.roll)
    }

    // --- Synthetic minimal image builders (pure JVM, zero personal data) ---

    private fun buildMinimalJpeg(width: Int, height: Int, targetSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08))
        out.write((height shr 8) and 0xFF)
        out.write(height and 0xFF)
        out.write((width shr 8) and 0xFF)
        out.write(width and 0xFF)
        out.write(byteArrayOf(0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x00, 0x03, 0x11, 0x00))
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
        val minPad = (targetSize - out.size() - 2).coerceAtLeast(4)
        out.write(ByteArray(minPad))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun buildMinimalPng(width: Int, height: Int, targetSize: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".encodeToByteArray())
        out.write(byteArrayOf((width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte()))
        out.write(byteArrayOf((height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte()))
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00))
        val iend = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        val pad = (targetSize - out.size() - iend.size)
        if (pad > 0) {
            out.write(ByteArray(pad))
        }
        out.write(iend)
        return out.toByteArray()
    }

    private fun buildMinimalWebpVp8x(width: Int, height: Int): ByteArray {
        val wm1 = width - 1
        val hm1 = height - 1
        val out = ByteArrayOutputStream()
        out.write("RIFF".encodeToByteArray())
        out.write(byteArrayOf(0x16, 0x00, 0x00, 0x00))
        out.write("WEBP".encodeToByteArray())
        out.write("VP8X".encodeToByteArray())
        out.write(byteArrayOf(0x0A, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        out.write(byteArrayOf((wm1 and 0xFF).toByte(), ((wm1 shr 8) and 0xFF).toByte(), ((wm1 shr 16) and 0xFF).toByte()))
        out.write(byteArrayOf((hm1 and 0xFF).toByte(), ((hm1 shr 8) and 0xFF).toByte(), ((hm1 shr 16) and 0xFF).toByte()))
        return out.toByteArray()
    }
}
