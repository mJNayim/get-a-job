package com.getajob.tracker.ui.pipeline

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.RecruitmentDeletionOutcome
import com.getajob.tracker.data.remote.RecruitmentDeletionService
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.ui.components.RecruitmentDeleteConfirmDialog
import com.getajob.tracker.worker.PendingUploadCache
import com.getajob.tracker.worker.RecruitmentDeletionWorker
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.ApplicationsTab
import com.getajob.tracker.domain.PipelineFilterHelper
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.components.AppSecondaryActionButton
import com.getajob.tracker.ui.components.CompactSearchBar
import com.getajob.tracker.ui.components.JobPostCard
import com.getajob.tracker.ui.theme.ApplicationStatusBadge
import com.getajob.tracker.ui.theme.EmptyStateBlock
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.util.AppLanguage
import com.getajob.tracker.ui.util.ExternalLinks
import com.getajob.tracker.ui.util.LocaleFormatters
import com.getajob.tracker.ui.util.OpenUrlResult
import kotlinx.coroutines.launch

/**
 * Pass F Applications workspace:
 * - Strictly TWO top-level filters: Saved and Active (excludes Completed/Archived from Active).
 * - Compact card layout matching Home: status badge above, Save above Apply, Apply aligned with Published row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PipelineScreen(
    jobRepository: JobRepository,
    settingsRepository: SettingsRepository? = null,
    sharedCircularStore: SharedCircularStore? = null,
    circularRuleCache: CircularRuleCache? = null,
    pendingUploadCache: PendingUploadCache? = null,
    recruitmentDeletionService: RecruitmentDeletionService? = null,
    ruleReports: Map<String, CircularRuleDetectionReport> = emptyMap(),
    @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN,
    listState: LazyListState,
    selectedTab: ApplicationsTab = ApplicationsTab.SAVED,
    onSelectTab: (ApplicationsTab) -> Unit = {},
    onOpenDetail: (String) -> Unit,
    onOpenCircularPdf: (JobPostEntity, driveFileId: String?, localPath: String?, initialPage: Int?) -> Unit = { _, _, _, _ -> },
    onShowMessage: (String) -> Unit = {}
) {
    val allPipelinePosts by jobRepository.observePipelinePosts()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val pendingDeletions by jobRepository.observeActivePendingDeletions()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val savedCredIds by jobRepository.observeSavedCredentialPostIds()
        .collectAsStateWithLifecycle(initialValue = emptySet())
    val allDocs by jobRepository.observeAllDocuments()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val docCounts = remember(allDocs) {
        allDocs.groupingBy { it.postPrimaryId }.eachCount()
    }
    val circularDocsByPost = remember(allDocs) {
        allDocs.filter { it.stage == DocumentStage.CIRCULAR }
            .associateBy { it.postPrimaryId }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var searchQuery by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<JobPostEntity?>(null) }
    var isDeleting by remember { mutableStateOf(false) }

    val savedCount = remember(allPipelinePosts) {
        PipelineFilterHelper.filterByTab(allPipelinePosts, { it.status }, ApplicationsTab.SAVED).size
    }
    val activeCount = remember(allPipelinePosts) {
        PipelineFilterHelper.filterByTab(allPipelinePosts, { it.status }, ApplicationsTab.ACTIVE).size
    }
    val displayedPosts = remember(allPipelinePosts, selectedTab, searchQuery) {
        PipelineFilterHelper.filterByTabAndQuery(
            items = allPipelinePosts,
            statusOf = { it.status },
            tab = selectedTab,
            query = searchQuery,
            searchTextOf = { post ->
                listOfNotNull(
                    post.orgName,
                    post.shortName,
                    post.postTitle,
                    post.postTitleBn,
                    post.circularId,
                    post.notes
                ).joinToString(" ")
            }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.apps_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            CompactSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "Search applications, org, post, status…",
                modifier = Modifier.padding(horizontal = Spacing.md + 2.dp, vertical = Spacing.xs)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md + 2.dp, vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                FilterChip(
                    selected = selectedTab == ApplicationsTab.SAVED,
                    onClick = { onSelectTab(ApplicationsTab.SAVED) },
                    label = { Text("${stringResource(R.string.status_saved)} ($savedCount)") },
                    colors = pipelineChipColors(),
                    modifier = Modifier.weight(1f).height(36.dp)
                )
                FilterChip(
                    selected = selectedTab == ApplicationsTab.ACTIVE,
                    onClick = { onSelectTab(ApplicationsTab.ACTIVE) },
                    label = { Text("${stringResource(R.string.apps_filter_all)} ($activeCount)") },
                    colors = pipelineChipColors(),
                    modifier = Modifier.weight(1f).height(36.dp)
                )
            }

            if (pendingDeletions.isNotEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md + 2.dp, vertical = Spacing.xs),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.sm, vertical = Spacing.xs + 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${com.getajob.tracker.domain.BackupTextFormatter.pluralize(pendingDeletions.size, "deletion")} pending cloud cleanup",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = pendingDeletions.first().lastError ?: "Waiting for Google Drive connection to permanently remove folder.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(
                            onClick = {
                                pendingDeletions.forEach { entry ->
                                    RecruitmentDeletionWorker.enqueue(
                                        context = context,
                                        postPrimaryId = entry.postPrimaryId,
                                        requiresNetwork = !entry.driveFolderId.isNullOrBlank() || entry.remainingDriveFileIdsJson != "[]"
                                    )
                                }
                                onShowMessage("Retrying pending Google Drive ${if (pendingDeletions.size == 1) "deletion" else "deletions"}.")
                            }
                        ) {
                            Text("Retry", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }

            if (displayedPosts.isEmpty()) {
                val (title, desc) = if (searchQuery.isNotBlank()) {
                    "No matching applications" to "Try a different organization, post title, or clear search."
                } else {
                    when (selectedTab) {
                        ApplicationsTab.SAVED -> stringResource(R.string.apps_empty_saved_title) to stringResource(R.string.apps_empty_saved_desc)
                        ApplicationsTab.ACTIVE -> stringResource(R.string.apps_empty_active_title) to stringResource(R.string.apps_empty_active_desc)
                    }
                }
                EmptyStateBlock(
                    iconRes = if (searchQuery.isNotBlank()) R.drawable.ic_search else R.drawable.ic_track,
                    title = title,
                    description = desc,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = Spacing.md + 2.dp,
                        end = Spacing.md + 2.dp,
                        top = Spacing.xs,
                        bottom = 96.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    val nowMillis = System.currentTimeMillis()
                    items(displayedPosts, key = { it.postPrimaryId }) { post ->
                        val circDoc = circularDocsByPost[post.postPrimaryId]
                        val hasCircularAvailable = !post.circularPdfUrl.isNullOrBlank() ||
                            !circDoc?.driveFileId.isNullOrBlank() ||
                            !circDoc?.localTempPath.isNullOrBlank()
                        val postRuleReport = ruleReports[post.postPrimaryId]
                        JobPostCard(
                            post = post,
                            ruleReport = postRuleReport,
                            nowMillis = nowMillis,
                            isManualReview = post.parsedVacancy == null || post.deadlineAt == null,
                            hasCredential = post.postPrimaryId in savedCredIds,
                            docCount = docCounts[post.postPrimaryId] ?: 0,
                            onOpenDetail = { onOpenDetail(post.postPrimaryId) },
                            onToggleSave = {
                                scope.launch { jobRepository.toggleSave(post) }
                            },
                            onOpenPdf = if (hasCircularAvailable) {
                                {
                                    onOpenCircularPdf(
                                        post,
                                        circDoc?.driveFileId,
                                        circDoc?.localTempPath,
                                        null
                                    )
                                }
                            } else null,
                            onViewRestriction = if (hasCircularAvailable && postRuleReport?.primaryMultiAppWarning != null) {
                                {
                                    onOpenCircularPdf(
                                        post,
                                        circDoc?.driveFileId,
                                        circDoc?.localTempPath,
                                        postRuleReport.primaryMultiAppWarning?.pageNumber
                                    )
                                }
                            } else null,
                            onRemoveApplication = { deleteTarget = post },
                            onApply = {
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
    }

    deleteTarget?.let { target ->
        val isAppliedStage = target.status != ApplicationStatus.SAVED
        val targetDocCount = docCounts[target.postPrimaryId] ?: 0
        val hasCred = target.postPrimaryId in savedCredIds
        RecruitmentDeleteConfirmDialog(
            postTitle = target.postTitle,
            docCount = targetDocCount,
            hasCredential = hasCred,
            isAppliedOrTracked = isAppliedStage,
            isDeleting = isDeleting,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    isDeleting = true
                    try {
                        if (isAppliedStage) {
                            val svc = recruitmentDeletionService ?: if (settingsRepository != null) {
                                RecruitmentDeletionService(
                                    jobRepository = jobRepository,
                                    settingsRepository = settingsRepository,
                                    sharedCircularStore = sharedCircularStore,
                                    circularRuleCache = circularRuleCache,
                                    deleteTempFile = { path ->
                                        pendingUploadCache?.deleteFile(path)
                                            ?: (!path.isNullOrBlank() && java.io.File(path).delete())
                                    }
                                )
                            } else null
                            when (svc?.deleteRecruitment(context, target.postPrimaryId)) {
                                is RecruitmentDeletionOutcome.CompletedLocally ->
                                    onShowMessage("Recruitment, documents, and credentials deleted.")
                                is RecruitmentDeletionOutcome.PendingCloudDeletion ->
                                    onShowMessage("Deleting recruitment and Google Drive folder…")
                                is RecruitmentDeletionOutcome.AlreadyInProgress ->
                                    onShowMessage("Deletion already in progress.")
                                is RecruitmentDeletionOutcome.NotFound, null ->
                                    onShowMessage("Recruitment was already removed.")
                            }
                        } else {
                            jobRepository.removeApplicationEntry(target.postPrimaryId)
                            onShowMessage("Removed from Saved.")
                        }
                    } finally {
                        isDeleting = false
                    }
                }
            }
        )
    }
}

@Composable
private fun pipelineChipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant
)
