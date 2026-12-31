package com.getajob.tracker.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.OrganizationGrouper
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge

data class RecruitmentMatchOption(
    val post: JobPostEntity,
    val scorePercent: Int?,
    val matchEvidence: String,
    val isExactMatch: Boolean = false,
    val isStrongMatch: Boolean = false,
    val orgConfidencePercent: Int? = null,
    val postConfidencePercent: Int? = null,
    val hasOrgConflict: Boolean = false
)

/**
 * Single universal recruitment-matching selector shared by BOTH:
 * - SMS credential import (`SmsCredentialReviewDialog`)
 * - Document import / review (`SmartImportReviewDialog`)
 *
 * Visual contract:
 * - Organization heading appears ONCE at the parent level above Best Match.
 * - Best Match clearly identifies `Exact match` when exact normalized org + post matched,
 *   or `Best match · XX%` otherwise.
 * - Alternatives inside `More (N)` show POST NAMES ONLY for candidates in the parent
 *   organization — NEVER repeating organization name, code, description, or label per row.
 *   If alternatives include a different organization, that org name appears once as a group
 *   heading above its post-name-only rows.
 */
@Composable
fun RecruitmentMatchSelector(
    options: List<RecruitmentMatchOption>,
    selectedPostId: String?,
    onSelectPost: (String?) -> Unit,
    includeNeedsReviewOption: Boolean = false,
    needsReviewLabel: String = "Leave unassigned (Needs Review)",
    emptyHint: String? = null,
    modifier: Modifier = Modifier
) {
    var showAlternatives by remember { mutableStateOf(false) }

    val primaryOption = options.firstOrNull { it.post.postPrimaryId == selectedPostId }
        ?: options.firstOrNull { !it.hasOrgConflict }
    val primaryOrgKey = primaryOption?.let {
        OrganizationGrouper.normalizeOrgKey(it.post.shortName, it.post.orgName)
    }
    val alternativeOptions = options.filter { it.post.postPrimaryId != primaryOption?.post?.postPrimaryId }
    val sameOrgAlternatives = remember(alternativeOptions, primaryOrgKey) {
        if (primaryOrgKey == null) emptyList()
        else alternativeOptions.filter {
            OrganizationGrouper.normalizeOrgKey(it.post.shortName, it.post.orgName) == primaryOrgKey
        }
    }
    val otherOrgGroups = remember(alternativeOptions, primaryOrgKey) {
        alternativeOptions
            .filter {
                primaryOrgKey == null ||
                    OrganizationGrouper.normalizeOrgKey(it.post.shortName, it.post.orgName) != primaryOrgKey
            }
            .groupBy { OrganizationGrouper.normalizeOrgKey(it.post.shortName, it.post.orgName) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        if (options.isEmpty() && !emptyHint.isNullOrBlank()) {
            Text(
                text = emptyHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }

        if (primaryOption != null) {
            val isSelected = selectedPostId == primaryOption.post.postPrimaryId
            val orgHeading = formatOrgHeading(primaryOption.post)

            Text(
                text = orgHeading,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelectPost(primaryOption.post.postPrimaryId) },
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(
                    width = if (isSelected) 1.1.dp else 0.75.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.xs + 2.dp, vertical = Spacing.xs),
                    verticalAlignment = Alignment.Top
                ) {
                    RadioButton(
                        selected = isSelected,
                        onClick = { onSelectPost(primaryOption.post.postPrimaryId) },
                        modifier = Modifier.size(32.dp)
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp, top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val badgeLabel = when {
                            primaryOption.hasOrgConflict -> "Org mismatch"
                            primaryOption.isExactMatch -> "Exact match"
                            primaryOption.isStrongMatch && primaryOption.scorePercent != null ->
                                "Strong match · ${primaryOption.scorePercent}%"
                            primaryOption.isStrongMatch -> "Strong match"
                            primaryOption.scorePercent != null -> "Best match · ${primaryOption.scorePercent}%"
                            else -> "Selected"
                        }
                        StatusBadge(
                            label = badgeLabel,
                            containerColor = if (primaryOption.hasOrgConflict) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            contentColor = if (primaryOption.hasOrgConflict) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        )
                        Text(
                            text = primaryOption.post.postTitle,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (primaryOption.matchEvidence.isNotBlank()) {
                            Text(
                                text = primaryOption.matchEvidence,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (includeNeedsReviewOption) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelectPost(null) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = selectedPostId == null,
                    onClick = { onSelectPost(null) },
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    text = needsReviewLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }

        if (alternativeOptions.isNotEmpty()) {
            val allConflicts = primaryOption == null && alternativeOptions.all { it.hasOrgConflict }
            TextButton(
                onClick = { showAlternatives = !showAlternatives },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp)
            ) {
                Text(
                    text = when {
                        showAlternatives -> "Hide alternatives"
                        allConflicts -> "Different organizations (${alternativeOptions.size})"
                        else -> "More (${alternativeOptions.size})"
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (allConflicts) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            }
            AnimatedVisibility(visible = showAlternatives) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // Same-org alternatives: POST NAMES ONLY (parent org heading is already shown once above).
                    sameOrgAlternatives.forEach { option ->
                        AlternativePostRow(
                            option = option,
                            selected = selectedPostId == option.post.postPrimaryId,
                            onSelect = { onSelectPost(option.post.postPrimaryId) }
                        )
                    }

                    // Different-org alternatives (rare): show each secondary org heading ONCE above its post-only rows.
                    otherOrgGroups.forEach { (_, groupOptions) ->
                        val groupHeading = groupOptions.firstOrNull()?.post?.let(::formatOrgHeading)
                        if (!groupHeading.isNullOrBlank()) {
                            Text(
                                text = groupHeading,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 2.dp)
                            )
                        }
                        groupOptions.forEach { option ->
                            AlternativePostRow(
                                option = option,
                                selected = selectedPostId == option.post.postPrimaryId,
                                onSelect = { onSelectPost(option.post.postPrimaryId) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlternativePostRow(
    option: RecruitmentMatchOption,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
            modifier = Modifier.size(32.dp)
        )
        Text(
            text = option.post.postTitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp)
        )
        val trailingScore = when {
            option.hasOrgConflict -> "Org mismatch"
            option.isExactMatch -> "Exact"
            option.scorePercent != null -> "${option.scorePercent}%"
            else -> null
        }
        if (trailingScore != null) {
            Text(
                text = trailingScore,
                style = MaterialTheme.typography.labelSmall,
                color = if (option.hasOrgConflict) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(start = 6.dp, end = 4.dp)
            )
        }
    }
}

private fun formatOrgHeading(post: JobPostEntity): String =
    post.shortName
        ?.trim()
        ?.takeIf { it.isNotBlank() && !it.equals(post.orgName.trim(), ignoreCase = true) }
        ?.let { "$it · ${post.orgName.trim()}" }
        ?: post.orgName.trim()
