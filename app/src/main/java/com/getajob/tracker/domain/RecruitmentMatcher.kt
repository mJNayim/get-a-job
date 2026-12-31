package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Priority tier used by BOTH SMS credential matching and Smart Document Import matching.
 * Higher rank ALWAYS outranks lower rank — an org-only match or Memo-only match on a wrong post
 * can NEVER outrank an exact normalized organization + exact normalized post match.
 */
enum class MatchTier(val rank: Int) {
    EXACT_ORG_AND_POST(5),
    EXACT_POST_STRONG_ORG(4),
    STRONG_POST_AND_ORG(3),
    SUPPORTING_IDENTITY(2),
    ORG_ONLY(1),
    ORG_CONFLICT(0)
}

/**
 * Single authoritative recruitment matching and ranking engine shared by:
 * - [SmsPasswordParser.matchApplications]
 * - [DocumentIntelligence.matchJobs]
 *
 * Design guarantees:
 * 1. Normalizes Unicode, NBSP, repeated whitespace, case, Bengali/English punctuation,
 *    slashes (`/`, `\`), and hyphens (`-`, `–`, `—`) WITHOUT collapsing distinct post titles.
 * 2. Evaluates ALL supplied candidates before ranking (zero premature `.take(5)` truncation).
 * 3. Transparently separates organization match confidence, post-name match confidence, and
 *    overall recruitment-match confidence — never inflating org-only or Memo-only wrong-post
 *    matches to 100%.
 * 4. Checks explicit extracted post/org hints AND falls back to normalized full-text post-title
 *    matching so sender headers or slight wording variations never drop an exact post present
 *    in the SMS or document.
 */
object RecruitmentMatcher {

    private val NON_ALNUM_EN = Regex("""[/\\\-–—_,.:;()\[\]{}"'!?।\s\u00A0]+""")
    private val MULTI_SPACE = Regex("""\s+""")

    private val GENERIC_POST_STOPWORDS = setOf(
        "of", "the", "and", "for", "in", "to", "at", "by", "on", "cum", "grade",
        "post", "posts", "position", "name", "bangladesh", "govt", "government"
    )
    private val POST_LEADING_WRAPPER_REGEX = Regex(
        """^(?:for\s+)?(?:the\s+)?(?:post\s+title|post\s+name|position\s+of|post\s+of|post|position)\s+"""
    )
    private val POST_TRAILING_WRAPPER_REGEX = Regex(
        """\s+(?:post|posts|position|পদ|পদে|পদের|পদের\s+জন্য|এর\s+জন্য)$"""
    )

    data class MatchInput(
        val rawText: String,
        val orgHint: String? = null,
        val postTitleHint: String? = null,
        val portalHost: String? = null,
        val memoOrCircularId: String? = null,
        val userId: String? = null,
        val rollNumber: String? = null,
        val requireStrongIdentityForWeakPost: Boolean = false,
        val knownUserIdsByPost: Map<String, String> = emptyMap(),
        val limit: Int = DEFAULT_LIMIT
    )

    const val DEFAULT_LIMIT = 25

