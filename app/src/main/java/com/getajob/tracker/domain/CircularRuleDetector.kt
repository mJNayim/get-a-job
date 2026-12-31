package com.getajob.tracker.domain

import kotlinx.serialization.Serializable

@Serializable
enum class RuleMatchQuality {
    EXACT_MATCH,
    STRONG_MATCH,
    APPROXIMATE_MATCH
}

@Serializable
enum class MultiAppPolicy {
    PROHIBITED,
    EXPLICITLY_PERMITTED,
    NOT_VERIFIED
}

@Serializable
enum class RuleDetectionStatus {
    PENDING,
    DETECTED,
    NO_MATCH,
    CONFLICTING,
    OCR_UNAVAILABLE,
    OCR_FAILED,
    RETRY_ELIGIBLE,
    UNABLE_TO_VERIFY
}

@Serializable
data class CircularRuleDefinition(
    val id: String,
    val bengaliPhrase: String,
    val classification: String,
    val isMultiAppRestriction: Boolean = true,
    val keywords: List<String> = emptyList()
)

@Serializable
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class CircularLineBox(
    val text: String,
    val rect: NormalizedRect? = null
)

@Serializable
data class DetectedCircularRule(
    val ruleId: String,
    val classification: String,
    val phrase: String,
    val matchedSnippet: String,
    val pageNumber: Int,
    val quality: RuleMatchQuality,
    val isMultiAppRestriction: Boolean = true,
    val matchedLineText: String? = null,
    val boundingBox: NormalizedRect? = null,
    val confidence: Float? = null
)

@Serializable
data class CircularRuleDetectionReport(
    val status: RuleDetectionStatus,
    val matches: List<DetectedCircularRule>,
    val multiAppPolicy: MultiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
    val note: String = VERIFICATION_DISCLAIMER,
    val sourceUrlOrHash: String? = null,
    val sourceSizeBytes: Long = 0L,
    val analyzedAtEpochMillis: Long = 0L,
    val analysisVersion: Int = 1,
    val totalPages: Int = 0,
    val pagesProcessed: Int = 0,
    val unreadablePages: List<Int> = emptyList(),
    val failedPages: List<Int> = emptyList(),
    val coverageComplete: Boolean = false,
    val hasConflict: Boolean = false,
    val hasConditionalRestriction: Boolean = false,
    val conflictingEvidence: List<DetectedCircularRule> = emptyList(),
    val verificationReason: String? = null,
    val engineSummary: String? = null,
    val meanOcrConfidence: Int? = null,
    val lowConfidencePages: List<Int> = emptyList()
) {
    val primaryMultiAppWarning: DetectedCircularRule?
        get() = matches.firstOrNull { it.isMultiAppRestriction }

    val isSuccessState: Boolean
        get() = status == RuleDetectionStatus.DETECTED ||
            status == RuleDetectionStatus.NO_MATCH ||
            status == RuleDetectionStatus.CONFLICTING

    val isRetryable: Boolean
        get() = status == RuleDetectionStatus.PENDING ||
            status == RuleDetectionStatus.OCR_FAILED ||
            status == RuleDetectionStatus.OCR_UNAVAILABLE ||
            status == RuleDetectionStatus.RETRY_ELIGIBLE ||
            status == RuleDetectionStatus.UNABLE_TO_VERIFY

    /**
     * True when verification stopped solely because the document exceeds the automatic
     * page-processing cap (no page error/unreadable failure). Retrying alone cannot
     * overcome this deterministic limit, so the UI must not offer a misleading Retry action.
     */
    val isDeterministicPageLimit: Boolean
        get() = status == RuleDetectionStatus.UNABLE_TO_VERIFY &&
            failedPages.isEmpty() &&
            unreadablePages.isEmpty() &&
            totalPages > 0 &&
            pagesProcessed < totalPages

    /** True when the circular contains a category-specific clause rather than a universal rule. */
    val isCategoryScopedRule: Boolean
        get() = status == RuleDetectionStatus.UNABLE_TO_VERIFY &&
            hasConditionalRestriction &&
            !hasConflict &&
            matches.isNotEmpty()

    /** True only when an explicit user retry can plausibly improve or repeat analysis. */
    val canUserRetry: Boolean
        get() = isRetryable &&
            !isDeterministicPageLimit &&
            !isCategoryScopedRule &&
            status != RuleDetectionStatus.PENDING

    val displayLabel: String
        get() = when {
            isCategoryScopedRule -> "Category-specific rule."
            status == RuleDetectionStatus.DETECTED -> "Restriction detected."
            status == RuleDetectionStatus.NO_MATCH -> "No restriction detected."
            status == RuleDetectionStatus.PENDING -> "Analysis pending."
            status == RuleDetectionStatus.CONFLICTING -> "Conflicting statements."
            else -> "Unable to verify."
        }

    /**
     * True only when all pages were analyzed cleanly under the current analysis version with
     * sufficient recognition quality and no restriction was detected. Prevents legacy or
     * incomplete `NO_MATCH` reports from being presented as verified negatives.
     */
    val isVerifiedNoRestriction: Boolean
        get() = status == RuleDetectionStatus.NO_MATCH &&
            analysisVersion >= CURRENT_ANALYSIS_VERSION &&
            coverageComplete &&
            totalPages > 0 &&
            unreadablePages.isEmpty() &&
            failedPages.isEmpty() &&
            lowConfidencePages.isEmpty()

    companion object {
        // v5: page-quality rule tightened to `conf in 1..29 || (conf in 1..39 && finalBnChars < 40)`.
        // Older v1-v4 NO_MATCH reports lack per-page confidence records and MUST be reanalyzed.
        const val CURRENT_ANALYSIS_VERSION = 5
        const val TARGET_SENTENCE = "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।"
        const val NO_RESTRICTION_MESSAGE =
            "No one-post application restriction was detected in this circular."
        const val UNABLE_TO_VERIFY_MESSAGE =
            "Some circular content could not be verified. Please check the original PDF."
        const val VERIFICATION_DISCLAIMER =
            "Automated text analysis. Please verify against the original circular."
    }
}

