package com.getajob.tracker.domain

/**
 * Parses individual post vacancy text supporting Bangla (০–৯) and ASCII (0–9) digits.
 * Never throws on unparseable or blank values; returns null when the vacancy is not specific
 * or cannot be parsed cleanly (routed to the "Manual Check" filter bucket).
 */
object VacancyParser {

    private val FIRST_INTEGER_REGEX = Regex("""\d+""")

    fun normalizeBanglaDigits(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch in '\u09E6'..'\u09EF') {
                sb.append(('0'.code + (ch.code - '\u09E6'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun parse(rawVacancyText: String?, vacancyNotSpecific: Boolean = false): Int? {
        if (vacancyNotSpecific) return null
        val trimmed = rawVacancyText?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val normalized = normalizeBanglaDigits(trimmed)
        val match = FIRST_INTEGER_REGEX.find(normalized) ?: return null
        return match.value.toIntOrNull()?.takeIf { it > 0 }
    }
}
