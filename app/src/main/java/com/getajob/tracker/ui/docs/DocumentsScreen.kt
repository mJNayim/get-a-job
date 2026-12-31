package com.getajob.tracker.ui.docs

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.doc.ExtractionStatus
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.ExtractionPrioritizer
import com.getajob.tracker.domain.FieldConfidenceTier
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.domain.UniversalDocumentSearchHelper
import com.getajob.tracker.ui.components.AppGhostActionButton
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.components.AppSecondaryActionButton
import com.getajob.tracker.ui.components.CompactSearchBar
import com.getajob.tracker.ui.components.ExtractionDetailItem
import com.getajob.tracker.ui.components.ExtractionResultCard
import com.getajob.tracker.ui.components.RecruitmentDeleteConfirmDialog
import com.getajob.tracker.ui.components.RecruitmentMatchOption
import com.getajob.tracker.ui.components.RecruitmentMatchSelector
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.EmptyStateBlock
import com.getajob.tracker.ui.theme.SectionHeader
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.theme.labelRes
import com.getajob.tracker.ui.util.ClipboardHelper
import com.getajob.tracker.ui.util.ExternalLinks
import com.getajob.tracker.ui.util.LocaleFormatters

/**
 * Pass F Documents workspace:
 * - Red Delete icon button per post group + safe confirmation dialog (device vs device & Drive).
 * - Clean filename presentation (no duplicate type heading above `Admit_Card.pdf` / `Applicant_Copy.pdf`).
 * - Smart Import Review + explicit 16222 SMS Password confirmation dialog (passwords readable, no FLAG_SECURE).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentsScreen(
    viewModel: DocumentsViewModel,
    onOpenDetail: (String) -> Unit,
    onOpenMyProfile: () -> Unit,
    onOpenDriveAccount: () -> Unit = {},
    onOpenPdfViewer: (DriveDocumentEntity) -> Unit = {},
    onOpenLocalPdf: (title: String, postPrimaryId: String, localPath: String) -> Unit = { _, _, _ -> }
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var assignTargetDoc by remember { mutableStateOf<InboxDocumentEntity?>(null) }
    var deleteRecruitmentTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleteInboxTarget by remember { mutableStateOf<InboxDocumentEntity?>(null) }
    var confirmMeteredUploadDoc by remember { mutableStateOf<DriveDocumentEntity?>(null) }
    var confirmMeteredInboxDoc by remember { mutableStateOf<InboxDocumentEntity?>(null) }
    var showImportFabMenu by remember { mutableStateOf(false) }
    var showManualPasteSmsDialog by remember { mutableStateOf(false) }
    var manualPasteInitialError by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.startSmartImport(context, uri)
        }
    }

    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    val credsByPost = remember(state.savedCredentials) {
        state.savedCredentials.associateBy { it.postPrimaryId }
    }
    val docsByPost = remember(state.allDocuments) {
        state.allDocuments.groupBy { it.postPrimaryId }
    }
    // Single universal Documents grouping: Organization -> Post -> (files + User ID and Password artifact).
    // No standalone "Saved Credentials" section!
    val universalOrgGroups = remember(docsByPost, credsByPost, state.jobsById, state.searchQuery) {
        val allPostIds = (docsByPost.keys + credsByPost.keys).toSet()
        val matchingPostIds = allPostIds.filter { postId ->
            if (state.searchQuery.isBlank()) return@filter true
            val job = state.jobsById[postId]
            val docs = docsByPost[postId].orEmpty()
            val hasCred = postId in credsByPost
            val docMatch = docs.any { doc ->
                UniversalDocumentSearchHelper.matches(
                    query = state.searchQuery,
                    orgName = job?.orgName,
                    shortName = job?.shortName,
                    postTitle = job?.postTitle,
                    docTypeLabel = doc.stage.folderDisplayName,
                    fileName = doc.fileName
                )
            }
            val credMatch = hasCred && UniversalDocumentSearchHelper.matches(
                query = state.searchQuery,
                orgName = job?.orgName,
                shortName = job?.shortName,
                postTitle = job?.postTitle,
                docTypeLabel = "User ID and Password",
                fileName = "User ID and Password"
            )
            docMatch || credMatch
        }
        matchingPostIds
            .groupBy { postId ->
                val post = state.jobsById[postId]
                post?.shortName ?: post?.orgName ?: "Other Organizations"
            }
            .entries
            .sortedBy { it.key }
    }
    val filteredInboxDocs = remember(state.inboxDocuments, state.searchQuery) {
        if (state.searchQuery.isBlank()) state.inboxDocuments
        else state.inboxDocuments.filter { doc ->
            UniversalDocumentSearchHelper.matches(
                query = state.searchQuery,
                orgName = doc.detectedOrg,
                shortName = null,
                postTitle = doc.detectedPost,
                docTypeLabel = doc.stage.folderDisplayName,
                fileName = doc.fileName,
                extraMetadata = doc.extractedSummary
            )
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.docs_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                actions = {
                    TextButton(onClick = onOpenMyProfile) {
                        Icon(painterResource(R.drawable.ic_person), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.profile_title))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            Box {
                FloatingActionButton(
                    onClick = { showImportFabMenu = !showImportFabMenu },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 4.dp)
                ) {
                    Icon(
                        painterResource(if (showImportFabMenu) R.drawable.ic_close else R.drawable.ic_plus),
                        contentDescription = "Import document or paste SMS"
                    )
                }
                DropdownMenu(
                    expanded = showImportFabMenu,
                    onDismissRequest = { showImportFabMenu = false },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_add_doc), contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        text = { Text("Import Document") },
                        onClick = {
                            showImportFabMenu = false
                            picker.launch(arrayOf("application/pdf", "image/*"))
                        }
                    )
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_sms), contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        text = { Text("Paste SMS") },
                        onClick = {
                            showImportFabMenu = false
                            // Restored ONE-TAP workflow: explicit tap reads clipboard immediately &
                            // extracts automatically into PendingSmsReview (Confirm & Upload)!
                            // Opens focused recovery dialog ONLY when clipboard is empty/invalid/fails.
                            val clipRes = ClipboardHelper.readTextResult(context)
                            when (clipRes) {
                                is com.getajob.tracker.ui.util.ClipboardReadResult.Success -> {
                                    val (autoParsed, recovery) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.parseOrRecover(clipRes.text)
                                    if (autoParsed != null) {
                                        viewModel.startSharedSmsImport(clipRes.text)
                                    } else {
                                        manualPasteInitialError = recovery?.message
                                        showManualPasteSmsDialog = true
                                    }
                                }
                                else -> {
                                    val (_, msg) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.applyClipboardResult("", clipRes)
                                    manualPasteInitialError = msg
                                    showManualPasteSmsDialog = true
                                }
                            }
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = Spacing.md + 2.dp,
                end = Spacing.md + 2.dp,
                top = Spacing.xs,
                bottom = 96.dp
            ),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            item(key = "docs_search") {
                CompactSearchBar(
                    query = state.searchQuery,
                    onQueryChange = viewModel::updateSearchQuery,
                    placeholder = "Search documents, org, post, type…"
                )
            }

            if (state.pendingDeletions.isNotEmpty()) {
                val firstPending = state.pendingDeletions.first()
                val pendingCount = state.pendingDeletions.size
                val isDisconnected = !state.driveConnected
                val isActivelyDeleting = !isDisconnected && firstPending.lastError == "Removing cloud folder…"
                item(key = "pending_deletions_banner") {
                    AppCard {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (isActivelyDeleting) {
                                    androidx.compose.material3.CircularProgressIndicator(
                                        modifier = Modifier
                                            .padding(end = Spacing.sm)
                                            .size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (isActivelyDeleting) {
                                            stringResource(R.string.pending_deletion_removing)
                                        } else {
                                            androidx.compose.ui.res.pluralStringResource(
                                                R.plurals.pending_deletions_title,
                                                pendingCount,
                                                pendingCount
                                            )
                                        },
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (isActivelyDeleting) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
                                    )
                                    if (!isActivelyDeleting) {
                                        Text(
                                            text = if (isDisconnected) {
                                                stringResource(R.string.pending_deletion_drive_disconnected_msg)
                                            } else {
                                                firstPending.lastError ?: stringResource(R.string.pending_deletion_waiting)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (!isActivelyDeleting && !isDisconnected) {
                                    val needsRestoredConfirm = state.pendingDeletions.any {
                                        it.status == com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_RESTORED_REVIEW
                                    }
                                    var showConfirmRestored by remember { mutableStateOf(false) }
                                    TextButton(
                                        onClick = {
                                            if (needsRestoredConfirm) {
                                                showConfirmRestored = true
                                            } else {
                                                state.pendingDeletions.forEach { entry ->
                                                    viewModel.retryPendingDeletion(context, entry)
                                                }
                                            }
                                        }
                                    ) {
                                        Text(
                                            if (needsRestoredConfirm) "Confirm" else stringResource(R.string.action_retry),
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    if (showConfirmRestored) {
                                        AlertDialog(
                                            onDismissRequest = { showConfirmRestored = false },
                                            title = { Text("Resume restored Drive deletions?") },
                                            text = {
                                                Text(
                                                    "These pending deletion records were restored from a backup. Confirm only if you want to permanently delete their Google Drive folders."
                                                )
                                            },
                                            confirmButton = {
                                                TextButton(
                                                    onClick = {
                                                        showConfirmRestored = false
                                                        state.pendingDeletions.forEach { entry ->
                                                            viewModel.retryPendingDeletion(
                                                                context,
                                                                entry,
                                                                userConfirmedReview = true
                                                            )
                                                        }
                                                    }
                                                ) { Text("Delete from Drive", color = MaterialTheme.colorScheme.error) }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = { showConfirmRestored = false }) {
                                                    Text(stringResource(R.string.action_cancel))
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                            if (isDisconnected) {
                                AppPrimaryActionButton(
                                    text = stringResource(R.string.drive_connect_account),
                                    onClick = onOpenDriveAccount,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }

            if (state.isAnalyzingImport) {
                item(key = "analyzing_banner") {
                    AppCard {
                        Text(
                            text = state.analyzingStepLabel ?: stringResource(R.string.import_analyzing),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(Spacing.xs))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            if (filteredInboxDocs.isNotEmpty()) {
                item(key = "review_header") {
                    SectionHeader(title = "${stringResource(R.string.docs_inbox_title)} (${filteredInboxDocs.size})")
                }
                items(filteredInboxDocs, key = { "review_${it.id}" }) { doc ->
                    val inboxFailure = state.uploadFailures[com.getajob.tracker.data.doc.UploadFailureStore.inboxKey(doc.id)]
                    val inboxNeedsReconnect = doc.uploadState == UploadState.FAILED &&
                        com.getajob.tracker.data.doc.UploadErrorClassifier.shouldShowReconnectAction(inboxFailure, state.driveConnected)
                    AppCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "${stringResource(doc.uploadState.labelRes())} · ${LocaleFormatters.formatBytes(doc.sizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (doc.uploadState == UploadState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (doc.uploadState == UploadState.FAILED) {
                                    val reasonText = when {
                                        inboxFailure != null -> inboxFailure.message
                                        !state.driveConnected -> stringResource(R.string.drive_disconnected_upload_msg)
                                        else -> null
                                    }
                                    if (!reasonText.isNullOrBlank()) {
                                        Text(
                                            text = reasonText,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                                doc.extractedSummary?.let {
                                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            IconButton(onClick = { deleteInboxTarget = doc }) {
                                Icon(
                                    painterResource(R.drawable.ic_delete),
                                    contentDescription = stringResource(R.string.action_delete),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        Spacer(Modifier.height(Spacing.xs))
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = { assignTargetDoc = doc }) {
                                Text(stringResource(R.string.docs_inbox_assign))
                            }
                            val inboxCanOpen = (doc.uploadState == UploadState.UPLOADED && !doc.webViewLink.isNullOrBlank()) ||
                                !doc.localTempPath.isNullOrBlank()
                            if (inboxCanOpen) {
                                TextButton(
                                    onClick = {
                                        if (!doc.localTempPath.isNullOrBlank() && doc.mimeType == "application/pdf") {
                                            onOpenLocalPdf(doc.fileName, "", doc.localTempPath)
                                        } else {
                                            ExternalLinks.openUrl(context, doc.webViewLink)
                                        }
                                    }
                                ) {
                                    Text(stringResource(R.string.action_open))
                                }
                            }
                            if (doc.uploadState == UploadState.FAILED) {
                                if (inboxNeedsReconnect) {
                                    TextButton(onClick = onOpenDriveAccount) {
                                        Text(stringResource(R.string.drive_connect_account))
                                    }
                                } else if (state.driveConnected && (inboxFailure == null || inboxFailure.category.isRetryableWhenConnected)) {
                                    TextButton(onClick = {
                                        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
                                        if (net.isConnected && net.isMetered) {
                                            confirmMeteredInboxDoc = doc
                                        } else {
                                            viewModel.retryInboxUpload(context, doc)
                                        }
                                    }) {
                                        Text(stringResource(R.string.action_retry))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!state.isLoaded) {
                item(key = "docs_loading") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = Spacing.md)
                    )
                }
            } else if (universalOrgGroups.isEmpty() && filteredInboxDocs.isEmpty()) {
                item(key = "docs_empty") {
                    EmptyStateBlock(
                        iconRes = if (state.searchQuery.isNotBlank()) R.drawable.ic_search else R.drawable.ic_folder,
                        title = if (state.searchQuery.isNotBlank()) "No matching documents" else stringResource(R.string.docs_empty_title),
                        description = if (state.searchQuery.isNotBlank()) {
                            "Try a different organization, post, document type, or clear search."
                        } else {
                            stringResource(R.string.docs_empty_desc)
                        }
                    )
                }
            } else {
                universalOrgGroups.forEach { (orgLabel, postIds) ->
                    item(key = "org_header_$orgLabel") {
                        SectionHeader(title = orgLabel)
                    }
                    postIds.forEach { postId ->
                        val job = state.jobsById[postId]
                        val docs = docsByPost[postId].orEmpty()
                        val cred = credsByPost[postId]
                        val audit = state.associationAudits[postId]
                        val postLabel = job?.postTitle ?: "Application $postId"
                        item(key = "job_folder_${orgLabel}_$postId") {
                            AppCard(onClick = { onOpenDetail(postId) }) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = postLabel,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (docs.isNotEmpty() || cred != null) {
                                        IconButton(
                                            onClick = { deleteRecruitmentTarget = postId to postLabel },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_delete),
                                                contentDescription = "Delete recruitment $postLabel",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(Modifier.height(Spacing.xs))
                                // Clean single-line filename entries (no duplicate type headings above filenames!)
                                docs.sortedBy { it.sequenceNumber }.forEachIndexed { idx, doc ->
                                    val docFailure = state.uploadFailures[com.getajob.tracker.data.doc.UploadFailureStore.jobKey(doc.id)]
                                    val docNeedsReconnect = doc.uploadState == UploadState.FAILED &&
                                        com.getajob.tracker.data.doc.UploadErrorClassifier.shouldShowReconnectAction(docFailure, state.driveConnected)
                                    val docCanOpen = (doc.uploadState == UploadState.UPLOADED &&
                                        (!doc.driveFileId.isNullOrBlank() || !doc.webViewLink.isNullOrBlank())) ||
                                        !doc.localTempPath.isNullOrBlank()
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 3.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = doc.fileName,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = "${stringResource(doc.uploadState.labelRes())} · ${LocaleFormatters.formatBytes(doc.sizeBytes)}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = when (doc.uploadState) {
                                                        UploadState.UPLOADED -> MaterialTheme.colorScheme.primary
                                                        UploadState.FAILED -> MaterialTheme.colorScheme.error
                                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                                    }
                                                )
                                            }
                                            if (docCanOpen) {
                                                TextButton(
                                                    onClick = {
                                                        if (!doc.localTempPath.isNullOrBlank() && doc.mimeType == "application/pdf") {
                                                            onOpenLocalPdf(doc.fileName, postId, doc.localTempPath)
                                                        } else if (doc.mimeType == "application/pdf" && !doc.driveFileId.isNullOrBlank()) {
                                                            onOpenPdfViewer(doc)
                                                        } else {
                                                            ExternalLinks.openUrl(context, doc.webViewLink)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                                ) {
                                                    Text(stringResource(R.string.action_open))
                                                }
                                            } else if (doc.uploadState == UploadState.FAILED && !docNeedsReconnect && state.driveConnected &&
                                                (docFailure == null || docFailure.category.isRetryableWhenConnected)
                                            ) {
                                                TextButton(
                                                    onClick = {
                                                        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
                                                        if (net.isConnected && net.isMetered) {
                                                            confirmMeteredUploadDoc = doc
                                                        } else {
                                                            viewModel.retryDocumentUpload(context, doc)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                                ) {
                                                    Text(stringResource(R.string.action_retry))
                                                }
                                            }
                                        }
                                        if (doc.uploadState == UploadState.FAILED) {
                                            val failureMsg = when {
                                                docFailure != null -> docFailure.message
                                                !state.driveConnected -> stringResource(R.string.drive_disconnected_upload_msg)
                                                else -> null
                                            }
                                            if (!failureMsg.isNullOrBlank()) {
                                                Text(
                                                    text = failureMsg,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.error
                                                )
                                            }
                                            if (docNeedsReconnect) {
                                                TextButton(
                                                    onClick = onOpenDriveAccount,
                                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                                                    modifier = Modifier.height(28.dp)
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.drive_connect_account),
                                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold)
                                                    )
                                                }
                                            } else if (docCanOpen && state.driveConnected &&
                                                (docFailure == null || docFailure.category.isRetryableWhenConnected)
                                            ) {
                                                TextButton(
                                                    onClick = {
                                                        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
                                                        if (net.isConnected && net.isMetered) {
                                                            confirmMeteredUploadDoc = doc
                                                        } else {
                                                            viewModel.retryDocumentUpload(context, doc)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                                                    modifier = Modifier.height(28.dp)
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.action_retry),
                                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (idx < docs.lastIndex || cred != null) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                                    }
                                }

                                // Universal `User ID and Password` document artifact inside this same post card!
                                // Individual Copy icons ONLY — recruitment deletion controls lifecycle (no credential Delete here).
                                if (cred != null) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = if (cred.userId.isBlank()) "User ID: Not saved yet" else "User ID: ${cred.userId}",
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                                color = if (cred.userId.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (cred.userId.isNotBlank()) {
                                                IconButton(
                                                    onClick = {
                                                        ClipboardHelper.copy(context, "User ID", cred.userId, sensitive = false)
                                                        viewModel.reportMessage("User ID copied")
                                                    },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(
                                                        painterResource(R.drawable.ic_copy),
                                                        contentDescription = "Copy User ID",
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = if (cred.password.isBlank()) "Password: Not saved yet" else "Password: ${cred.password}",
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                                color = if (cred.password.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (cred.password.isNotBlank()) {
                                                IconButton(
                                                    onClick = {
                                                        ClipboardHelper.copy(context, "Password", cred.password, sensitive = true)
                                                        viewModel.reportMessage("Password copied (clears in 60s)")
                                                    },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(
                                                        painterResource(R.drawable.ic_copy),
                                                        contentDescription = "Copy Password",
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (audit?.isSharedAcrossMultiplePosts == true) {
                                            Text(
                                                text = "Shared ID — review association (${audit.otherPostLabels.joinToString(", ")})",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.tertiary,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }

                                // Honest Applicant Copy download action when not yet present.
                                if (job != null && docs.none { it.stage == DocumentStage.APPLICANT_COPY }) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(top = Spacing.xs),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                    TextButton(
                                        onClick = {
                                            viewModel.downloadApplicantCopy(
                                                context = context,
                                                post = job,
                                                onOpenPdf = { path -> onOpenLocalPdf("Applicant Copy", job.postPrimaryId, path) },
                                                onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) }
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                                    ) {
                                        Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(Spacing.xs))
                                        Text("Download Applicant Copy", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Universal recruitment deletion dialog — EXACT SAME component & operation as Applied!
    deleteRecruitmentTarget?.let { (postId, postLabel) ->
        val docs = docsByPost[postId].orEmpty()
        val hasCred = credsByPost[postId] != null
        RecruitmentDeleteConfirmDialog(
            postTitle = postLabel,
            docCount = docs.size,
            hasCredential = hasCred,
            isAppliedOrTracked = true,
            onDismiss = { deleteRecruitmentTarget = null },
            onConfirm = {
                deleteRecruitmentTarget = null
                viewModel.deleteRecruitment(context, postId)
            }
        )
    }

    deleteInboxTarget?.let { doc ->
        val hasDriveFile = !doc.driveFileId.isNullOrBlank()
        AlertDialog(
            onDismissRequest = { deleteInboxTarget = null },
            title = { Text(stringResource(R.string.docs_delete_group_title, doc.fileName)) },
            text = { Text(stringResource(R.string.docs_delete_group_desc, 1)) },
            confirmButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.End
                ) {
                    TextButton(onClick = {
                        deleteInboxTarget = null
                        viewModel.deleteInboxDocument(doc, deleteFromDrive = false)
                    }) {
                        Text(stringResource(R.string.docs_delete_device_only), maxLines = 1)
                    }
                    if (hasDriveFile) {
                        TextButton(onClick = {
                            deleteInboxTarget = null
                            viewModel.deleteInboxDocument(doc, deleteFromDrive = true)
                        }) {
                            Text(
                                text = stringResource(R.string.docs_delete_device_and_drive),
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1
                            )
                        }
                    }
                    TextButton(onClick = { deleteInboxTarget = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            },
            dismissButton = null
        )
    }

    val activeSmsRecovery = state.smsRecoveryRequest
    if (showManualPasteSmsDialog || activeSmsRecovery != null) {
        com.getajob.tracker.ui.components.SmsPasteRecoveryDialog(
            initialError = activeSmsRecovery?.message ?: manualPasteInitialError,
            onDismiss = {
                showManualPasteSmsDialog = false
                manualPasteInitialError = null
                viewModel.dismissSmsRecovery()
            },
            onExtractedForReview = { rawText, _ ->
                showManualPasteSmsDialog = false
                manualPasteInitialError = null
                viewModel.dismissSmsRecovery()
                viewModel.startSharedSmsImport(rawText)
            }
        )
    }

    state.pendingReview?.let { review ->
        SmartImportReviewDialog(
            review = review,
            onSelectStage = { viewModel.updateReviewSelection(stage = it) },
            onSelectPost = { id ->
                if (id == null) viewModel.updateReviewSelection(clearPost = true, applyToJob = false, saveCredentialsConfirmed = false)
                else viewModel.updateReviewSelection(postId = id)
            },
            onToggleSaveCreds = { viewModel.updateReviewSelection(saveCredentialsConfirmed = it) },
            onToggleApplyJob = { viewModel.updateReviewSelection(applyToJob = it) },
            onPasteInlineSms = { text -> viewModel.extractInlineSmsFromClipboard(text) },
            onUpdateExtractedFields = { uid, roll -> viewModel.updateReviewExtractedFields(uid, roll) },
            onRetryOcr = { viewModel.retryPendingOcr(context) },
            isRetrying = state.isAnalyzingImport,
            onCancel = viewModel::cancelPendingReview,
            onConfirm = { viewModel.confirmPendingReview(context) }
        )
    }

    state.pendingSmsReview?.let { smsReview ->
        SmsCredentialReviewDialog(
            review = smsReview,
            fallbackJobs = state.allJobs.take(25),
            onSelectPost = { viewModel.updateSmsSelection(postId = it) },
            onFindCorrectPost = viewModel::findCorrectPostForSms,
            onRetryRecovery = viewModel::retrySmsRecovery,
            onCancel = viewModel::cancelSmsReview,
            onSave = { downloadAfter ->
                viewModel.confirmSmsCredential(
                    context = context,
                    downloadApplicantCopyAfter = downloadAfter,
                    onOpenPdf = { postId, path -> onOpenLocalPdf("Applicant Copy", postId, path) },
                    onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) }
                )
            }
        )
    }

    confirmMeteredUploadDoc?.let { doc ->
        AlertDialog(
            onDismissRequest = { confirmMeteredUploadDoc = null },
            title = { Text(stringResource(R.string.network_confirm_upload_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.network_confirm_upload_body,
                        doc.fileName,
                        LocaleFormatters.formatBytes(doc.sizeBytes)
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmMeteredUploadDoc = null
                    viewModel.retryDocumentUpload(context, doc, userConfirmedMobileData = true)
                }) {
                    Text(stringResource(R.string.action_upload))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmMeteredUploadDoc = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    confirmMeteredInboxDoc?.let { doc ->
        AlertDialog(
            onDismissRequest = { confirmMeteredInboxDoc = null },
            title = { Text(stringResource(R.string.network_confirm_upload_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.network_confirm_upload_body,
                        doc.fileName,
                        LocaleFormatters.formatBytes(doc.sizeBytes)
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmMeteredInboxDoc = null
                    viewModel.retryInboxUpload(context, doc, userConfirmedMobileData = true)
                }) {
                    Text(stringResource(R.string.action_upload))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmMeteredInboxDoc = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    assignTargetDoc?.let { doc ->
        AssignJobDialog(
            jobs = state.allJobs.take(30),
            onDismiss = { assignTargetDoc = null },
            onSelectJob = { job ->
                viewModel.assignInboxToJob(context, doc, job)
                assignTargetDoc = null
            }
        )
    }
}

@Composable
private fun SmsCredentialReviewDialog(
    review: PendingSmsReview,
    fallbackJobs: List<JobPostEntity>,
    onSelectPost: (String) -> Unit,
    onFindCorrectPost: () -> Unit,
    onRetryRecovery: () -> Unit,
    onCancel: () -> Unit,
    onSave: (downloadAfter: Boolean) -> Unit
) {
    val selectedCandidate = remember(review.selectedPostId, review.matchCandidates) {
        review.matchCandidates.firstOrNull { it.post.postPrimaryId == review.selectedPostId }
    }
    val selectedPostFallback = remember(review.selectedPostId, fallbackJobs) {
        fallbackJobs.firstOrNull { it.postPrimaryId == review.selectedPostId }
    }
    val selectedPostConflicts = when {
        selectedCandidate != null -> selectedCandidate.hasOrgConflict || review.parsed.conflictsWithJob(selectedCandidate.post)
        selectedPostFallback != null -> review.parsed.conflictsWithJob(selectedPostFallback)
        else -> false
    }
    val isExactReliableMatch = selectedCandidate != null &&
        !selectedCandidate.hasOrgConflict &&
        !review.parsed.conflictsWithJob(selectedCandidate.post) &&
        selectedCandidate.matchTier in setOf(
            com.getajob.tracker.domain.MatchTier.EXACT_ORG_AND_POST,
            com.getajob.tracker.domain.MatchTier.EXACT_POST_STRONG_ORG
        )
    var selectionConfirmed by remember(review.selectedPostId, review.requestId) { mutableStateOf(false) }

    val isBlockedPendingDeletion = review.recoveryStatus == SmsRecoveryLookupStatus.BLOCKED_PENDING_DELETION
    val isSearching = review.recoveryStatus == SmsRecoveryLookupStatus.SEARCHING
    val actionVisibility = com.getajob.tracker.ui.components.SmsDialogActionPolicy.resolveForDocumentsReview(
        isSearching = isSearching,
        hasSelectedPost = !isBlockedPendingDeletion && review.selectedPostId != null,
        selectedPostConflicts = isBlockedPendingDeletion || selectedPostConflicts,
        isExactReliableMatch = !isBlockedPendingDeletion && isExactReliableMatch,
        selectionConfirmed = !isBlockedPendingDeletion && selectionConfirmed
    )

    val primaryItems = buildList {
        review.parsed.userId?.let { add(ExtractionDetailItem("User ID", it)) }
        review.parsed.password?.let { add(ExtractionDetailItem("Password", it)) }
    }
    val altDetailItems = buildList {
        review.parsed.postTitleHint?.let { add(ExtractionDetailItem("Post", it)) }
        review.parsed.orgHint?.let { add(ExtractionDetailItem("Organization", it)) }
        review.parsed.referenceHint?.let { add(ExtractionDetailItem("Ref", it)) }
        review.parsed.portalHost?.let { add(ExtractionDetailItem("Portal", it)) }
    }
    val matchOptions = remember(review.matchCandidates, fallbackJobs, isBlockedPendingDeletion) {
        if (isBlockedPendingDeletion) {
            emptyList()
        } else {
            // Never present explicit organization-conflict candidates as saveable alternatives or Best match!
            val nonConflicting = review.matchCandidates.filterNot { it.hasOrgConflict }
            if (nonConflicting.isNotEmpty()) {
                nonConflicting.map {
                    RecruitmentMatchOption(
                        post = it.post,
                        scorePercent = it.score,
                        matchEvidence = it.matchReason,
                        isExactMatch = it.isExactMatch,
                        isStrongMatch = it.matchTier == com.getajob.tracker.domain.MatchTier.EXACT_POST_STRONG_ORG,
                        orgConfidencePercent = it.orgConfidencePercent,
                        postConfidencePercent = it.postConfidencePercent,
                        hasOrgConflict = false
                    )
                }
            } else if (review.matchCandidates.isEmpty()) {
                fallbackJobs.map {
                    RecruitmentMatchOption(
                        post = it,
                        scorePercent = null,
                        matchEvidence = "Manual match"
                    )
                }
            } else {
                emptyList()
            }
        }
    }

    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel) {
        androidx.compose.material3.Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = androidx.compose.material3.AlertDialogDefaults.shape,
            color = androidx.compose.material3.AlertDialogDefaults.containerColor,
            tonalElevation = androidx.compose.material3.AlertDialogDefaults.TonalElevation
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.lg + 4.dp, vertical = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        text = stringResource(R.string.sms_review_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = androidx.compose.material3.AlertDialogDefaults.titleContentColor
                    )
                    if (review.parsed.isFrom16222) {
                        StatusBadge(
                            label = stringResource(R.string.sms_review_16222_badge),
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }

                ExtractionResultCard(
                    badgeLabel = when {
                        isBlockedPendingDeletion -> "Pending cleanup"
                        selectedPostConflicts -> "Mismatch"
                        review.parsed.isFrom16222 -> "Payment SMS"
                        else -> "Extracted credentials"
                    },
                    confidencePercent = null,
                    primaryItems = primaryItems,
                    alternativeItems = altDetailItems,
                    alwaysShowDetails = true
                )

                if (!review.recoveryMessage.isNullOrBlank() && !isSearching) {
                    Text(
                        text = review.recoveryMessage,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = when (review.recoveryStatus) {
                            SmsRecoveryLookupStatus.RECOVERED -> MaterialTheme.colorScheme.primary
                            SmsRecoveryLookupStatus.FAILED,
                            SmsRecoveryLookupStatus.BLOCKED_PENDING_DELETION -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.tertiary
                        }
                    )
                }

                if (!isBlockedPendingDeletion) {
                    review.missingExactMatchHint?.let { hint ->
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }

                    if (selectedPostConflicts && review.selectedPostId != null) {
                        val badPost = selectedCandidate?.post ?: selectedPostFallback
                        if (badPost != null) {
                            Text(
                                text = "Warning: Detected post/organization does not match ${badPost.shortName ?: badPost.orgName} · ${badPost.postTitle}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    RecruitmentMatchSelector(
                        options = matchOptions,
                        selectedPostId = review.selectedPostId,
                        onSelectPost = { id ->
                            if (id != null) {
                                selectionConfirmed = false
                                onSelectPost(id)
                            }
                        },
                        includeNeedsReviewOption = false,
                        emptyHint = stringResource(R.string.sms_review_not_matched)
                    )
                }

                if (actionVisibility.matchState == com.getajob.tracker.ui.components.SmsDialogMatchState.VALID_CONFIRMED) {
                    if (review.conflictNeedsConfirmation) {
                        Text(
                            text = "Different credentials already exist for this job. Tap again to confirm replacing them.",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (review.existingCredForSelectedJob) {
                        Text(
                            text = "Existing credentials for this job will be updated.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Spacing.xs),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppGhostActionButton(
                            text = stringResource(R.string.action_cancel),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = onCancel
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            if (actionVisibility.showSaveAndDownload) {
                                AppSecondaryActionButton(
                                    text = "Save & Download",
                                    iconRes = R.drawable.ic_download,
                                    onClick = { onSave(true) }
                                )
                            }
                            if (actionVisibility.showSave) {
                                AppPrimaryActionButton(
                                    text = when {
                                        review.conflictNeedsConfirmation -> "Replace"
                                        review.parsed.password.isNullOrBlank() -> "Save User ID"
                                        else -> stringResource(R.string.action_save)
                                    },
                                    onClick = { onSave(false) }
                                )
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        if (actionVisibility.showConfirmMatch) {
                            AppPrimaryActionButton(
                                text = "Confirm match",
                                enabled = review.selectedPostId != null,
                                onClick = { selectionConfirmed = true },
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (actionVisibility.showFindCorrectPost) {
                                AppSecondaryActionButton(
                                    text = "Find correct post",
                                    onClick = onFindCorrectPost,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            AppGhostActionButton(
                                text = stringResource(R.string.action_cancel),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                onClick = onCancel,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            if (actionVisibility.showFindCorrectPost && (!isBlockedPendingDeletion || review.canRetryRecovery)) {
                                AppPrimaryActionButton(
                                    text = if (isSearching) "Finding correct post…" else "Find correct post",
                                    loading = isSearching,
                                    enabled = !isSearching,
                                    onClick = if (review.canRetryRecovery) onRetryRecovery else onFindCorrectPost,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            AppSecondaryActionButton(
                                text = stringResource(R.string.action_cancel),
                                onClick = onCancel,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmartImportReviewDialog(
    review: PendingImportReview,
    onSelectStage: (DocumentStage) -> Unit,
    onSelectPost: (String?) -> Unit,
    onToggleSaveCreds: (Boolean) -> Unit,
    onToggleApplyJob: (Boolean) -> Unit,
    onPasteInlineSms: (String) -> Unit = {},
    onUpdateExtractedFields: (userId: String?, rollNumber: String?) -> Unit = { _, _ -> },
    onRetryOcr: () -> Unit = {},
    isRetrying: Boolean = false,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val info = review.extracted
    val ext = review.extraction
    var showOtherDetected by remember { mutableStateOf(false) }
    var showRawText by remember { mutableStateOf(false) }
    var showFieldEditor by remember { mutableStateOf(false) }
    var editUserId by remember(info.userId) { mutableStateOf(info.userId.orEmpty()) }
    var editRoll by remember(info.rollNumber) { mutableStateOf(info.rollNumber.orEmpty()) }
    val prioritized = remember(info, ext.isFailure, ext.ocrEngineConfidence, ext.text) {
        ExtractionPrioritizer.prioritize(
            info = info,
            extractionSucceeded = !ext.isFailure,
            ocrEngineConfidence = ext.ocrEngineConfidence,
            readableSignalScore = ext.readableSignalScore
        )
    }

    val (badgeText, badgeBg, badgeFg) = when (ext.status) {
        ExtractionStatus.SUCCESS_OCR -> Triple(
            "${stringResource(R.string.import_ocr_badge)} (${ext.pageCount} pg)",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        ExtractionStatus.SUCCESS_NATIVE -> Triple(
            "${stringResource(R.string.import_digital_badge)} (${ext.pageCount} pg)",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        ExtractionStatus.OCR_MODEL_UNAVAILABLE -> Triple(
            stringResource(R.string.import_ocr_unavailable_badge),
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        ExtractionStatus.OCR_FAILED -> Triple(
            stringResource(R.string.import_ocr_failed_badge),
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error
        )
        ExtractionStatus.MALFORMED_PDF -> Triple(
            stringResource(R.string.import_invalid_pdf_badge),
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error
        )
        ExtractionStatus.EMPTY_CONTENT -> Triple(
            stringResource(R.string.import_empty_text_badge),
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        ExtractionStatus.UNSUPPORTED -> Triple(
            stringResource(R.string.import_ocr_failed_badge),
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error
        )
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.import_review_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Spacing.xs))
                StatusBadge(label = badgeText, containerColor = badgeBg, contentColor = badgeFg)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = review.staged.displayName ?: "Imported document",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (ext.isFailure || !ext.errorDetail.isNullOrBlank()) {
                    Text(
                        text = ext.errorDetail.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (ext.status == ExtractionStatus.OCR_MODEL_UNAVAILABLE) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                    if (ext.status == ExtractionStatus.OCR_MODEL_UNAVAILABLE || ext.status == ExtractionStatus.OCR_FAILED) {
                        OutlinedButton(
                            onClick = onRetryOcr,
                            enabled = !isRetrying,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text(stringResource(R.string.import_retry_ocr), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } else {
                    val truncNote = if (ext.truncated) " · ${ext.pageCount}/${ext.totalPages}p" else ""
                    // Strictly separated metrics: Text/OCR quality vs Document-Type classification %!
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${ext.textQualityLabel()}$truncNote · Type ${(info.confidence * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (prioritized.needsManualReview) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (ext.text.isNotBlank()) {
                            TextButton(
                                onClick = { showRawText = !showRawText },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(22.dp)
                            ) {
                                Text(
                                    text = if (showRawText) "Hide text" else "Raw text",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                    AnimatedVisibility(visible = showRawText) {
                        Text(
                            text = ext.text.take(1200),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }

                // 1. Compact single-row Document Type selector.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DocumentStage.ACTIVE_CATEGORIES.forEach { stage ->
                        FilterChip(
                            selected = review.selectedStage == stage,
                            onClick = { onSelectStage(stage) },
                            label = {
                                Text(
                                    stringResource(stage.labelRes()),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                // 2. Recruitment Best Match & Alternatives.
                val docMatchOptions = remember(review.matchCandidates) {
                    review.matchCandidates.map { cand ->
                        RecruitmentMatchOption(
                            post = cand.post,
                            scorePercent = cand.score,
                            matchEvidence = cand.matchReason,
                            isExactMatch = cand.isExactMatch,
                            orgConfidencePercent = cand.orgConfidencePercent,
                            postConfidencePercent = cand.postConfidencePercent,
                            hasOrgConflict = cand.hasOrgConflict
                        )
                    }
                }
                RecruitmentMatchSelector(
                    options = docMatchOptions,
                    selectedPostId = review.selectedPostId,
                    onSelectPost = onSelectPost,
                    includeNeedsReviewOption = true,
                    needsReviewLabel = stringResource(R.string.import_match_inbox)
                )

                // Phase 4: Hide empty OCR details AND never duplicate User ID / Password above the Credentials card!
                val showConsolidatedCreds = info.hasCredentialFields() && review.selectedPostId != null
                val nonCredPrimary = prioritized.primaryResult?.takeUnless {
                    showConsolidatedCreds && (it.label.equals("User ID", true) || it.label.equals("Password", true))
                }
                val nonCredOthers = prioritized.otherDetectedResults.filterNot {
                    showConsolidatedCreds && (it.label.equals("User ID", true) || it.label.equals("Password", true))
                }
                val effectivePrimary = nonCredPrimary ?: nonCredOthers.firstOrNull()
                val effectiveOthers = if (nonCredPrimary != null) nonCredOthers else nonCredOthers.drop(1)

                if (effectivePrimary != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${effectivePrimary.label}: ${effectivePrimary.value}",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        StatusBadge(
                            label = when (effectivePrimary.tier) {
                                FieldConfidenceTier.HIGH -> "Verified"
                                FieldConfidenceTier.AMBIGUOUS -> "Check"
                                else -> "Review"
                            },
                            containerColor = if (effectivePrimary.tier == FieldConfidenceTier.HIGH) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.tertiaryContainer
                            },
                            contentColor = if (effectivePrimary.tier == FieldConfidenceTier.HIGH) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            }
                        )
                    }
                    effectivePrimary.validationNote?.let { note ->
                        Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (effectiveOthers.isNotEmpty()) {
                            TextButton(
                                onClick = { showOtherDetected = !showOtherDetected },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text(
                                    text = if (showOtherDetected) "Hide" else "More (${effectiveOthers.size})",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        if (info.userId != null || info.rollNumber != null || prioritized.needsManualReview) {
                            TextButton(
                                onClick = { showFieldEditor = !showFieldEditor },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text(
                                    text = if (showFieldEditor) "Done" else "Edit fields",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                    AnimatedVisibility(visible = showOtherDetected) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            effectiveOthers.forEach { item ->
                                Text(
                                    text = "${item.label}: ${item.value}${item.validationNote?.let { " ($it)" }.orEmpty()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    AnimatedVisibility(visible = showFieldEditor) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedTextField(
                                value = editUserId,
                                onValueChange = { editUserId = it; onUpdateExtractedFields(it, editRoll) },
                                label = { Text("User ID", style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = editRoll,
                                onValueChange = { editRoll = it; onUpdateExtractedFields(editUserId, it) },
                                label = { Text("Roll No.", style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                // One-tap Paste payment SMS inside normal Import Document flow (ZERO manual box!).
                val docReviewContext = LocalContext.current
                TextButton(
                    onClick = {
                        val clip = ClipboardHelper.readText(docReviewContext)
                        onPasteInlineSms(clip.orEmpty())
                    },
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_sms), contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        "Paste payment SMS (optional)",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                review.inlineSmsStatus?.let { status ->
                    Text(
                        text = status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (review.inlineSmsIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                }

                // Phase 4: Consolidated Credentials card — no separate "Save Credentials" button;
                // "Confirm & Upload" is the single commit action (with double-tap conflict guard).
                if (showConsolidatedCreds) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val credItems = buildList {
                        info.userId?.let { add(ExtractionDetailItem("User ID", it)) }
                        if (info.passwordDetected && !info.extractedPassword.isNullOrBlank()) {
                            add(ExtractionDetailItem("Password", info.extractedPassword))
                        }
                    }
                    ExtractionResultCard(
                        badgeLabel = if (info.passwordDetected) "Credentials" else "User ID detected",
                        primaryItems = credItems
                    )
                    if (!info.passwordDetected) {
                        Text(
                            text = "Password can be added later via Paste SMS.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (review.existingCredForSelectedJob) {
                        Text(
                            text = if (review.inlineSmsConflictNeedsConfirmation) {
                                "Conflicts with existing login (${review.existingUserIdForSelectedJob.orEmpty()}) — confirm twice to replace."
                            } else if (!review.existingUserIdForSelectedJob.isNullOrBlank()) {
                                "Existing User ID (${review.existingUserIdForSelectedJob}) will be updated on Confirm & Upload."
                            } else "Existing credentials for this job will be updated on Confirm & Upload.",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (review.inlineSmsConflictNeedsConfirmation) {
                                MaterialTheme.colorScheme.error
                            } else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Pass I.4 Section 5.4: "Also fill empty fields in My Profile" workflow removed completely.
                // Pass I.2/I.4: Extracted job details apply only after user confirms Save/Import.
                if (review.selectedPostId != null && (info.rollNumber != null || info.examVenue != null || info.examDateEpochMillis != null || info.educationRequirement != null || info.suggestedStatus != null)) {
                    Text(
                        text = "Detected exam/status details will be applied to this job on confirm.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.import_confirm_upload))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun AssignJobDialog(
    jobs: List<JobPostEntity>,
    onDismiss: () -> Unit,
    onSelectJob: (JobPostEntity) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.docs_assign_dialog_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                jobs.forEach { job ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectJob(job) }
                            .padding(vertical = Spacing.sm)
                    ) {
                        Text(job.shortName ?: job.orgName, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Text(job.postTitle, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
