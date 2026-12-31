package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * Structured extraction output from a single untrusted document.
 *
 * Security invariant:
 * - [extractedPassword] is transient ONLY for the protected confirmation review UI.
 * - [summaryLine] and [toPersistableCopy] MUST NEVER include the raw password.
 */
data class ExtractedDocumentInfo(
    val probableStage: DocumentStage,
    val confidence: Float,
    val evidence: String = "",
    val organization: String? = null,
    val postTitle: String? = null,
    val applicantName: String? = null,
    val fatherName: String? = null,
    val motherName: String? = null,
    val nid: String? = null,
    val mobile: String? = null,
    val email: String? = null,
    val userId: String? = null,
    val extractedPassword: String? = null,
    val passwordDetected: Boolean = false,
    val rollNumber: String? = null,
    val applicationRef: String? = null,
    val submissionInfo: String? = null,
    val vacancyText: String? = null,
    val parsedVacancy: Int? = null,
    val openingDateText: String? = null,
    val deadlineDateText: String? = null,
    val applicationUrl: String? = null,
    val examDateText: String? = null,
    val examDateEpochMillis: Long? = null,
    val reportingTimeText: String? = null,
    val examTimeText: String? = null,
    val examVenue: String? = null,
    val examInstructions: String? = null,
    val educationRequirement: CircularEducationRequirement? = null,
    val suggestedStatus: ApplicationStatus? = null,
    val rawSnippet: String = ""
) {
    fun hasProfileFields(): Boolean = listOf(
        applicantName, fatherName, motherName, nid, email
    ).any { !it.isNullOrBlank() }

    fun hasCredentialFields(): Boolean = !userId.isNullOrBlank()

    fun summaryLine(): String = buildList {
        userId?.let { add("User ID: $it") }
        rollNumber?.let { add("Roll: $it") }
        examDateText?.let { add("Exam: $it") }
        applicationRef?.let { add("Ref: $it") }
    }.joinToString(" · ")

    /** Safe copy with password stripped before any persistence outside the encrypted credential vault. */
    fun toPersistableCopy(): ExtractedDocumentInfo = copy(extractedPassword = null)
}

data class JobMatchCandidate(
    val post: JobPostEntity,
    val score: Int,
    val matchReason: String = "",
    val isExactMatch: Boolean = false,
    val orgConfidencePercent: Int = 0,
    val postConfidencePercent: Int = 0,
    val matchTier: MatchTier = MatchTier.ORG_ONLY,
    val rawRankScore: Int = score,
    val hasOrgConflict: Boolean = false
)

/**
 * Multi-signal on-device classifier, Bangla/English-normalized extractor, and job matcher (Pass D).
 * Never confuses application deadline, reporting time, and exam start time.
 */
object DocumentIntelligence {

