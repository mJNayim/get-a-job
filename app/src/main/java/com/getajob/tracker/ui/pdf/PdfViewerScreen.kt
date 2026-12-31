package com.getajob.tracker.ui.pdf

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.drawscope.Stroke
import com.getajob.tracker.domain.DetectedCircularRule
import com.getajob.tracker.domain.NormalizedRect
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.doc.BengaliOcrModelState
import com.getajob.tracker.domain.RuleDetectionStatus
import com.getajob.tracker.domain.RuleMatchQuality
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import kotlinx.coroutines.launch

/**
 * Built-in Android PDF Viewer (Pass H Part 10 + Part 12):
 * - Native `PdfRenderer` with bounded LRU bitmap caching
 * - Vertical scroll + pinch-to-zoom + double-tap reset
 * - Page counter & jump controls
 * - Search inside text/OCR-backed PDFs
 * - Share via FileProvider + Save copy via SAF
 * - On-demand Bengali OCR Circular Rule Detection (with clear verification notice)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewerScreen(
    title: String,
    isCircular: Boolean,
    viewModel: PdfViewerViewModel,
    initialPage: Int? = null,
    highlightRulePage: Int? = null,
    onBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    var showSearchBar by remember { mutableStateOf(false) }
    var showRulesPanel by remember { mutableStateOf(highlightRulePage != null) }
    var didJumpToInitialPage by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val isZoomed = zoomScale > 1.02f

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri: Uri? ->
        if (uri != null) viewModel.saveCopyToUri(uri)
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    LaunchedEffect(state.pageCount, initialPage) {
        if (!didJumpToInitialPage && initialPage != null && state.pageCount > 0) {
            didJumpToInitialPage = true
            val targetIdx = (initialPage - 1).coerceIn(0, state.pageCount - 1)
            listState.scrollToItem(targetIdx)
        }
    }

    val currentPage by remember {
        derivedStateOf { (listState.firstVisibleItemIndex + 1).coerceAtLeast(1) }
    }

    val sharePdf: () -> Unit = {
        state.pdfFile?.let { file ->
            runCatching {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Share PDF"))
            }.onFailure {
                scope.launch { snackbarHostState.showSnackbar("Unable to share PDF file.") }
            }
        }
    }

    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val targetWidthPx = remember(config.screenWidthDp, density.density) {
        (config.screenWidthDp * density.density).toInt().coerceIn(720, 1440)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.pageCount > 0) {
                            val badge = if (state.usedCachedCopy) " · Cached" else ""
                            Text(
                                text = "Page $currentPage / ${state.pageCount}$badge",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                    }
                },
                actions = {
                    if (state.pageCount > 0) {
                        IconButton(onClick = { showSearchBar = !showSearchBar }) {
                            Icon(painterResource(R.drawable.ic_search), contentDescription = "Search PDF")
                        }
                        IconButton(onClick = sharePdf) {
                            Icon(painterResource(R.drawable.ic_share), contentDescription = "Share PDF")
                        }
                        IconButton(onClick = {
                            val safeName = title.replace(Regex("""[^A-Za-z0-9._\-]+"""), "_").take(40).ifBlank { "document" }
                            saveLauncher.launch("$safeName.pdf")
                        }) {
                            Icon(painterResource(R.drawable.ic_download), contentDescription = "Save PDF copy")
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedVisibility(visible = showSearchBar) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            OutlinedTextField(
                                value = state.searchQuery,
                                onValueChange = viewModel::updateSearchQuery,
                                placeholder = { Text("Search inside PDF…") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { viewModel.runSearch() }),
                                modifier = Modifier.weight(1f)
                            )
                            Button(onClick = viewModel::runSearch, enabled = !state.isSearching) {
                                Text("Find")
                            }
                        }
                        if (state.isSearching) {
                            Spacer(Modifier.height(Spacing.xs))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        state.searchNote?.let { note ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(note, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                if (state.matchingPages.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            val firstHit = (state.matchingPages.first() - 1).coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
                                            scope.launch { listState.animateScrollToItem(firstHit) }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) { Text("Jump") }
                                }
                            }
                        }
                    }
                }
            }

            // Compact expandable one-post rule strip maximizing PDF viewing area.
            if (isCircular && state.pageCount > 0) {
                val report = state.ruleReport
                val isDetected = report?.status == RuleDetectionStatus.DETECTED
                val isNoMatch = report?.isVerifiedNoRestriction == true
                val isConflicting = report?.status == RuleDetectionStatus.CONFLICTING
                val isCategoryScoped = report?.isCategoryScopedRule == true
                val isPending = report?.status == RuleDetectionStatus.PENDING || state.isScanningRules
                val isFailedOrUnverified = report != null && !isPending && !isDetected && !isNoMatch && !isConflicting && !isCategoryScoped
                val targetRestrictionPage = (report?.primaryMultiAppWarning?.pageNumber
                    ?: report?.conflictingEvidence?.firstOrNull()?.pageNumber
                    ?: 1).coerceIn(1, state.pageCount.coerceAtLeast(1))
                val barIconRes = when {
                    isDetected || isConflicting -> R.drawable.ic_warning
                    isNoMatch -> R.drawable.ic_check_circle
                    else -> R.drawable.ic_help_circle
                }
                val barTint = when {
                    isDetected -> MaterialTheme.colorScheme.error
                    isNoMatch -> MaterialTheme.colorScheme.primary
                    isConflicting || isCategoryScoped -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val barLabel = when {
                    state.isScanningRules -> state.ruleScanProgress ?: "Analyzing circular…"
                    isPending -> "Analyzing one-post rule…"
                    isDetected -> "Possible one-post restriction · p.$targetRestrictionPage"
                    isNoMatch -> "No matching restriction found"
                    isConflicting -> "Conflicting clauses · Review"
                    isCategoryScoped -> "Category-specific rule · p.$targetRestrictionPage"
                    isFailedOrUnverified -> "Unable to verify"
                    else -> "One-post rule not checked"
                }
                val goToPage: (Int) -> Unit = { pageNum ->
                    zoomScale = 1f
                    offsetX = 0f
                    offsetY = 0f
                    val idx = (pageNum - 1).coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
                    scope.launch { listState.animateScrollToItem(idx) }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = 4.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 42.dp)
                                    .then(
                                        if (report != null) {
                                            Modifier.clickable { showRulesPanel = !showRulesPanel }
                                        } else Modifier
                                    )
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                if (isPending) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 1.75.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(barIconRes),
                                        contentDescription = null,
                                        tint = barTint,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                                Text(
                                    text = barLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        lineHeight = 16.sp
                                    ),
                                    color = if (isDetected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (report != null && !state.isScanningRules) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_expand_more),
                                        contentDescription = if (showRulesPanel) "Collapse details" else "Expand details",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .rotate(if (showRulesPanel) 180f else 0f)
                                    )
                                }
                            }
                            if (!state.isScanningRules && !isPending) {
                                if (isDetected || isConflicting || isCategoryScoped) {
                                    TextButton(
                                        onClick = {
                                            showRulesPanel = true
                                            goToPage(targetRestrictionPage)
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        modifier = Modifier.heightIn(min = 36.dp)
                                    ) {
                                        Text(
                                            text = "Go to restriction",
                                            maxLines = 1,
                                            softWrap = false,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (isDetected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
                                        )
                                    }
                                } else {
                                    TextButton(
                                        onClick = {
                                            showRulesPanel = true
                                            viewModel.scanBengaliCircularRules()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        modifier = Modifier.heightIn(min = 36.dp)
                                    ) {
                                        Text(
                                            text = when {
                                                report == null -> "Analyze"
                                                isFailedOrUnverified -> "Retry"
                                                else -> "Re-scan"
                                            },
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold)
                                        )
                                    }
                                }
                            }
                        }

                        AnimatedVisibility(visible = showRulesPanel && report != null) {
                            val activeReport = report!!
                            val evidenceItems = if (isDetected || isConflicting || isCategoryScoped) {
                                activeReport.matches + activeReport.conflictingEvidence
                            } else emptyList()
                            Column(
                                modifier = Modifier
                                    .padding(bottom = Spacing.xs)
                                    .heightIn(max = 176.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                            ) {
                                evidenceItems.forEach { m ->
                                    val barColor = if (m.isMultiAppRestriction) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.tertiary
                                    }
                                    val validBox = PdfViewerViewModel.isValidNormalizedRect(m.boundingBox)
                                    val coordNote = if (validBox) "Passage highlighted" else "Page match · exact location unavailable"
                                    val kind = if (m.isMultiAppRestriction) "Restriction" else "Permission"
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { goToPage(m.pageNumber) }
                                            .padding(vertical = 2.dp)
                                            .height(IntrinsicSize.Min)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .width(3.dp)
                                                .fillMaxHeight()
                                                .background(barColor, MaterialTheme.shapes.extraSmall)
                                        )
                                        Spacer(Modifier.width(Spacing.sm))
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = "“${m.matchedLineText?.takeIf { it.isNotBlank() } ?: m.phrase}”",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = "$kind · p.${m.pageNumber} · $coordNote",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }

                                val detailMessage = when {
                                    isPending -> null
                                    isNoMatch -> "No matching restriction found in ${activeReport.pagesProcessed}/${activeReport.totalPages} analyzed pages. Automated OCR cannot guarantee absence — please verify the circular."
                                    isDetected -> "Automated OCR finding — verify the clause directly in the circular."
                                    !activeReport.verificationReason.isNullOrBlank() &&
                                        activeReport.verificationReason != activeReport.note ->
                                        activeReport.verificationReason
                                    else -> activeReport.note
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = detailMessage ?: activeReport.note,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (!state.isScanningRules && !isPending && (isDetected || isConflicting || isCategoryScoped)) {
                                        TextButton(
                                            onClick = { viewModel.scanBengaliCircularRules() },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.heightIn(min = 32.dp)
                                        ) { Text("Re-scan", style = MaterialTheme.typography.labelSmall) }
                                    }
                                    TextButton(
                                        onClick = { showRulesPanel = false },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.heightIn(min = 32.dp)
                                    ) { Text("Hide", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                    }
                }
            }

            when {
                state.isLoading -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(Spacing.md))
                        Text(state.loadingLabel, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                state.error != null -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(Spacing.xl),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Unable to open PDF", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(Spacing.xs))
                        Text(
                            text = state.error.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(Spacing.md))
                        OutlinedButton(onClick = viewModel::retry) {
                            Text("Retry")
                        }
                    }
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clipToBounds()
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                            .onSizeChanged { viewportSize = it }
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onDoubleTap = { tapOffset ->
                                        if (zoomScale > 1.05f) {
                                            zoomScale = 1f
                                            offsetX = 0f
                                            offsetY = 0f
                                        } else {
                                            val targetZoom = 2.25f
                                            val w = viewportSize.width.toFloat().coerceAtLeast(1f)
                                            val h = viewportSize.height.toFloat().coerceAtLeast(1f)
                                            val maxX = ((w * (targetZoom - 1f)) / 2f).coerceAtLeast(0f)
                                            val maxY = ((h * (targetZoom - 1f)) / 2f).coerceAtLeast(0f)
                                            // Center zoom around user's double-tap point!
                                            offsetX = ((w / 2f - tapOffset.x) * (targetZoom - 1f)).coerceIn(-maxX, maxX)
                                            offsetY = ((h / 2f - tapOffset.y) * (targetZoom - 1f)).coerceIn(-maxY, maxY)
                                            zoomScale = targetZoom
                                        }
                                    }
                                )
                            }
                            .pointerInput(viewportSize) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    do {
                                        val event = awaitPointerEvent()
                                        val pointerCount = event.changes.count { it.pressed }
                                        val isPinching = pointerCount >= 2
                                        if (isPinching || zoomScale > 1.02f) {
                                            val zoomChange = event.calculateZoom()
                                            val panChange = event.calculatePan()
                                            val centroid = event.calculateCentroid(useCurrent = true)
                                            val oldZoom = zoomScale
                                            val newZoom = (oldZoom * zoomChange).coerceIn(1f, 4f)
                                            val w = viewportSize.width.toFloat().coerceAtLeast(1f)
                                            val h = viewportSize.height.toFloat().coerceAtLeast(1f)
                                            if (newZoom <= 1.02f) {
                                                zoomScale = 1f
                                                offsetX = 0f
                                                offsetY = 0f
                                            } else {
                                                val maxX = ((w * (newZoom - 1f)) / 2f).coerceAtLeast(0f)
                                                val maxY = ((h * (newZoom - 1f)) / 2f).coerceAtLeast(0f)
                                                val ratio = newZoom / oldZoom
                                                val cx = w / 2f
                                                val cy = h / 2f
                                                val focusShiftX = if (centroid.x.isFinite()) (centroid.x - cx) * (1f - ratio) else 0f
                                                val focusShiftY = if (centroid.y.isFinite()) (centroid.y - cy) * (1f - ratio) else 0f
                                                offsetX = (offsetX * ratio + focusShiftX + panChange.x).coerceIn(-maxX, maxX)
                                                offsetY = (offsetY * ratio + focusShiftY + panChange.y).coerceIn(-maxY, maxY)
                                                zoomScale = newZoom
                                            }
                                            event.changes.forEach { ch ->
                                                if (ch.positionChanged()) ch.consume()
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                    ) {
                        LazyColumn(
                            state = listState,
                            userScrollEnabled = !isZoomed,
                            contentPadding = PaddingValues(vertical = Spacing.sm, horizontal = Spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    transformOrigin = TransformOrigin.Center
                                    scaleX = zoomScale
                                    scaleY = zoomScale
                                    translationX = offsetX
                                    translationY = offsetY
                                }
                        ) {
                            items(state.pageCount, key = { it }) { pageIndex ->
                                val pageNum = pageIndex + 1
                                val pageRules = state.ruleReport?.matches
                                    ?.filter { it.pageNumber == pageNum }
                                    .orEmpty()
                                val pageRuleBoxes = pageRules.mapNotNull { it.boundingBox }
                                    .filter { PdfViewerViewModel.isValidNormalizedRect(it) }
                                PdfPageTile(
                                    pageIndex = pageIndex,
                                    targetWidthPx = targetWidthPx,
                                    highlighted = pageNum in state.matchingPages,
                                    ruleHighlighted = pageRules.isNotEmpty() || pageNum == highlightRulePage,
                                    highlightBoxes = pageRuleBoxes,
                                    render = { viewModel.renderPage(pageIndex, targetWidthPx) }
                                )
                            }
                        }

                        // Pass I.2 Phase 6: Clear one-tap Reset Zoom recovery pill whenever zoomed in.
                        if (isZoomed) {
                            Surface(
                                onClick = {
                                    zoomScale = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                },
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
                                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = Spacing.md)
                            ) {
                                Text(
                                    text = "Reset Zoom (${"%.1f".format(zoomScale)}× → 1×)",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs + 2.dp)
                                )
                            }
                        }
                    }

                    // Bottom quick page navigation bar.
                    if (state.pageCount > 1) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.md, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = {
                                        val prev = (currentPage - 2).coerceAtLeast(0)
                                        scope.launch { listState.animateScrollToItem(prev) }
                                    },
                                    enabled = currentPage > 1
                                ) { Text("Previous") }
                                Text(
                                    text = "$currentPage / ${state.pageCount}",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                                )
                                TextButton(
                                    onClick = {
                                        val next = currentPage.coerceAtMost(state.pageCount - 1)
                                        scope.launch { listState.animateScrollToItem(next) }
                                    },
                                    enabled = currentPage < state.pageCount
                                ) { Text("Next") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfPageTile(
    pageIndex: Int,
    targetWidthPx: Int,
    highlighted: Boolean,
    ruleHighlighted: Boolean = false,
    highlightBoxes: List<NormalizedRect> = emptyList(),
    render: suspend () -> Bitmap?
) {
    var bitmap by remember(pageIndex, targetWidthPx) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(pageIndex, targetWidthPx) {
        bitmap = render()
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = androidx.compose.ui.graphics.Color.White,
        border = when {
            ruleHighlighted && highlightBoxes.isEmpty() -> BorderStroke(2.dp, ComposeColor(0xFFD50000))
            highlighted -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            else -> BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Page ${pageIndex + 1}",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth()
                )
                if (highlightBoxes.isNotEmpty()) {
                    Canvas(modifier = Modifier.matchParentSize()) {
                        val fill = ComposeColor(0x3DFF1744)
                        val stroke = ComposeColor(0xCCD50000)
                        for (rect in highlightBoxes) {
                            val padX = size.width * 0.008f
                            val padY = size.height * 0.004f
                            val l = (rect.left * size.width - padX).coerceAtLeast(0f)
                            val t = (rect.top * size.height - padY).coerceAtLeast(0f)
                            val r = (rect.right * size.width + padX).coerceAtMost(size.width)
                            val b = (rect.bottom * size.height + padY).coerceAtMost(size.height)
                            if (r > l && b > t) {
                                drawRect(
                                    color = fill,
                                    topLeft = Offset(l, t),
                                    size = Size(r - l, b - t)
                                )
                                drawRect(
                                    color = stroke,
                                    topLeft = Offset(l, t),
                                    size = Size(r - l, b - t),
                                    style = Stroke(width = 3f)
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.707f),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            }
        }
    }
}
