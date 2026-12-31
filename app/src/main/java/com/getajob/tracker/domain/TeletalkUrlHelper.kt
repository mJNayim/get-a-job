package com.getajob.tracker.domain

import java.net.URI

/**
 * Extracts a clean host/subdomain (e.g. "biwta.teletalk.com.bd") from http://, https://,
 * and sub-path application URLs without depending on Android framework APIs.
 */
object TeletalkUrlHelper {

    fun extractSubdomainHost(applicationUrl: String?): String? {
        val trimmed = applicationUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val parsed = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val host = parsed.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return host.removePrefix("www.")
    }
}
