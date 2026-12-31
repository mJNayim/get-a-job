package com.getajob.tracker.domain

enum class ApplicationStatus {
    DISCOVERED,
    SAVED,
    /** Legacy enum constant retained solely for non-destructive deserialization of historical Room rows. */
    FEE_PENDING,
    APPLIED,
    ADMIT_CARD,
    WRITTEN,
    VIVA,
    RESULT,
    ARCHIVED;

    fun normalizedForUi(): ApplicationStatus =
        if (this == FEE_PENDING) APPLIED else this

    companion object {
        val TRACKABLE_STAGES: List<ApplicationStatus> = listOf(
            SAVED,
            APPLIED,
            ADMIT_CARD,
            WRITTEN,
            VIVA,
            RESULT,
            ARCHIVED
        )

        val DETAIL_STAGES: List<ApplicationStatus> = listOf(
            DISCOVERED,
            SAVED,
            APPLIED,
            ADMIT_CARD,
            WRITTEN,
            VIVA,
            RESULT,
            ARCHIVED
        )
    }
}

enum class DocumentStage(
    val sequencePrefix: Int,
    val baseLabel: String,
    val folderDisplayName: String,
    val isLegacyCategory: Boolean = false
) {
    CIRCULAR(1, "Circular", "Circular"),
    APPLICANT_COPY(2, "Applicant_Copy", "Applicant Copy"),
    /** Legacy categories kept strictly for deserializing pre-Pass-D records without data loss. */
    PAYMENT_RECEIPT(3, "Payment_Receipt", "Other", isLegacyCategory = true),
    ADMIT_CARD(4, "Admit_Card", "Admit Card"),
    EXAM_NOTICE(5, "Exam_Notice", "Other", isLegacyCategory = true),
    RESULT(6, "Result", "Other", isLegacyCategory = true),
    OTHER(7, "Other", "Other");

    fun activeNormalized(): DocumentStage = if (isLegacyCategory) OTHER else this

    companion object {
        val ACTIVE_CATEGORIES: List<DocumentStage> = listOf(
            CIRCULAR,
            APPLICANT_COPY,
            ADMIT_CARD,
            OTHER
        )
    }
}

enum class UploadState {
    QUEUED,
    UPLOADING,
    UPLOADED,
    FAILED
}

enum class FeedFilter(val label: String) {
    QUALIFYING("Vacancies"),
    ELIGIBLE("Eligible"),
    UNSEEN("Unseen"),
    MANUAL_CHECK("Manual Check"),
    EXPIRING_SOON("Expiring Soon")
}
