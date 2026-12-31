package com.getajob.tracker.domain

/** Pure-JVM validators for optional Contact, Date, and Teletalk Photo/Signature guidance. */
object ProfileFieldValidators {
    private val BD_MOBILE_RX = Regex("""^01[3-9]\d{8}$""")
    private val EMAIL_RX = Regex("""^[^@\s]+@[^@\s]+\.[^@\s]+$""")
    private val ISO_DATE_RX = Regex("""^\d{4}-\d{2}-\d{2}$""")

    const val PHOTO_REQUIRED_WIDTH = 300
    const val PHOTO_REQUIRED_HEIGHT = 300
    const val PHOTO_MAX_BYTES = 100L * 1024L

    const val SIGNATURE_REQUIRED_WIDTH = 300
    const val SIGNATURE_REQUIRED_HEIGHT = 80
    const val SIGNATURE_MAX_BYTES = 50L * 1024L

    fun validateMobile(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return if (BD_MOBILE_RX.matches(t)) null else "Enter a valid 11-digit BD mobile (e.g. 017XXXXXXXX)."
    }

    fun validateEmail(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return if (EMAIL_RX.matches(t)) null else "Enter a valid email address."
    }

    fun validateIsoDate(raw: String, label: String = "Date"): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (!ISO_DATE_RX.matches(t)) return "$label must be YYYY-MM-DD."
        val parts = t.split("-").map { it.toIntOrNull() ?: return "$label is invalid." }
        val (y, m, d) = parts
        if (y !in 1940..2035 || m !in 1..12 || d !in 1..31) return "$label is out of valid range."
        return null
    }

    fun validateExperienceDates(startDate: String, endDate: String, currentlyWorking: Boolean): String? {
        validateIsoDate(startDate, "Start date")?.let { return it }
        if (!currentlyWorking) {
            validateIsoDate(endDate, "End date")?.let { return it }
            if (startDate.isNotBlank() && endDate.isNotBlank() && endDate < startDate) {
                return "End date cannot be earlier than start date."
            }
        }
        return null
    }
}
