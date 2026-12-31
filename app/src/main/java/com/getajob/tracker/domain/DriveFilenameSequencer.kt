package com.getajob.tracker.domain

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Google Drive hierarchy (Pass G — simplified flat-per-post structure):
 *
 * ```text
 * Get a Job/
 * └── BEPZA/
 *     ├── Circular.pdf                  (FILE directly inside Org folder!)
 *     ├── Office Sohayok/
 *     │   ├── Applicant_Copy.pdf        (FILE directly inside Post folder — NO subfolder!)
 *     │   └── Admit_Card.pdf            (FILE directly inside Post folder — NO subfolder!)
 *     └── Cum Computer Typist/
 *         ├── Applicant_Copy.pdf
 *         └── Admit_Card.pdf
 * ```
 *
 * Security note: credentials are NEVER uploaded as plaintext files. Portable cross-device
 * backups use AES-256-GCM + PBKDF2 passphrase encryption via EncryptedBackupCodec.
 */
object DriveFilenameSequencer {

    val ROOT_FOLDER_NAME: String
        get() = DriveEnvironmentConfig.rootFolderName
    const val KIT_FOLDER_NAME = "My_Profile"
    const val LEGACY_KIT_FOLDER_NAME_UNDERSCORE = "_My_Profile"
    const val LEGACY_KIT_FOLDER_NAME = "_Form_Fill_Kit"
    const val INBOX_FOLDER_NAME = "_Needs_Review"

    private val YEAR_MONTH_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM", Locale.US).withZone(ZoneOffset.UTC)

    private val SANITIZE_REGEX = Regex("""[^A-Za-z0-9]+""")
    private val OTHER_SEQ_REGEX = Regex("""^(?:07_)?Other_(\d+)\.[^.]+$""", RegexOption.IGNORE_CASE)

    fun sanitizeSegment(raw: String, maxLength: Int = 24): String {
        val cleaned = raw.trim()
            .replace(SANITIZE_REGEX, "_")
            .trim('_')
        if (cleaned.isEmpty()) return "Item"
        return cleaned.take(maxLength).trim('_').ifEmpty { "Item" }
    }

    /** Human-readable Organization folder name under `Get a Job/<Organization>/`. */
    fun buildOrganizationFolderName(orgShortOrName: String): String =
        sanitizeSegment(orgShortOrName, maxLength = 32)

    /**
     * Clean Post subfolder directly inside `<Organization>/<Post Title>/` (e.g. `Office Sohayok`).
     * Pass [shortIdForDisambiguation] when another distinct post in the same org shares the name.
     */
    fun buildPostFolderName(postTitle: String, shortIdForDisambiguation: String? = null): String {
        val base = postTitle.trim()
            .replace(SANITIZE_REGEX, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(42)
            .trim()
            .ifEmpty { "Post" }
        val disamb = shortIdForDisambiguation?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { sanitizeSegment(it, maxLength = 12) }
        return if (disamb != null) "$base ($disamb)" else base
    }

    /** Legacy folder name kept solely for backward-compatible callers/tests. */
    fun buildJobPostSubfolderName(
        publishedAtEpochMillis: Long?,
        postTitle: String,
        postPrimaryId: String,
        fallbackEpochMillis: Long = System.currentTimeMillis()
    ): String {
        val ym = YEAR_MONTH_FORMATTER.format(Instant.ofEpochMilli(publishedAtEpochMillis ?: fallbackEpochMillis))
        val post = sanitizeSegment(postTitle, maxLength = 28)
        val shortId = sanitizeSegment(postPrimaryId, maxLength = 12)
        return "${ym}_${post}_${shortId}"
    }

    /**
     * Pass G simplified Drive hierarchy:
     * ALL document files are placed directly inside `<Org>/` (for `CIRCULAR`) or
     * `<Org>/<Post>/` (for `APPLICANT_COPY`, `ADMIT_CARD`, `OTHER`) — NO redundant
     * `Applicant Copy/`, `Admit Card/`, or `Other/` subfolders!
     */
    fun buildDocumentTypeFolderNameOrNull(@Suppress("UNUSED_PARAMETER") stage: DocumentStage): String? = null

    /** Backward-compatible non-null helper used by tests & display code. */
    fun buildDocumentTypeFolderName(stage: DocumentStage): String =
        stage.activeNormalized().folderDisplayName

    /**
     * Organization-level circular filename directly inside `Get a Job/<Organization>/`.
     * First circular uses `Circular.<ext>`; additional distinct circulars add a short Memo/ID suffix
     * so multiple circulars under one org never collide or overwrite each other.
     */
    fun buildOrganizationCircularFileName(
        extension: String,
        circularIdOrMemo: String? = null,
        existingCircularNamesInOrg: List<String> = emptyList()
    ): String {
        val cleanExt = extension.trim().trimStart('.').lowercase(Locale.US).ifEmpty { "pdf" }
        val base = "Circular.$cleanExt"
        if (existingCircularNamesInOrg.none { it.equals(base, ignoreCase = true) }) {
            return base
        }
        val suffix = circularIdOrMemo?.trim()?.takeIf { it.isNotEmpty() }
            ?.replace(Regex("""[^A-Za-z0-9]+"""), "_")
            ?.trim('_')
            ?.takeLast(14)
        if (!suffix.isNullOrBlank()) {
            val candidate = "Circular_$suffix.$cleanExt"
            if (existingCircularNamesInOrg.none { it.equals(candidate, ignoreCase = true) }) {
                return candidate
            }
        }
        var n = 2
        while (existingCircularNamesInOrg.any { it.equals("Circular_$n.$cleanExt", ignoreCase = true) }) {
            n++
        }
        return "Circular_$n.$cleanExt"
    }

    /** Clean human-readable filenames without numeric prefixes. */
    fun buildDocumentFileName(
        stage: DocumentStage,
        extension: String,
        existingOtherFileNames: List<String> = emptyList()
    ): String {
        val cleanExt = extension.trim().trimStart('.').lowercase(Locale.US).ifEmpty { "bin" }
        val normalized = stage.activeNormalized()
        return if (normalized == DocumentStage.OTHER) {
            val nextSeq = nextOtherSequenceNumber(existingOtherFileNames)
            "Other_%02d.%s".format(Locale.US, nextSeq, cleanExt)
        } else {
            "${normalized.baseLabel}.$cleanExt"
        }
    }

    fun nextOtherSequenceNumber(existingFileNames: List<String>): Int {
        val maxExisting = existingFileNames.mapNotNull { name ->
            OTHER_SEQ_REGEX.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxExisting + 1
    }

    fun buildKitAssetFileName(isPhoto: Boolean, extension: String): String {
        val cleanExt = extension.trim().trimStart('.').lowercase(Locale.US).ifEmpty { "jpg" }
        val base = if (isPhoto) "Photo_300x300" else "Signature_300x80"
        return "$base.$cleanExt"
    }

    fun resolveExtension(fileName: String?, mimeType: String?): String {
        val fromVerifiedMime = when (mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US)) {
            "application/pdf" -> "pdf"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "text/plain" -> "txt"
            else -> null
        }
        // Prefer magic-byte-verified MIME types over untrusted or misleading extensions (e.g. `.bin`).
        if (fromVerifiedMime != null) return fromVerifiedMime

        val fromName = fileName
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.trim()
            ?.lowercase(Locale.US)
            ?.takeIf { it.isNotEmpty() && it.length <= 6 && it.all { ch -> ch.isLetterOrDigit() } }
        return fromName ?: "bin"
    }
}
