package com.getajob.tracker.domain

import java.util.Locale

enum class OrgMatchSource {
    CANONICAL_ALIAS,
    EXACT_CODE,
    EXACT_FULL_NAME,
    ABBREVIATION_INITIALS,
    PORTAL_HOST,
    TOKEN_OVERLAP,
    CONFLICT,
    NONE
}

data class OrgResolutionResult(
    val confidencePercent: Int,
    val source: OrgMatchSource,
    val canonicalId: String? = null,
    val isConflict: Boolean = false
)

/**
 * Deterministic, explainable organization identity resolver shared by:
 * - [RecruitmentMatcher]
 * - [ParsedSmsCredential.conflictsWithJob]
 * - [SmsAutoMatchPolicy.findMatchingPendingDeletion]
 *
 * Resolution layers (highest precedence first):
 * 1. Exact dotted/spaced acronym & punctuation normalization (`"C.I.I.D."` -> `"ciid"`).
 * 2. Verified canonical alias table (for official names, renamed bodies, and non-obvious Teletalk codes).
 * 3. Explicit organization code (`shortName`, parenthetical `(CODE)`, or leading uppercase acronym token).
 * 4. Exact full official name match (ignoring boilerplate punctuation and optional leading `"Office of the"`).
 * 5. Initial-based abbreviation derivation (general across Bangladesh government directorates/departments/boards,
 *    e.g., `"Customs Intelligence & Investigation Directorate"` -> `"ciid"`,
 *    `"Bangladesh Road Transport Authority"` -> `"brta"`,
 *    `"Directorate of Secondary and Higher Education"` -> `"dshe"`).
 * 6. Official portal host (`ciid.teletalk.com.bd` -> `"ciid"`).
 * 7. Careful multi-token overlap when no conflicting code/canonical identity exists.
 *
 * Never treats coincidental substrings (`"acc"` in `"account"`) as a match, and never guesses
 * across conflicting canonical identities (e.g., `CCFFD` vs `DCCHANDPUR`, `BIWTA` vs `BIWTC`).
 */
object OrganizationIdentityResolver {

    private data class CanonicalOrgEntry(
        val canonicalId: String,
        val aliases: Set<String>
    )

