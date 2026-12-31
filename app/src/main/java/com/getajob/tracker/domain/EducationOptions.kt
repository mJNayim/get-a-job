package com.getajob.tracker.domain

/**
 * Bangladesh-contextual education catalogs powering the dynamic Qualification Editor (Pass F).
 * Users can always select "Other" or enter custom degree, subject, board, or university names.
 */
object EducationOptions {

    val SSC_BOARDS = listOf(
        "Dhaka", "Cumilla", "Chattogram", "Rajshahi", "Khulna", "Jashore",
        "Barishal", "Sylhet", "Dinajpur", "Mymensingh", "Madrasah", "Technical",
        "Open University", "Others"
    )

    val GENDER_OPTIONS = listOf("Male", "Female", "Other")
    val RELIGION_OPTIONS = listOf("Islam", "Hinduism", "Christianity", "Buddhism", "Other")
    val MARITAL_STATUS_OPTIONS = listOf("Single", "Married", "Other")
    val BLOOD_GROUP_OPTIONS = listOf("A+", "A-", "B+", "B-", "AB+", "AB-", "O+", "O-")
    val QUOTA_OPTIONS = listOf(
        "Non Quota",
        "Freedom Fighter",
        "Child of Freedom Fighter",
        "Grand Child of Freedom Fighter",
        "Physically Handicapped",
        "Orphan",
        "Ethnic Minority",
        "Ansar-VDP"
    )
    val EMPLOYMENT_TYPE_OPTIONS = listOf("Full Time", "Part Time", "Contractual", "Temporary", "Internship")
    val DURATION_OPTIONS = listOf("3 years", "4 years", "5 years")
    val GPA_SCALE_OPTIONS = listOf("4.00", "5.00")
    const val MIN_PASSING_YEAR = 1970
    val DHAKA_ZONE: java.time.ZoneId = java.time.ZoneId.of("Asia/Dhaka")

    /** Current Bangladesh local calendar year computed dynamically using `Asia/Dhaka`. */
    fun currentDhakaYear(clock: java.time.Clock = java.time.Clock.system(DHAKA_ZONE)): Int =
        java.time.LocalDate.now(clock.withZone(DHAKA_ZONE)).year

    /**
     * Descending passing-year options (`currentDhakaYear` down to `1970`) with NO hardcoded ceiling.
     * Preserves any legacy saved year outside the generated range without duplicates.
     */
    fun passingYearOptions(
        clock: java.time.Clock = java.time.Clock.system(DHAKA_ZONE),
        existingYear: String = ""
    ): List<String> = passingYearOptions(
        currentYear = currentDhakaYear(clock),
        existingYear = existingYear
    )

    fun passingYearOptions(
        currentYear: Int,
        existingYear: String = ""
    ): List<String> {
        val base = (currentYear downTo MIN_PASSING_YEAR).map { it.toString() }
        val trimmed = existingYear.trim()
        return if (trimmed.isNotEmpty() && trimmed.all { it.isDigit() } && trimmed !in base) {
            (base + trimmed).distinct().sortedByDescending { it.toIntOrNull() ?: 0 }
        } else {
            base
        }
    }

    val UNIVERSITIES = listOf(
        "University of Dhaka", "BUET", "KUET", "CUET", "RUET",
        "Jahangirnagar University", "Rajshahi University", "University of Chittagong",
        "Khulna University", "Shahjalal University (SUST)", "Bangladesh Agricultural University",
        "National University", "Islamic University", "Jagannath University",
        "North South University", "BRAC University", "AIUB", "Other"
    )

