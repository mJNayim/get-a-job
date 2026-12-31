package com.getajob.tracker.data.prefs

import com.getajob.tracker.domain.EducationQualification
import com.getajob.tracker.domain.QualificationLevel
import com.getajob.tracker.domain.ResultType
import com.getajob.tracker.domain.UploadState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class StructuredAddress(
    val careOf: String = "",
    val division: String = "",
    val district: String = "",
    val upazila: String = "",
    val postOffice: String = "",
    val postCode: String = "",
    val addressLine: String = ""
) {
    fun hasAnyContent(): Boolean =
        careOf.isNotBlank() || division.isNotBlank() || district.isNotBlank() ||
            upazila.isNotBlank() || postOffice.isNotBlank() || postCode.isNotBlank() ||
            addressLine.isNotBlank()

    fun formatSingleLine(): String = buildList {
        careOf.takeIf { it.isNotBlank() }?.let { add("C/O: $it") }
        addressLine.takeIf { it.isNotBlank() }?.let(::add)
        postOffice.takeIf { it.isNotBlank() }?.let { add("PO: $it") }
        postCode.takeIf { it.isNotBlank() }?.let(::add)
        upazila.takeIf { it.isNotBlank() }?.let(::add)
        district.takeIf { it.isNotBlank() }?.let(::add)
        division.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(", ")

    /**
     * Returns the copyable address text omitting [postCode] while preserving stored data,
     * component order, and clean comma separation with no trailing punctuation.
     */
    fun formatForClipboard(): String = buildList {
        careOf.takeIf { it.isNotBlank() }?.let { add("C/O: $it") }
        addressLine.takeIf { it.isNotBlank() }?.let(::add)
        postOffice.takeIf { it.isNotBlank() }?.let { add("PO: $it") }
        upazila.takeIf { it.isNotBlank() }?.let(::add)
        district.takeIf { it.isNotBlank() }?.let(::add)
        division.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(", ")
}

@Serializable
data class WorkExperience(
    val id: String = UUID.randomUUID().toString(),
    val organization: String = "",
    val designation: String = "",
    val employmentType: String = "",
    val startDate: String = "",
    val endDate: String = "",
    val currentlyWorking: Boolean = false,
    val responsibilities: String = ""
) {
    fun periodLabel(): String = buildString {
        if (startDate.isNotBlank()) append(startDate)
        if (currentlyWorking) {
            if (isNotEmpty()) append(" – ")
            append("Present")
        } else if (endDate.isNotBlank()) {
            if (isNotEmpty()) append(" – ")
            append(endDate)
        }
    }
}

@Serializable
data class AcademicRecord(
    val boardOrUniversity: String = "",
    val roll: String = "",
    val registration: String = "",
    val gpaOrCgpa: String = "",
    val passingYear: String = "",
    val groupOrSubject: String = ""
) {
    fun isEmpty(): Boolean =
        boardOrUniversity.isBlank() &&
            roll.isBlank() &&
            registration.isBlank() &&
            gpaOrCgpa.isBlank() &&
            passingYear.isBlank() &&
            groupOrSubject.isBlank()
}

@Serializable
data class FormFillKit(
    val fullName: String = "",
    val fullNameBn: String = "",
    val fatherName: String = "",
    val fatherNameBn: String = "",
    val motherName: String = "",
    val motherNameBn: String = "",
    val dateOfBirth: String = "",
    val gender: String = "",
    val religion: String = "",
    val maritalStatus: String = "",
    val nationality: String = "",
    val bloodGroup: String = "",
    val nid: String = "",
    val birthRegNo: String = "",
    val passportNo: String = "",
    val passportExpiry: String = "",
    val drivingLicenseNo: String = "",
    val drivingLicenseExpiry: String = "",
    val defaultQuota: String = "",
    val mobile: String = "",
    val email: String = "",
    // Legacy fixed fields kept intact for non-destructive backward compatibility.
    val ssc: AcademicRecord = AcademicRecord(),
    val hsc: AcademicRecord = AcademicRecord(),
    val honours: AcademicRecord = AcademicRecord(),
    val masters: AcademicRecord = AcademicRecord(),
    // Pass D dynamic education profile list.
    val qualifications: List<EducationQualification> = emptyList(),
    // Phase 3.5: becomes true once the dynamic qualifications list is authoritative
    // (after any add, edit, or delete), preventing legacy ssc/hsc/honours/masters
    // fields from resurrecting explicitly deleted records when the list is empty.
    val qualificationsInitialized: Boolean = false,
    // Phase 3.2 optional work experience records.
    val workExperiences: List<WorkExperience> = emptyList(),
    // Legacy plain-text addresses kept intact for non-destructive backward compatibility.
    val presentAddress: String = "",
    val permanentAddress: String = "",
    // Phase 3.2 structured addresses with single-source sameAsPresentAddress flag.
    val presentAddressStructured: StructuredAddress = StructuredAddress(),
    val permanentAddressStructured: StructuredAddress = StructuredAddress(),
    val sameAsPresentAddress: Boolean = false,
    val photoDriveFileId: String? = null,
    val photoWebViewLink: String? = null,
    val photoUploadState: UploadState? = null,
    val photoLocalTempPath: String? = null,
    val signatureDriveFileId: String? = null,
    val signatureWebViewLink: String? = null,
    val signatureUploadState: UploadState? = null,
    val signatureLocalTempPath: String? = null
) {
    /** Non-destructively resolves structured present address, falling back to legacy plain text. */
    fun resolvedPresentAddress(): StructuredAddress =
        if (presentAddressStructured.hasAnyContent()) presentAddressStructured
        else if (presentAddress.isNotBlank()) StructuredAddress(addressLine = presentAddress)
        else StructuredAddress()

    /** Single source of truth: mirrors present address when `sameAsPresentAddress` is enabled. */
    fun resolvedPermanentAddress(): StructuredAddress =
        if (sameAsPresentAddress) resolvedPresentAddress()
        else if (permanentAddressStructured.hasAnyContent()) permanentAddressStructured
        else if (permanentAddress.isNotBlank()) StructuredAddress(addressLine = permanentAddress)
        else StructuredAddress()
    /**
     * Returns dynamic qualifications, falling back non-destructively to legacy fixed
     * ssc/hsc/honours/masters fields ONLY when the user has not initialized or mutated
     * the dynamic qualifications list yet.
     */
    fun resolvedQualifications(): List<EducationQualification> {
        if (qualificationsInitialized || qualifications.isNotEmpty()) return qualifications
        return buildList {
            fun addLegacy(id: String, level: QualificationLevel, degree: String, scale: String, rec: AcademicRecord) {
                if (rec.isEmpty()) return
                add(
                    EducationQualification(
                        id = "legacy_$id",
                        level = level,
                        degreeName = degree,
                        subject = rec.groupOrSubject,
                        boardOrUniversity = rec.boardOrUniversity,
                        passingYear = rec.passingYear,
                        resultType = if (level == QualificationLevel.SSC || level == QualificationLevel.HSC) ResultType.GPA else ResultType.CGPA,
                        resultValue = rec.gpaOrCgpa,
                        scale = scale,
                        details = buildList {
                            rec.roll.takeIf { it.isNotBlank() }?.let { add("Roll: $it") }
                            rec.registration.takeIf { it.isNotBlank() }?.let { add("Reg: $it") }
                        }.joinToString(", ")
                    )
                )
            }
            addLegacy("ssc", QualificationLevel.SSC, "SSC", "5.00", ssc)
            addLegacy("hsc", QualificationLevel.HSC, "HSC", "5.00", hsc)
            addLegacy("honours", QualificationLevel.BACHELOR, "Honours / Bachelor's", "4.00", honours)
            addLegacy("masters", QualificationLevel.MASTERS, "Master's", "4.00", masters)
        }
    }

    /** Adds or updates a qualification and marks the dynamic list authoritative. */
    fun withUpsertedQualification(qualification: EducationQualification): FormFillKit {
        val list = resolvedQualifications().toMutableList()
        val idx = list.indexOfFirst { it.id == qualification.id }
        if (idx >= 0) list[idx] = qualification else list.add(qualification)
        return copy(qualifications = list, qualificationsInitialized = true)
    }

    /**
     * Removes a qualification idempotently and marks the dynamic list authoritative so
     * legacy fixed academic fields cannot resurrect an explicitly deleted record.
     */
    fun withDeletedQualification(id: String): FormFillKit {
        val currentList = resolvedQualifications()
        val updated = currentList.filterNot { it.id == id }
        if (qualificationsInitialized && updated.size == currentList.size) {
            return this
        }
        return copy(qualifications = updated, qualificationsInitialized = true)
    }

    fun hasPersonalInfo(): Boolean =
        fullName.isNotBlank() || fullNameBn.isNotBlank() ||
            fatherName.isNotBlank() || fatherNameBn.isNotBlank() ||
            motherName.isNotBlank() || motherNameBn.isNotBlank() ||
            dateOfBirth.isNotBlank() || gender.isNotBlank() ||
            religion.isNotBlank() || maritalStatus.isNotBlank() ||
            nationality.isNotBlank() || bloodGroup.isNotBlank() ||
            nid.isNotBlank() || birthRegNo.isNotBlank() ||
            passportNo.isNotBlank() || passportExpiry.isNotBlank() ||
            drivingLicenseNo.isNotBlank() || drivingLicenseExpiry.isNotBlank()

    fun hasContactInfo(): Boolean = mobile.isNotBlank() || email.isNotBlank()

    fun hasAddresses(): Boolean =
        resolvedPresentAddress().hasAnyContent() || resolvedPermanentAddress().hasAnyContent()

    /** Clears ONLY Personal Information fields, leaving every other section intact. */
    fun withoutPersonalInfo(): FormFillKit = copy(
        fullName = "",
        fullNameBn = "",
        fatherName = "",
        fatherNameBn = "",
        motherName = "",
        motherNameBn = "",
        dateOfBirth = "",
        gender = "",
        religion = "",
        maritalStatus = "",
        nationality = "",
        bloodGroup = "",
        nid = "",
        birthRegNo = "",
        passportNo = "",
        passportExpiry = "",
        drivingLicenseNo = "",
        drivingLicenseExpiry = ""
    )

    /** Clears ONLY Contact Information fields, leaving every other section intact. */
    fun withoutContactInfo(): FormFillKit = copy(mobile = "", email = "")

    /** Clears ONLY Addresses (both structured and legacy), leaving every other section intact. */
    fun withoutAddresses(): FormFillKit = copy(
        presentAddress = "",
        permanentAddress = "",
        presentAddressStructured = StructuredAddress(),
        permanentAddressStructured = StructuredAddress(),
        sameAsPresentAddress = false
    )

    /** Clears ONLY Work Experience records, leaving every other section intact. */
    fun withoutWorkExperiences(): FormFillKit = copy(workExperiences = emptyList())

    fun activeTempPaths(): Set<String> = buildSet {
        if (photoUploadState == UploadState.QUEUED || photoUploadState == UploadState.UPLOADING) {
            photoLocalTempPath?.takeIf { it.isNotBlank() }?.let(this::add)
        }
        if (signatureUploadState == UploadState.QUEUED || signatureUploadState == UploadState.UPLOADING) {
            signatureLocalTempPath?.takeIf { it.isNotBlank() }?.let(this::add)
        }
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encode(kit: FormFillKit): String = json.encodeToString(serializer(), kit)

        fun decode(raw: String): FormFillKit = json.decodeFromString(serializer(), raw)
    }
}