/**
 * Narrow, high-precision Bengali OCR detector (Pass I.2 Phase 4).
 *
 * ONE specific purpose: identify whether a circular explicitly restricts candidates to
 * **one position only**:
 * `একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।`
 * (plus genuine semantic/typographical variations of that exact restriction).
 *
 * EXPLICITLY EXCLUDES unrelated instructions — these NEVER trigger `PROHIBITED`:
 * - বাতিল বলে গণ্য হবে
 * - আবেদন ফি অফেরতযোগ্য
 * - অসম্পূর্ণ আবেদন
 * - নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়
 *
 * Absence of a match ALWAYS returns `MultiAppPolicy.NOT_VERIFIED` (never infers permitted).
 */
object CircularRuleDetector {

    /** Exact agreed Bengali target phrase for strict single-rule matching. */
    const val EXACT_RESTRICTED_PHRASE_BN = "একাধিক পদে আবেদন করা যাবে না"

    /** Minimum Bengali script characters required to trust a negative (NOT_DETECTED) OCR result. */
    const val MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE = 20

    /** Minimum Latin letters required to trust a negative result on an English-only circular. */
    const val MIN_LATIN_CHARS_FOR_VERIFIED_NEGATIVE = 80

    /**
     * Extensible strict rule registry. Currently activates ONLY the single agreed exact Bengali
     * phrase (`একাধিক পদে আবেদন করা যাবে না`); additional explicit rules can be added here later.
     */
    val ONE_POST_RULE_SET: List<CircularRuleDefinition> = listOf(
        CircularRuleDefinition(
            id = "one_post_multi_not_allowed",
            bengaliPhrase = EXACT_RESTRICTED_PHRASE_BN,
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("একাধিক", "পদে", "আবেদন", "যাবে", "না")
        )
    )

