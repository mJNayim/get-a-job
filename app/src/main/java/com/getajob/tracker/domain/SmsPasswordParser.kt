package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity

/**
 * Transient extracted payload from a pasted or shared Teletalk / 16222 SMS message.
 * Security invariant: `password` MUST NEVER be logged, persisted in plaintext, or shown in notifications.
 */
data class ParsedSmsCredential(
    val isFrom16222: Boolean,
    val userId: String?,
    val password: String?,
    val applicantName: String? = null,
    val postTitleHint: String? = null,
    val orgHint: String?,
    val portalHost: String?,
    val referenceHint: String?,
    val confidence: Float
) {
    val hasCredentialData: Boolean get() = !userId.isNullOrBlank() || !password.isNullOrBlank()

    /** Checks whether the SMS hints conflict with the currently open circular. */
    fun conflictsWithJob(post: JobPostEntity): Boolean {
        val orgMatches = OrganizationIdentityResolver.matchesOrganization(
            orgHint = orgHint,
            candidateShortName = post.shortName,
            candidateOrgName = post.orgName,
            portalHost = portalHost,
            candidatePortalHost = TeletalkUrlHelper.extractSubdomainHost(post.applicationUrl)
        )

        val postCanon = RecruitmentMatcher.normalizePostTitle(postTitleHint).takeIf { it.length >= 3 }
        val titleVariants = listOfNotNull(
            RecruitmentMatcher.normalizePostTitle(post.postTitle).takeIf { it.isNotBlank() },
            RecruitmentMatcher.normalizePostTitle(post.postTitleBn).takeIf { it.isNotBlank() }
        )
        val postMatches = postCanon == null || titleVariants.any { title ->
            title == postCanon
        }
        return !orgMatches || !postMatches
    }
}

/**
 * Pure-JVM parser and strict matcher for BOTH English and Bengali Teletalk 16222 SMS formats.
 *
 * Verified supported formats (Pass I.2 Section 2.2):
 * 1. Bengali payment SMS:
 *    `[NAME], এর মাধ্যমে [ORG] এর [POST] এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: [USER_ID] এবং পাসওয়ার্ড: [PASSWORD]. Powered by Teletalk.`
 * 2. English payment SMS:
 *    `Congrats! [NAME], payment completed for [POST] of [ORG] through . User: [USER_ID] and Pass: [PASSWORD]. For more jobs, visit http://alljobs.teletalk.com.bd`
 * 3. Standard bilingual labels: `ইউজার:` / `User ID:` / `User:` and `পাসওয়ার্ড:` / `Password:` / `Pass:`
 *
 * Never hardcodes any applicant name; never extracts mobile numbers.
 */
object SmsPasswordParser {

    private val SENDER_16222_REGEX = Regex("""(?i)\b16222\b""")

    // Bengali payment SMS pattern (unanchored + multiline-safe so sender headers like `16222\n` never break parsing!):
    // `NAME, এর মাধ্যমে ORG এর POST এর জন্য পেমেন্ট সম্পন্ন হয়েছে`
    private val BENGALI_PAYMENT_REGEX = Regex(
        """([^,।\n]{2,80}?)[,।\s\u00A0]+এর\s*মাধ্যমে\s+([^\n]{2,60}?)\s+এর\s+([^\n]{2,120}?)\s+(?:পদের\s*জন্য|এর\s*জন্য|পদে)\s*পেমেন্ট\s*সম্পন্ন"""
    )

    // English payment SMS patterns (handles Congrats! prefix or direct wording,
    // optional `through`/`via`/`with`, dotted acronyms like `C.I.I.D.`, and varied separators).
    private val PAYMENT_PATTERN_REGEX = Regex(
        """(?i)(?:congrats[!.,\s]+([^,\n]{2,60}?),\s*)?payment\s+(?:is\s+)?(?:completed|successful|confirmed|received)\s+for\s+(?:the\s+)?(?:post\s+of\s+)?([^\n]{2,80}?)\s+of\s+([^\n]{2,100}?)(?:\s+(?:through|via|with|by)\b|\.(?!\w)|[,।\n;]|$)"""
    )
    private val APPLIED_PATTERN_REGEX = Regex(
        """(?i)applied\s+for\s+(?:the\s+)?(?:post\s+of\s+)?([^\n]{2,80}?)\s+(?:at|of|in|under)\s+([^\n]{2,100}?)(?:\s+(?:through|via|with|by)\b|\.(?!\w)|[,।\n;]|$)"""
    )
    private val LABELED_POST_REGEX = Regex(
        """(?i)(?:^|[\n.;।,\s])(?:post(?:\s+name|\s+title)?|position|পদ)\s*[:=]\s*([^\n.;।,]{2,80})"""
    )
    private val LABELED_ORG_REGEX = Regex(
        """(?i)(?:^|[\n.;।,\s])(?:org(?:anization)?|department|directorate|commission|ministry|প্রতিষ্ঠান)\s*[:=]\s*([^\n.;।,]{2,120})"""
    )
    private val LEADING_ORG_PAYMENT_REGEX = Regex(
        """(?m)^\s*(?:16222[\s\n]+)?([A-Z][A-Za-z0-9&.\-]{1,15})\s+payment\s+(?:is\s+)?(?:completed|successful|confirmed|done|received)\b"""
    )

