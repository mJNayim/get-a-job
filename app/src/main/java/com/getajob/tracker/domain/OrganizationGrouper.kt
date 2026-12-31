package com.getajob.tracker.domain

import java.util.Locale

data class OrgGroup<T>(
    val orgKey: String,
    val displayName: String,
    val posts: List<T>,
    val newestPublishedAt: Long?,
    val newestFirstSeenAt: Long,
    val isMarked: Boolean
) {
    val postCount: Int get() = posts.size
}

/**
 * Normalizes and groups job posts into expandable organization folders (Pass H).
 *
 * Guarantees:
 * - Harmless formatting differences (leading/trailing spaces, multiple spaces, casing,
 *   trailing punctuation) collapse into one folder without merging distinct orgs.
 * - Blank or missing organization names fall back safely to `"Other Organizations"`.
 * - Organizations sort by the publication date of their newest matching post, newest first.
 * - Posts inside each organization sort newest first.
 * - Marking is strictly local-only metadata passed in from DataStore; it never deletes,
 *   archives, or mutates post records.
 */
object OrganizationGrouper {

    const val FALLBACK_ORG_NAME = "Other Organizations"
    private const val FALLBACK_ORG_KEY = "__other_organizations__"
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun normalizeOrgKey(shortName: String?, orgName: String?): String {
        val raw = shortName?.trim()?.takeIf { it.isNotEmpty() }
            ?: orgName?.trim()?.takeIf { it.isNotEmpty() }
            ?: return FALLBACK_ORG_KEY
        val normalized = raw
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '.', ',', ';', ':', '-', '–', '—')
            .lowercase(Locale.ENGLISH)
        return normalized.ifEmpty { FALLBACK_ORG_KEY }
    }

    fun displayOrgName(shortName: String?, orgName: String?): String {
        val raw = shortName?.trim()?.takeIf { it.isNotEmpty() }
            ?: orgName?.trim()?.takeIf { it.isNotEmpty() }
            ?: return FALLBACK_ORG_NAME
        return raw
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .ifEmpty { FALLBACK_ORG_NAME }
    }

    fun <T> group(
        posts: List<T>,
        shortNameOf: (T) -> String?,
        orgNameOf: (T) -> String?,
        publishedAtOf: (T) -> Long?,
        firstSeenAtOf: (T) -> Long,
        postIdOf: (T) -> String,
        markedOrgKeys: Set<String> = emptySet()
    ): List<OrgGroup<T>> {
        if (posts.isEmpty()) return emptyList()

        val postComparator = compareByDescending<T> { publishedAtOf(it) ?: Long.MIN_VALUE }
            .thenByDescending { firstSeenAtOf(it) }
            .thenByDescending { postIdOf(it) }

        val buckets = LinkedHashMap<String, MutableList<T>>()
        val labels = LinkedHashMap<String, String>()

        for (post in posts) {
            val key = normalizeOrgKey(shortNameOf(post), orgNameOf(post))
            buckets.getOrPut(key) { mutableListOf() }.add(post)
            val candidateLabel = displayOrgName(shortNameOf(post), orgNameOf(post))
            val existingLabel = labels[key]
            if (existingLabel == null || (existingLabel == FALLBACK_ORG_NAME && candidateLabel != FALLBACK_ORG_NAME)) {
                labels[key] = candidateLabel
            }
        }

        return buckets.entries.map { (key, groupPosts) ->
            val sortedPosts = groupPosts.sortedWith(postComparator)
            val newestPub = sortedPosts.mapNotNull(publishedAtOf).maxOrNull()
            val newestSeen = sortedPosts.maxOfOrNull(firstSeenAtOf) ?: 0L
            OrgGroup(
                orgKey = key,
                displayName = labels[key] ?: FALLBACK_ORG_NAME,
                posts = sortedPosts,
                newestPublishedAt = newestPub,
                newestFirstSeenAt = newestSeen,
                isMarked = key in markedOrgKeys
            )
        }.sortedWith(
            compareByDescending<OrgGroup<T>> { it.newestPublishedAt ?: Long.MIN_VALUE }
                .thenByDescending { it.newestFirstSeenAt }
                .thenBy { it.displayName.lowercase(Locale.ENGLISH) }
        )
    }
}
