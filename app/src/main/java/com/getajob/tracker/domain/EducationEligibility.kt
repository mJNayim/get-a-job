package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
enum class QualificationLevel(val label: String, val rank: Int) {
    SSC("SSC / Equivalent", 1),
    HSC("HSC / Equivalent", 2),
    DIPLOMA("Diploma", 3),
    BACHELOR("Bachelor's / Honours", 4),
    MASTERS("Master's", 5),
    PHD("PhD / MPhil", 6),
    OTHER("Other / Professional", 0)
}

@Serializable
enum class ResultType(val label: String) {
    GPA("GPA"),
    CGPA("CGPA"),
    DIVISION("Division"),
    CLASS("Class"),
    PASSED("Passed"),
    OTHER("Other")
}

@Serializable
data class EducationQualification(
    val id: String = UUID.randomUUID().toString(),
    val level: QualificationLevel = QualificationLevel.BACHELOR,
    val degreeName: String = "",
    val subject: String = "",
    val institution: String = "",
    val boardOrUniversity: String = "",
    val roll: String = "",
    val registration: String = "",
    val durationYears: String = "",
    val passingYear: String = "",
    val resultType: ResultType = ResultType.CGPA,
    val resultValue: String = "",
    val scale: String = "",
    val divisionOrClass: String = "",
    val details: String = ""
) {
    fun summaryTitle(): String = degreeName.ifBlank { level.label }

    fun summarySubtitle(): String = buildList {
        subject.takeIf { it.isNotBlank() }?.let(this::add)
        boardOrUniversity.ifBlank { institution }.takeIf { it.isNotBlank() }?.let(this::add)
        durationYears.takeIf { it.isNotBlank() }?.let(this::add)
        passingYear.takeIf { it.isNotBlank() }?.let(this::add)
        when {
            resultType == ResultType.GPA || resultType == ResultType.CGPA -> {
                if (resultValue.isNotBlank()) {
                    val scaleSuffix = scale.takeIf { it.isNotBlank() }?.let { "/$it" }.orEmpty()
                    add("${resultType.label} $resultValue$scaleSuffix")
                }
            }
            divisionOrClass.isNotBlank() -> add(divisionOrClass)
            resultValue.isNotBlank() -> add(resultValue)
        }
    }.joinToString(" · ")

    fun formattedRollReg(): String = buildList {
        roll.takeIf { it.isNotBlank() }?.let { add("Roll: $it") }
        registration.takeIf { it.isNotBlank() }?.let { add("Reg: $it") }
    }.joinToString(" · ")
}

@Serializable
data class CircularEducationRequirement(
    val minimumLevel: QualificationLevel? = null,
    val requiredSubjects: List<String> = emptyList(),
    val allowsEquivalent: Boolean = false,
    val minResultNumeric: Double? = null,
    val resultScale: Double? = null,
    val minDivisionOrClass: String? = null,
    val hasExperienceOrAgeCondition: Boolean = false,
    val sourceEvidence: String = ""
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun encode(req: CircularEducationRequirement): String = json.encodeToString(serializer(), req)
        fun decode(raw: String?): CircularEducationRequirement? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), raw) }.getOrNull()
        }
    }
}

enum class EligibilityStatus(val label: String) {
    LIKELY_ELIGIBLE("Likely eligible"),
    NEEDS_VERIFICATION("Needs verification"),
    DOES_NOT_MATCH("Does not match")
}

data class EligibilityResult(
    val status: EligibilityStatus,
    val reason: String
)

object EducationRequirementExtractor {