    val DEFAULT_RULES: List<CircularRuleDefinition> = listOf(
        CircularRuleDefinition(
            id = "one_post_exact_target",
            bengaliPhrase = "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "কেবল", "একটি", "পদেই", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_kebalmatro_podei",
            // Exact verified wording from real HED2026 circular page 2 clause (জ)!
            bengaliPhrase = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "কেবলমাত্র", "একটি", "পদেই", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_shudhumatro_podei",
            bengaliPhrase = "একজন প্রার্থী শুধুমাত্র একটি পদেই আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "শুধুমাত্র", "একটি", "পদেই", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_shudhumatro",
            bengaliPhrase = "একজন প্রার্থী শুধুমাত্র একটি পদে আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "শুধুমাত্র", "একটি", "পদে", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_kebalmatro",
            bengaliPhrase = "একজন প্রার্থী কেবলমাত্র একটি পদে আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "কেবলমাত্র", "একটি", "পদে", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_not_more_than_one",
            bengaliPhrase = "একজন প্রার্থী একটির বেশি পদে আবেদন করতে পারবেন না",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "একটির", "বেশি", "পদে", "আবেদন", "না")
        ),
        CircularRuleDefinition(
            id = "one_post_multi_not_allowed",
            bengaliPhrase = "একাধিক পদে আবেদন করা যাবে না",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("একাধিক", "পদে", "আবেদন", "যাবে", "না")
        ),
        CircularRuleDefinition(
            id = "one_post_multi_cannot_apply",
            bengaliPhrase = "একজন প্রার্থী একাধিক পদে আবেদন করতে পারবেন না",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "একাধিক", "পদে", "আবেদন", "পারবেন", "না")
        ),
        CircularRuleDefinition(
            id = "one_post_shudhu_ekti_jabe",
            bengaliPhrase = "শুধুমাত্র একটি পদে আবেদন করা যাবে",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("শুধুমাত্র", "একটি", "পদে", "আবেদন", "যাবে")
        ),
        CircularRuleDefinition(
            id = "one_post_kebal_ekti_parben",
            bengaliPhrase = "একজন প্রার্থী কেবল একটি পদে আবেদন করতে পারবেন",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("প্রার্থী", "কেবল", "একটি", "পদে", "আবেদন", "পারবেন")
        ),
        CircularRuleDefinition(
            id = "one_post_en_only_one",
            bengaliPhrase = "apply for only one post",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("apply", "only", "one", "post")
        ),
        CircularRuleDefinition(
            id = "one_post_en_only_one_position",
            bengaliPhrase = "apply for only one position",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("apply", "only", "one", "position")
        ),
        CircularRuleDefinition(
            id = "one_post_en_only_one_app_permitted",
            bengaliPhrase = "only one application is permitted per candidate",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("only", "one", "application", "permitted", "candidate")
        ),
        CircularRuleDefinition(
            id = "one_post_en_only_one_post_permitted",
            bengaliPhrase = "only one post is permitted per candidate",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("only", "one", "post", "permitted", "candidate")
        ),
        CircularRuleDefinition(
            id = "one_post_en_cannot_apply_more",
            bengaliPhrase = "cannot apply for more than one post",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("cannot", "apply", "more", "one", "post")
        ),
        CircularRuleDefinition(
            id = "one_post_en_not_more_than_one",
            bengaliPhrase = "more than one post is not allowed",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("more", "than", "one", "post", "not", "allowed")
        ),
        CircularRuleDefinition(
            id = "one_post_en_multiple_not_allowed",
            bengaliPhrase = "multiple applications are not allowed",
            classification = "One position only",
            isMultiAppRestriction = true,
            keywords = listOf("multiple", "applications", "not", "allowed")
        )
    )

    // Semantic restriction regexes (Bengali + English, including numerals ১/1 and cancellation forms)
    private val SINGLE_POST_OCR_REGEX = Regex(
        """(?:একজন\s+)?(?:প্রার্থী|আবেদনকারী)\s+(?:কেবলমাত্র|কেবল|শুধুমাত্র|শুধু)\s+(?:একটি|১\s*(?:এক\s*)?টি|১\s*একটি|1\s*টি)(?:মাত্র)?\s+পদে[ই]?\s+আবেদন\s+করতে\s+(?:পারবেন|পারবে)"""
    )
    private val SINGLE_POST_ONLY_IMPERSONAL_BN_REGEX = Regex(
        """(?:কেবলমাত্র|কেবল|শুধুমাত্র|শুধু)\s+(?:একটি|১\s*(?:এক\s*)?টি|১\s*একটি|1\s*টি)(?:মাত্র)?\s+পদে[ই]?\s+(?:আবেদন\s+করা\s+যাবে|আবেদন\s+গ্রহণযোগ্য|আবেদন\s+করতে\s+(?:পারবেন|পারবে))"""
    )
    private val SINGLE_POST_MULTI_NEG_BN_REGEX = Regex(
        """(?:একাধিক|একটির\s+(?:বেশি|অধিক)|১\s*টির\s+(?:বেশি|অধিক))\s+পদে(?:র\s+জন্য)?\s+(?:আবেদন\s+করা\s+যাবে\s+না|আবেদন\s+করতে\s+(?:পারবেন|পারবে)\s+না|আবেদন\s+গ্রহণযোগ্য\s+ন(?:য়|য়)|আবেদন\s+বাতিল\s+বলে\s+গণ্য\s+হবে|আবেদন\s+করলে\s+(?:সকল|সবগুলো?|সব)\s+আবেদন\s+বাতিল)"""
    )
    private val SINGLE_POST_MULTI_APP_NEG_BN_REGEX = Regex(
        """(?:একজন\s+)?(?:প্রার্থী|আবেদনকারী)\s+(?:একাধিক|একটির\s+(?:বেশি|অধিক)|১\s*টির\s+(?:বেশি|অধিক))\s+(?:পদে\s+)?আবেদন\s+(?:করতে\s+(?:পারবেন|পারবে)\s+না|করলে\s+(?:সকল|সবগুলো?|সব)\s+আবেদন\s+বাতিল)"""
    )
    private val SINGLE_POST_EN_REGEX = Regex(
        """(?i)(?:can(?:not|'t)|may\s+not|shall\s+not|not\s+(?:allowed|eligible|permitted)\s+to|no\s+(?:candidate|applicant)\s+(?:may|can|shall))\s+apply\s+for\s+(?:more\s+than\s+(?:one|1)|multiple)\s+(?:posts?|positions?|applications?)"""
    )
    private val SINGLE_POST_EN_ONLY_REGEX = Regex(
        """(?i)(?:apply\s+for\s+(?:only\s+(?:one|1)|one)\s+(?:post|position)(?:\s+only)?|only\s+(?:one|1)\s+(?:application|post|position)(?:\s*/\s*(?:post|application))?\s+(?:is\s+)?(?:permitted|allowed|accepted)\s+per\s+(?:candidate|applicant)|only\s+(?:one|1)\s+(?:post|position)\s+per\s+(?:candidate|applicant)|multiple\s+applications?\s+(?:will|shall)\s+be\s+(?:cancelled|canceled|rejected))\b"""
    )

    // Explicit multi-post permission regexes (Bengali + English) — MUST NOT trigger false positives!
    // Note: Java regex `\b` does not recognize Bengali combining marks as word chars, AND without
    // a word-end boundary after `পারবেন|পারবে`, regex backtracks to `পারবে` before `ন না`.
    private val EXPLICIT_MULTI_PERMITTED_BN = Regex(
        """(?:একাধিক|একটির\s+(?:বেশি|অধিক)|ভিন্ন\s+ভিন্ন)\s+পদে(?:র\s+জন্য)?\s+(?:পৃথকভাবে\s+|আলাদা\s+আলাদা\s+)?আবেদন\s+(?:করা\s+যাবে|করতে\s+(?:পারবেন|পারবে))(?=[\s।.,;:!?]|$)(?!\s*(?:না|নয়|নয়)(?:[\s।.,;:!?]|$))"""
    )
    private val EXPLICIT_MULTI_PERMITTED_EN = Regex(
        """(?i)\b(?:may|can|are\s+allowed\s+to|are\s+permitted\s+to)\s+apply\s+for\s+(?:more\s+than\s+(?:one|1)|multiple)\s+(?:posts?|positions?|applications?)\b"""
    )

    private enum class ClauseScope {
        UNIVERSAL,
        DEPARTMENTAL_ONLY,
        GENERAL_ONLY,
        SEPARATE_CIRCULAR
    }

    private val SCOPE_DEPARTMENTAL_BN = Regex("""(?:বিভাগীয়|কর্মরত|অভ্যন্তরীণ)\s+প্রার্থীদের?\s*(?:ক্ষেত্রে|জন্য|বেলায়)?|বিভাগীয়\s+প্রার্থীরা""")
    private val SCOPE_DEPARTMENTAL_EN = Regex("""(?i)\b(?:departmental|in[- ]service|internal)\s+candidates?\b""")
    private val SCOPE_GENERAL_BN = Regex("""(?:সাধারণ|অন্যান্য|বাহ্যিক|বহিঃস্থ)\s+প্রার্থীদের?\s*(?:ক্ষেত্রে|জন্য|বেলায়)?|(?:সাধারণ|অন্যান্য|বাহ্যিক)\s+প্রার্থীরা""")
    private val SCOPE_GENERAL_EN = Regex("""(?i)\b(?:general|other|external|non[- ]departmental)\s+candidates?\b""")
    private val SCOPE_SEPARATE_CIRCULAR_BN = Regex("""(?:ভিন্ন\s+ভিন্ন|পৃথক|আলাদা)\s+বিজ্ঞপ্তি""")
    private val SCOPE_SEPARATE_CIRCULAR_EN = Regex("""(?i)\b(?:separate|different)\s+(?:circulars?|advertisements?|recruitments?)\b""")

    // Conditional / exception cue regexes (used to annotate genuine restrictions with exception cues)
    private val CONDITIONAL_BN_REGEX = Regex(
        """(?:তবে|ব্যতিক্রম|ক্ষেত্রবিশেষে|বিভাগীয়\s+প্রার্থীদের\s+ক্ষেত্রে|সাপেক্ষে|শর্তসাপেক্ষে|যদি\s+যোগ্যতা\s+থাকে)"""
    )
    private val CONDITIONAL_EN_REGEX = Regex(
        """(?i)\b(?:except|unless|subject\s+to|provided\s+that|departmental\s+candidates|where\s+applicable)\b"""
    )

    fun normalizeBengaliText(raw: String): String =
        BengaliTextNormalizer.normalizeForMatching(raw)

    /** Detects one-post restrictions retaining real OCR line bounding boxes when available. */
    fun detectAcrossPagesWithLines(
        pages: List<Pair<Int, String>>,
        lineBoxesByPage: Map<Int, List<CircularLineBox>> = emptyMap(),
        ocrAvailable: Boolean,
        ocrFailed: Boolean = false,
        rules: List<CircularRuleDefinition> = DEFAULT_RULES,
        sourceUrlOrHash: String? = null,
        sourceSizeBytes: Long = 0L,
        analyzedAtEpochMillis: Long = System.currentTimeMillis(),
        minBengaliCharsForNegative: Int = 0,
        totalPages: Int = pages.size,
        unreadablePages: List<Int> = emptyList(),
        failedPages: List<Int> = emptyList(),
        lowConfidencePages: List<Int> = emptyList(),
        meanOcrConfidence: Int? = null,
        engineSummary: String? = null
    ): CircularRuleDetectionReport {
        val base = detectAcrossPages(
            pages = pages,
            ocrAvailable = ocrAvailable,
            ocrFailed = ocrFailed,
            rules = rules,
            sourceUrlOrHash = sourceUrlOrHash,
            sourceSizeBytes = sourceSizeBytes,
            analyzedAtEpochMillis = analyzedAtEpochMillis,
            minBengaliCharsForNegative = minBengaliCharsForNegative,
            totalPages = totalPages,
            unreadablePages = unreadablePages,
            failedPages = failedPages,
            lowConfidencePages = lowConfidencePages,
            meanOcrConfidence = meanOcrConfidence,
            engineSummary = engineSummary
        )
        if (base.matches.isEmpty() && base.conflictingEvidence.isEmpty()) return base
        if (lineBoxesByPage.isEmpty()) return base

        fun attachLineBox(match: DetectedCircularRule): DetectedCircularRule {
            val lines = lineBoxesByPage[match.pageNumber].orEmpty()
            val normPhrase = normalizeBengaliText(match.phrase).lowercase()
            val prefixProbe = normPhrase.take(24)
            // Never match against `matchedSnippet` (which includes 28 leading chars of the
            // previous line and can mis-highlight the preceding clause, e.g. clause ছ instead of জ!).
            val matchedLine = lines.firstOrNull { line ->
                val normLine = normalizeBengaliText(line.text).lowercase()
                normPhrase.length >= 8 && normLine.contains(normPhrase)
            } ?: lines.firstOrNull { line ->
                val normLine = normalizeBengaliText(line.text).lowercase()
                if (match.isMultiAppRestriction) {
                    SINGLE_POST_OCR_REGEX.containsMatchIn(normLine) ||
                        SINGLE_POST_ONLY_IMPERSONAL_BN_REGEX.containsMatchIn(normLine) ||
                        SINGLE_POST_MULTI_NEG_BN_REGEX.containsMatchIn(normLine) ||
                        SINGLE_POST_MULTI_APP_NEG_BN_REGEX.containsMatchIn(normLine) ||
                        SINGLE_POST_EN_REGEX.containsMatchIn(normLine) ||
                        SINGLE_POST_EN_ONLY_REGEX.containsMatchIn(normLine)
                } else {
                    EXPLICIT_MULTI_PERMITTED_BN.containsMatchIn(normLine) ||
                        EXPLICIT_MULTI_PERMITTED_EN.containsMatchIn(normLine)
                }
            } ?: lines.firstOrNull { line ->
                val normLine = normalizeBengaliText(line.text).lowercase()
                prefixProbe.length >= 16 && normLine.contains(prefixProbe)
            }
            return if (matchedLine != null) {
                match.copy(
                    matchedLineText = matchedLine.text.trim(),
                    boundingBox = matchedLine.rect
                )
            } else match
        }

        return base.copy(
            matches = base.matches.map(::attachLineBox),
            conflictingEvidence = base.conflictingEvidence.map(::attachLineBox)
        )
    }

    /**
     * Strict single-rule Bengali detector activating ONLY [ONE_POST_RULE_SET]
     * (`একাধিক পদে আবেদন করা যাবে না`) with NFC, whitespace, line-break, and punctuation
     * normalization — NO broad fuzzy regex matching.
     *
     * Never reports `NO_MATCH` (`NOT_DETECTED`) on empty or insufficient Bengali text;
     * returns `RETRY_ELIGIBLE` instead.
     */
    fun detectOnePostRuleStrict(
        pages: List<Pair<Int, String>>,
        ocrAvailable: Boolean,
        ocrFailed: Boolean = false,
        rules: List<CircularRuleDefinition> = ONE_POST_RULE_SET,
        sourceUrlOrHash: String? = null,
        sourceSizeBytes: Long = 0L,
        analyzedAtEpochMillis: Long = System.currentTimeMillis(),
        minBengaliCharsForNegative: Int = MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE
    ): CircularRuleDetectionReport {
        if (!ocrAvailable) {
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_UNAVAILABLE,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Bengali OCR model is not available. Please verify in the original circular.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis
            )
        }
        if (ocrFailed) {
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_FAILED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Analysis failed on this circular. Please verify in the original circular.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis
            )
        }

        val found = mutableListOf<DetectedCircularRule>()
        val seenPages = HashSet<Int>()
        var totalBengaliChars = 0

        for ((pageNumber, rawPageText) in pages) {
            if (rawPageText.isBlank()) continue
            val normPage = normalizeBengaliText(rawPageText)
            totalBengaliChars += BengaliTextNormalizer.countBengaliChars(normPage)
            for (rule in rules) {
                val exactRaw = rawPageText.contains(rule.bengaliPhrase)
                val normPhrase = normalizeBengaliText(rule.bengaliPhrase)
                val normMatch = normPhrase.isNotEmpty() && normPage.contains(normPhrase)
                if ((exactRaw || normMatch) && seenPages.add(pageNumber)) {
                    val snippet = extractContextSnippet(normPage, normPhrase)
                    found.add(
                        DetectedCircularRule(
                            ruleId = rule.id,
                            classification = rule.classification,
                            phrase = rule.bengaliPhrase,
                            matchedSnippet = snippet,
                            matchedLineText = findBestMatchingLine(rawPageText, rule.bengaliPhrase),
                            pageNumber = pageNumber,
                            quality = if (exactRaw) RuleMatchQuality.EXACT_MATCH else RuleMatchQuality.STRONG_MATCH,
                            isMultiAppRestriction = rule.isMultiAppRestriction,
                            confidence = if (exactRaw) 0.99f else 0.92f
                        )
                    )
                    break
                }
            }
        }

        return when {
            found.isNotEmpty() -> CircularRuleDetectionReport(
                status = RuleDetectionStatus.DETECTED,
                matches = found.sortedBy { it.pageNumber },
                multiAppPolicy = MultiAppPolicy.PROHIBITED,
                note = CircularRuleDetectionReport.VERIFICATION_DISCLAIMER,
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis
            )
            totalBengaliChars < minBengaliCharsForNegative -> CircularRuleDetectionReport(
                status = RuleDetectionStatus.RETRY_ELIGIBLE,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Insufficient Bengali text extracted to verify restriction. Eligible for retry.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis
            )
            else -> CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Not detected on analyzed pages. Please verify in the original circular.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis
            )
        }
    }

    fun detectAcrossPages(
        pages: List<Pair<Int, String>>,
        ocrAvailable: Boolean,
        ocrFailed: Boolean = false,
        rules: List<CircularRuleDefinition> = DEFAULT_RULES,
        sourceUrlOrHash: String? = null,
        sourceSizeBytes: Long = 0L,
        analyzedAtEpochMillis: Long = System.currentTimeMillis(),
        minBengaliCharsForNegative: Int = 0,
        totalPages: Int = pages.size,
        unreadablePages: List<Int> = emptyList(),
        failedPages: List<Int> = emptyList(),
        lowConfidencePages: List<Int> = emptyList(),
        meanOcrConfidence: Int? = null,
        engineSummary: String? = null
    ): CircularRuleDetectionReport {
        val pagesProcessed = pages.size
        val effectiveTotalPages = maxOf(totalPages, pagesProcessed)
        val coverageComplete = effectiveTotalPages > 0 &&
            pagesProcessed >= effectiveTotalPages &&
            unreadablePages.isEmpty() &&
            failedPages.isEmpty()

        if (!ocrAvailable) {
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_UNAVAILABLE,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Bengali OCR model is not available yet. Please verify in the original circular.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                totalPages = effectiveTotalPages,
                pagesProcessed = pagesProcessed,
                unreadablePages = unreadablePages,
                failedPages = failedPages,
                coverageComplete = false,
                verificationReason = "Offline OCR engine is unavailable.",
                engineSummary = engineSummary,
                meanOcrConfidence = meanOcrConfidence,
                lowConfidencePages = lowConfidencePages
            )
        }
        if (ocrFailed) {
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_FAILED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Analysis failed on this circular. Please verify in the original circular.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                totalPages = effectiveTotalPages,
                pagesProcessed = pagesProcessed,
                unreadablePages = unreadablePages,
                failedPages = failedPages,
                coverageComplete = false,
                verificationReason = "OCR or PDF parsing failed before verification completed.",
                engineSummary = engineSummary,
                meanOcrConfidence = meanOcrConfidence,
                lowConfidencePages = lowConfidencePages
            )
        }

        val restrictionMatches = mutableListOf<DetectedCircularRule>()
        val restrictionScopes = HashMap<Pair<Int, String>, ClauseScope>()
        val permissionMatches = mutableListOf<DetectedCircularRule>()
        val permissionScopes = HashMap<Pair<Int, String>, ClauseScope>()
        val seenRestrictionPages = HashSet<Int>()
        val seenPermissionPages = HashSet<Int>()
        var anyConditional = false

        for ((pageNumber, rawPageText) in pages) {
            if (rawPageText.isBlank()) continue
            val normPage = normalizeBengaliText(rawPageText)
            val normPageLower = normPage.lowercase()

            // Detect explicit permission clauses (Bengali + English), ignoring statements about
            // a DIFFERENT circular/advertisement process so they never create false conflicts.
            val bnPerm = EXPLICIT_MULTI_PERMITTED_BN.find(normPage)
            val enPerm = EXPLICIT_MULTI_PERMITTED_EN.find(normPage)
            val permMatch = bnPerm ?: enPerm
            if (permMatch != null && seenPermissionPages.add(pageNumber)) {
                val permSnippet = extractContextSnippet(normPage, permMatch.value.trim())
                val permLine = findBestMatchingLine(rawPageText, permMatch.value.trim())
                val permScope = classifyClauseScope(permLine ?: permSnippet)
                if (permScope != ClauseScope.SEPARATE_CIRCULAR) {
                    val permRule = DetectedCircularRule(
                        ruleId = if (bnPerm != null) "multi_post_permitted_bn" else "multi_post_permitted_en",
                        classification = "Multiple posts permitted",
                        phrase = permMatch.value.trim(),
                        matchedSnippet = permSnippet,
                        matchedLineText = permLine,
                        pageNumber = pageNumber,
                        quality = RuleMatchQuality.STRONG_MATCH,
                        isMultiAppRestriction = false,
                        confidence = 0.86f
                    )
                    permissionMatches.add(permRule)
                    permissionScopes[pageNumber to permRule.ruleId] = permScope
                }
            }

            // 1. Exact verbatim match against known restriction phrases (retaining ACTUAL circular wording!).
            var matchedForPage: DetectedCircularRule? = null
            for (rule in rules) {
                val isEn = rule.id.startsWith("one_post_en_")
                val isMatch = if (isEn) {
                    rawPageText.contains(rule.bengaliPhrase, ignoreCase = true)
                } else {
                    rawPageText.contains(rule.bengaliPhrase)
                }
                if (isMatch) {
                    val snippet = extractContextSnippet(normPage, normalizeBengaliText(rule.bengaliPhrase))
                    val matchedLine = findBestMatchingLine(rawPageText, rule.bengaliPhrase)
                    val scope = classifyClauseScope(matchedLine ?: snippet)
                    if (scope == ClauseScope.SEPARATE_CIRCULAR) continue
                    val conditional = isConditionalContext(snippet) || (matchedLine != null && isConditionalContext(matchedLine))
                    if (conditional) anyConditional = true
                    matchedForPage = DetectedCircularRule(
                        ruleId = rule.id,
                        classification = rule.classification,
                        phrase = if (rule.id == "one_post_exact_target") CircularRuleDetectionReport.TARGET_SENTENCE else rule.bengaliPhrase,
                        matchedSnippet = snippet,
                        matchedLineText = matchedLine ?: snippet,
                        pageNumber = pageNumber,
                        quality = RuleMatchQuality.EXACT_MATCH,
                        isMultiAppRestriction = true,
                        confidence = 0.98f
                    )
                    restrictionScopes[pageNumber to rule.id] = scope
                    break
                }
            }

            // 2. Strong normalized match (handles Bengali nukta/matra/OCR spacing/punctuation/line breaks).
            if (matchedForPage == null) {
                for (rule in rules) {
                    val isEn = rule.id.startsWith("one_post_en_")
                    val normPhrase = normalizeBengaliText(rule.bengaliPhrase).lowercase()
                    if (normPhrase.isNotEmpty() && normPageLower.contains(normPhrase)) {
                        val snippet = extractContextSnippet(normPage, normalizeBengaliText(rule.bengaliPhrase))
                        val matchedLine = findBestMatchingLine(rawPageText, rule.bengaliPhrase)
                        val scope = classifyClauseScope(matchedLine ?: snippet)
                        if (scope == ClauseScope.SEPARATE_CIRCULAR) continue
                        val conditional = isConditionalContext(snippet) || (matchedLine != null && isConditionalContext(matchedLine))
                        if (conditional) anyConditional = true
                        matchedForPage = DetectedCircularRule(
                            ruleId = rule.id,
                            classification = rule.classification,
                            phrase = if (rule.id == "one_post_exact_target") CircularRuleDetectionReport.TARGET_SENTENCE else rule.bengaliPhrase,
                            matchedSnippet = snippet,
                            matchedLineText = matchedLine ?: snippet,
                            pageNumber = pageNumber,
                            quality = RuleMatchQuality.STRONG_MATCH,
                            isMultiAppRestriction = true,
                            confidence = 0.88f
                        )
                        restrictionScopes[pageNumber to rule.id] = scope
                        break
                    }
                }
            }

            // 3. Semantic OCR-resilient patterns strictly for one-post restrictions (Bengali + English).
            if (matchedForPage == null) {
                val bnMatch = SINGLE_POST_OCR_REGEX.find(normPage)
                    ?: SINGLE_POST_ONLY_IMPERSONAL_BN_REGEX.find(normPage)
                    ?: SINGLE_POST_MULTI_NEG_BN_REGEX.find(normPage)
                    ?: SINGLE_POST_MULTI_APP_NEG_BN_REGEX.find(normPage)
                val enMatch = if (bnMatch == null) {
                    SINGLE_POST_EN_REGEX.find(normPage) ?: SINGLE_POST_EN_ONLY_REGEX.find(normPage)
                } else null
                val m = bnMatch ?: enMatch
                if (m != null) {
                    val snippet = extractContextSnippet(normPage, m.value.trim())
                    val matchedLine = findBestMatchingLine(rawPageText, m.value.trim())
                    val scope = classifyClauseScope(matchedLine ?: snippet)
                    if (scope != ClauseScope.SEPARATE_CIRCULAR) {
                        val conditional = isConditionalContext(snippet) || (matchedLine != null && isConditionalContext(matchedLine))
                        if (conditional) anyConditional = true
                        val ruleId = if (bnMatch != null) "one_post_ocr_pattern" else "one_post_en_pattern"
                        matchedForPage = DetectedCircularRule(
                            ruleId = ruleId,
                            classification = "One position only",
                            phrase = m.value.trim(),
                            matchedSnippet = snippet,
                            matchedLineText = matchedLine ?: m.value.trim(),
                            pageNumber = pageNumber,
                            quality = RuleMatchQuality.STRONG_MATCH,
                            isMultiAppRestriction = true,
                            confidence = 0.82f
                        )
                        restrictionScopes[pageNumber to ruleId] = scope
                    }
                }
            }

            if (matchedForPage != null && seenRestrictionPages.add(pageNumber)) {
                restrictionMatches.add(matchedForPage)
            }
        }

        val sortedRestrictions = restrictionMatches.sortedWith(
            compareBy<DetectedCircularRule> { it.quality.ordinal }
                .thenBy { it.pageNumber }
        )
        val sortedPermissions = permissionMatches.sortedBy { it.pageNumber }

        // Scope-aware conflict & category-specific handling:
        // - Disjoint candidate categories (e.g. departmental restriction + general permission) are
        //   NOT merged into a false conflict, and a category-specific restriction is NEVER reported
        //   as a universal prohibition.
        // - Overlapping or universal/unresolved restriction + permission remain CONFLICTING.
        if (sortedRestrictions.isNotEmpty()) {
            val rScopes = sortedRestrictions.map { restrictionScopes[it.pageNumber to it.ruleId] ?: ClauseScope.UNIVERSAL }
            val hasUniversalRestriction = rScopes.any { it == ClauseScope.UNIVERSAL }

            if (sortedPermissions.isNotEmpty()) {
                val pScopes = sortedPermissions.map { permissionScopes[it.pageNumber to it.ruleId] ?: ClauseScope.UNIVERSAL }
                val clearlyDisjoint = !hasUniversalRestriction && rScopes.all { rs ->
                    pScopes.all { ps ->
                        (rs == ClauseScope.DEPARTMENTAL_ONLY && ps == ClauseScope.GENERAL_ONLY) ||
                            (rs == ClauseScope.GENERAL_ONLY && ps == ClauseScope.DEPARTMENTAL_ONLY)
                    }
                }
                if (clearlyDisjoint) {
                    return CircularRuleDetectionReport(
                        status = RuleDetectionStatus.UNABLE_TO_VERIFY,
                        matches = sortedRestrictions,
                        conflictingEvidence = sortedPermissions,
                        multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                        hasConflict = false,
                        hasConditionalRestriction = true,
                        note = "Different rules apply to separate candidate categories. Check which rule applies to you.",
                        verificationReason = "Restriction and permission statements apply to different candidate categories (departmental vs. general candidates).",
                        sourceUrlOrHash = sourceUrlOrHash,
                        sourceSizeBytes = sourceSizeBytes,
                        analyzedAtEpochMillis = analyzedAtEpochMillis,
                        analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                        totalPages = effectiveTotalPages,
                        pagesProcessed = pagesProcessed,
                        unreadablePages = unreadablePages,
                        failedPages = failedPages,
                        coverageComplete = coverageComplete,
                        engineSummary = engineSummary,
                        meanOcrConfidence = meanOcrConfidence,
                        lowConfidencePages = lowConfidencePages
                    )
                }

                val scopeScoped = anyConditional || (sortedRestrictions + sortedPermissions).any {
                    isConditionalContext(it.matchedSnippet) ||
                        (it.matchedLineText != null && isConditionalContext(it.matchedLineText))
                }
                val conflictNote = if (scopeScoped) {
                    "Both restriction and permission statements were identified (possibly for different applicant categories or conditions). Please verify manually in the circular."
                } else {
                    "Both restriction and permission statements were identified. Please verify manually in the circular."
                }
                val conflictReason = if (scopeScoped) {
                    "Restriction and permission wording appear with category or conditional cues; applicable scope could not be resolved reliably."
                } else {
                    "Both restriction and permission statements were detected across the circular."
                }
                return CircularRuleDetectionReport(
                    status = RuleDetectionStatus.CONFLICTING,
                    matches = sortedRestrictions,
                    conflictingEvidence = sortedPermissions,
                    multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                    hasConflict = true,
                    hasConditionalRestriction = scopeScoped,
                    note = conflictNote,
                    verificationReason = conflictReason,
                    sourceUrlOrHash = sourceUrlOrHash,
                    sourceSizeBytes = sourceSizeBytes,
                    analyzedAtEpochMillis = analyzedAtEpochMillis,
                    analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                    totalPages = effectiveTotalPages,
                    pagesProcessed = pagesProcessed,
                    unreadablePages = unreadablePages,
                    failedPages = failedPages,
                    coverageComplete = coverageComplete,
                    engineSummary = engineSummary,
                    meanOcrConfidence = meanOcrConfidence,
                    lowConfidencePages = lowConfidencePages
                )
            }

            // Category-specific restriction alone MUST NOT be interpreted as universal PROHIBITED!
            if (!hasUniversalRestriction) {
                return CircularRuleDetectionReport(
                    status = RuleDetectionStatus.UNABLE_TO_VERIFY,
                    matches = sortedRestrictions,
                    multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                    hasConflict = false,
                    hasConditionalRestriction = true,
                    note = "A category-specific one-post rule was found. Verify whether it applies to your candidate group.",
                    verificationReason = "Restriction clause appears limited to a specific candidate category rather than all applicants.",
                    sourceUrlOrHash = sourceUrlOrHash,
                    sourceSizeBytes = sourceSizeBytes,
                    analyzedAtEpochMillis = analyzedAtEpochMillis,
                    analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                    totalPages = effectiveTotalPages,
                    pagesProcessed = pagesProcessed,
                    unreadablePages = unreadablePages,
                    failedPages = failedPages,
                    coverageComplete = coverageComplete,
                    engineSummary = engineSummary,
                    meanOcrConfidence = meanOcrConfidence,
                    lowConfidencePages = lowConfidencePages
                )
            }

            val conditionalNote = if (anyConditional) {
                "Conditional wording or exception cues detected nearby. Please check the full clause in the original circular."
            } else {
                CircularRuleDetectionReport.VERIFICATION_DISCLAIMER
            }
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.DETECTED,
                matches = sortedRestrictions,
                multiAppPolicy = MultiAppPolicy.PROHIBITED,
                hasConditionalRestriction = anyConditional,
                note = conditionalNote,
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                totalPages = effectiveTotalPages,
                pagesProcessed = pagesProcessed,
                unreadablePages = unreadablePages,
                failedPages = failedPages,
                coverageComplete = coverageComplete,
                engineSummary = engineSummary,
                meanOcrConfidence = meanOcrConfidence,
                lowConfidencePages = lowConfidencePages
            )
        }

        // Strict negative-result safeguard: NEVER issue NO_MATCH if pages were skipped/unreadable/failed,
        // had low OCR confidence with sparse text, or if total readable text is insufficient.
        if (!coverageComplete || lowConfidencePages.isNotEmpty()) {
            val isPageCapOnly = pagesProcessed < effectiveTotalPages &&
                failedPages.isEmpty() &&
                unreadablePages.isEmpty() &&
                lowConfidencePages.isEmpty()
            val reason = buildString {
                if (isPageCapOnly) {
                    append("Only $pagesProcessed of $effectiveTotalPages pages were analyzed (automatic 16-page limit). Please check the remaining pages in the original PDF.")
                } else if (pagesProcessed < effectiveTotalPages) {
                    append("Only $pagesProcessed of $effectiveTotalPages pages were analyzed.")
                }
                if (failedPages.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append("Page(s) ${failedPages.joinToString(", ")} could not be processed.")
                }
                if (unreadablePages.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append("Page(s) ${unreadablePages.joinToString(", ")} had unreadable text.")
                }
                if (lowConfidencePages.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append("Page(s) ${lowConfidencePages.joinToString(", ")} had low OCR confidence.")
                }
                if (isEmpty()) append("Not all pages could be verified.")
            }
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.UNABLE_TO_VERIFY,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = CircularRuleDetectionReport.UNABLE_TO_VERIFY_MESSAGE,
                verificationReason = reason,
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                totalPages = effectiveTotalPages,
                pagesProcessed = pagesProcessed,
                unreadablePages = unreadablePages,
                failedPages = failedPages,
                coverageComplete = false,
                engineSummary = engineSummary,
                meanOcrConfidence = meanOcrConfidence,
                lowConfidencePages = lowConfidencePages
            )
        }

        val totalBengaliChars = pages.sumOf { BengaliTextNormalizer.countBengaliChars(normalizeBengaliText(it.second)) }
        val totalLatinChars = pages.sumOf { (_, text) -> text.count { it in 'a'..'z' || it in 'A'..'Z' } }
        val hasEnoughReadableText = if (minBengaliCharsForNegative <= 0) {
            true
        } else {
            totalBengaliChars >= minBengaliCharsForNegative ||
                totalLatinChars >= MIN_LATIN_CHARS_FOR_VERIFIED_NEGATIVE
        }
        if (!hasEnoughReadableText) {
            return CircularRuleDetectionReport(
                status = RuleDetectionStatus.RETRY_ELIGIBLE,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Insufficient readable text extracted to verify restriction. Eligible for retry.",
                verificationReason = "Recognized text quality/volume was too low to confirm absence.",
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = sourceSizeBytes,
                analyzedAtEpochMillis = analyzedAtEpochMillis,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                totalPages = effectiveTotalPages,
                pagesProcessed = pagesProcessed,
                unreadablePages = unreadablePages,
                failedPages = failedPages,
                coverageComplete = false,
                engineSummary = engineSummary,
                meanOcrConfidence = meanOcrConfidence,
                lowConfidencePages = lowConfidencePages
            )
        }

        return CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
            note = CircularRuleDetectionReport.NO_RESTRICTION_MESSAGE,
            sourceUrlOrHash = sourceUrlOrHash,
            sourceSizeBytes = sourceSizeBytes,
            analyzedAtEpochMillis = analyzedAtEpochMillis,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = effectiveTotalPages,
            pagesProcessed = pagesProcessed,
            unreadablePages = emptyList(),
            failedPages = emptyList(),
            coverageComplete = true,
            engineSummary = engineSummary,
            meanOcrConfidence = meanOcrConfidence,
            lowConfidencePages = emptyList()
        )
    }

    private fun classifyClauseScope(text: String): ClauseScope {
        val norm = BengaliTextNormalizer.normalize(text)
        if (SCOPE_SEPARATE_CIRCULAR_BN.containsMatchIn(norm) || SCOPE_SEPARATE_CIRCULAR_EN.containsMatchIn(norm)) {
            return ClauseScope.SEPARATE_CIRCULAR
        }
        val dept = SCOPE_DEPARTMENTAL_BN.containsMatchIn(norm) || SCOPE_DEPARTMENTAL_EN.containsMatchIn(norm)
        val gen = SCOPE_GENERAL_BN.containsMatchIn(norm) || SCOPE_GENERAL_EN.containsMatchIn(norm)
        return when {
            dept && !gen -> ClauseScope.DEPARTMENTAL_ONLY
            gen && !dept -> ClauseScope.GENERAL_ONLY
            else -> ClauseScope.UNIVERSAL
        }
    }

    private fun isConditionalContext(text: String): Boolean =
        CONDITIONAL_BN_REGEX.containsMatchIn(text) || CONDITIONAL_EN_REGEX.containsMatchIn(text)

    private fun extractContextSnippet(normPage: String, needle: String): String {
        val idx = normPage.indexOf(needle, ignoreCase = true)
        if (idx < 0) return needle
        val start = (idx - 28).coerceAtLeast(0)
        val end = (idx + needle.length + 36).coerceAtMost(normPage.length)
        return normPage.substring(start, end).trim()
    }

    private fun findBestMatchingLine(rawPageText: String, needle: String): String? {
        val normNeedle = normalizeBengaliText(needle).lowercase()
        if (normNeedle.length < 6) return null
        return rawPageText.lines()
            .map { it.trim() }
            .firstOrNull { line ->
                val normLine = normalizeBengaliText(line).lowercase()
                normLine.contains(normNeedle)
            }
            ?.take(220)
    }
}
