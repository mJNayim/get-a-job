package com.getajob.tracker.data.remote

object AlljobsMediaHelper {
    const val MEDIA_BASE_URL = "https://alljobs.teletalk.com.bd/media/"

    fun resolveUrl(relativePath: String?): String? {
        val cleaned = relativePath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleaned.startsWith("https://", ignoreCase = true) ||
            cleaned.startsWith("http://", ignoreCase = true)
        ) {
            return cleaned
        }
        return MEDIA_BASE_URL + cleaned.trimStart('/')
    }
}
