package com.getajob.tracker.domain

enum class ApplicationsTab {
    SAVED,
    ACTIVE
}

/**
 * Pure filtering helper for the Applications screen.
 * Pass F keeps exactly two top-level tabs:
 * - SAVED: saved opportunities not yet applied.
 * - ACTIVE: ongoing applications (APPLIED, legacy FEE_PENDING, ADMIT_CARD, WRITTEN, VIVA).
 * Completed (RESULT) and ARCHIVED records are NEVER mixed into Active.
 */
object PipelineFilterHelper {

    fun <T> filterByTab(
        items: List<T>,
        statusOf: (T) -> ApplicationStatus,
        tab: ApplicationsTab
    ): List<T> = items.filter { item ->
        val s = statusOf(item).normalizedForUi()
        when (tab) {
            ApplicationsTab.SAVED -> s == ApplicationStatus.SAVED
            ApplicationsTab.ACTIVE -> s in ACTIVE_STATUSES
        }
    }

    /**
     * Composable tab + search query filter for the Applications screen (Pass I.4.2).
     * Never modifies stored records and preserves existing order when query is blank.
     */
    fun <T> filterByTabAndQuery(
        items: List<T>,
        statusOf: (T) -> ApplicationStatus,
        tab: ApplicationsTab,
        query: String,
        searchTextOf: (T) -> String
    ): List<T> {
        val tabFiltered = filterByTab(items, statusOf, tab)
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return tabFiltered
        val tokens = needle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return tabFiltered.filter { item ->
            val hay = buildString {
                append(searchTextOf(item))
                append(' ')
                append(statusOf(item).normalizedForUi().name.replace('_', ' '))
            }.lowercase()
            tokens.all { token -> hay.contains(token) }
        }
    }

    /** Legacy overload retained for backward test compatibility. */
    fun <T> filter(
        items: List<T>,
        statusOf: (T) -> ApplicationStatus,
        selectedStage: ApplicationStatus?,
        showArchived: Boolean
    ): List<T> {
        return items.filter { item ->
            val status = statusOf(item).normalizedForUi()
            when {
                showArchived -> status == ApplicationStatus.ARCHIVED
                selectedStage != null -> status == selectedStage.normalizedForUi() && status != ApplicationStatus.ARCHIVED
                else -> status != ApplicationStatus.ARCHIVED && status != ApplicationStatus.DISCOVERED
            }
        }
    }

    val ACTIVE_STATUSES: Set<ApplicationStatus> = setOf(
        ApplicationStatus.APPLIED,
        ApplicationStatus.ADMIT_CARD,
        ApplicationStatus.WRITTEN,
        ApplicationStatus.VIVA
    )
}