    /**
     * Normalizes an English/Bengali phrase for safe exact comparison:
     * collapses slashes, hyphens, punctuation, NBSP, case, and repeated whitespace while
     * preserving every word token in order so distinct posts remain distinct.
     */
    fun normalizePhrase(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val bnNorm = BengaliTextNormalizer.normalize(raw)
        return bnNorm
            .lowercase(Locale.ENGLISH)
            .replace(NON_ALNUM_EN, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
    }

    /**
     * Normalizes a post title by stripping harmless boilerplate wrappers such as
     * `"post of"`, `"the post of"`, `"post"`, `"position"`, `"পদ"`, `"পদের জন্য"`
     * WITHOUT removing any meaningful words that distinguish two different posts.
     */
    fun normalizePostTitle(raw: String?): String {
        var norm = normalizePhrase(raw)
        if (norm.isBlank()) return ""
        repeat(2) {
            val strippedLead = POST_LEADING_WRAPPER_REGEX.replace(norm, "").trim()
            if (strippedLead.isNotBlank()) norm = strippedLead
            val strippedTrail = POST_TRAILING_WRAPPER_REGEX.replace(norm, "").trim()
            if (strippedTrail.isNotBlank()) norm = strippedTrail
        }
        return norm
    }

    /** Exact phrase containment using space-token boundaries (`" data entry control operator "`). */
    private fun containsExactPhrase(haystackNorm: String, needleNorm: String): Boolean {
        if (needleNorm.isBlank() || haystackNorm.isBlank()) return false
        return " $haystackNorm ".contains(" $needleNorm ")
    }

    private fun significantTokens(normalized: String, stopWords: Set<String>): Set<String> {
        if (normalized.isBlank()) return emptySet()
        return normalized.split(' ')
            .filter { it.length >= 2 && it !in stopWords }
            .toSet()
    }

    private fun evaluateOrgConfidence(
        post: JobPostEntity,
        orgHint: String?,
        rawText: String,
        portalHostLower: String?,
        postHostLower: String?
    ): Pair<Int, String?> {
        val resolution = OrganizationIdentityResolver.resolve(
            orgHint = orgHint,
            rawText = rawText,
            portalHost = portalHostLower,
            candidateShortName = post.shortName,
            candidateOrgName = post.orgName,
            candidatePortalHost = postHostLower
        )
        return if (resolution.confidencePercent >= 45 && !resolution.isConflict) {
            resolution.confidencePercent to "Org"
        } else {
            0 to null
        }
    }

    private fun evaluatePostConfidence(
        post: JobPostEntity,
        normPostHint: String,
        normFullText: String
    ): Pair<Int, Boolean> {
        val rawEn = normalizePhrase(post.postTitle)
        val rawBn = normalizePhrase(post.postTitleBn)
        val canonPostHint = normalizePostTitle(normPostHint)
        val titleVariants = listOf(rawEn, rawBn)
            .filter { it.isNotBlank() }
            .flatMap { listOf(it, normalizePostTitle(it)) }
            .filter { it.isNotBlank() }
            .distinct()
        if (titleVariants.isEmpty()) return 0 to false

        // 1. Exact normalized match against explicit extracted post hint (including harmless
        //    "Sepoy" == "Sepoy post" == "Post of Sepoy" wrapper normalization).
        if (canonPostHint.isNotBlank()) {
            for (title in titleVariants) {
                if (normPostHint == title || canonPostHint == title) return 100 to true
            }
            // Phrase containment inside extracted post hint ONLY when remaining words closely match
            // (never marks "Assistant Inspector" == "Inspector" as exact!).
            for (title in titleVariants) {
                if (title.length >= 4 && containsExactPhrase(canonPostHint, title)) {
                    val tToks = title.split(' ').filter { it.isNotBlank() }
                    val hToks = canonPostHint.split(' ').filter { it.isNotBlank() }
                    val ratio = tToks.size.toFloat() / hToks.size.coerceAtLeast(1).toFloat()
                    return if (ratio >= 0.85f) 96 to true else 86 to false
                }
            }
        }

        // 2. Direct exact phrase match in normalized full text (handles missing/partial regex hint, e.g. header lines!)
        var bestDirect = 0
        var bestDirectIsDistinctive = false
        for (title in titleVariants) {
            if (title.length >= 4 && containsExactPhrase(normFullText, title)) {
                val tokens = title.split(' ').filter { it.isNotBlank() }
                val isSingleGeneric = tokens.size == 1 && tokens.first() in GENERIC_POST_STOPWORDS
                if (isSingleGeneric) continue
                val tokenCount = tokens.size
                val score = when {
                    tokenCount >= 3 -> 95
                    tokenCount == 2 -> 92
                    title.length >= 5 -> 92 // Distinctive single-word post (e.g., "Sepoy", "Cashier", "Driver")
                    else -> 88
                }
                if (score > bestDirect) {
                    bestDirect = score
                    bestDirectIsDistinctive = tokenCount >= 2 || title.length >= 5
                }
            }
        }
        // Only treat direct full-text match as "exact" if no DIFFERENT explicit post hint contradicted it!
        val contradictedByHint = canonPostHint.length >= 3 && titleVariants.none {
            canonPostHint == it || containsExactPhrase(canonPostHint, it) || containsExactPhrase(it, canonPostHint)
        }
        if (bestDirect > 0 && !contradictedByHint) {
            val isDirectExact = canonPostHint.isBlank() && bestDirectIsDistinctive && bestDirect >= 92
            return bestDirect to isDirectExact
        }

        // 3. Careful token F1 scoring against post hint first (avoids false positives across similar posts)
        val hintTokens = significantTokens(canonPostHint, GENERIC_POST_STOPWORDS)
        var bestF1 = 0
        if (hintTokens.isNotEmpty()) {
            for (title in titleVariants) {
                val postTokens = significantTokens(title, GENERIC_POST_STOPWORDS)
                if (postTokens.isEmpty()) continue
                val overlap = postTokens.count { it in hintTokens }
                if (overlap == 0) continue
                val precision = overlap.toFloat() / hintTokens.size.toFloat()
                val recall = overlap.toFloat() / postTokens.size.toFloat()
                val f1 = (2f * precision * recall) / (precision + recall)
                // Require at least 2 matching tokens or single distinctive match with strong F1
                val scored = when {
                    overlap == postTokens.size && overlap == hintTokens.size -> 95
                    f1 >= 0.75f -> (68 + f1 * 22f).roundToInt()
                    f1 >= 0.50f && overlap >= 2 -> (52 + f1 * 24f).roundToInt()
                    else -> 0
                }
                if (scored > bestF1) bestF1 = scored
            }
        }
        if (bestF1 > 0) return bestF1 to false

        // 4. Careful fallback token overlap against full text (never matches single generic word!)
        val textTokens = significantTokens(normFullText, GENERIC_POST_STOPWORDS)
        for (title in titleVariants) {
            val postTokens = significantTokens(title, GENERIC_POST_STOPWORDS)
            if (postTokens.size < 2) continue
            val overlap = postTokens.count { it in textTokens }
            val recall = overlap.toFloat() / postTokens.size.toFloat()
            if (overlap >= 2 && recall >= 0.75f) {
                val scored = (50 + recall * 22f).roundToInt().coerceAtMost(72)
                if (scored > bestF1) bestF1 = scored
            }
        }
        return bestF1 to false
    }

    fun match(
        input: MatchInput,
        candidates: List<JobPostEntity>
    ): List<JobMatchCandidate> {
        if (candidates.isEmpty()) return emptyList()

        val normFullText = normalizePhrase(input.rawText)
        val rawLower = BengaliTextNormalizer.normalize(input.rawText).lowercase(Locale.ENGLISH)
        val normOrgHint = normalizePhrase(input.orgHint)
        val normPostHint = normalizePhrase(input.postTitleHint)
        val portalHostLower = input.portalHost?.trim()?.lowercase(Locale.ENGLISH)
            ?.takeIf { it.isNotBlank() && it != "alljobs.teletalk.com.bd" }

        val ranked = candidates.mapNotNull { post ->
            val postHostLower = TeletalkUrlHelper.extractSubdomainHost(post.applicationUrl)
                ?.lowercase(Locale.ENGLISH)
            val reasons = mutableListOf<String>()

            // Supporting identity signals
            val knownUid = input.knownUserIdsByPost[post.postPrimaryId]?.trim()
            val hasUserId = !knownUid.isNullOrBlank() && !input.userId.isNullOrBlank() &&
                knownUid.equals(input.userId.trim(), ignoreCase = true)
            if (hasUserId) reasons.add("User ID")

            val hasRoll = !post.rollNumber.isNullOrBlank() && !input.rollNumber.isNullOrBlank() &&
                post.rollNumber.trim() == input.rollNumber.trim()
            if (hasRoll) reasons.add("Roll No.")

            val circular = post.circularId?.trim()?.lowercase(Locale.ENGLISH)
            val hasMemo = !circular.isNullOrBlank() && circular.length >= 5 &&
                (rawLower.contains(circular) ||
                    (!input.memoOrCircularId.isNullOrBlank() && input.memoOrCircularId.trim().equals(circular, ignoreCase = true)))
            if (hasMemo) reasons.add("Memo ID")

            val hasPortal = !portalHostLower.isNullOrBlank() && !postHostLower.isNullOrBlank() &&
                portalHostLower == postHostLower
            if (hasPortal) reasons.add("Portal URL")

            val (orgConf, orgReason) = evaluateOrgConfidence(
                post = post,
                orgHint = input.orgHint,
                rawText = input.rawText,
                portalHostLower = portalHostLower,
                postHostLower = postHostLower
            )
            if (orgReason != null && orgConf >= 45) reasons.add(orgReason)

            val (postConf, isExactPost) = evaluatePostConfidence(
                post = post,
                normPostHint = normPostHint,
                normFullText = normFullText
            )
            if (postConf >= 50) {
                reasons.add(if (isExactPost) "Exact post" else "Post")
            }

            val hasStrongIdentity = hasUserId || hasRoll || hasMemo || hasPortal || orgConf >= 75
            if (input.requireStrongIdentityForWeakPost && !hasStrongIdentity) return@mapNotNull null

            val anySignal = hasUserId || hasRoll || hasMemo || hasPortal || orgConf >= 45 || postConf >= 68
            if (!anySignal) return@mapNotNull null

            val hasExplicitOrgInput = normOrgHint.length >= 2 || !portalHostLower.isNullOrBlank()
            val candidateHasExplicitOrg =
                normalizePhrase(post.shortName).length >= 2 || normalizePhrase(post.orgName).length >= 2
            val isExplicitOrgConflict =
                hasExplicitOrgInput &&
                    candidateHasExplicitOrg &&
                    orgConf == 0 &&
                    !hasUserId &&
                    !hasRoll &&
                    !hasMemo &&
                    !hasPortal

            val isExactMatch = isExactPost && orgConf >= 85 && !isExplicitOrgConflict
            val tier = when {
                isExactMatch -> MatchTier.EXACT_ORG_AND_POST
                postConf >= 90 && orgConf >= 80 -> MatchTier.EXACT_POST_STRONG_ORG
                postConf >= 65 && orgConf >= 45 -> MatchTier.STRONG_POST_AND_ORG
                hasUserId || hasRoll || hasMemo || hasPortal -> MatchTier.SUPPORTING_IDENTITY
                isExplicitOrgConflict -> MatchTier.ORG_CONFLICT
                else -> MatchTier.ORG_ONLY
            }

            // Transparent overall confidence % strictly reflecting actual evidence (NEVER inflating wrong posts!).
            val displayScore = when (tier) {
                MatchTier.EXACT_ORG_AND_POST -> {
                    val bonus = (if (hasUserId || hasRoll) 3 else 0) +
                        (if (hasMemo) 2 else 0) +
                        (if (hasPortal) 2 else 0)
                    (96 + bonus).coerceAtMost(100)
                }
                MatchTier.EXACT_POST_STRONG_ORG -> {
                    val bonus = (if (hasUserId || hasRoll) 4 else 0) +
                        (if (hasMemo || hasPortal) 2 else 0)
                    (90 + bonus).coerceAtMost(96)
                }
                MatchTier.STRONG_POST_AND_ORG -> {
                    val weighted = (postConf * 0.55f + orgConf * 0.35f).roundToInt()
                    val bonus = if (hasUserId || hasRoll) 8 else if (hasMemo || hasPortal) 5 else 0
                    (weighted + bonus).coerceIn(68, 88)
                }
                MatchTier.SUPPORTING_IDENTITY -> {
                    when {
                        hasUserId || hasRoll -> if (orgConf >= 75) 84 else 76
                        hasMemo && orgConf >= 75 -> 68
                        hasPortal && orgConf >= 75 -> 62
                        else -> 52
                    }
                }
                MatchTier.ORG_ONLY -> if (orgConf >= 80) 45 else 35
                MatchTier.ORG_CONFLICT -> 0
            }

            // Deterministic tie-break key (uncapped) preserving strict tier precedence.
            val rawRankScore = (tier.rank * 1000) +
                (postConf * 4) +
                (if (hasUserId) 120 else 0) +
                (if (hasRoll) 120 else 0) +
                (if (hasMemo) 60 else 0) +
                (if (hasPortal) 45 else 0) +
                orgConf +
                (if (post.status != ApplicationStatus.DISCOVERED) 8 else 0)

            val evidence = buildList {
                when {
                    isExactMatch -> add("Exact Org + Post")
                    tier == MatchTier.ORG_CONFLICT -> add("Org mismatch · different organization")
                    tier == MatchTier.ORG_ONLY && postConf >= 80 && orgConf < 45 ->
                        add("Post only · verify org")
                    else -> {
                        addAll(reasons.distinct())
                        if (tier == MatchTier.ORG_ONLY) add("verify post")
                    }
                }
            }.distinct().joinToString(" · ")

            rawRankScore to JobMatchCandidate(
                post = post,
                score = displayScore,
                matchReason = evidence,
                isExactMatch = isExactMatch,
                orgConfidencePercent = orgConf,
                postConfidencePercent = postConf,
                matchTier = tier,
                rawRankScore = rawRankScore,
                hasOrgConflict = isExplicitOrgConflict
            )
        }

        // Evaluate & sort ALL candidates BEFORE applying the final limit!
        return ranked
            .sortedWith(
                compareByDescending<Pair<Int, JobMatchCandidate>> { it.second.matchTier.rank }
                    .thenByDescending { it.first }
                    .thenBy { it.second.post.postTitle.lowercase(Locale.ENGLISH) }
            )
            .map { it.second }
            .take(input.limit.coerceAtLeast(1))
    }
}
