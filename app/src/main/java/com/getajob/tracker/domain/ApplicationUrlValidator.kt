package com.getajob.tracker.domain

import java.net.URI

sealed class ApplicationUrlResult {
    data class Valid(val normalizedUrl: String, val isTeletalkPortal: Boolean) : ApplicationUrlResult()
    data class Invalid(val reason: String) : ApplicationUrlResult()
}

/**
 * Pure-JVM validator for job-specific application URLs.
 * - Accepts only well-formed http/https URLs with a non-blank host.
 * - Rejects missing, malformed, or dangerous schemes (javascript, file, content, data, intent).
 * - Never substitutes a generic organization homepage when a specific application URL is missing.
 */
object ApplicationUrlValidator {

    private val ALLOWED_SCHEMES = setOf("https", "http")
    private val GENERIC_HOME_SUFFIXES = listOf(".gov.bd", ".org.bd", ".edu.bd")

    fun validate(rawUrl: String?): ApplicationUrlResult {
        val cleaned = rawUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ApplicationUrlResult.Invalid("No official application URL is listed for this circular.")

        if (cleaned.any { it.isWhitespace() || it.isISOControl() }) {
            return ApplicationUrlResult.Invalid("The application URL contains invalid characters.")
        }

        val uri = try {
            URI(cleaned)
        } catch (_: Exception) {
            return ApplicationUrlResult.Invalid("The application URL format is invalid.")
        }

        val scheme = uri.scheme?.lowercase()
            ?: return ApplicationUrlResult.Invalid("The application URL is missing a valid scheme.")
        if (scheme !in ALLOWED_SCHEMES) {
            return ApplicationUrlResult.Invalid("Unsupported or unsafe URL scheme: $scheme")
        }

        val host = uri.host?.trim()?.lowercase()
            ?: return ApplicationUrlResult.Invalid("The application URL is missing a valid host.")
        if (host.isEmpty() || !host.contains('.')) {
            return ApplicationUrlResult.Invalid("The application URL host is invalid.")
        }

        val isTeletalk = host == "teletalk.com.bd" || host.endsWith(".teletalk.com.bd")
        return ApplicationUrlResult.Valid(normalizedUrl = uri.toString(), isTeletalkPortal = isTeletalk)
    }

    /**
     * Distinguishes a likely job-specific application portal from a bare organization homepage.
     * Teletalk subdomains (e.g. `biwta.teletalk.com.bd`) and URLs with explicit paths count as portals.
     */
    fun isLikelyGenericHomepage(rawUrl: String?): Boolean {
        val valid = validate(rawUrl) as? ApplicationUrlResult.Valid ?: return false
        if (valid.isTeletalkPortal) return false
        val uri = runCatching { URI(valid.normalizedUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path?.trim('/').orEmpty()
        val query = uri.query.orEmpty()
        return GENERIC_HOME_SUFFIXES.any { host.endsWith(it) } && path.isEmpty() && query.isEmpty()
    }
}
