package com.getajob.tracker.ui.feed

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.FeedFilterHelper
import com.getajob.tracker.domain.MultiAppPolicy
import com.getajob.tracker.domain.OrgGroup
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.components.CompactSearchBar
import com.getajob.tracker.ui.components.JobPostCard
import com.getajob.tracker.ui.theme.ApplicationStatusBadge
import com.getajob.tracker.ui.theme.EmptyStateBlock
import com.getajob.tracker.ui.theme.SectionHeader
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.util.ExternalLinks
import com.getajob.tracker.ui.util.LocaleFormatters
import com.getajob.tracker.ui.util.OpenUrlResult

private const val DAY_MILLIS = 24L * 60L * 60L * 1000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    viewModel: FeedViewModel,
    listState: LazyListState,
    onOpenDetail: (String) -> Unit,
    onOpenCircularPdf: (JobPostEntity) -> Unit,
    onOpenSavedApplications: () -> Unit,
    onOpenScanHistory: () -> Unit,
    onShowMessage: (String) -> Unit = {}
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val nowMillis = System.currentTimeMillis()
    var showVacancyMenu by remember { mutableStateOf(false) }
    var showCustomThresholdDialog by remember { mutableStateOf(false) }
    var showNotifExplanationDialog by remember { mutableStateOf(false) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    fun checkNotifPermission(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    var hasNotifPermission by remember { mutableStateOf(checkNotifPermission()) }
    val notifPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted || checkNotifPermission()
        if (hasNotifPermission) {
            viewModel.clearNotificationReminderDismissal()
        } else if (!granted) {
            val activity = context as? android.app.Activity
            val canAskAgain = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                activity?.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS) == true
            if (!canAskAgain) {
                val settingsIntent = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
                runCatching { context.startActivity(settingsIntent) }
            }
        }
    }

    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val grantedNow = checkNotifPermission()
                hasNotifPermission = grantedNow
                if (grantedNow && state.notifBannerDismissed) {
                    viewModel.clearNotificationReminderDismissal()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(hasNotifPermission, state.notifBannerDismissed) {
        if (hasNotifPermission && state.notifBannerDismissed) {
            viewModel.clearNotificationReminderDismissal()
        }
    }
    val showPermissionBanner = !hasNotifPermission && !state.notifBannerDismissed

    // Scroll-triggered predictive preload for next 1-2 likely circulars (Wi-Fi only).
    val lastVisibleIdx = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
    LaunchedEffect(lastVisibleIdx) {
        if (lastVisibleIdx > 2) {
            viewModel.preloadOnScroll(lastVisibleIdx - 1)
        }
    }

    PullToRefreshBox(
        isRefreshing = state.isScanning,
        onRefresh = viewModel::scanNow,
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Spacing.md + 2.dp,
                end = Spacing.md + 2.dp,
                top = Spacing.sm,
                bottom = 96.dp // Clearance for bottom-right clockwise Refresh FAB.
            ),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            // 0. Compact permission reminder (48dp slim row, shown only when notification permission is missing & not dismissed)
            if (showPermissionBanner) {
                item(key = "permission_reminder") {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(start = Spacing.sm + 2.dp, end = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_notifications),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.perm_reminder_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { showNotifExplanationDialog = true },
                                contentPadding = PaddingValues(horizontal = Spacing.xs + 2.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.perm_reminder_enable),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                            IconButton(
                                onClick = viewModel::dismissNotificationReminder,
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.perm_reminder_dismiss_cd),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 1. Get a Job section WITH New Today & Saved directly underneath + truthful available count!
            item(key = "header_and_metrics") {
                HomeSectionHeaderCard(
                    state = state,
                    onOpenHistory = onOpenScanHistory,
                    onTapNewToday = viewModel::toggleNewToday,
                    onTapSaved = onOpenSavedApplications
                )
            }

            // 2. Search + compact right-anchored filter row
            item(key = "search_and_filters") {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
                    CompactSearchBar(
                        query = state.filterState.searchQuery,
                        onQueryChange = viewModel::updateSearchQuery,
                        placeholder = stringResource(R.string.home_search_hint)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = state.filterState.unseenOnly,
                            onClick = viewModel::toggleUnseen,
                            label = {
                                Text(
                                    text = stringResource(R.string.home_filter_unseen),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1
                                )
                            },
                            colors = chipColors(),
                            modifier = Modifier.height(34.dp)
                        )
                        FilterChip(
                            selected = state.filterState.expiringOnly,
                            onClick = viewModel::toggleExpiring,
                            label = {
                                Text(
                                    text = stringResource(R.string.home_filter_expiring_short),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1
                                )
                            },
                            colors = chipColors(),
                            modifier = Modifier.height(34.dp)
                        )

                        Box(contentAlignment = Alignment.CenterEnd) {
                            val activeMin = state.filterState.minVacancy
                            val isActive = !state.newTodayOnly && activeMin != null
                            Surface(
                                onClick = { showVacancyMenu = true },
                                shape = MaterialTheme.shapes.small,
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                },
                                border = BorderStroke(
                                    0.75.dp,
                                    if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                    else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = Spacing.sm + 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${state.filterState.activeVacancyLabel} ▾",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (isActive) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1
                                    )
                                }
                            }

                            DropdownMenu(
                                expanded = showVacancyMenu,
                                onDismissRequest = { showVacancyMenu = false },
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                val currentMin = state.filterState.minVacancy
                                FeedFilterHelper.VACANCY_PRESETS.forEach { preset ->
                                    val selected = !state.newTodayOnly && currentMin == preset && !state.filterState.manualCheckOnly
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = "$preset+",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                            )
                                        },
                                        trailingIcon = if (selected) {
                                            {
                                                Icon(
                                                    painterResource(R.drawable.ic_check_circle),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            showVacancyMenu = false
                                            viewModel.setMinVacancyThreshold(preset)
                                        }
                                    )
                                }
                                val isCustom = !state.newTodayOnly && currentMin != null && currentMin !in FeedFilterHelper.VACANCY_PRESETS
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (isCustom) "${stringResource(R.string.action_custom)} ($currentMin+)"
                                            else stringResource(R.string.action_custom),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isCustom) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isCustom) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                        )
                                    },
                                    trailingIcon = if (isCustom) {
                                        {
                                            Icon(
                                                painterResource(R.drawable.ic_check_circle),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        showVacancyMenu = false
                                        showCustomThresholdDialog = true
                                    }
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                val isAll = !state.newTodayOnly && currentMin == null && !state.filterState.manualCheckOnly
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(R.string.home_filter_all_vacancies),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isAll) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isAll) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    },
                                    onClick = {
                                        showVacancyMenu = false
                                        viewModel.clearMinVacancyFilter()
                                    }
                                )
                            }
                        }
                    }

                    if (state.newTodayOnly || state.filterState.eligibleOnly || state.filterState.manualCheckOnly) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val label = when {
                                state.newTodayOnly -> stringResource(R.string.home_metric_new_today)
                                state.filterState.eligibleOnly -> stringResource(R.string.home_filter_eligible)
                                else -> stringResource(R.string.home_filter_manual)
                            }
                            FilterChip(
                                selected = true,
                                onClick = viewModel::clearSecondaryToggles,
                                label = { Text("$label  ×", style = MaterialTheme.typography.labelSmall) },
                                colors = chipColors(),
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SectionHeader(
                            title = if (state.newTodayOnly) {
                                stringResource(R.string.home_metric_new_today)
                            } else {
                                stringResource(R.string.home_opportunities_title)
                            },
                            modifier = Modifier.weight(1f),
                            trailingAction = {
                                val countLabel = when {
                                    state.newTodayOnly -> "${state.displayedCount} today"
                                    state.isScanning && state.sourceAvailableCount == null -> "Loading…"
                                    state.availableDenominator > 0 ->
                                        "${state.filteredCount} of ${state.availableDenominator} available"
                                    else -> "${state.displayedCount} posts"
                                }
                                StatusBadge(
                                    label = countLabel,
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        )
                        if (state.filterState.unseenOnly && state.posts.isNotEmpty()) {
                            TextButton(
                                onClick = viewModel::markAllSeen,
                                contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(stringResource(R.string.action_mark_seen), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // 3. Organization-based expandable folders
            if (state.orgGroups.isEmpty()) {
                item(key = "empty_home") {
                    EmptyStateBlock(
                        iconRes = R.drawable.ic_refresh,
                        title = stringResource(
                            when {
                                state.newTodayOnly -> R.string.home_empty_new_today_title
                                state.totalStoredPosts > 0 -> R.string.home_empty_filtered_title
                                else -> R.string.home_empty_title
                            }
                        ),
                        description = stringResource(
                            when {
                                state.newTodayOnly -> R.string.home_empty_new_today_desc
                                state.totalStoredPosts > 0 -> R.string.home_empty_filtered_desc
                                else -> R.string.home_empty_desc
                            }
                        )
                    )
                }
            } else {
                items(state.orgGroups, key = { "org_${it.orgKey}" }) { group ->
                    val expanded = group.orgKey in state.expandedOrgKeys
                    OrganizationFolderCard(
                        group = group,
                        totalInOrg = state.orgTotalCounts[group.orgKey] ?: group.postCount,
                        expanded = expanded,
                        ruleReports = state.ruleReportsByPostId,
                        nowMillis = nowMillis,
                        onToggleExpand = { viewModel.toggleOrgExpanded(group.orgKey) },
                        onToggleMark = { viewModel.toggleOrgMarked(group.orgKey) },
                        onOpenDetail = { post ->
                            viewModel.onPostOpened(post)
                            onOpenDetail(post.postPrimaryId)
                        },
                        onToggleSave = viewModel::toggleSave,
                        onOpenPdf = onOpenCircularPdf,
                        onApply = { post ->
                            when (val res = ExternalLinks.openApplicationUrl(context, post.applicationUrl)) {
                                OpenUrlResult.Opened -> Unit
                                is OpenUrlResult.Invalid -> onShowMessage(res.reason)
                                OpenUrlResult.NoBrowserAvailable -> onShowMessage(
                                    context.getString(R.string.import_no_browser)
                                )
                            }
                        }
                    )
                }
            }
        }
    }

    if (showNotifExplanationDialog) {
        AlertDialog(
            onDismissRequest = { showNotifExplanationDialog = false },
            title = { Text(stringResource(R.string.perm_reminder_dialog_title)) },
            text = {
                Text(
                    text = stringResource(R.string.perm_reminder_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNotifExplanationDialog = false
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                            notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            val settingsIntent = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                            }
                            runCatching { context.startActivity(settingsIntent) }
                        }
                    }
                ) {
                    Text(stringResource(R.string.perm_reminder_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNotifExplanationDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showCustomThresholdDialog) {
        CustomThresholdDialog(
            current = state.filterState.minVacancy ?: state.minVacancyThreshold,
            onDismiss = { showCustomThresholdDialog = false },
            onConfirm = { value ->
                viewModel.setMinVacancyThreshold(value)
                showCustomThresholdDialog = false
            }
        )
    }
}

@Composable
private fun OrganizationFolderCard(
    group: OrgGroup<JobPostEntity>,
    totalInOrg: Int = group.postCount,
    expanded: Boolean,
    ruleReports: Map<String, CircularRuleDetectionReport>,
    nowMillis: Long,
    onToggleExpand: () -> Unit,
    onToggleMark: () -> Unit,
    onOpenDetail: (JobPostEntity) -> Unit,
    onToggleSave: (JobPostEntity) -> Unit,
    onOpenPdf: (JobPostEntity) -> Unit,
    onApply: (JobPostEntity) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = 0.75.dp,
            color = if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column {
            // Folder Header Row
            Surface(
                onClick = onToggleExpand,
                color = if (expanded) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.md, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painterResource(R.drawable.ic_folder),
                        contentDescription = null,
                        tint = if (group.isMarked) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = group.displayName,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                textDecoration = if (group.isMarked) TextDecoration.LineThrough else TextDecoration.None
                            ),
                            color = if (group.isMarked) {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = buildString {
                            if (totalInOrg > group.postCount) {
                                append("${group.postCount} of $totalInOrg posts")
                            } else {
                                append(if (group.postCount == 1) "1 post" else "${group.postCount} posts")
                            }
                            group.newestPublishedAt?.let {
                                append(" · ")
                                append(LocaleFormatters.formatDate(it))
                            }
                        }
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // Separate local-only Mark button with comfortable spacing from Collapse chevron (Pass I.4 Section 7.1).
                    val markCd = if (group.isMarked) "Unmark ${group.displayName}" else "Mark ${group.displayName}"
                    IconButton(
                        onClick = onToggleMark,
                        modifier = Modifier
                            .size(40.dp)
                            .semantics { contentDescription = markCd }
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = if (group.isMarked) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            },
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Spacer(Modifier.width(Spacing.sm + 2.dp))
                    Icon(
                        painterResource(R.drawable.ic_expand_more),
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(22.dp)
                            .rotate(if (expanded) 180f else 0f)
                    )
                    Spacer(Modifier.width(Spacing.sm))
                }
            }

            // Expanded inline post cards (restored comfortable Pass G card proportions!)
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    group.posts.forEach { post ->
                        JobPostCard(
                            post = post,
                            ruleReport = ruleReports[post.postPrimaryId],
                            nowMillis = nowMillis,
                            isManualReview = post.parsedVacancy == null || post.deadlineAt == null,
                            showUnreadDot = true,
                            onOpenDetail = { onOpenDetail(post) },
                            onToggleSave = { onToggleSave(post) },
                            onOpenPdf = { onOpenPdf(post) },
                            onApply = { onApply(post) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant
)

@Composable
private fun OverviewCard(
    label: String,
    value: String,
    selected: Boolean,
    isError: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = when {
            selected -> MaterialTheme.colorScheme.secondaryContainer
            isError -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        border = BorderStroke(
            0.75.dp,
            when {
                selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                else -> MaterialTheme.colorScheme.outlineVariant
            }
        ),
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = when {
                    isError -> MaterialTheme.colorScheme.error
                    selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

@Composable
private fun HomeSectionHeaderCard(
    state: HomeUiState,
    onOpenHistory: () -> Unit,
    onTapNewToday: () -> Unit,
    onTapSaved: () -> Unit
) {
    val gradient = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            MaterialTheme.colorScheme.surfaceContainer
        )
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .background(gradient)
                .padding(horizontal = Spacing.md, vertical = Spacing.sm + 2.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        state.isScanning -> MaterialTheme.colorScheme.primary
                                        state.lastScanFailed -> MaterialTheme.colorScheme.error
                                        state.latestScanLog != null -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.outline
                                    }
                                )
                        )
                        if (state.availableDenominator > 0) {
                            StatusBadge(
                                label = "${state.availableDenominator} available",
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    val log = state.latestScanLog
                    val scanLine = when {
                        log == null -> stringResource(R.string.home_last_scan_none)
                        state.lastScanFailed -> stringResource(
                            R.string.home_last_scan_error,
                            log.status,
                            LocaleFormatters.formatDateTime(log.ranAt)
                        )
                        else -> "Synced ${LocaleFormatters.formatDateTime(log.ranAt)}"
                    }
                    Text(
                        text = scanLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.lastScanFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onOpenHistory, modifier = Modifier.size(34.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_history),
                        contentDescription = stringResource(R.string.history_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                OverviewCard(
                    label = stringResource(R.string.home_metric_new_today),
                    value = if (state.lastScanFailed && state.newTodayCount == 0) "—" else "${state.newTodayCount}",
                    selected = state.newTodayOnly,
                    isError = state.lastScanFailed && state.newTodayCount == 0,
                    modifier = Modifier.weight(1f),
                    onClick = onTapNewToday
                )
                OverviewCard(
                    label = stringResource(R.string.home_metric_saved),
                    value = "${state.savedCount}",
                    selected = false,
                    isError = false,
                    modifier = Modifier.weight(1f),
                    onClick = onTapSaved
                )
            }
        }
    }
}

@Composable
private fun CustomThresholdDialog(
    current: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var draft by remember { mutableStateOf(current.toString()) }
    val parsed = FeedFilterHelper.parseCustomMinVacancy(draft)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_custom_min_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.filter { ch -> ch.isDigit() }.take(4) },
                    placeholder = { Text(stringResource(R.string.home_custom_min_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = draft.isNotEmpty() && parsed == null,
                    modifier = Modifier.fillMaxWidth()
                )
                if (draft.isNotEmpty() && parsed == null) {
                    Text(
                        text = stringResource(R.string.home_filter_custom_error),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { parsed?.let(onConfirm) },
                enabled = parsed != null
            ) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
