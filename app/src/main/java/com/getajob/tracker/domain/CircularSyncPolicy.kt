package com.getajob.tracker.domain

/**
 * Explicit outcome when uploading an Applicant Copy and ensuring its matching Circular
 * is also present in Google Drive (Pass J Part 5).
 *
 * Never claims both documents succeeded unless both are actually confirmed active in Drive.
 */
enum class CircularSyncOutcome {
    NOT_APPLICABLE,
    CIRCULAR_REUSED_EXISTING,
    CIRCULAR_UPLOADED,
    CIRCULAR_UNAVAILABLE_LOCALLY,
    CIRCULAR_UPLOAD_FAILED,
    CIRCULAR_AMBIGUOUS
}

data class ExistingCircularCandidate(
    val postPrimaryId: String,
    val orgFolderName: String,
    val circularId: String?,
    val circularPdfUrl: String?,
    val driveFileId: String,
    val fileName: String
)

sealed class CircularMatchDecision {
    data class Reuse(val candidate: ExistingCircularCandidate) : CircularMatchDecision()
    data object NoneFound : CircularMatchDecision()
    data class Ambiguous(val count: Int) : CircularMatchDecision()
}

object CircularSyncPolicy {

    /**
     * Resolves whether an existing uploaded Circular in Google Drive belongs unambiguously
     * to the target recruitment.
     *
     * Rules:
     * - A Circular already linked to [targetPostPrimaryId] matches directly.
     * - Otherwise a sibling post in the same normalized org folder matches ONLY if its
     *   non-blank `circularId` OR `circularPdfUrl` matches exactly.
     * - If multiple distinct `driveFileId`s match, returns [CircularMatchDecision.Ambiguous]
     *   instead of guessing or silently overwriting.
     */
    fun findMatchingUploadedCircular(
        targetPostPrimaryId: String,
        targetOrgFolderName: String,
        targetCircularId: String?,
        targetCircularPdfUrl: String?,
        candidates: List<ExistingCircularCandidate>
    ): CircularMatchDecision {
        val own = candidates
            .filter { it.postPrimaryId == targetPostPrimaryId && it.driveFileId.isNotBlank() }
            .distinctBy { it.driveFileId }
        if (own.size == 1) return CircularMatchDecision.Reuse(own.first())
        if (own.size > 1) return CircularMatchDecision.Ambiguous(own.size)

        val cleanCircId = targetCircularId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanPdfUrl = targetCircularPdfUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanCircId == null && cleanPdfUrl == null) return CircularMatchDecision.NoneFound

        val matches = candidates.filter { c ->
            c.driveFileId.isNotBlank() &&
                c.orgFolderName == targetOrgFolderName &&
                (
                    (cleanCircId != null && c.circularId?.trim() == cleanCircId) ||
                        (cleanPdfUrl != null && c.circularPdfUrl?.trim() == cleanPdfUrl)
                    )
        }.distinctBy { it.driveFileId }

        return when (matches.size) {
            0 -> CircularMatchDecision.NoneFound
            1 -> CircularMatchDecision.Reuse(matches.first())
            else -> CircularMatchDecision.Ambiguous(matches.size)
        }
    }

    /**
     * Honest user-facing summary message combining Applicant Copy and Circular outcomes.
     */
    fun formatUploadSummary(
        applicantCopyUploaded: Boolean,
        circularOutcome: CircularSyncOutcome
    ): String {
        if (!applicantCopyUploaded) {
            return "Applicant Copy upload failed — Circular not claimed uploaded."
        }
        return when (circularOutcome) {
            CircularSyncOutcome.NOT_APPLICABLE -> "Applicant Copy uploaded to Google Drive."
            CircularSyncOutcome.CIRCULAR_REUSED_EXISTING ->
                "Applicant Copy uploaded · matching Circular already in Drive."
            CircularSyncOutcome.CIRCULAR_UPLOADED ->
                "Applicant Copy and matching Circular uploaded to Google Drive."
            CircularSyncOutcome.CIRCULAR_UNAVAILABLE_LOCALLY ->
                "Applicant Copy uploaded · matching Circular is not available locally."
            CircularSyncOutcome.CIRCULAR_UPLOAD_FAILED ->
                "Applicant Copy uploaded · matching Circular upload failed (retry later)."
            CircularSyncOutcome.CIRCULAR_AMBIGUOUS ->
                "Applicant Copy uploaded · multiple matching Circulars found (left untouched)."
        }
    }
}