    fun degreeSuggestionsFor(level: QualificationLevel): List<String> = when (level) {
        QualificationLevel.SSC -> listOf("SSC", "Dakhil", "SSC (Vocational)", "O Level", "Other")
        QualificationLevel.HSC -> listOf("HSC", "Alim", "HSC (BM)", "HSC (Vocational)", "A Level", "Other")
        QualificationLevel.DIPLOMA -> listOf(
            "Diploma in Engineering", "Diploma in Civil", "Diploma in CSE",
            "Diploma in Electrical", "Diploma in Mechanical", "Diploma in Agriculture", "Other"
        )
        QualificationLevel.BACHELOR -> listOf(
            "B.Sc (Honours)", "B.Sc (Engineering)", "B.A (Honours)", "B.S.S (Honours)",
            "BBA", "B.Com / BBS", "LLB (Honours)", "MBBS", "B.Sc (Pass)", "Other"
        )
        QualificationLevel.MASTERS -> listOf(
            "M.Sc", "M.A", "M.S.S", "MBA", "M.Com / MBS", "LLM", "M.Sc (Engineering)", "Other"
        )
        QualificationLevel.PHD -> listOf("MPhil", "PhD", "Other")
        QualificationLevel.OTHER -> listOf("Short Course", "Professional Certificate", "Trade Course", "Other")
    }

    fun subjectSuggestionsFor(level: QualificationLevel): List<String> = when (level) {
        QualificationLevel.SSC, QualificationLevel.HSC -> listOf(
            "Science", "Business Studies", "Humanities", "General", "Other"
        )
        QualificationLevel.DIPLOMA -> listOf(
            "Civil Technology", "Computer Science & Technology", "Electrical Technology",
            "Mechanical Technology", "Architecture", "Electronics", "Survey", "Other"
        )
        QualificationLevel.BACHELOR, QualificationLevel.MASTERS -> listOf(
            "Computer Science & Engineering", "EEE", "Civil Engineering", "Mechanical Engineering",
            "Economics", "Accounting", "Finance", "Management", "Marketing",
            "English", "Bangla", "Mathematics", "Physics", "Chemistry",
            "Statistics", "Law", "Sociology", "Public Administration", "Agriculture", "Other"
        )
        else -> listOf("General", "Other")
    }

    fun institutionLabelFor(level: QualificationLevel): String = when (level) {
        QualificationLevel.SSC, QualificationLevel.HSC, QualificationLevel.DIPLOMA -> "Board"
        QualificationLevel.BACHELOR, QualificationLevel.MASTERS, QualificationLevel.PHD -> "University / Institution"
        QualificationLevel.OTHER -> "Institution / Authority"
    }

    fun institutionSuggestionsFor(level: QualificationLevel): List<String> = when (level) {
        QualificationLevel.SSC, QualificationLevel.HSC, QualificationLevel.DIPLOMA -> SSC_BOARDS
        else -> UNIVERSITIES
    }

    fun allowedResultTypesFor(level: QualificationLevel): List<ResultType> = when (level) {
        QualificationLevel.SSC, QualificationLevel.HSC -> listOf(ResultType.GPA, ResultType.DIVISION, ResultType.PASSED)
        QualificationLevel.DIPLOMA, QualificationLevel.BACHELOR, QualificationLevel.MASTERS ->
            listOf(ResultType.CGPA, ResultType.CLASS, ResultType.DIVISION, ResultType.PASSED)
        else -> listOf(ResultType.PASSED, ResultType.CGPA, ResultType.CLASS, ResultType.OTHER)
    }

    fun defaultScaleFor(level: QualificationLevel, resultType: ResultType): String = when (resultType) {
        ResultType.GPA -> if (level == QualificationLevel.SSC || level == QualificationLevel.HSC) "5.00" else "4.00"
        ResultType.CGPA -> "4.00"
        else -> ""
    }

    fun usesScale(resultType: ResultType): Boolean =
        resultType == ResultType.GPA || resultType == ResultType.CGPA

    fun usesDivisionOrClass(resultType: ResultType): Boolean =
        resultType == ResultType.DIVISION || resultType == ResultType.CLASS

    val DIVISION_CLASS_OPTIONS = listOf("First", "Second", "Third")
}
