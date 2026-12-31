package com.getajob.tracker.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure-JVM helpers for My Profile native input controls:
 * - Date picker ISO <-> UTC millis conversion and readable display formatting (no extra library)
 * - Date-of-birth & expiry boundary validation
 * - Bangla-script-only filtering preserving conjunct joiners, spaces, punctuation, and cursor offset
 */
object ProfileInputHelpers {

    private val DISPLAY_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)

    const val MIN_DOB_YEAR = 1940
    const val MIN_EXPIRY_YEAR = 1940
    const val MAX_EXPIRY_YEAR = 2050

    /** Converts stored `YYYY-MM-DD` string into UTC epoch millis expected by Material 3 `DatePicker`. */
    fun isoToUtcMillis(iso: String): Long? {
        val parsed = runCatching { LocalDate.parse(iso.trim()) }.getOrNull() ?: return null
        return parsed.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    /** Converts Material 3 `DatePicker` UTC epoch millis back into canonical `YYYY-MM-DD`. */
    fun utcMillisToIso(utcMillis: Long): String =
        Instant.ofEpochMilli(utcMillis).atZone(ZoneOffset.UTC).toLocalDate().toString()

    /** Formats canonical `YYYY-MM-DD` for readable display (e.g., `21 Aug 1999`), or returns raw text if blank/legacy. */
    fun formatDisplayDate(iso: String): String {
        val trimmed = iso.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { LocalDate.parse(trimmed) }.getOrNull() ?: return trimmed
        return parsed.format(DISPLAY_DATE_FMT)
    }

    /** Validates Date of Birth strictly: valid ISO date in `1940..today` (Asia/Dhaka; never future). */
    fun validateDateOfBirth(raw: String, today: LocalDate = LocalDate.now(EducationOptions.DHAKA_ZONE)): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val parsed = runCatching { LocalDate.parse(t) }.getOrNull()
            ?: return "Date of birth must be YYYY-MM-DD."
        if (parsed.year < MIN_DOB_YEAR) return "Date of birth year must be $MIN_DOB_YEAR or later."
        if (parsed.isAfter(today)) return "Date of birth cannot be in the future."
        return null
    }

    /** Validates optional document expiry dates (Passport / Driving License) in `1940..2050`. */
    fun validateExpiryDate(raw: String, label: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val parsed = runCatching { LocalDate.parse(t) }.getOrNull()
            ?: return "$label must be YYYY-MM-DD."
        if (parsed.year !in MIN_EXPIRY_YEAR..MAX_EXPIRY_YEAR) {
            return "$label year must be between $MIN_EXPIRY_YEAR and $MAX_EXPIRY_YEAR."
        }
        return null
    }

    /** Validates a selectable DatePicker UTC timestamp for non-future fields (DOB, Start Date). */
    fun isSelectablePastOrToday(utcMillis: Long, today: LocalDate = LocalDate.now(), minYear: Int = MIN_DOB_YEAR): Boolean {
        val date = Instant.ofEpochMilli(utcMillis).atZone(ZoneOffset.UTC).toLocalDate()
        return date.year >= minYear && !date.isAfter(today)
    }

    /** Validates a selectable DatePicker UTC timestamp for expiry dates. */
    fun isSelectableExpiry(utcMillis: Long, minYear: Int = MIN_EXPIRY_YEAR, maxYear: Int = MAX_EXPIRY_YEAR): Boolean {
        val date = Instant.ofEpochMilli(utcMillis).atZone(ZoneOffset.UTC).toLocalDate()
        return date.year in minYear..maxYear
    }

    /**
     * Permits ONLY:
     * - Bangla Unicode block (`U+0980`..`U+09FF`)
     * - Devanagari/Bengali danda punctuation (`U+0964` `।`, `U+0965` `॥`)
     * - Zero-width non-joiner / joiner (`U+200C`, `U+200D`) for Bangla conjuncts
     * - Normal space (`' '`) and safe name punctuation (`.`, `,`, `-`, `'`, `(`, `)`)
     *
     * Strictly rejects Latin letters (`A-Z`, `a-z`), ASCII digits (`0-9`), and unrelated scripts.
     */
    fun isAllowedBanglaChar(ch: Char): Boolean = when {
        ch in '\u0980'..'\u09FF' -> true
        ch == '\u0964' || ch == '\u0965' -> true // danda / double danda
        ch == '\u200C' || ch == '\u200D' -> true // ZWNJ / ZWJ for Bangla conjuncts
        ch == ' ' -> true
        ch == '.' || ch == ',' || ch == '-' || ch == '\'' || ch == '(' || ch == ')' -> true
        else -> false
    }

    /** Filters [raw] down to allowed Bangla-script characters without altering valid sequences. */
    fun filterBanglaInput(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (isAllowedBanglaChar(ch)) sb.append(ch)
        }
        return sb.toString()
    }

    data class FilteredText(
        val text: String,
        val cursorOffset: Int,
        val rejectedAny: Boolean
    )

    /**
     * Filters [raw] while shifting [cursorOffset] precisely by the count of rejected characters
     * strictly preceding the cursor, so editing existing Bangla text never jumps the caret.
     */
    fun filterBanglaWithCursor(raw: String, cursorOffset: Int): FilteredText {
        val clampedCursor = cursorOffset.coerceIn(0, raw.length)
        val sb = StringBuilder(raw.length)
        var newCursor = 0
        var rejected = false
        for (i in raw.indices) {
            val ch = raw[i]
            if (isAllowedBanglaChar(ch)) {
                sb.append(ch)
                if (i < clampedCursor) newCursor++
            } else {
                rejected = true
            }
        }
        return FilteredText(
            text = sb.toString(),
            cursorOffset = newCursor.coerceIn(0, sb.length),
            rejectedAny = rejected
        )
    }
}
