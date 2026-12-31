package com.getajob.tracker.domain

import java.util.Locale

/**
 * Unified user-facing document categories inside the single Universal Documents system (Pass I.4.2).
 *
 * Notice `USER_ID_PASSWORD` represents the encrypted Teletalk credential artifact managed INSIDE
 * the same organization/recruitment grouping as Circular, Applicant Copy, and Admit Card —
 * eliminating any standalone "Saved Credentials" section while preserving Room schema v5 and
 * SQLCipher encryption untouched.
 */
enum class UniversalDocumentType(val displayLabel: String, val sortOrder: Int) {
    CIRCULAR("Circular", 1),
    APPLICANT_COPY("Applicant Copy", 2),
    ADMIT_CARD("Admit Card", 3),
    USER_ID_PASSWORD("User ID and Password", 4),
    OTHER("Other", 5)
}

/**
 * Authoritative result when Applicant Copy downloading requests credentials from the universal
 * Documents service for a specific recruitment/post.
 */
sealed class CredentialDocumentLookup {
    data class Found(
        val postPrimaryId: String,
        val userId: String,
        val password: String,
        val teletalkSubdomain: String?
    ) : CredentialDocumentLookup()

    data object Missing : CredentialDocumentLookup()

    data class Ambiguous(
        val reason: String,
        val matchingPostIds: List<String>
    ) : CredentialDocumentLookup()
}

/**
 * Association health flag for a `User ID and Password` document artifact.
 * Never auto-moves or auto-deletes records; surfaces potential conflicts safely for user review.
 */
data class CredentialAssociationAudit(
    val postPrimaryId: String,
    val isSharedAcrossMultiplePosts: Boolean,
    val otherPostLabels: List<String> = emptyList()
)

/**
 * Single non-duplicated representation of a document artifact in the universal Documents view.
 * Sensitive values (`userId`, `password`) are kept strictly out of search indexing and logs.
 */
data class UniversalDocumentEntry(
    val key: String,
    val postPrimaryId: String,
    val type: UniversalDocumentType,
    val fileName: String,
    val sizeBytes: Long? = null,
    val uploadState: UploadState? = null,
    val driveFileId: String? = null,
    val webViewLink: String? = null,
    val mimeType: String? = null,
    val documentId: Long? = null,
    val userIdDisplay: String? = null,
    val passwordDisplay: String? = null,
    val associationWarning: String? = null,
    val updatedAt: Long = 0L
)

/**
 * Pure search matcher for Universal Documents.
 *
 * SECURITY INVARIANT: Searches strictly non-sensitive metadata (organization, short name,
 * post title, document type label, filename). Decrypted passwords and User IDs are NEVER
 * inspected, indexed, or exposed via search.
 */
object UniversalDocumentSearchHelper {

    fun matches(
        query: String,
        orgName: String?,
        shortName: String?,
        postTitle: String?,
        docTypeLabel: String,
        fileName: String,
        extraMetadata: String? = null
    ): Boolean {
        val needle = query.trim().lowercase(Locale.ENGLISH)
        if (needle.isEmpty()) return true
        val tokens = needle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val haystack = buildString {
            orgName?.let { append(it).append(' ') }
            shortName?.let { append(it).append(' ') }
            postTitle?.let { append(it).append(' ') }
            append(docTypeLabel).append(' ')
            append(fileName).append(' ')
            extraMetadata?.let { append(it) }
        }.lowercase(Locale.ENGLISH)
        return tokens.all { token -> haystack.contains(token) }
    }
}
