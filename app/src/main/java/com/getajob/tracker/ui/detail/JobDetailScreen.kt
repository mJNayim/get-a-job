package com.getajob.tracker.ui.detail

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.SmsPasswordParser
import com.getajob.tracker.domain.TeletalkUrlHelper
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.ui.components.AppGhostActionButton
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.components.AppSecondaryActionButton
import com.getajob.tracker.ui.components.ExtractionDetailItem
import com.getajob.tracker.ui.components.ExtractionResultCard
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.ApplicationStatusBadge
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.theme.labelRes
import com.getajob.tracker.ui.util.ClipboardHelper
import com.getajob.tracker.ui.util.ExternalLinks
import com.getajob.tracker.ui.util.LocaleFormatters
import com.getajob.tracker.ui.util.OpenUrlResult
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Single coherent, vertically scrollable Job Detail screen (Pass C):
 * Essential circular facts and primary actions are immediately visible without tabs.
 * Secondary sections (Exam, Credentials, Documents, Notes, Official Links) expand in place.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun JobDetailScreen(
    viewModel: JobDetailViewModel,
    onOpenPdfViewer: (title: String, postPrimaryId: String?, remoteUrl: String?, driveFileId: String?, localPath: String?, isCircular: Boolean, initialPage: Int?, highlightRulePage: Int?) -> Unit = { _, _, _, _, _, _, _, _ -> },
    onBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val findCorrectPostState by viewModel.findCorrectPostState.collectAsStateWithLifecycle()
    val post = state.post
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var showCredentialDialog by remember { mutableStateOf(false) }
    var showPasteSmsDialog by remember { mutableStateOf(false) }
    var pasteSmsInitialParsed by remember { mutableStateOf<ParsedSmsCredential?>(null) }
    var pasteSmsInitialRawText by remember { mutableStateOf("") }
    var pasteSmsInitialError by remember { mutableStateOf<String?>(null) }
    var showDeleteCredentialDialog by remember { mutableStateOf(false) }
    var showExamDatePicker by remember { mutableStateOf(false) }
    var pendingExamDateMillis by remember { mutableStateOf<Long?>(null) }
    var showExamTimePicker by remember { mutableStateOf(false) }
    var showExamDetailsDialog by remember { mutableStateOf(false) }
    var pendingUploadStage by remember { mutableStateOf<DocumentStage?>(null) }
    var confirmReplaceStage by remember { mutableStateOf<DocumentStage?>(null) }
    var notesExpanded by remember(!post?.notes.isNullOrBlank()) {
        mutableStateOf(!post?.notes.isNullOrBlank())
    }

    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val stage = pendingUploadStage
        pendingUploadStage = null
        if (uri != null && stage != null) {
            viewModel.stageAndUploadSafDocument(context, stage, uri)
        }
    }

    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        val openTarget = state.lastDownloadedOpenTarget
        if (openTarget != null && (msg.contains("downloaded", ignoreCase = true) || msg.contains("replaced", ignoreCase = true))) {
            val result = snackbarHostState.showSnackbar(
                message = msg,
                actionLabel = context.getString(R.string.action_open)
            )
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                onOpenPdfViewer(
                    openTarget.title,
                    post?.postPrimaryId,
                    openTarget.remoteUrl,
                    null,
                    openTarget.localPath,
                    openTarget.isCircular,
                    null,
                    null
                )
            }
            viewModel.clearLastDownloadedOpenTarget()
        } else {
            snackbarHostState.showSnackbar(msg)
        }
        viewModel.clearMessage()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = post?.shortName ?: post?.orgName ?: "Circular",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.fetchDetails(forceRefresh = true) }) {
                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(R.string.action_refresh))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        if (post == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(Spacing.xl),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LinearProgressIndicator()
            }
            return@Scaffold
        }

        val normalizedStatus = post.status.normalizedForUi()
        val isSaved = normalizedStatus == ApplicationStatus.SAVED
        val canToggleSave = normalizedStatus == ApplicationStatus.DISCOVERED || normalizedStatus == ApplicationStatus.SAVED
        val isExpired = post.deadlineAt != null && post.deadlineAt < System.currentTimeMillis()
        val needsManualCheck = post.parsedVacancy == null || post.deadlineAt == null

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            if (state.isFetchingDetails) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // 1. Readable Header Card (Memo / Circular removed per product decision)
            AppCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = post.orgName,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    ApplicationStatusBadge(status = normalizedStatus)
                }
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = post.postTitle,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (!post.postTitleBn.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = post.postTitleBn,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(Spacing.xs + 2.dp))
                // Section: One-post application rule (clear, compact, evidence-backed states + expandable details)
                val circDocForRule = state.driveDocuments.firstOrNull { it.stage == DocumentStage.CIRCULAR }
                val canOpenCircularForRule = !post.circularPdfUrl.isNullOrBlank() ||
                    !circDocForRule?.driveFileId.isNullOrBlank() ||
                    !circDocForRule?.localTempPath.isNullOrBlank()
                OnePostRuleSection(
                    report = state.ruleReport,
                    canOpenCircular = canOpenCircularForRule,
                    onOpenCircularPage = { page ->
                        onOpenPdfViewer(
                            "${post.shortName ?: post.orgName} — Circular",
                            post.postPrimaryId,
                            post.circularPdfUrl,
                            circDocForRule?.driveFileId,
                            circDocForRule?.localTempPath,
                            true,
                            page,
                            page
                        )
                    },
                    onRetryAnalysis = { viewModel.retryOnePostRuleAnalysis(context) }
                )
                Spacer(Modifier.height(Spacing.xs + 2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusBadge(
                        label = stringResource(R.string.detail_vacancy_line, post.rawVacancyText.ifBlank { post.parsedVacancy?.toString() ?: "Check" }),
                        containerColor = if (post.parsedVacancy == null) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = if (post.parsedVacancy == null) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = post.deadlineAt?.let {
                            "Due ${LocaleFormatters.formatDate(it)}"
                        } ?: stringResource(R.string.home_deadline_missing),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (post.deadlineAt == null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(Modifier.height(Spacing.md))
                val largeFontScale = androidx.compose.ui.platform.LocalConfiguration.current.fontScale > 1.1f
                val primaryBtnWeight = if (largeFontScale) 0.88f else 1f
                val circularBtnWeight = if (largeFontScale) 1.44f else 1f
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    val openApply: () -> Unit = {
                        when (val res = ExternalLinks.openApplicationUrl(context, post.applicationUrl)) {
                            OpenUrlResult.Opened -> Unit
                            is OpenUrlResult.Invalid -> scope.launch { snackbarHostState.showSnackbar(res.reason) }
                            OpenUrlResult.NoBrowserAvailable -> scope.launch {
                                snackbarHostState.showSnackbar(context.getString(R.string.import_no_browser))
                            }
                        }
                    }
                    when {
                        isExpired -> AppSecondaryActionButton(
                            text = "Closed",
                            enabled = false,
                            onClick = {},
                            modifier = Modifier.weight(primaryBtnWeight)
                        )
                        !canToggleSave -> AppSecondaryActionButton(
                            text = "Portal",
                            iconRes = R.drawable.ic_open_browser,
                            onClick = openApply,
                            modifier = Modifier.weight(primaryBtnWeight)
                        )
                        else -> AppPrimaryActionButton(
                            text = stringResource(R.string.action_apply),
                            iconRes = R.drawable.ic_open_browser,
                            onClick = openApply,
                            modifier = Modifier.weight(primaryBtnWeight)
                        )
                    }
                    AppSecondaryActionButton(
                        text = stringResource(R.string.action_circular_pdf),
                        iconRes = R.drawable.ic_description,
                        enabled = !post.circularPdfUrl.isNullOrBlank(),
                        onClick = {
                            onOpenPdfViewer(
                                "${post.shortName ?: post.orgName} — Circular",
                                post.postPrimaryId,
                                post.circularPdfUrl,
                                null,
                                null,
                                true,
                                null,
                                null
                            )
                        },
                        modifier = Modifier.weight(circularBtnWeight)
                    )
                    if (canToggleSave) {
                        AppSecondaryActionButton(
                            text = stringResource(if (isSaved) R.string.action_saved else R.string.action_save),
                            iconRes = if (isSaved) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_outline,
                            selected = isSaved,
                            onClick = viewModel::toggleSave
                        )
                    }
                }
            }

            // 2. Consistent icon-only Documents layout (Pass J Part 4):
            //    Open · Download · Upload icons across Circular, Applicant Copy, and Admit Card.
            AppCard {
                Text(
                    stringResource(R.string.detail_docs_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                )
                val primaryStages = DocumentStage.ACTIVE_CATEGORIES.filter { it != DocumentStage.OTHER }
                primaryStages.forEachIndexed { idx, stage ->
                    val existing = state.driveDocuments.firstOrNull { it.stage == stage }
                    val canOpen = existing != null && (
                        (existing.uploadState == UploadState.UPLOADED &&
                            (!existing.driveFileId.isNullOrBlank() || !existing.webViewLink.isNullOrBlank())) ||
                            !existing.localTempPath.isNullOrBlank()
                    )
                    val openExisting: () -> Unit = {
                        if (existing != null) {
                            if (!existing.localTempPath.isNullOrBlank()) {
                                onOpenPdfViewer(existing.fileName, post.postPrimaryId, null, null, existing.localTempPath, stage == DocumentStage.CIRCULAR, null, null)
                            } else if (existing.mimeType == "application/pdf" && !existing.driveFileId.isNullOrBlank()) {
                                onOpenPdfViewer(existing.fileName, post.postPrimaryId, null, existing.driveFileId, null, stage == DocumentStage.CIRCULAR, null, null)
                            } else {
                                ExternalLinks.openUrl(context, existing.webViewLink)
                            }
                        }
                    }
                    val stageLabel = stringResource(stage.labelRes())
                    val canDownload = when (stage) {
                        DocumentStage.APPLICANT_COPY, DocumentStage.ADMIT_CARD -> true
                        DocumentStage.CIRCULAR -> !post.circularPdfUrl.isNullOrBlank()
                        else -> false
                    }
                    val isStageDownloading = when (stage) {
                        DocumentStage.ADMIT_CARD -> state.isDownloadingAdmitCard
                        DocumentStage.APPLICANT_COPY -> state.isDownloadingApplicantCopy
                        DocumentStage.CIRCULAR -> state.isFetchingDetails
                        else -> false
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stageLabel,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = if (canOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (canOpen) Modifier.weight(1f).clickable(onClick = openExisting) else Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(Spacing.sm))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (canOpen) {
                                com.getajob.tracker.ui.components.AppIconActionButton(
                                    iconRes = R.drawable.ic_open_browser,
                                    contentDescription = "Open $stageLabel",
                                    tint = MaterialTheme.colorScheme.primary,
                                    onClick = openExisting
                                )
                            }
                            if (canDownload) {
                                com.getajob.tracker.ui.components.AppIconActionButton(
                                    iconRes = R.drawable.ic_download,
                                    contentDescription = "Download $stageLabel",
                                    loading = isStageDownloading,
                                    enabled = !isStageDownloading,
                                    onClick = {
                                        when (stage) {
                                            DocumentStage.ADMIT_CARD -> viewModel.checkAndDownloadAdmitCard(
                                                context = context,
                                                onOpenPdf = { localPath, remoteUrl ->
                                                    onOpenPdfViewer("${post.shortName ?: post.orgName} — Admit Card", post.postPrimaryId, remoteUrl, null, localPath, false, null, null)
                                                },
                                                onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) }
                                            )
                                            DocumentStage.APPLICANT_COPY -> viewModel.downloadApplicantCopy(
                                                context = context,
                                                onOpenPdf = { localPath ->
                                                    onOpenPdfViewer("${post.shortName ?: post.orgName} — Applicant Copy", post.postPrimaryId, null, null, localPath, false, null, null)
                                                },
                                                onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) },
                                                forceReplace = existing != null
                                            )
                                            DocumentStage.CIRCULAR -> {
                                                val pdfUrl = post.circularPdfUrl
                                                if (!pdfUrl.isNullOrBlank()) {
                                                    onOpenPdfViewer("${post.shortName ?: post.orgName} — Circular", post.postPrimaryId, pdfUrl, null, null, true, null, null)
                                                }
                                            }
                                            else -> Unit
                                        }
                                    }
                                )
                            }
                            if (existing?.uploadState == UploadState.FAILED) {
                                com.getajob.tracker.ui.components.AppIconActionButton(
                                    iconRes = R.drawable.ic_refresh,
                                    contentDescription = "Retry upload $stageLabel",
                                    tint = MaterialTheme.colorScheme.error,
                                    onClick = { viewModel.retryDocumentUpload(context, existing) }
                                )
                            }
                            if (state.driveConnected) {
                                com.getajob.tracker.ui.components.AppIconActionButton(
                                    iconRes = R.drawable.ic_cloud_upload,
                                    contentDescription = "Upload $stageLabel",
                                    onClick = {
                                        if (existing != null) {
                                            confirmReplaceStage = stage
                                        } else {
                                            pendingUploadStage = stage
                                            safLauncher.launch(arrayOf("application/pdf", "image/*"))
                                        }
                                    }
                                )
                            }
                        }
                    }
                    if (idx < primaryStages.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }

            // 3. Universal `User ID and Password` artifact (encrypted in SQLCipher; displayed readably).
            //    Single top-right Edit + Delete beside it; compact Copy icons per credential row.
            CompactDetailCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "User ID and Password",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                // Restored ONE-TAP workflow: explicit tap reads clipboard immediately &
                                // extracts automatically. Falls back to focused recovery dialog ONLY on failure!
                                val clipRes = ClipboardHelper.readTextResult(context)
                                when (clipRes) {
                                    is com.getajob.tracker.ui.util.ClipboardReadResult.Success -> {
                                        val (autoParsed, recovery) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.parseOrRecover(clipRes.text)
                                        if (autoParsed != null) {
                                            pasteSmsInitialParsed = autoParsed
                                            pasteSmsInitialRawText = clipRes.text
                                            pasteSmsInitialError = null
                                        } else {
                                            pasteSmsInitialParsed = null
                                            pasteSmsInitialRawText = ""
                                            pasteSmsInitialError = recovery?.message
                                        }
                                    }
                                    else -> {
                                        val (_, msg) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.applyClipboardResult("", clipRes)
                                        pasteSmsInitialParsed = null
                                        pasteSmsInitialRawText = ""
                                        pasteSmsInitialError = msg
                                    }
                                }
                                showPasteSmsDialog = true
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(stringResource(R.string.detail_paste_sms))
                        }
                        TextButton(
                            onClick = { showCredentialDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(if (state.credential == null) "Add" else stringResource(R.string.action_edit))
                        }
                        if (state.credential != null) {
                            IconButton(
                                onClick = { showDeleteCredentialDialog = true },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = stringResource(R.string.action_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                CredentialsSectionBody(
                    credential = state.credential,
                    orgName = post.shortName ?: post.orgName,
                    postTitle = post.postTitle,
                    onCopyUserId = { id ->
                        ClipboardHelper.copy(context, "User ID", id, sensitive = false)
                        scope.launch { snackbarHostState.showSnackbar("Copied User ID") }
                    },
                    onCopyPassword = { pw ->
                        ClipboardHelper.copy(context, "Password", pw, sensitive = true)
                        scope.launch { snackbarHostState.showSnackbar("Copied Password") }
                    }
                )
            }

            // 4. Exam Details
            CompactDetailCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.detail_exam_title), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            onClick = { showExamDatePicker = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(if (post.examDateAt == null) "Set Date" else "Date")
                        }
                        TextButton(
                            onClick = { showExamDetailsDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text("Roll / Venue")
                        }
                    }
                }
                val hasExamInfo = post.examDateAt != null || !post.rollNumber.isNullOrBlank() ||
                    !post.examVenue.isNullOrBlank() || !post.reportingTimeText.isNullOrBlank()
                if (!hasExamInfo) {
                    Text(
                        text = stringResource(R.string.detail_exam_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        post.examDateAt?.let {
                            Text("Exam: ${LocaleFormatters.formatFullDateTime(it)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        post.reportingTimeText?.let {
                            Text("Reporting: $it", style = MaterialTheme.typography.bodyMedium)
                        }
                        post.rollNumber?.let {
                            Text("Roll: $it", style = MaterialTheme.typography.bodyMedium)
                        }
                        post.examVenue?.let {
                            Text("Venue: $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            // Notes stays below the fold (excluded from single-screen target per Pass G).
            ExpandableCard(
                title = stringResource(R.string.detail_notes_title),
                subtitle = post.notes?.take(48) ?: stringResource(R.string.detail_notes_hint),
                expanded = notesExpanded,
                onToggle = { notesExpanded = !notesExpanded }
            ) {
                var draft by remember(post.notes) { mutableStateOf(post.notes.orEmpty()) }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text(stringResource(R.string.detail_notes_hint)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                Button(onClick = { viewModel.saveNotes(draft) }) {
                    Text(stringResource(R.string.detail_save_notes))
                }
            }

            if (!post.admitCardUrl.isNullOrBlank() || !post.noticeUrl.isNullOrBlank() || !post.resultUrl.isNullOrBlank()) {
                AppCard {
                    Text(stringResource(R.string.detail_official_links), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(Spacing.xs))
                    post.admitCardUrl?.let { url ->
                        TextButton(onClick = { ExternalLinks.openUrl(context, url) }, contentPadding = PaddingValues(0.dp)) {
                            Text(stringResource(R.string.detail_admit_link))
                        }
                    }
                    post.noticeUrl?.let { url ->
                        TextButton(onClick = { ExternalLinks.openUrl(context, url) }, contentPadding = PaddingValues(0.dp)) {
                            Text(stringResource(R.string.detail_notice_link))
                        }
                    }
                    post.resultUrl?.let { url ->
                        TextButton(onClick = { ExternalLinks.openUrl(context, url) }, contentPadding = PaddingValues(0.dp)) {
                            Text(stringResource(R.string.detail_result_link))
                        }
                    }
                }
            }

            Spacer(Modifier.height(Spacing.xl))
        }
    }

    if (showPasteSmsDialog && post != null) {
        PasteSmsDialog(
            currentPost = post,
            existingCredential = state.credential,
            initialError = pasteSmsInitialError,
            initialParsed = pasteSmsInitialParsed,
            initialRawText = pasteSmsInitialRawText,
            findCorrectPostState = findCorrectPostState,
            onFindCorrectPost = { parsed, rawText ->
                viewModel.findCorrectPostForSms(parsed, rawText)
            },
            onResetFindCorrectPost = viewModel::resetFindCorrectPost,
            onSaveForConfirmedPost = { targetPostId, parsed, downloadAfter, confirmOverwrite ->
                viewModel.saveCredentialForConfirmedPost(
                    context = context,
                    targetPostId = targetPostId,
                    parsed = parsed,
                    downloadApplicantCopyAfter = downloadAfter,
                    confirmOverwrite = confirmOverwrite,
                    onConflictNeedsConfirmation = {
                        viewModel.reportMessage("Different credentials already exist for that post. Confirm Replace to overwrite.")
                    },
                    onCompleted = {
                        showPasteSmsDialog = false
                        pasteSmsInitialParsed = null
                        pasteSmsInitialRawText = ""
                        pasteSmsInitialError = null
                    },
                    onOpenPdf = { title, targetId, localPath ->
                        onOpenPdfViewer(title, targetId, null, null, localPath, false, null, null)
                    },
                    onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) }
                )
            },
            onDismiss = {
                viewModel.resetFindCorrectPost()
                showPasteSmsDialog = false
                pasteSmsInitialParsed = null
                pasteSmsInitialRawText = ""
                pasteSmsInitialError = null
            },
            onSave = { parsed, downloadAfter ->
                val uid = parsed.userId?.takeIf { it.isNotBlank() } ?: state.credential?.userId.orEmpty()
                val pw = parsed.password?.takeIf { it.isNotBlank() } ?: state.credential?.password.orEmpty()
                viewModel.resetFindCorrectPost()
                viewModel.saveCredential(
                    subdomain = state.credential?.teletalkSubdomain
                        ?: parsed.portalHost
                        ?: TeletalkUrlHelper.extractSubdomainHost(post.applicationUrl).orEmpty(),
                    userId = uid,
                    password = pw,
                    paymentRef = state.credential?.paymentRef ?: parsed.referenceHint.orEmpty(),
                    markAppliedIfEarlier = true
                )
                showPasteSmsDialog = false
                pasteSmsInitialParsed = null
                pasteSmsInitialRawText = ""
                pasteSmsInitialError = null
                if (downloadAfter) {
                    viewModel.downloadApplicantCopy(
                        context = context,
                        onOpenPdf = { localPath ->
                            onOpenPdfViewer("${post.shortName ?: post.orgName} — Applicant Copy", post.postPrimaryId, null, null, localPath, false, null, null)
                        },
                        onOpenBrowser = { url -> ExternalLinks.openApplicationUrl(context, url) }
                    )
                }
            }
        )
    }

    if (showCredentialDialog) {
        val defaultSubdomain = state.credential?.teletalkSubdomain
            ?: TeletalkUrlHelper.extractSubdomainHost(post?.applicationUrl).orEmpty()
        CredentialEditDialog(
            initialSubdomain = defaultSubdomain,
            initialUserId = state.credential?.userId.orEmpty(),
            initialPassword = state.credential?.password.orEmpty(),
            initialPaymentRef = state.credential?.paymentRef.orEmpty(),
            onDismiss = { showCredentialDialog = false },
            onSave = { sub, uid, pw, ref ->
                viewModel.saveCredential(sub, uid, pw, ref)
                showCredentialDialog = false
            }
        )
    }

    if (confirmReplaceStage != null) {
        val stage = confirmReplaceStage!!
        AlertDialog(
            onDismissRequest = { confirmReplaceStage = null },
            title = { Text("Replace ${stringResource(stage.labelRes())}?") },
            text = { Text("This will replace the existing ${stringResource(stage.labelRes())} document for this recruitment.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReplaceStage = null
                        pendingUploadStage = stage
                        safLauncher.launch(arrayOf("application/pdf", "image/*"))
                    }
                ) {
                    Text(stringResource(R.string.action_replace))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReplaceStage = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showDeleteCredentialDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteCredentialDialog = false },
            title = { Text(stringResource(R.string.detail_cred_delete_title)) },
            text = { Text(stringResource(R.string.detail_cred_delete_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteCredential()
                    showDeleteCredentialDialog = false
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteCredentialDialog = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showExamDetailsDialog && post != null) {
        ExamDetailsDialog(
            initialRoll = post.rollNumber.orEmpty(),
            initialVenue = post.examVenue.orEmpty(),
            onDismiss = { showExamDetailsDialog = false },
            onSave = { roll, venue ->
                viewModel.saveExamDetails(roll, venue)
                showExamDetailsDialog = false
            }
        )
    }

    if (showExamDatePicker) {
        val dpState = rememberDatePickerState(initialSelectedDateMillis = post?.examDateAt ?: System.currentTimeMillis())
        DatePickerDialog(
            onDismissRequest = { showExamDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    pendingExamDateMillis = dpState.selectedDateMillis
                    showExamDatePicker = false
                    showExamTimePicker = true
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showExamDatePicker = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        ) {
            DatePicker(state = dpState, title = {
                Text(stringResource(R.string.detail_picker_exam_date), modifier = Modifier.padding(Spacing.lg))
            })
        }
    }

    if (showExamTimePicker) {
        val tpState = rememberTimePickerState(initialHour = 10, initialMinute = 0, is24Hour = false)
        AlertDialog(
            onDismissRequest = { showExamTimePicker = false },
            title = { Text(stringResource(R.string.detail_picker_exam_time)) },
            text = { TimePicker(state = tpState) },
            confirmButton = {
                TextButton(onClick = {
                    val dateMillis = pendingExamDateMillis ?: System.currentTimeMillis()
                    val date = Instant.ofEpochMilli(dateMillis).atZone(ZoneOffset.UTC).toLocalDate()
                    val combined = LocalDateTime.of(date, LocalTime.of(tpState.hour, tpState.minute))
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    viewModel.updateExamDate(combined)
                    showExamTimePicker = false
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showExamTimePicker = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    state.lastSafUriForDeletePrompt?.let { uri ->
        AlertDialog(
            onDismissRequest = viewModel::dismissSafDeletePrompt,
            title = { Text(stringResource(R.string.detail_saf_delete_title)) },
            text = { Text(stringResource(R.string.detail_saf_delete_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.dismissSafDeletePrompt()
                    val deleted = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, uri)
                    }.getOrDefault(false)
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            if (deleted) context.getString(R.string.detail_saf_deleted)
                            else context.getString(R.string.detail_saf_cannot_delete)
                        )
                    }
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissSafDeletePrompt) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@Composable
private fun CompactSurfaceCard(
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm + 2.dp),
            content = content
        )
    }
}

@Composable
private fun CredentialsSectionBodyCompact(
    credential: JobCredentialEntity?,
    onCopyUserId: (String) -> Unit,
    onCopyPassword: (String) -> Unit,
    onDelete: () -> Unit
) {
    if (credential == null) {
        Text(
            text = "No saved login yet — use Paste SMS or Add.",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("User ID: ${credential.userId}", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = { onCopyUserId(credential.userId) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
            Text(stringResource(R.string.action_copy), style = MaterialTheme.typography.labelSmall)
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Pass: ${credential.password}",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onCopyPassword(credential.password) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
                Text(stringResource(R.string.action_copy), style = MaterialTheme.typography.labelSmall)
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                Icon(painterResource(R.drawable.ic_delete), contentDescription = stringResource(R.string.action_delete), tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun DocumentsSectionBodyCompact(
    docs: List<DriveDocumentEntity>,
    driveConnected: Boolean,
    onPickUpload: (DocumentStage) -> Unit,
    onRetry: (DriveDocumentEntity) -> Unit,
    onCancelPending: (DriveDocumentEntity) -> Unit,
    onOpenLink: (String) -> Unit
) {
    val primaryStages = DocumentStage.ACTIVE_CATEGORIES.filter { it != DocumentStage.OTHER }
    primaryStages.forEach { stage ->
        val existing = docs.firstOrNull { it.stage == stage }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = existing?.fileName ?: stringResource(stage.labelRes()),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = existing?.let { "${stringResource(it.uploadState.labelRes())} · ${LocaleFormatters.formatBytes(it.sizeBytes)}" }
                        ?: stringResource(R.string.detail_docs_not_uploaded),
                    style = MaterialTheme.typography.labelSmall,
                    color = when (existing?.uploadState) {
                        UploadState.UPLOADED -> MaterialTheme.colorScheme.primary
                        UploadState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Row {
                if (existing?.uploadState == UploadState.UPLOADED && !existing.webViewLink.isNullOrBlank()) {
                    TextButton(onClick = { onOpenLink(existing.webViewLink) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
                        Text(stringResource(R.string.action_open), style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (existing?.uploadState == UploadState.FAILED) {
                    TextButton(onClick = { onRetry(existing) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
                        Text(stringResource(R.string.action_retry), style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = { onCancelPending(existing) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
                        Text(stringResource(R.string.action_remove), style = MaterialTheme.typography.labelSmall)
                    }
                }
                TextButton(onClick = { onPickUpload(stage) }, enabled = driveConnected, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), modifier = Modifier.height(26.dp)) {
                    Text(stringResource(if (existing == null) R.string.action_upload else R.string.action_replace), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun PasteSmsDialog(
    currentPost: JobPostEntity,
    existingCredential: JobCredentialEntity?,
    initialError: String? = null,
    initialParsed: ParsedSmsCredential? = null,
    initialRawText: String = "",
    findCorrectPostState: FindCorrectPostUiState = FindCorrectPostUiState.Idle,
    onFindCorrectPost: (ParsedSmsCredential, String) -> Unit = { _, _ -> },
    onResetFindCorrectPost: () -> Unit = {},
    onSaveForConfirmedPost: (String, ParsedSmsCredential, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
    onDismiss: () -> Unit,
    onSave: (ParsedSmsCredential, downloadApplicantCopyAfter: Boolean) -> Unit
) {
    com.getajob.tracker.ui.components.SmsPasteRecoveryDialog(
        initialError = initialError,
        initialParsed = initialParsed,
        initialRawText = initialRawText,
        currentPost = currentPost,
        existingCredential = existingCredential,
        showDownloadApplicantCopy = true,
        findCorrectPostState = findCorrectPostState,
        onFindCorrectPost = onFindCorrectPost,
        onResetFindCorrectPost = onResetFindCorrectPost,
        onSaveForConfirmedPost = onSaveForConfirmedPost,
        onDismiss = onDismiss,
        onSaveForJob = onSave
    )
}

@Composable
private fun ExpandableCard(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    AppCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (!expanded) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                painterResource(if (expanded) R.drawable.ic_close else R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(top = Spacing.md)) {
                content()
            }
        }
    }
}

@Composable
private fun CompactDetailCard(
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
            content = content
        )
    }
}

@Composable
private fun CredentialsSectionBody(
    credential: JobCredentialEntity?,
    orgName: String = "",
    postTitle: String = "",
    onCopyUserId: (String) -> Unit,
    onCopyPassword: (String) -> Unit
) {
    if (credential == null) {
        Text(
            text = stringResource(R.string.detail_cred_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        if (orgName.isNotBlank() || postTitle.isNotBlank()) {
            Text(
                text = listOf(orgName, postTitle).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        credential.teletalkSubdomain?.takeIf { !it.equals("alljobs.teletalk.com.bd", ignoreCase = true) }?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(2.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.detail_cred_user_id), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(credential.userId, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
            }
            IconButton(
                onClick = { onCopyUserId(credential.userId) },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    painterResource(R.drawable.ic_copy),
                    contentDescription = "Copy User ID",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.detail_cred_password), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (credential.password.isBlank()) {
                    Text(
                        "Not saved yet",
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        credential.password,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                    )
                }
            }
            if (credential.password.isNotBlank()) {
                IconButton(
                    onClick = { onCopyPassword(credential.password) },
                    modifier = Modifier.size(36.dp)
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
        credential.paymentRef?.let { ref ->
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(Spacing.xs))
            Text("${stringResource(R.string.detail_cred_payment_ref)}: $ref", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun DocumentsSectionBody(
    post: JobPostEntity,
    docs: List<DriveDocumentEntity>,
    driveConnected: Boolean,
    onArchiveCircular: () -> Unit,
    onPickUpload: (DocumentStage) -> Unit,
    onRetry: (DriveDocumentEntity) -> Unit,
    onCancelPending: (DriveDocumentEntity) -> Unit,
    onOpenLink: (String) -> Unit
) {
    Text(
        text = stringResource(if (driveConnected) R.string.detail_docs_drive_note else R.string.detail_docs_connect_hint),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (!post.circularPdfUrl.isNullOrBlank()) {
        Spacer(Modifier.height(Spacing.sm))
        OutlinedButton(onClick = onArchiveCircular, enabled = driveConnected) {
            Icon(painterResource(R.drawable.ic_cloud_upload), contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(Spacing.xs))
            Text(stringResource(R.string.detail_archive_pdf))
        }
    }
    Spacer(Modifier.height(Spacing.sm))
    val primaryStages = DocumentStage.ACTIVE_CATEGORIES.filter { it != DocumentStage.OTHER }
    primaryStages.forEachIndexed { idx, stage ->
        val existing = docs.firstOrNull { it.stage == stage }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Spacing.xs),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(stage.labelRes()),
                    style = MaterialTheme.typography.bodyMedium
                )
                val subtitle = existing?.let {
                    "${stringResource(it.uploadState.labelRes())} · ${LocaleFormatters.formatBytes(it.sizeBytes)}"
                } ?: stringResource(R.string.detail_docs_not_uploaded)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = when (existing?.uploadState) {
                        UploadState.UPLOADED -> MaterialTheme.colorScheme.primary
                        UploadState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Row {
                if (existing?.uploadState == UploadState.UPLOADED && !existing.webViewLink.isNullOrBlank()) {
                    TextButton(onClick = { onOpenLink(existing.webViewLink) }) { Text(stringResource(R.string.action_open)) }
                }
                if (existing?.uploadState == UploadState.FAILED) {
                    TextButton(onClick = { onRetry(existing) }) { Text(stringResource(R.string.action_retry)) }
                    TextButton(onClick = { onCancelPending(existing) }) { Text(stringResource(R.string.action_remove)) }
                }
                TextButton(onClick = { onPickUpload(stage) }, enabled = driveConnected) {
                    Text(stringResource(if (existing == null) R.string.action_upload else R.string.action_replace))
                }
            }
        }
        if (idx < primaryStages.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    Spacer(Modifier.height(Spacing.sm))
    val others = docs.filter { it.stage.activeNormalized() == DocumentStage.OTHER }
    if (others.isNotEmpty()) {
        Text(stringResource(R.string.detail_other_section), style = MaterialTheme.typography.titleSmall)
        others.forEach { doc ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(doc.fileName, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (doc.uploadState == UploadState.UPLOADED && !doc.webViewLink.isNullOrBlank()) {
                    TextButton(onClick = { onOpenLink(doc.webViewLink) }) { Text(stringResource(R.string.action_open)) }
                } else if (doc.uploadState == UploadState.FAILED) {
                    TextButton(onClick = { onRetry(doc) }) { Text(stringResource(R.string.action_retry)) }
                }
            }
        }
    }
    TextButton(onClick = { onPickUpload(DocumentStage.OTHER) }, enabled = driveConnected) {
        Icon(painterResource(R.drawable.ic_add_doc), contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(Spacing.xs))
        Text("Add Other Document")
    }
}

@Composable
private fun CredentialEditDialog(
    initialSubdomain: String,
    initialUserId: String,
    initialPassword: String,
    initialPaymentRef: String,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit
) {
    var subdomain by remember { mutableStateOf(initialSubdomain) }
    var userId by remember { mutableStateOf(initialUserId) }
    var password by remember { mutableStateOf(initialPassword) }
    var ref by remember { mutableStateOf(initialPaymentRef) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.detail_cred_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(value = subdomain, onValueChange = { subdomain = it }, label = { Text(stringResource(R.string.detail_cred_subdomain)) }, singleLine = true)
                OutlinedTextField(value = userId, onValueChange = { userId = it }, label = { Text(stringResource(R.string.detail_cred_user_id)) }, singleLine = true)
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.detail_cred_password)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false)
                )
                OutlinedTextField(value = ref, onValueChange = { ref = it }, label = { Text(stringResource(R.string.detail_cred_payment_ref)) }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(subdomain, userId, password, ref) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@Composable
private fun ExamDetailsDialog(
    initialRoll: String,
    initialVenue: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var roll by remember { mutableStateOf(initialRoll) }
    var venue by remember { mutableStateOf(initialVenue) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.detail_exam_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(value = roll, onValueChange = { roll = it }, label = { Text(stringResource(R.string.detail_roll_label)) }, singleLine = true)
                OutlinedTextField(value = venue, onValueChange = { venue = it }, label = { Text(stringResource(R.string.detail_venue_label)) }, minLines = 2)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(roll, venue) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnePostRuleSection(
    report: com.getajob.tracker.domain.CircularRuleDetectionReport?,
    canOpenCircular: Boolean,
    onOpenCircularPage: (Int?) -> Unit,
    onRetryAnalysis: () -> Unit
) {
    var detailsExpanded by remember { mutableStateOf(false) }
    val status = report?.status
    val isDetected = report?.multiAppPolicy == com.getajob.tracker.domain.MultiAppPolicy.PROHIBITED ||
        status == com.getajob.tracker.domain.RuleDetectionStatus.DETECTED
    val isNoMatch = report?.isVerifiedNoRestriction == true
    val isLegacyUnverifiedNoMatch =
        status == com.getajob.tracker.domain.RuleDetectionStatus.NO_MATCH && !isNoMatch
    val isPending = status == com.getajob.tracker.domain.RuleDetectionStatus.PENDING
    val isConflicting = status == com.getajob.tracker.domain.RuleDetectionStatus.CONFLICTING
    val isCategoryScoped = report?.isCategoryScopedRule == true

    val accentColor = when {
        isDetected -> MaterialTheme.colorScheme.error
        isNoMatch -> MaterialTheme.colorScheme.primary
        isConflicting || isCategoryScoped -> MaterialTheme.colorScheme.tertiary
        isPending -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val chipBgColor = when {
        isDetected -> MaterialTheme.colorScheme.errorContainer
        isNoMatch -> MaterialTheme.colorScheme.secondaryContainer
        isConflicting || isCategoryScoped -> MaterialTheme.colorScheme.tertiaryContainer
        isPending -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val chipContentColor = when {
        isDetected -> MaterialTheme.colorScheme.error
        isNoMatch -> MaterialTheme.colorScheme.onSecondaryContainer
        isConflicting || isCategoryScoped -> MaterialTheme.colorScheme.onTertiaryContainer
        isPending -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusText = when {
        isDetected -> "Restriction detected"
        isNoMatch -> "No restriction"
        isPending -> "Checking"
        isConflicting -> "Conflicting clauses"
        isCategoryScoped -> "Category-specific"
        else -> "Unable to verify"
    }
    val fullOutcomeLabel = when {
        isDetected -> "Restriction detected"
        isNoMatch -> "No restriction detected"
        isPending -> "Analysis pending"
        isConflicting -> "Conflicting statements"
        isCategoryScoped -> "Category-specific rule"
        else -> "Unable to verify"
    }
    val statusIconRes = when {
        isDetected -> R.drawable.ic_warning
        isNoMatch -> R.drawable.ic_check_circle
        isConflicting -> R.drawable.ic_warning
        isCategoryScoped -> R.drawable.ic_help_circle
        else -> R.drawable.ic_help_circle
    }

    val summarySentence = when {
        isDetected && report?.hasConditionalRestriction == true ->
            "Restriction found with conditional or exception wording nearby. Read the full clause."
        isDetected ->
            "Applicants are restricted to a single post in this circular."
        isNoMatch ->
            com.getajob.tracker.domain.CircularRuleDetectionReport.NO_RESTRICTION_MESSAGE
        isPending ->
            "Checking circular pages for one-post restrictions…"
        isConflicting ->
            "Both restriction and permission statements were found. Review before applying."
        isCategoryScoped ->
            report?.note?.takeIf { it.isNotBlank() }
                ?: "Rule appears limited to a specific candidate category. Verify if it applies to you."
        isLegacyUnverifiedNoMatch ->
            "Previous analysis did not verify all pages. Open the circular to re-check."
        !report?.verificationReason.isNullOrBlank() ->
            report!!.verificationReason!!
        !report?.note.isNullOrBlank() ->
            report!!.note
        canOpenCircular ->
            "Some circular content could not be verified. Open the circular to analyze."
        else ->
            "Circular PDF is not available yet."
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )

        // Header row: quiet section title + compact icon+label status pill (never color alone).
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = "One-post application rule",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterVertically)
            )
            androidx.compose.material3.Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = chipBgColor
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (isPending) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.75.dp,
                            color = chipContentColor
                        )
                    } else {
                        Icon(
                            painter = painterResource(statusIconRes),
                            contentDescription = null,
                            tint = chipContentColor,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = chipContentColor
                    )
                }
            }
        }

        // One concise explanatory sentence.
        Text(
            text = summarySentence,
            style = MaterialTheme.typography.bodySmall,
            color = if (isDetected || isConflicting) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )

        // Slim accent-striped evidence quote(s) preserving exact original Bengali/English text.
        if (!isPending && (isDetected || isConflicting || isCategoryScoped)) {
            val restrictionItem = report?.primaryMultiAppWarning
            val permissionItem = report?.conflictingEvidence?.firstOrNull()
            if (restrictionItem != null) {
                val quote = restrictionItem.matchedLineText?.takeIf { it.isNotBlank() }
                    ?: restrictionItem.matchedSnippet.takeIf { it.isNotBlank() }
                    ?: restrictionItem.phrase
                RuleEvidenceLine(
                    label = if (isConflicting || isCategoryScoped) "Restriction · Page ${restrictionItem.pageNumber}" else "Page ${restrictionItem.pageNumber}",
                    quote = quote,
                    barColor = MaterialTheme.colorScheme.error,
                    onClick = if (canOpenCircular) {
                        { onOpenCircularPage(restrictionItem.pageNumber) }
                    } else null
                )
            }
            if (permissionItem != null && (isConflicting || isCategoryScoped)) {
                val permQuote = permissionItem.matchedLineText?.takeIf { it.isNotBlank() }
                    ?: permissionItem.matchedSnippet.takeIf { it.isNotBlank() }
                    ?: permissionItem.phrase
                RuleEvidenceLine(
                    label = "Permission · Page ${permissionItem.pageNumber}",
                    quote = permQuote,
                    barColor = MaterialTheme.colorScheme.tertiary,
                    onClick = if (canOpenCircular) {
                        { onOpenCircularPage(permissionItem.pageNumber) }
                    } else null
                )
            }
        }

        // Quiet coverage & timestamp line (omitted while pending so stale data never misleads).
        if (!isPending && report != null) {
            val metaParts = buildList {
                if (report.totalPages > 0) {
                    val coverageSuffix = if (!report.coverageComplete || report.lowConfidencePages.isNotEmpty()) {
                        " (incomplete)"
                    } else ""
                    add("${report.pagesProcessed}/${report.totalPages} pages$coverageSuffix")
                } else {
                    add("Pages not verified")
                }
                if (report.analyzedAtEpochMillis > 0L) {
                    add(LocaleFormatters.formatFullDateTime(report.analyzedAtEpochMillis))
                }
            }
            Text(
                text = metaParts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Compact action row with accessible touch targets and narrow-screen wrapping.
        if (!isPending) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                when {
                    isDetected && canOpenCircular -> {
                        val pageNum = report?.primaryMultiAppWarning?.pageNumber ?: 1
                        TextButton(
                            onClick = { onOpenCircularPage(pageNum) },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = "View restriction in circular",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = accentColor
                            )
                            Spacer(Modifier.width(2.dp))
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    (isConflicting || isCategoryScoped) && canOpenCircular -> {
                        val targetPage = report?.primaryMultiAppWarning?.pageNumber
                            ?: report?.conflictingEvidence?.firstOrNull()?.pageNumber
                            ?: 1
                        TextButton(
                            onClick = { onOpenCircularPage(targetPage) },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = "Open circular",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = accentColor
                            )
                        }
                    }
                    !isNoMatch -> {
                        if (report != null && report.canUserRetry && canOpenCircular) {
                            TextButton(
                                onClick = onRetryAnalysis,
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                                modifier = Modifier.heightIn(min = 38.dp)
                            ) {
                                Text(
                                    text = "Retry",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (canOpenCircular) {
                            TextButton(
                                onClick = { onOpenCircularPage(null) },
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                                modifier = Modifier.heightIn(min = 38.dp)
                            ) {
                                Text(
                                    text = "Open circular",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (report != null) {
                    TextButton(
                        onClick = { detailsExpanded = !detailsExpanded },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 38.dp)
                    ) {
                        Text(
                            text = if (detailsExpanded) "Hide details" else "Details",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (report != null) {
                AnimatedVisibility(visible = detailsExpanded) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = Spacing.xs)
                    ) {
                        val pagesText = if (report.totalPages > 0) {
                            "${report.pagesProcessed} / ${report.totalPages}"
                        } else {
                            "Not started"
                        }
                        RuleDetailMetaRow("Pages processed", pagesText)
                        RuleDetailMetaRow("Outcome", fullOutcomeLabel)
                        if (report.meanOcrConfidence != null) {
                            RuleDetailMetaRow("OCR confidence", "~${report.meanOcrConfidence}%")
                        }
                        if (report.unreadablePages.isNotEmpty()) {
                            RuleDetailMetaRow("Unreadable pages", report.unreadablePages.sorted().joinToString(", "))
                        }
                        if (report.failedPages.isNotEmpty()) {
                            RuleDetailMetaRow("Failed pages", report.failedPages.sorted().joinToString(", "))
                        }
                        if (report.lowConfidencePages.isNotEmpty()) {
                            RuleDetailMetaRow("Low-confidence pages", report.lowConfidencePages.sorted().joinToString(", "))
                        }
                        if (report.isDeterministicPageLimit) {
                            RuleDetailMetaRow("Page limit", "16-page automatic limit reached; review remaining pages manually.")
                        }
                        if (!report.verificationReason.isNullOrBlank()) {
                            RuleDetailMetaRow("Reason", report.verificationReason)
                        }
                        if (report.analyzedAtEpochMillis > 0L) {
                            RuleDetailMetaRow("Last analyzed", LocaleFormatters.formatFullDateTime(report.analyzedAtEpochMillis))
                        }
                    }
                }
            }
        }

        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
private fun RuleEvidenceLine(
    label: String,
    quote: String,
    barColor: androidx.compose.ui.graphics.Color,
    onClick: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
            )
            .padding(vertical = 2.dp)
            .height(IntrinsicSize.Min)
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(
                    color = barColor,
                    shape = MaterialTheme.shapes.extraSmall
                )
        )
        Spacer(Modifier.width(Spacing.sm))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "“$quote”",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RuleDetailMetaRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = "$label:",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
    }
}
