package com.getajob.tracker.domain

/**
 * Pure-JVM policy and state helpers for My Profile collapsible sections, chronological
 * education-level ordering/headings, and non-destructive legacy qualification field extraction.
 */
enum class ProfileSectionKey(val title: String) {
    PERSONAL("Personal Information"),
    CONTACT("Contact Information"),
    ADDRESSES("Addresses"),
    EDUCATION("Educational Qualifications"),
    EXPERIENCE("Work Experience"),
    PHOTO_SIGNATURE("Photo & Signature")
}

data class QualificationDisplayFields(
    val roll: String,
    val registration: String,
    val notes: String
)

object ProfileFieldPolicy {

    private val LEGACY_ROLL_RX = Regex("""\bRoll:\s*([^,]+)""", RegexOption.IGNORE_CASE)
    private val LEGACY_REG_RX = Regex("""\bReg:\s*([^,]+)""", RegexOption.IGNORE_CASE)

    /** Toggles one section independently without collapsing other expanded sections. */
    fun toggleSection(expanded: Set<ProfileSectionKey>, target: ProfileSectionKey): Set<ProfileSectionKey> =
        if (target in expanded) expanded - target else expanded + target

    /**
     * Chronological Bangladesh education-level progression order (`SSC` -> `HSC` -> `Diploma` ->
     * `Bachelor's / Honours` -> `Master's` -> `PhD / MPhil` -> `Other / Professional`).
     */
    fun qualificationProgressionOrder(level: QualificationLevel): Int = when (level) {
        QualificationLevel.SSC -> 1
        QualificationLevel.HSC -> 2
        QualificationLevel.DIPLOMA -> 3
        QualificationLevel.BACHELOR -> 4
        QualificationLevel.MASTERS -> 5
        QualificationLevel.PHD -> 6
        QualificationLevel.OTHER -> 7
    }

    /** Returns qualifications sorted chronologically by education level (then passing year/degree/id). */
    fun sortQualificationsChronologically(
        qualifications: List<EducationQualification>
    ): List<EducationQualification> = qualifications.sortedWith(
        compareBy<EducationQualification>(
            { qualificationProgressionOrder(it.level) },
            { it.passingYear.trim().toIntOrNull() ?: Int.MAX_VALUE },
            { it.degreeName.trim().lowercase() },
            { it.id }
        )
    )

    /**
     * Builds an education-level heading for a qualification (never generic `Qualification 1/2/3`).
     * When multiple records share the same [QualificationLevel], distinguishes each record using
     * its degree name, subject, passing year, board/university, or short ID suffix.
     */
    fun qualificationHeading(
        qualification: EducationQualification,
        allSorted: List<EducationQualification>
    ): String {
        val levelLabel = qualification.level.label
        val siblings = allSorted.filter { it.level == qualification.level }
        if (siblings.size <= 1) return levelLabel

        val candidateParts = listOf(
            qualification.degreeName.trim().takeIf { it.isNotEmpty() && !it.equals(levelLabel, ignoreCase = true) },
            qualification.subject.trim().takeIf { it.isNotEmpty() },
            qualification.passingYear.trim().takeIf { it.isNotEmpty() },
            qualification.boardOrUniversity.trim().takeIf { it.isNotEmpty() }
        ).filterNotNull()

        val siblingByFirstPart = if (candidateParts.isNotEmpty()) {
            val first = candidateParts.first()
            if (siblings.count { sib ->
                    sib.degreeName.trim().equals(first, ignoreCase = true)
                } <= 1
            ) first else candidateParts.take(2).joinToString(" · ")
        } else {
            null
        }

        val fallbackSuffix = qualification.id.takeLast(6).uppercase()
        val distinguisher = siblingByFirstPart?.takeIf { part ->
            siblings.count { sib ->
                val sibFirst = listOf(
                    sib.degreeName.trim().takeIf { it.isNotEmpty() && !it.equals(levelLabel, ignoreCase = true) },
                    sib.subject.trim().takeIf { it.isNotEmpty() },
                    sib.passingYear.trim().takeIf { it.isNotEmpty() },
                    sib.boardOrUniversity.trim().takeIf { it.isNotEmpty() }
                ).filterNotNull()
                val sibLabel = if (sibFirst.isNotEmpty()) {
                    val f = sibFirst.first()
                    if (siblings.count { it.degreeName.trim().equals(f, ignoreCase = true) } <= 1) f
                    else sibFirst.take(2).joinToString(" · ")
                } else ""
                sibLabel.equals(part, ignoreCase = true)
            } <= 1
        } ?: listOfNotNull(siblingByFirstPart, fallbackSuffix).joinToString(" · ")

        return "$levelLabel — $distinguisher"
    }

    /**
     * Extracts Roll / Registration from legacy `details` strings (e.g. `"Roll: 123456, Reg: 654321"`)
     * strictly for display/copy without mutating persisted profile records.
     */
    fun resolveQualificationDisplayFields(qual: EducationQualification): QualificationDisplayFields {
        val rawDetails = qual.details.trim()
        var roll = qual.roll.trim()
        var reg = qual.registration.trim()
        var remaining = rawDetails
        if (roll.isEmpty() && rawDetails.isNotEmpty()) {
            LEGACY_ROLL_RX.find(rawDetails)?.let { m ->
                roll = m.groupValues[1].trim()
                remaining = remaining.replace(m.value, "")
            }
        }
        if (reg.isEmpty() && rawDetails.isNotEmpty()) {
            LEGACY_REG_RX.find(rawDetails)?.let { m ->
                reg = m.groupValues[1].trim()
                remaining = remaining.replace(m.value, "")
            }
        }
        val cleanNotes = remaining
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ")
        return QualificationDisplayFields(
            roll = roll,
            registration = reg,
            notes = cleanNotes
        )
    }
}