    // Verified Bangladesh government organization aliases (for non-obvious Teletalk codes & official variants).
    // Standard initial-based abbreviations (e.g., BRTA, BWDB, LGED, DSHE, DGHS, BPDB, DPHE, BIWTA, BIWTC, BGB, HED)
    // are also derived automatically without needing hardcoded entries.
    private val CANONICAL_ORGS = listOf(
        CanonicalOrgEntry(
            canonicalId = "ciid",
            aliases = setOf(
                "ciid",
                "customs intelligence investigation directorate",
                "customs intelligence and investigation directorate"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "ccffd",
            aliases = setOf(
                "ccffd",
                "office of the chief conservator of forests",
                "chief conservator of forests",
                "chief controller of factories field duties",
                "chief controller of factories and field duties"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "acc",
            aliases = setOf(
                "acc",
                "anti corruption commission",
                "durniti daman commission"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "dcchandpur",
            aliases = setOf(
                "dcchandpur",
                "dc office chandpur",
                "office of the deputy commissioner chandpur"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "mopa",
            aliases = setOf(
                "mopa",
                "ministry of public administration"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "dgfood",
            aliases = setOf(
                "dgfood",
                "directorate general of food"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "dghs",
            aliases = setOf(
                "dghs",
                "directorate general of health services"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "dshe",
            aliases = setOf(
                "dshe",
                "directorate of secondary and higher education",
                "directorate of secondary higher education"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "dpe",
            aliases = setOf(
                "dpe",
                "directorate of primary education"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "breb",
            aliases = setOf(
                "breb",
                "reb",
                "bangladesh rural electrification board",
                "rural electrification board"
            )
        ),
        CanonicalOrgEntry(
            canonicalId = "nbr",
            aliases = setOf(
                "nbr",
                "national board of revenue"
            )
        )
    )

    private val DOTTED_ACRONYM_REGEX = Regex("""\b(?:[A-Za-z]\.){2,}[A-Za-z]?\.?""")
    private val PAREN_CODE_REGEX = Regex("""\(([A-Za-z0-9&\-\s]{2,20})\)""")
    private val LEADING_CODE_REGEX = Regex("""^\s*([A-Z][A-Z0-9]{1,11})(?:\s*[:\-–—]|\s+)(.+)$""")
    private val AMPERSAND_REGEX = Regex("""&+""")
    private val NON_ALNUM = Regex("""[/\\\-–—_,.:;()\[\]{}"'!?।\s\u00A0]+""")
    private val MULTI_SPACE = Regex("""\s+""")
    private val LEADING_OFFICE_OF_THE = Regex("""^office of the\s+""")

    private val INITIAL_CONNECTOR_WORDS = setOf(
        "of", "the", "and", "for", "in", "to", "at", "by", "on", "with"
    )
    private val ORG_OVERLAP_STOPWORDS = setOf(
        "of", "the", "and", "for", "in", "to", "at", "bangladesh", "govt", "government",
        "office", "commission", "directorate", "department", "ministry", "corporation",
        "authority", "board", "council", "limited", "ltd", "general"
    )

    private val ALIAS_TO_CANONICAL: Map<String, String> = buildMap {
        CANONICAL_ORGS.forEach { entry ->
            entry.aliases.forEach { alias ->
                put(normalizeOrgText(alias), entry.canonicalId)
            }
        }
    }

    data class OrgIdentityProfile(
        val rawName: String,
        val explicitCodes: Set<String>,
        val fullNameVariants: Set<String>,
        val derivedAbbreviations: Set<String>,
        val canonicalIds: Set<String>,
        val significantTokens: Set<String>
    )

    /** Normalizes organization text while collapsing dotted acronyms (`C.I.I.D.` -> `ciid`) and `&`. */
    fun normalizeOrgText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val bnNorm = BengaliTextNormalizer.normalize(raw)
        val dotsCollapsed = DOTTED_ACRONYM_REGEX.replace(bnNorm) { m ->
            m.value.replace(".", "")
        }
        return dotsCollapsed
            .lowercase(Locale.ENGLISH)
            .replace(AMPERSAND_REGEX, " and ")
            .replace(NON_ALNUM, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
    }

    /**
     * Derives uppercase-style lowercase initial abbreviations from an official organization name.
     * Example: `"Customs Intelligence & Investigation Directorate"` -> `{"ciid"}`.
     * Example: `"Anti-Corruption Commission"` -> `{"acc"}`.
     * Skips connector words (`of`, `the`, `and`, `for`, etc.) and requires length >= 3
     * to avoid coincidental 2-letter collisions.
     */
    fun deriveInitialAbbreviations(rawName: String?): Set<String> {
        if (rawName.isNullOrBlank()) return emptySet()
        val cleaned = PAREN_CODE_REGEX.replace(BengaliTextNormalizer.normalize(rawName), " ")
        val withoutLeadingCode = LEADING_CODE_REGEX.find(cleaned)?.groupValues?.getOrNull(2)?.trim()
            ?.takeIf { it.split(MULTI_SPACE).size >= 2 }
            ?: cleaned.trim()

        val result = LinkedHashSet<String>()
        fun addFromText(text: String) {
            val tokens = text
                .lowercase(Locale.ENGLISH)
                .replace(AMPERSAND_REGEX, " ")
                .replace(NON_ALNUM, " ")
                .replace(MULTI_SPACE, " ")
                .trim()
                .split(' ')
                .filter { it.isNotBlank() && it !in INITIAL_CONNECTOR_WORDS && it.first().isLetter() }
            if (tokens.size >= 3) {
                val initials = buildString { tokens.forEach { append(it.first()) } }
                if (initials.length in 3..12) result.add(initials)
            }
            // Also check variant stripping leading "Bangladesh" (e.g. REB vs BREB) when >= 3 tokens remain.
            if (tokens.size >= 4 && tokens.first() == "bangladesh") {
                val withoutBd = tokens.drop(1)
                val initials = buildString { withoutBd.forEach { append(it.first()) } }
                if (initials.length in 3..12) result.add(initials)
            }
        }

        addFromText(withoutLeadingCode)
        val noOfficePrefix = withoutLeadingCode.replace(Regex("""(?i)^office\s+of\s+the\s+"""), "").trim()
        if (noOfficePrefix != withoutLeadingCode) {
            addFromText(noOfficePrefix)
        }
        return result
    }

    fun buildProfile(shortName: String?, orgName: String?): OrgIdentityProfile {
        val rawOrg = orgName?.trim().orEmpty()
        val rawShort = shortName?.trim().orEmpty()
        val explicitCodes = LinkedHashSet<String>()
        val fullVariants = LinkedHashSet<String>()
        val derivedAbbrs = LinkedHashSet<String>()
        val canonicalIds = LinkedHashSet<String>()

        val shortNorm = normalizeOrgText(rawShort)
        if (shortNorm.length >= 2) explicitCodes.add(shortNorm)

        // Parenthetical codes like "(CCFFD)" or "( DCCHANDPUR )".
        PAREN_CODE_REGEX.findAll(rawOrg).forEach { m ->
            val code = normalizeOrgText(m.groupValues[1])
            if (code.length in 2..16 && !code.contains(' ')) explicitCodes.add(code)
        }

        val orgWithoutParens = PAREN_CODE_REGEX.replace(rawOrg, " ").trim()
        val leadingMatch = LEADING_CODE_REGEX.find(orgWithoutParens)
        val leadingCode = leadingMatch?.groupValues?.getOrNull(1)?.let(::normalizeOrgText)
        val bodyAfterLeading = leadingMatch?.groupValues?.getOrNull(2)?.trim()
        val restDerived = bodyAfterLeading?.let(::deriveInitialAbbreviations).orEmpty()

        // Accept a leading uppercase token as an explicit org code when it matches the rest's
        // initials, a known alias, or has >= 2 characters followed by a multi-word official name.
        if (!leadingCode.isNullOrBlank() && leadingCode.length >= 2 && bodyAfterLeading != null) {
            val restWordCount = normalizeOrgText(bodyAfterLeading).split(' ').count { it.isNotBlank() }
            if (leadingCode in restDerived || leadingCode in ALIAS_TO_CANONICAL || restWordCount >= 2) {
                explicitCodes.add(leadingCode)
            }
        }

        listOfNotNull(
            normalizeOrgText(rawOrg).takeIf { it.isNotBlank() },
            normalizeOrgText(orgWithoutParens).takeIf { it.isNotBlank() },
            bodyAfterLeading?.let(::normalizeOrgText)?.takeIf { it.isNotBlank() }
        ).forEach { v ->
            fullVariants.add(v)
            val stripped = v.replace(LEADING_OFFICE_OF_THE, "").trim()
            if (stripped.length >= 4) fullVariants.add(stripped)
            // Also normalize "and" omission for "&" vs space variants.
            val withoutAnd = v.replace(Regex("""\band\b"""), " ").replace(MULTI_SPACE, " ").trim()
            if (withoutAnd.length >= 4) fullVariants.add(withoutAnd)
        }

        // Only derive initial abbreviations from multi-word full names (never single acronyms).
        fullVariants.filter { it.contains(' ') }.forEach { variant ->
            derivedAbbrs.addAll(deriveInitialAbbreviations(variant))
        }
        derivedAbbrs.addAll(restDerived)

        // Resolve canonical IDs from explicit codes, full variants, and derived abbreviations.
        (explicitCodes + fullVariants + derivedAbbrs).forEach { key ->
            ALIAS_TO_CANONICAL[key]?.let(canonicalIds::add)
        }

        val tokenSource = bodyAfterLeading?.takeIf { it.isNotBlank() }
            ?: orgWithoutParens.takeIf { it.isNotBlank() }
            ?: rawShort
        val sigTokens = normalizeOrgText(tokenSource)
            .split(' ')
            .filter { it.length >= 2 && it !in ORG_OVERLAP_STOPWORDS && it !in explicitCodes }
            .toSet()

        return OrgIdentityProfile(
            rawName = rawOrg,
            explicitCodes = explicitCodes,
            fullNameVariants = fullVariants,
            derivedAbbreviations = derivedAbbrs,
            canonicalIds = canonicalIds,
            significantTokens = sigTokens
        )
    }

    private fun containsExactPhrase(haystackNorm: String, needleNorm: String): Boolean {
        if (needleNorm.isBlank() || haystackNorm.isBlank()) return false
        return " $haystackNorm ".contains(" $needleNorm ")
    }

    private fun isSingleAbbreviationToken(normText: String): Boolean =
        normText.isNotBlank() && !normText.contains(' ') && normText.length in 2..12

    fun resolve(
        orgHint: String?,
        rawText: String = "",
        portalHost: String? = null,
        candidateShortName: String?,
        candidateOrgName: String,
        candidatePortalHost: String? = null
    ): OrgResolutionResult {
        val candidate = buildProfile(candidateShortName, candidateOrgName)
        val hintNorm = normalizeOrgText(orgHint)
        val rawNorm = normalizeOrgText(rawText)
        val rawLower = BengaliTextNormalizer.normalize(rawText).lowercase(Locale.ENGLISH)
        val portalHostLower = portalHost?.trim()?.lowercase(Locale.ENGLISH)
            ?.takeIf { it.isNotBlank() && it != "alljobs.teletalk.com.bd" }
        val postHostLower = candidatePortalHost?.trim()?.lowercase(Locale.ENGLISH)
            ?.takeIf { it.isNotBlank() && it != "alljobs.teletalk.com.bd" }

        val hintProfile = if (hintNorm.isNotBlank()) buildProfile(null, orgHint) else null
        val hintCanonicalIds = hintProfile?.canonicalIds.orEmpty()

        // 1. Canonical alias equivalence (and explicit canonical conflict!).
        if (hintCanonicalIds.isNotEmpty() && candidate.canonicalIds.isNotEmpty()) {
            val shared = hintCanonicalIds.intersect(candidate.canonicalIds)
            if (shared.isNotEmpty()) {
                return OrgResolutionResult(
                    confidencePercent = 100,
                    source = OrgMatchSource.CANONICAL_ALIAS,
                    canonicalId = shared.first()
                )
            }
            // Both hint and candidate resolved to DIFFERENT verified canonical orgs -> explicit conflict.
            return OrgResolutionResult(
                confidencePercent = 0,
                source = OrgMatchSource.CONFLICT,
                isConflict = true
            )
        }

        // 2. Explicit code match (shortName, parenthetical code, or leading uppercase acronym like "CIID ...").
        if (candidate.explicitCodes.isNotEmpty()) {
            if (hintNorm.isNotBlank()) {
                for (code in candidate.explicitCodes) {
                    if (hintNorm == code || hintProfile?.explicitCodes?.contains(code) == true) {
                        return OrgResolutionResult(100, OrgMatchSource.EXACT_CODE, candidate.canonicalIds.firstOrNull())
                    }
                    if (containsExactPhrase(hintNorm, code)) {
                        return OrgResolutionResult(96, OrgMatchSource.EXACT_CODE, candidate.canonicalIds.firstOrNull())
                    }
                }
            }
            // Fallback word-boundary match in raw text (e.g., header or body without parsed orgHint).
            if (hintNorm.isBlank()) {
                for (code in candidate.explicitCodes) {
                    val codeRegex = Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(code)}(?![A-Za-z0-9])""")
                    if (codeRegex.containsMatchIn(rawLower)) {
                        return OrgResolutionResult(95, OrgMatchSource.EXACT_CODE, candidate.canonicalIds.firstOrNull())
                    }
                }
            }
        }

        // 3. Exact full official name OR exact normalized single-token org name match
        //    (e.g. pending deletion entry storing `orgName = "ALPHA"` or `"CIID"` without `shortName`).
        if (hintNorm.isNotBlank() && hintProfile != null) {
            for (candVariant in candidate.fullNameVariants) {
                if (candVariant.length < 2) continue
                if (candVariant in hintProfile.fullNameVariants) {
                    val src = if (!candVariant.contains(' ')) OrgMatchSource.EXACT_CODE else OrgMatchSource.EXACT_FULL_NAME
                    return OrgResolutionResult(100, src, candidate.canonicalIds.firstOrNull())
                }
            }
            for (candVariant in candidate.fullNameVariants) {
                if (candVariant.length < 8) continue
                if (containsExactPhrase(hintNorm, candVariant) || containsExactPhrase(candVariant, hintNorm)) {
                    // Guard against short single-word containment unless hint itself is >= 8 chars multi-word.
                    if (hintNorm.contains(' ') || candVariant == hintNorm) {
                        return OrgResolutionResult(92, OrgMatchSource.EXACT_FULL_NAME, candidate.canonicalIds.firstOrNull())
                    }
                }
            }
        }

        // 4. Initial-based abbreviation resolution (general across ALL orgs — works even without shortName or alias!).
        if (hintNorm.isNotBlank() && hintProfile != null) {
            if (isSingleAbbreviationToken(hintNorm) && hintNorm in candidate.derivedAbbreviations) {
                return OrgResolutionResult(96, OrgMatchSource.ABBREVIATION_INITIALS, candidate.canonicalIds.firstOrNull())
            }
            val hintAbbrMatch = hintProfile.derivedAbbreviations.intersect(candidate.explicitCodes)
            if (hintAbbrMatch.isNotEmpty()) {
                return OrgResolutionResult(96, OrgMatchSource.ABBREVIATION_INITIALS, candidate.canonicalIds.firstOrNull())
            }
            val sharedDerived = hintProfile.derivedAbbreviations.intersect(candidate.derivedAbbreviations)
            if (sharedDerived.isNotEmpty() && hintNorm.contains(' ') && candidate.fullNameVariants.any { it.contains(' ') }) {
                // Only accept derived-to-derived match if tokens also broadly agree (prevents unrelated 3-letter collisions).
                val tokOverlap = hintProfile.significantTokens.intersect(candidate.significantTokens).size
                if (tokOverlap >= 2) {
                    return OrgResolutionResult(92, OrgMatchSource.ABBREVIATION_INITIALS, candidate.canonicalIds.firstOrNull())
                }
            }
            // Also check single explicit code inside a multi-word org hint matching derived initials.
            for (hintCode in hintProfile.explicitCodes) {
                if (hintCode.length >= 3 && hintCode in candidate.derivedAbbreviations) {
                    return OrgResolutionResult(95, OrgMatchSource.ABBREVIATION_INITIALS, candidate.canonicalIds.firstOrNull())
                }
            }
        }

        // When orgHint is absent, check explicit code / full name / canonical alias against normalized full text.
        if (hintNorm.isBlank() && rawNorm.isNotBlank()) {
            for (candVariant in candidate.fullNameVariants) {
                if (candVariant.length >= 8 && containsExactPhrase(rawNorm, candVariant)) {
                    return OrgResolutionResult(90, OrgMatchSource.EXACT_FULL_NAME, candidate.canonicalIds.firstOrNull())
                }
            }
            for (abbr in candidate.derivedAbbreviations) {
                if (abbr.length >= 3) {
                    val abbrRegex = Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(abbr)}(?![A-Za-z0-9])""")
                    if (abbrRegex.containsMatchIn(rawLower)) {
                        return OrgResolutionResult(92, OrgMatchSource.ABBREVIATION_INITIALS, candidate.canonicalIds.firstOrNull())
                    }
                }
            }
        }

        // 5. Portal subdomain host matching org code or candidate portal host.
        val subPrefix = portalHostLower?.substringBefore('.')?.lowercase(Locale.ENGLISH)
        if (!subPrefix.isNullOrBlank()) {
            if (subPrefix in candidate.explicitCodes || subPrefix in candidate.derivedAbbreviations) {
                return OrgResolutionResult(88, OrgMatchSource.PORTAL_HOST, candidate.canonicalIds.firstOrNull())
            }
            val subCanon = ALIAS_TO_CANONICAL[subPrefix]
            if (subCanon != null && subCanon in candidate.canonicalIds) {
                return OrgResolutionResult(88, OrgMatchSource.PORTAL_HOST, subCanon)
            }
        }
        if (!portalHostLower.isNullOrBlank() && !postHostLower.isNullOrBlank() && portalHostLower == postHostLower) {
            return OrgResolutionResult(85, OrgMatchSource.PORTAL_HOST, candidate.canonicalIds.firstOrNull())
        }

        // 6. Token overlap ONLY against explicit orgHint when provided (never unrelated SMS body words!).
        if (candidate.significantTokens.isNotEmpty()) {
            val targetTokens = if (hintProfile != null && hintNorm.isNotBlank()) {
                hintProfile.significantTokens
            } else {
                normalizeOrgText(rawText)
                    .split(' ')
                    .filter { it.length >= 2 && it !in ORG_OVERLAP_STOPWORDS }
                    .toSet()
            }
            val hits = candidate.significantTokens.count { it in targetTokens }
            if (hits >= 2) {
                val ratio = hits.toFloat() / candidate.significantTokens.size.toFloat()
                val conf = (60 + (ratio * 30f)).toInt().coerceAtMost(88)
                return OrgResolutionResult(conf, OrgMatchSource.TOKEN_OVERLAP, candidate.canonicalIds.firstOrNull())
            } else if (hits == 1 && candidate.significantTokens.size == 1 && hintNorm.isNotBlank()) {
                return OrgResolutionResult(75, OrgMatchSource.TOKEN_OVERLAP, candidate.canonicalIds.firstOrNull())
            } else if (hits == 1 && hintNorm.isBlank()) {
                return OrgResolutionResult(45, OrgMatchSource.TOKEN_OVERLAP, candidate.canonicalIds.firstOrNull())
            }
        }

        // If an explicit org hint was supplied and nothing matched, mark explicit conflict.
        val hasExplicitHint = hintNorm.length >= 2 || !portalHostLower.isNullOrBlank()
        val hasCandidateIdentity = candidate.explicitCodes.isNotEmpty() || candidate.fullNameVariants.isNotEmpty()
        return if (hasExplicitHint && hasCandidateIdentity) {
            OrgResolutionResult(0, OrgMatchSource.CONFLICT, isConflict = true)
        } else {
            OrgResolutionResult(0, OrgMatchSource.NONE, isConflict = false)
        }
    }

    /** Convenience check used by `conflictsWithJob` and pending-deletion checks. */
    fun matchesOrganization(
        orgHint: String?,
        candidateShortName: String?,
        candidateOrgName: String,
        portalHost: String? = null,
        candidatePortalHost: String? = null
    ): Boolean {
        val hintNorm = normalizeOrgText(orgHint)
        if (hintNorm.length < 2 && portalHost.isNullOrBlank()) return true
        val res = resolve(
            orgHint = orgHint,
            portalHost = portalHost,
            candidateShortName = candidateShortName,
            candidateOrgName = candidateOrgName,
            candidatePortalHost = candidatePortalHost
        )
        return !res.isConflict && res.confidencePercent >= 80
    }
}
