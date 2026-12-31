package com.getajob.tracker.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.getajob.tracker.R
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.MultiAppPolicy
import com.getajob.tracker.ui.theme.ApplicationStatusBadge
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.util.LocaleFormatters

private const val CARD_DAY_MILLIS = 86_400_000L

/**
 * Universal job-post card shared by **Jobs** (`FeedScreen`) and **Applications** (`PipelineScreen`).
 *
 * Derived directly from the preferred Jobs card layout (`surfaceContainerLow`, `0.75.dp` border,
 * `shortName` + status top row, vacancy pill right, title + bn title + org left, icon-only
 * Save + optional PDF right, deadline pill + published date left, `Apply` primary button right).
 * Optional application-specific extras (remove button, exam date, saved login, doc count) slot in
 * seamlessly without creating a second divergent card design.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JobPostCard(
    post: JobPostEntity,
    nowMillis: Long,
    onOpenDetail: () -> Unit,
    onToggleSave: () -> Unit,
    onApply: () -> Unit,
    ruleReport: CircularRuleDetectionReport? = null,
    isManualReview: Boolean = false,
    onOpenPdf: (() -> Unit)? = null,
    onViewRestriction: (() -> Unit)? = null,
    onRemoveApplication: (() -> Unit)? = null,
    hasCredential: Boolean = false,
    docCount: Int = 0,
    showUnreadDot: Boolean = false,
    modifier: Modifier = Modifier
) {
    val normalizedStatus = post.status.normalizedForUi()
    val isSaved = normalizedStatus == ApplicationStatus.SAVED
    val canToggleSave = normalizedStatus == ApplicationStatus.DISCOVERED || normalizedStatus == ApplicationStatus.SAVED
    val isPostApplication = !canToggleSave
    val isExpired = post.deadlineAt != null && post.deadlineAt < nowMillis
    val daysLeft = post.deadlineAt?.let { ((it - nowMillis).coerceAtLeast(0L) / CARD_DAY_MILLIS).toInt() }
    val endsToday = post.deadlineAt != null && !isExpired && (post.deadlineAt - nowMillis) <= CARD_DAY_MILLIS
    val isRedUrgent = post.deadlineAt != null && !isExpired && daysLeft != null && daysLeft <= 3
    val isAmberUrgent = post.deadlineAt != null && !isExpired && daysLeft != null && daysLeft in 4..7

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
        onClick = onOpenDetail
    ) {
        Column(
            modifier = Modifier.padding(
                start = Spacing.md,
                end = Spacing.md,
                top = Spacing.sm + 2.dp,
                bottom = Spacing.sm + 2.dp
            )
        ) {
            // Top metadata row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = post.shortName ?: post.orgName,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (showUnreadDot && post.seenAt == null && normalizedStatus == ApplicationStatus.DISCOVERED) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                    if (normalizedStatus != ApplicationStatus.DISCOVERED) {
                        ApplicationStatusBadge(status = normalizedStatus)
                    }
                }
                Spacer(Modifier.width(Spacing.xs))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val vacancyLabel = post.parsedVacancy?.let {
                        pluralStringResource(R.plurals.vacancy_posts_count, it, it)
                    } ?: stringResource(R.string.home_vacancy_manual)
                    StatusBadge(
                        label = vacancyLabel,
                        containerColor = if (isManualReview) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        contentColor = if (isManualReview) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        }
                    )
                    if (onRemoveApplication != null) {
                        IconButton(
                            onClick = onRemoveApplication,
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_delete),
                                contentDescription = "Remove from Applications",
                                tint = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = post.postTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!post.postTitleBn.isNullOrBlank()) {
                        Text(
                            text = post.postTitleBn,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = post.orgName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(Spacing.sm))
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (canToggleSave) {
                        IconButton(
                            onClick = onToggleSave,
                            modifier = Modifier
                                .size(32.dp)
                                .semantics { contentDescription = if (isSaved) "Remove from Saved" else "Save job" }
                        ) {
                            Icon(
                                painterResource(if (isSaved) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_outline),
                                contentDescription = null,
                                tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                    if (onOpenPdf != null) {
                        IconButton(
                            onClick = onOpenPdf,
                            modifier = Modifier
                                .size(32.dp)
                                .semantics { contentDescription = "Open circular PDF" }
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_description),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }

            if (ruleReport?.multiAppPolicy == MultiAppPolicy.PROHIBITED) {
                Spacer(Modifier.height(4.dp))
                val rulePage = ruleReport.primaryMultiAppWarning?.pageNumber
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    onClick = { onViewRestriction?.invoke() ?: onOpenPdf?.invoke() },
                    enabled = onViewRestriction != null || onOpenPdf != null
                ) {
                    Text(
                        text = if (rulePage != null) {
                            "${CircularRuleDetectionReport.TARGET_SENTENCE} (p.$rulePage)"
                        } else {
                            CircularRuleDetectionReport.TARGET_SENTENCE
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            Spacer(Modifier.height(Spacing.xs + 2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val deadlineText = when {
                        post.deadlineAt == null -> stringResource(R.string.home_deadline_missing)
                        isExpired -> stringResource(R.string.home_expired_badge)
                        endsToday -> stringResource(R.string.home_ends_today)
                        daysLeft != null && daysLeft <= 3 -> "Deadline · ${daysLeft}d left"
                        else -> stringResource(R.string.home_deadline_label, LocaleFormatters.formatDate(post.deadlineAt))
                    }
                    val (deadlineBg, deadlineFg) = when {
                        isExpired || isRedUrgent -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
                        isAmberUrgent || post.deadlineAt == null -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f) to MaterialTheme.colorScheme.onSecondaryContainer
                    }
                    StatusBadge(label = deadlineText, containerColor = deadlineBg, contentColor = deadlineFg)
                    post.examDateAt?.let { exam ->
                        Text(
                            text = stringResource(R.string.apps_exam_label, LocaleFormatters.formatDateTime(exam)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (hasCredential || docCount > 0) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (hasCredential) {
                                StatusBadge(
                                    label = stringResource(R.string.apps_cred_saved),
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            if (docCount > 0) {
                                StatusBadge(
                                    label = pluralStringResource(R.plurals.apps_docs_plural, docCount, docCount),
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Text(
                        text = post.publishedAt?.let {
                            stringResource(R.string.home_published_label, LocaleFormatters.formatDate(it))
                        } ?: stringResource(R.string.home_published_missing),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }

                Spacer(Modifier.width(Spacing.sm))

                when {
                    isExpired -> AppSecondaryActionButton(
                        text = "Closed",
                        enabled = false,
                        onClick = {},
                        modifier = Modifier.width(104.dp)
                    )
                    isPostApplication -> AppSecondaryActionButton(
                        text = "Portal",
                        iconRes = R.drawable.ic_open_browser,
                        onClick = onApply,
                        modifier = Modifier.width(104.dp)
                    )
                    else -> AppPrimaryActionButton(
                        text = stringResource(R.string.action_apply),
                        iconRes = R.drawable.ic_open_browser,
                        onClick = onApply,
                        modifier = Modifier.width(104.dp)
                    )
                }
            }
        }
    }
}