    private val USER_ID_REGEX = Regex("""(?i)(?:\buser\s*(?:id|name)?|ইউজার(?:\s*আইডি)?)\s*[:=\-]\s*([A-Z0-9_]{4,18})\b""")
    private val PASSWORD_REGEX = Regex("""(?i)(?:\b(?:pass(?:word)?|pwd)|পাসওয়ার্ড|পাসওয়ার্ড)\s*[:=\-]\s*([^\s,।;\n\r]{3,48})""")
    private val ROLL_REGEX = Regex("""(?i)(?:\broll\s*(?:no|number)?\.?|রোল(?:\s*নং|\s*নম্বর)?)\s*[:=\-]\s*([0-9]{4,12})\b""")
    private val APP_REF_REGEX = Regex("""(?i)(?:memo|ref|reference|advt|advertisement|tracking|স্মারক)(?:\s*no|\s*number|\s*id|\s*নং|\s*নম্বর)?\.?\s*[:=\-]\s*([A-Z0-9./\-()]{4,48})""")
    private val SUBMISSION_REGEX = Regex("""(?i)(?:submitted\s*(?:on|at)|date\s*of\s*submission|application\s*date)\s*[:\-]\s*([^\n\r]{4,40})""")
    private val VACANCY_REGEX = Regex("""(?i)(?:vacanc(?:y|ies)|no\.?\s*of\s*posts?|total\s*posts?|শূন্যপদ|পদের\s*সংখ্যা)\s*[:\-]?\s*([0-9]{1,5})""")
    private val OPENING_DATE_REGEX = Regex("""(?i)(?:online\s+application\s+(?:start|opening)|application\s+starts?|starting\s+date)\s*[:\-]?\s*([0-9]{1,2}[\s/\-\.][A-Za-z0-9]{2,9}[\s/\-\.][0-9]{2,4})""")
    private val DEADLINE_DATE_REGEX = Regex("""(?i)(?:last\s+date|application\s+deadline|deadline|closing\s+date|আবেদনের\s+শেষ\s+তারিখ|শেষ\s+তারিখ)\s*[:\-]?\s*([0-9]{1,2}[\s/\-\.][A-Za-z0-9]{2,9}[\s/\-\.][0-9]{2,4})""")
    private val URL_REGEX = Regex("""(?i)\b(https?://[^\s,;)"]+|(?:[a-z0-9\-]+\.)+teletalk\.com\.bd(?:/[^\s,;)]*)?)""")
    private val EXAM_DATE_REGEX = Regex("""(?i)(?:exam(?:ination)?\s*date|date\s*of\s*exam(?:ination)?|test\s*date|held\s*on|পরীক্ষার\s*তারিখ)\s*[:\-]?\s*([0-9]{1,2}[\s/\-\.][A-Za-z0-9]{2,9}[\s/\-\.][0-9]{2,4})""")
    private val REPORTING_TIME_REGEX = Regex("""(?i)(?:reporting\s*time|report\s*(?:at|by)|রিপোর্টিং\s*সময়)\s*[:\-]?\s*([0-9]{1,2}:[0-9]{2}\s*(?:am|pm)?)""")
    private val EXAM_TIME_REGEX = Regex("""(?i)(?:exam(?:ination)?\s*time|time\s*of\s*exam(?:ination)?|starts?\s*at|পরীক্ষার\s*সময়)\s*[:\-]?\s*([0-9]{1,2}:[0-9]{2}\s*(?:am|pm)?)""")
    private val EXAM_VENUE_REGEX = Regex("""(?i)(?:venue|exam(?:ination)?\s*center|exam(?:ination)?\s*centre|center\s*name|পরীক্ষার\s*কেন্দ্র|কেন্দ্রের\s*নাম)\s*[:\-]\s*([^\n\r]{3,90})""")
    private val INSTRUCTIONS_REGEX = Regex("""(?i)(?:instructions?|important\s*note|নির্দেশাবলী)\s*[:\-]?\s*([^\n\r]{8,220}(?:\n[^\n\r]{4,160})?)""")
    private val APPLICANT_NAME_REGEX = Regex("""(?i)(?:applicant(?:'s)?\s*name|candidate(?:'s)?\s*name)\s*[:\-]\s*([A-Za-z][A-Za-z .'\-]{2,60})""")
    private val FALLBACK_NAME_REGEX = Regex("""(?i)(?<!post )(?<!father's )(?<!mother's )(?<!org )(?<!organization )(?<!user )\bname\s*[:\-]\s*([A-Za-z][A-Za-z .'\-]{2,60})""")
    private val FATHER_NAME_REGEX = Regex("""(?i)(?:father(?:'s)?\s*name)\s*[:\-]\s*([A-Za-z][A-Za-z .'\-]{2,60})""")
    private val MOTHER_NAME_REGEX = Regex("""(?i)(?:mother(?:'s)?\s*name)\s*[:\-]\s*([A-Za-z][A-Za-z .'\-]{2,60})""")
    private val POST_NAME_REGEX = Regex("""(?i)(?:name\s*of\s*(?:the\s*)?post|post\s*name|position|পদের\s*নাম)\s*[:\-]\s*([^\n\r]{2,80})""")
    private val NID_REGEX = Regex("""(?i)(?:national\s*id|nid)\s*(?:no|number)?\.?\s*[:\-]?\s*([0-9]{10}|[0-9]{13}|[0-9]{17})\b""")
    private val MOBILE_REGEX = Regex("""(?:\+?88)?(01[3-9][0-9]{8})\b""")
    private val EMAIL_REGEX = Regex("""([A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,})""")