    // Strict bilingual field-anchored extraction (never confuses User ID & Password, never extracts mobile numbers!)
    private val USER_FIELD_REGEX = Regex(
        """(?i)(?:\buser(?:\s*[-_]?\s*id|\s*name)?|ইউজার(?:\s*আইডি)?)\s*[:=\-]\s*([A-Za-z0-9_]{3,24})\b"""
    )
    private val PASS_FIELD_REGEX = Regex(
        """(?i)(?:\b(?:pass(?:word)?|pwd)|পাসওয়ার্ড|পাসওয়ার্ড)\s*[:=\-]\s*([^\s,।;\n\r]{3,48})"""
    )
    private val MOBILE_NUMBER_REGEX = Regex("""^(?:\+?88)?01[3-9]\d{8}$""")
    private val REF_REGEX = Regex("""(?i)\b(?:ref(?:erence)?|trxn|txnid|trxid|tracking)\s*(?:no|id)?\.?\s*[:=\-]\s*([A-Z0-9\-]{5,24})""")
    private val PORTAL_REGEX = Regex("""(?i)\b((?:[a-z0-9\-]+\.)+teletalk\.com\.bd)\b""")
    private val ORG_PREFIX_REGEX = Regex("""(?i)\b(?:congratulations|welcome|dear\s+applicant)[!.,\s]+([A-Z][A-Z0-9&\s]{2,20})\b""")
    private val NON_ORG_PREFIXES = setOf(
        "your", "the", "dear", "payment", "congrats", "congratulations",
        "applicant", "this", "online", "fee", "sms", "please", "thank", "thanks"
    )
    private val NON_CREDENTIAL_TOKENS = setOf(
        "and", "or", "pass", "password", "pwd", "user", "userid", "teletalk",
        "powered", "payment", "completed", "failed", "null", "none", "for", "the",
        "16222", "paid", "successful", "tk", "bdt", "versus", "vs"
    )

    private fun cleanExtractedHint(raw: String?): String? = raw
        ?.trim()
        ?.trimEnd('.', ',', ';', '।', '-', '–', '—')
        ?.trim()
        ?.takeIf { it.isNotBlank() }

    private fun isSafeUserIdToken(token: String?): Boolean {
        if (!isSafeCredentialToken(token)) return false
        val trimmed = token!!.trim()
        // Reject purely lowercase prose words (e.g., "versus") that have neither digits, uppercase, nor underscore.
        if (trimmed.all { it.isLetter() && it.isLowerCase() }) return false
        return true
    }

    private fun isSafeCredentialToken(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        val trimmed = token.trim()
        if (trimmed.lowercase() in NON_CREDENTIAL_TOKENS) return false
        if (MOBILE_NUMBER_REGEX.matches(trimmed.replace("-", ""))) return false
        return true
    }