    private val LEVEL_PATTERNS: List<Pair<QualificationLevel, Regex>> = listOf(
        QualificationLevel.MASTERS to Regex("""(?i)\b(master'?s|m\.?sc|m\.?a|m\.?com|mba|post[\s\-]?grad)\b"""),
        QualificationLevel.BACHELOR to Regex("""(?i)\b(bachelor'?s|honours|hons|b\.?sc|b\.?a|b\.?com|bba|graduate|degree\s+pass|graduation)\b"""),
        QualificationLevel.DIPLOMA to Regex("""(?i)\b(diploma(?:\s+in\s+[a-z\s]+)?|polytechnic)\b"""),
        QualificationLevel.HSC to Regex("""(?i)\b(hsc|h\.s\.c|higher\s+secondary|alim)\b"""),
        QualificationLevel.SSC to Regex("""(?i)\b(ssc|s\.s\.c|secondary\s+school|dakhil)\b""")
    )

    private val KNOWN_SUBJECTS = listOf(
        "computer science", "cse", "eee", "electrical", "civil", "mechanical",
        "economics", "accounting", "finance", "management", "marketing",
        "english", "bangla", "mathematics", "physics", "chemistry",
        "statistics", "law", "llb", "agriculture", "sociology", "pharmacy"
    )

    private val GPA_REGEX = Regex("""(?i)\b(?:c?gpa)\s*(?:of\s*|at\s*least\s*|minimum\s*|>=?\s*)?([1-5](?:\.\d{1,2})?)(?:\s*(?:out\s+of|/)\s*([45](?:\.0{1,2})?))?""")
    private val DIVISION_REGEX = Regex("""(?i)\b(first|second|1st|2nd)\s+(class|division)\b""")
    private val EQUIV_REGEX = Regex("""(?i)\b(equivalent|eqv\.?|or\s+equivalent)\b""")
    private val EXTRA_COND_REGEX = Regex("""(?i)\b(years?\s+(?:of\s+)?experience|age\s+limit|typing\s+speed|driving\s+licen[cs]e)\b""")

    fun extract(rawText: String): CircularEducationRequirement? {
        val normalized = VacancyParser.normalizeBanglaDigits(rawText)
        if (normalized.length < 12) return null

        val lower = normalized.lowercase()
        val matchedLines = normalized.lines().filter { line ->
            val l = line.lowercase()
            l.contains("qualification") || l.contains("education") || l.contains("degree") ||
                l.contains("bachelor") || l.contains("honours") || l.contains("diploma") ||
                l.contains("hsc") || l.contains("ssc") || l.contains("cgpa") || l.contains("gpa")
        }
        val focusText = if (matchedLines.isNotEmpty()) matchedLines.joinToString("\n") else normalized
        val focusLower = focusText.lowercase()

        val foundLevels = LEVEL_PATTERNS.filter { (_, rx) -> rx.containsMatchIn(focusText) }.map { it.first }
        // Choose the lowest explicitly accepted floor if multiple degrees appear (e.g., Bachelor or Master's -> Bachelor).
        val minimumLevel = foundLevels.minByOrNull { it.rank }

        val subjects = KNOWN_SUBJECTS.filter { subj ->
            Regex("""\b${Regex.escape(subj)}\b""").containsMatchIn(focusLower)
        }.distinct()

        val gpaMatch = GPA_REGEX.find(focusText)
        val minGpa = gpaMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val scale = gpaMatch?.groupValues?.getOrNull(2)?.toDoubleOrNull()
        val divMatch = DIVISION_REGEX.find(focusText)?.value?.trim()

        val hasAnything = minimumLevel != null || subjects.isNotEmpty() || minGpa != null || divMatch != null
        if (!hasAnything) return null

        return CircularEducationRequirement(
            minimumLevel = minimumLevel,
            requiredSubjects = subjects,
            allowsEquivalent = EQUIV_REGEX.containsMatchIn(focusLower),
            minResultNumeric = minGpa,
            resultScale = scale,
            minDivisionOrClass = divMatch,
            hasExperienceOrAgeCondition = EXTRA_COND_REGEX.containsMatchIn(lower),
            sourceEvidence = focusText.replace(Regex("""\s+"""), " ").trim().take(260)
        )
    }
}

object EligibilityMatcher {

