package com.getajob.tracker.ui.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.local.ScanLogEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.PostReconciliationReport
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.EmptyStateBlock
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.util.AppLanguage
import com.getajob.tracker.ui.util.LocaleFormatters

internal fun formatReconciliationSummary(rep: PostReconciliationReport): String = buildString {
    append("Live: ${rep.availableLive} · Expired: ${rep.expired} · Saved: ${rep.retainedForHistory}")
    if (rep.dismissed > 0) append(" · Hidden: ${rep.dismissed}")
}

internal fun formatReconciliationAccessibilityLabel(rep: PostReconciliationReport): String = buildString {
    append("Stored Record Reconciliation. ${rep.totalStored} stored. ")
    append("Live ${rep.availableLive}, Expired ${rep.expired}, Saved ${rep.retainedForHistory}")
    if (rep.dismissed > 0) append(", Hidden ${rep.dismissed}")
    if (rep.duplicatesDetected > 0) append(", Duplicates skipped ${rep.duplicatesDetected}")
    append(".")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanHistoryScreen(
    jobRepository: JobRepository,
    reconciliation: PostReconciliationReport? = null,
    @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN,
    onBack: () -> Unit
) {
    val logs by jobRepository.observeRecentScanLogs()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.history_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        if (logs.isEmpty()) {
            EmptyStateBlock(
                iconRes = R.drawable.ic_history,
                title = stringResource(R.string.history_empty_title),
                description = stringResource(R.string.history_empty_desc),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                reconciliation?.let { rep ->
                    item(key = "reconciliation_summary") {
                        val summaryText = formatReconciliationSummary(rep)
                        val summaryA11y = formatReconciliationAccessibilityLabel(rep)
                        AppCard {
                            Column(
                                modifier = Modifier.semantics(mergeDescendants = true) {
                                    contentDescription = summaryA11y
                                },
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Stored Record Reconciliation",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    StatusBadge(
                                        label = "${rep.totalStored} stored",
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Text(
                                    text = summaryText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (rep.duplicatesDetected > 0) {
                                    Text(
                                        text = "Duplicates skipped: ${rep.duplicatesDetected}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                            }
                        }
                    }
                }
                items(logs, key = { it.id }) { log ->
                    ScanLogRowCard(log = log)
                }
            }
        }
    }
}

@Composable
private fun ScanLogRowCard(log: ScanLogEntity) {
    val ok = log.status == JobRepository.STATUS_SUCCESS
    val statusLabel = stringResource(
        when (log.status) {
            JobRepository.STATUS_SUCCESS -> R.string.history_status_success
            JobRepository.STATUS_NETWORK_ERROR -> R.string.history_status_network_error
            JobRepository.STATUS_PARSE_ERROR -> R.string.history_status_parse_error
            else -> R.string.history_status_network_error
        }
    )
    AppCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = LocaleFormatters.formatFullDateTime(log.ranAt),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            StatusBadge(
                label = statusLabel,
                containerColor = if (ok) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
                contentColor = if (ok) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onErrorContainer
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.lg)) {
            Text(
                text = stringResource(R.string.history_fetched, log.totalPostsFetched),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = pluralStringResource(R.plurals.history_new_qualifying_plural, log.qualifyingNewPosts, log.qualifyingNewPosts),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (!log.errorMessage.isNullOrBlank()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = log.errorMessage,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