    fun looksLikeCredentialSms(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.length < 8) return false
        val hasUser = USER_FIELD_REGEX.containsMatchIn(text)
        val hasPass = PASS_FIELD_REGEX.containsMatchIn(text)
        val has16222 = SENDER_16222_REGEX.containsMatchIn(text)
        val hasTeletalk = text.contains("teletalk", ignoreCase = true)
        val hasPayment = text.contains("payment completed", ignoreCase = true) ||
            text.contains("payment successful", ignoreCase = true) ||
            text.contains("payment confirmed", ignoreCase = true) ||
            text.contains("পেমেন্ট সম্পন্ন")
        return (hasUser && hasPass) || (hasPass && (has16222 || hasTeletalk || hasPayment)) || (has16222 && hasUser)
    }

    fun parse(rawText: String): ParsedSmsCredential? {
        val normalized = BengaliTextNormalizer.normalizeForFieldExtraction(rawText)
        if (!looksLikeCredentialSms(normalized)) return null

        val is16222 = SENDER_16222_REGEX.containsMatchIn(normalized)
        val userId = USER_FIELD_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf(::isSafeUserIdToken)
        val password = PASS_FIELD_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.trimEnd('.', '।', ',', ';', ')', ']')
            ?.takeIf {
                it.length >= 3 &&
                    !it.equals(userId, ignoreCase = false) &&
                    isSafeCredentialToken(it)
            }
        val portalHost = PORTAL_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.lowercase()
            ?.takeIf { it != "alljobs.teletalk.com.bd" }
        val ref = REF_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()

        val bnMatch = BENGALI_PAYMENT_REGEX.find(normalized)
        val enMatch = if (bnMatch == null) PAYMENT_PATTERN_REGEX.find(normalized) else null
        val appliedMatch = if (bnMatch == null && enMatch == null) APPLIED_PATTERN_REGEX.find(normalized) else null
        val labeledPost = if (bnMatch == null && enMatch == null && appliedMatch == null) {
            cleanExtractedHint(LABELED_POST_REGEX.find(normalized)?.groupValues?.getOrNull(1))
        } else null
        val labeledOrg = if (bnMatch == null && enMatch == null && appliedMatch == null) {
            cleanExtractedHint(LABELED_ORG_REGEX.find(normalized)?.groupValues?.getOrNull(1))
        } else null

        val applicantName = bnMatch?.groupValues?.getOrNull(1)?.trim()?.trimEnd(',', '।')
            ?: enMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        val orgFromPayment = cleanExtractedHint(bnMatch?.groupValues?.getOrNull(2))
            ?: cleanExtractedHint(enMatch?.groupValues?.getOrNull(3))
            ?: cleanExtractedHint(appliedMatch?.groupValues?.getOrNull(2))
            ?: labeledOrg
        val postTitleHint = cleanExtractedHint(bnMatch?.groupValues?.getOrNull(3))
            ?: cleanExtractedHint(enMatch?.groupValues?.getOrNull(2))
            ?: cleanExtractedHint(appliedMatch?.groupValues?.getOrNull(1))
            ?: labeledPost

        val orgHint = orgFromPayment
            ?: cleanExtractedHint(LEADING_ORG_PAYMENT_REGEX.find(normalized)?.groupValues?.getOrNull(1))
                ?.takeIf { it.lowercase() !in NON_ORG_PREFIXES }
            ?: portalHost?.substringBefore('.').takeIf { !it.isNullOrBlank() && it != "alljobs" }
            ?: ORG_PREFIX_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()

        val hasStructuredContext = bnMatch != null || enMatch != null || appliedMatch != null ||
            (labeledPost != null && labeledOrg != null)
        val score = (if (is16222 || hasStructuredContext) 0.30f else 0f) +
            (if (!userId.isNullOrBlank()) 0.30f else 0f) +
            (if (!password.isNullOrBlank()) 0.30f else 0f) +
            (if (!portalHost.isNullOrBlank() || !postTitleHint.isNullOrBlank()) 0.10f else 0f)

        if (userId.isNullOrBlank() && password.isNullOrBlank()) return null

        return ParsedSmsCredential(
            isFrom16222 = is16222 || hasStructuredContext,
            userId = userId,
            password = password,
            applicantName = applicantName,
            postTitleHint = postTitleHint,
            orgHint = orgHint,
            portalHost = portalHost,
            referenceHint = ref,
            confidence = score.coerceIn(0.25f, 1f)
        )
    }

    /**
     * Strict multi-signal matcher for SMS credentials delegating to the single shared
     * [RecruitmentMatcher] engine.
     * NEVER assigns an SMS password solely based on arrival timing.
     */
    fun matchApplications(
        sms: ParsedSmsCredential,
        rawText: String,
        candidates: List<JobPostEntity>,
        knownUserIdsByPost: Map<String, String>,
        limit: Int = DEFAULT_MATCH_LIMIT
    ): List<JobMatchCandidate> = RecruitmentMatcher.match(
        input = RecruitmentMatcher.MatchInput(
            rawText = rawText,
            orgHint = sms.orgHint,
            postTitleHint = sms.postTitleHint,
            portalHost = sms.portalHost,
            memoOrCircularId = sms.referenceHint,
            userId = sms.userId,
            requireStrongIdentityForWeakPost = false,
            knownUserIdsByPost = knownUserIdsByPost,
            limit = limit
        ),
        candidates = candidates
    )

    const val DEFAULT_MATCH_LIMIT = RecruitmentMatcher.DEFAULT_LIMIT
}