    private val DATE_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("d/M/yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d-M-yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d.M.yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d/M/yy", Locale.ENGLISH)
    )

    private val TIME_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("H:mm", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    )

    fun analyze(rawText: String, fileName: String? = null): ExtractedDocumentInfo {
        val text = BengaliTextNormalizer.normalizeForFieldExtraction(rawText)
        val hasUsableText = text.trim().length >= 15
        val (stage, confidence, evidence) = if (hasUsableText) {
            // Content-only classification: never let filename alone dictate document type.
            classifyWithEvidence(text)
        } else {
            Triple(DocumentStage.OTHER, 0.10f, "No readable text extracted from document")
        }

        val suggestedStatus = when (stage) {
            DocumentStage.APPLICANT_COPY -> ApplicationStatus.APPLIED
            DocumentStage.ADMIT_CARD -> ApplicationStatus.ADMIT_CARD
            else -> null
        }

        val pwMatch = PASSWORD_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.trimEnd('.', '।', ',', ';', ')', ']')
            ?.takeIf { it.length >= 3 }
        val rawVacancy = VACANCY_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
        val examDateText = EXAM_DATE_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
        val reportingTimeText = REPORTING_TIME_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()
        val examTimeText = EXAM_TIME_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()

        // Strictly use exam time (NOT reporting time!) when building exam timestamp in Asia/Dhaka.
        val examEpoch = parseDhakaExamDateTime(examDateText, examTimeText)

        val educationReq = if (stage == DocumentStage.CIRCULAR || stage == DocumentStage.OTHER) {
            EducationRequirementExtractor.extract(text)
        } else null

        val cleanedSnippet = rawText.replace(Regex("""\s+"""), " ").trim().take(240)
        return ExtractedDocumentInfo(
            probableStage = stage,
            confidence = confidence,
            evidence = evidence,
            organization = extractOrganizationHint(text),
            postTitle = POST_NAME_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(80),
            applicantName = (APPLICANT_NAME_REGEX.find(text) ?: FALLBACK_NAME_REGEX.find(text))
                ?.groupValues?.get(1)?.trim()?.take(60),
            fatherName = FATHER_NAME_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(60),
            motherName = MOTHER_NAME_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(60),
            nid = NID_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            // Intentionally NO mobile-number extraction per Pass H Part 5.3 / 5.4.
            mobile = null,
            email = EMAIL_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            userId = USER_ID_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            extractedPassword = pwMatch,
            passwordDetected = pwMatch != null,
            rollNumber = ROLL_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            applicationRef = APP_REF_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            submissionInfo = SUBMISSION_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(40),
            vacancyText = rawVacancy,
            parsedVacancy = VacancyParser.parse(rawVacancy),
            openingDateText = OPENING_DATE_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            deadlineDateText = DEADLINE_DATE_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            applicationUrl = URL_REGEX.find(text)?.groupValues?.get(1)?.trim(),
            examDateText = examDateText,
            examDateEpochMillis = examEpoch,
            reportingTimeText = reportingTimeText,
            examTimeText = examTimeText,
            examVenue = EXAM_VENUE_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(90),
            examInstructions = INSTRUCTIONS_REGEX.find(text)?.groupValues?.get(1)?.trim()?.take(240),
            educationRequirement = educationReq,
            suggestedStatus = suggestedStatus,
            rawSnippet = cleanedSnippet
        )
    }

    /** Multi-signal bilingual (English + Bengali) classification strictly targeting Circular, Applicant Copy, Admit Card, or Other. */
    fun classifyWithEvidence(rawText: String): Triple<DocumentStage, Float, String> {
        val lower = BengaliTextNormalizer.normalize(rawText).lowercase()
        val admitSignals = matchedKeywords(
            lower,
            "admit card", "roll no", "roll number", "exam center", "exam centre",
            "exam venue", "hall ticket", "seat plan", "reporting time", "exam date",
            "প্রবেশপত্র", "রোল নং", "রোল নম্বর", "পরীক্ষার কেন্দ্র", "পরীক্ষার তারিখ", "আসন বিন্যাস"
        )
        val applicantSignals = matchedKeywords(
            lower,
            "applicant's copy", "applicants copy", "applicant copy", "user id",
            "submitted successfully", "declaration", "date of submission", "sms payment",
            "আবেদনকারীর কপি", "ইউজার আইডি", "পেমেন্ট সম্পন্ন", "অঙ্গীকারনামা"
        )
        val circularSignals = matchedKeywords(
            lower,
            "job circular", "recruitment notice", "vacancy", "vacancies",
            "application deadline", "last date", "age limit", "advertisement no",
            "educational qualification", "circular",
            "নিয়োগ বিজ্ঞপ্তি", "বিজ্ঞপ্তি", "শূন্যপদ", "পদের নাম", "আবেদনের শেষ তারিখ", "বয়সসীমা", "শিক্ষাগত যোগ্যতা", "স্মারক নং"
        )

        val scored = listOf(
            Triple(DocumentStage.ADMIT_CARD, admitSignals.size * 2 + if (lower.contains("admit card") || lower.contains("প্রবেশপত্র")) 3 else 0, admitSignals),
            Triple(DocumentStage.APPLICANT_COPY, applicantSignals.size * 2 + if (lower.contains("applicant") || lower.contains("আবেদনকারীর কপি")) 2 else 0, applicantSignals),
            Triple(DocumentStage.CIRCULAR, circularSignals.size * 2 + if (lower.contains("circular") || lower.contains("recruitment") || lower.contains("নিয়োগ বিজ্ঞপ্তি")) 2 else 0, circularSignals)
        ).sortedByDescending { it.second }

        val best = scored.first()
        if (best.second <= 1) return Triple(DocumentStage.OTHER, 0.15f, "Insufficient document signals")
        val confidence = (best.second / 8f).coerceIn(0.35f, 0.98f)
        return Triple(best.first, confidence, best.third.take(4).joinToString(", "))
    }

    fun classify(rawText: String): Pair<DocumentStage, Float> {
        val (stage, conf, _) = classifyWithEvidence(rawText)
        return stage to conf
    }

    /**
     * Parses exam date + optional explicit exam start time in Asia/Dhaka.
     * Returns null when date is missing or ambiguous (never guesses!).
     */
    fun parseDhakaExamDateTime(dateText: String?, timeText: String?): Long? {
        val cleanDate = dateText?.trim()?.replace(Regex("""\s+"""), " ")?.takeIf { it.isNotEmpty() } ?: return null
        val localDate = DATE_FORMATTERS.firstNotNullOfOrNull { fmt ->
            try {
                LocalDate.parse(cleanDate, fmt)
            } catch (_: DateTimeParseException) {
                null
            }
        } ?: return null

        val cleanTime = timeText?.trim()?.uppercase(Locale.ENGLISH)
            ?.replace(Regex("""(\d)(AM|PM)"""), "$1 $2")
        val localTime = if (!cleanTime.isNullOrBlank()) {
            TIME_FORMATTERS.firstNotNullOfOrNull { fmt ->
                try {
                    LocalTime.parse(cleanTime, fmt)
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        } else null

        // If no explicit exam time is parsed, return null so we do NOT invent an erroneous reminder time!
        if (localTime == null) return null
        return LocalDateTime.of(localDate, localTime)
            .atZone(DailyDigestCalculator.DHAKA_ZONE)
            .toInstant()
            .toEpochMilli()
    }

    /**
     * Multi-signal job matcher delegating to the single shared [RecruitmentMatcher] engine.
     * Ensures SMS and Document review enforce identical normalization, ranking, and confidence rules.
     */
    fun matchJobs(
        info: ExtractedDocumentInfo,
        fullText: String,
        candidates: List<JobPostEntity>,
        knownUserIdsByPost: Map<String, String> = emptyMap(),
        limit: Int = RecruitmentMatcher.DEFAULT_LIMIT
    ): List<JobMatchCandidate> {
        val extractedHost = TeletalkUrlHelper.extractSubdomainHost(info.applicationUrl)
        return RecruitmentMatcher.match(
            input = RecruitmentMatcher.MatchInput(
                rawText = fullText,
                orgHint = info.organization,
                postTitleHint = info.postTitle,
                portalHost = extractedHost,
                memoOrCircularId = info.applicationRef,
                userId = info.userId,
                rollNumber = info.rollNumber,
                requireStrongIdentityForWeakPost = true,
                knownUserIdsByPost = knownUserIdsByPost,
                limit = limit
            ),
            candidates = candidates
        )
    }

    private fun extractOrganizationHint(text: String): String? {
        val orgRegex = Regex("""(?i)\b((?:ministry|directorate|department|bangladesh|office)\s+of\s+[^\n\r,]{3,60}|[^\n\r\s]{3,40}\.teletalk\.com\.bd)""")
        return orgRegex.find(text)?.value?.trim()?.take(70)
    }

    private fun matchedKeywords(lower: String, vararg keywords: String): List<String> =
        keywords.filter { lower.contains(it) }

    private fun tokenize(text: String): Set<String> {
        val stop = setOf("of", "the", "and", "for", "in", "to", "at", "bangladesh", "govt", "government", "post", "assistant", "officer", "junior", "senior", "office")
        return text.lowercase()
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 3 && it !in stop }
            .toSet()
    }
}