    fun evaluate(
        qualifications: List<EducationQualification>,
        requirement: CircularEducationRequirement?
    ): EligibilityResult {
        if (requirement == null) {
            return EligibilityResult(
                EligibilityStatus.NEEDS_VERIFICATION,
                "Circular education requirements not parsed yet — check the PDF."
            )
        }
        if (qualifications.isEmpty()) {
            return EligibilityResult(
                EligibilityStatus.NEEDS_VERIFICATION,
                "Add your education qualifications in My Profile to check matching."
            )
        }

        val reqLevel = requirement.minimumLevel
        val levelQualified = if (reqLevel == null) {
            qualifications
        } else {
            qualifications.filter { it.level.rank >= reqLevel.rank }
        }

        if (reqLevel != null && levelQualified.isEmpty()) {
            return EligibilityResult(
                EligibilityStatus.DOES_NOT_MATCH,
                "Requires at least ${reqLevel.label}."
            )
        }

        // Subject check
        if (requirement.requiredSubjects.isNotEmpty()) {
            val subjectMatched = levelQualified.filter { q ->
                val haystack = "${q.subject} ${q.degreeName} ${q.details}".lowercase()
                requirement.requiredSubjects.any { reqSubj -> haystack.contains(reqSubj) }
            }
            if (subjectMatched.isEmpty()) {
                return if (requirement.allowsEquivalent) {
                    EligibilityResult(
                        EligibilityStatus.NEEDS_VERIFICATION,
                        "Lists ${requirement.requiredSubjects.joinToString("/")} or equivalent — verify equivalence."
                    )
                } else {
                    EligibilityResult(
                        EligibilityStatus.DOES_NOT_MATCH,
                        "Requires subject: ${requirement.requiredSubjects.joinToString(", ")}."
                    )
                }
            }
        }

        // GPA / CGPA check (scale-aware)
        val reqGpa = requirement.minResultNumeric
        if (reqGpa != null) {
            val numericCandidates = levelQualified.mapNotNull { q ->
                val value = VacancyParser.normalizeBanglaDigits(q.resultValue).toDoubleOrNull()
                    ?: return@mapNotNull null
                val scale = VacancyParser.normalizeBanglaDigits(q.scale).toDoubleOrNull()
                Triple(q, value, scale)
            }
            if (numericCandidates.isEmpty()) {
                return EligibilityResult(
                    EligibilityStatus.NEEDS_VERIFICATION,
                    "Requires minimum ${formatGpa(reqGpa, requirement.resultScale)} — add your result in My Profile."
                )
            }
            val compatible = numericCandidates.filter { (_, _, qScale) ->
                requirement.resultScale == null || qScale == null || qScale == requirement.resultScale
            }
            if (compatible.isEmpty()) {
                return EligibilityResult(
                    EligibilityStatus.NEEDS_VERIFICATION,
                    "Grading scale differs from circular (${requirement.resultScale}). Verify manually."
                )
            }
            if (compatible.none { (_, value, _) -> value >= reqGpa }) {
                return EligibilityResult(
                    EligibilityStatus.DOES_NOT_MATCH,
                    "Below minimum ${formatGpa(reqGpa, requirement.resultScale)}."
                )
            }
        }

        // Never claim definitive eligibility if age, experience, or equivalence remains unverified.
        if (requirement.hasExperienceOrAgeCondition || requirement.allowsEquivalent) {
            return EligibilityResult(
                EligibilityStatus.NEEDS_VERIFICATION,
                "Education matches — verify age, experience, or equivalence in circular."
            )
        }

        return EligibilityResult(
            EligibilityStatus.LIKELY_ELIGIBLE,
            buildString {
                append("Matches ")
                append(reqLevel?.label ?: "listed degree")
                if (requirement.requiredSubjects.isNotEmpty()) {
                    append(" (${requirement.requiredSubjects.first()})")
                }
            }
        )
    }

    private fun formatGpa(value: Double, scale: Double?): String =
        if (scale != null) "$value/$scale" else "GPA/CGPA $value"
}
