package com.getajob.tracker.ui

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.getajob.tracker.R
import com.getajob.tracker.data.prefs.ScanSettings
import com.getajob.tracker.di.AppContainer
import com.getajob.tracker.ui.components.UpdateBanner
import com.getajob.tracker.ui.detail.JobDetailScreen
import com.getajob.tracker.ui.detail.JobDetailViewModel
import com.getajob.tracker.ui.docs.DocumentsScreen
import com.getajob.tracker.ui.docs.DocumentsViewModel
import com.getajob.tracker.ui.feed.FeedScreen
import com.getajob.tracker.ui.feed.FeedViewModel
import com.getajob.tracker.ui.feed.HomeBannerEvent
import com.getajob.tracker.ui.history.ScanHistoryScreen
import com.getajob.tracker.ui.kit.KitViewModel
import com.getajob.tracker.ui.kit.MyProfileScreen
import com.getajob.tracker.ui.navigation.AppDestination
import com.getajob.tracker.ui.navigation.isTopLevel
import com.getajob.tracker.ui.navigation.topLevelTabs
import com.getajob.tracker.ui.pdf.PdfViewerScreen
import com.getajob.tracker.ui.pdf.PdfViewerViewModel
import com.getajob.tracker.ui.pipeline.PipelineScreen
import com.getajob.tracker.ui.settings.AboutScreen
import com.getajob.tracker.ui.settings.AppearanceSettingsScreen
import com.getajob.tracker.ui.settings.DriveAccountScreen
import com.getajob.tracker.ui.settings.MoreScreen
import com.getajob.tracker.ui.settings.ScanSettingsScreen
import com.getajob.tracker.ui.settings.SettingsViewModel
import com.getajob.tracker.ui.theme.GetAJobTheme
import kotlinx.coroutines.launch

@Composable
fun MainScreen(
    container: AppContainer,
    sharedDocumentUri: Uri? = null,
    onSharedDocumentConsumed: () -> Unit = {},
    sharedSmsText: String? = null,
    onSharedSmsConsumed: () -> Unit = {},
    openDestinationExtra: String? = null,
    onOpenDestinationConsumed: () -> Unit = {},
    openPostIdExtra: String? = null,
    onOpenPostIdConsumed: () -> Unit = {}
) {
    val settings by container.settingsRepository.settingsFlow
        .collectAsStateWithLifecycle(initialValue = ScanSettings())

    GetAJobTheme(themeMode = settings.themeMode) {
        MainScreenContent(
            container = container,
            dismissedUpdateVersion = settings.dismissedUpdateVersion,
            sharedDocumentUri = sharedDocumentUri,
            onSharedDocumentConsumed = onSharedDocumentConsumed,
            sharedSmsText = sharedSmsText,
            onSharedSmsConsumed = onSharedSmsConsumed,
            openDestinationExtra = openDestinationExtra,
            onOpenDestinationConsumed = onOpenDestinationConsumed,
            openPostIdExtra = openPostIdExtra,
            onOpenPostIdConsumed = onOpenPostIdConsumed
        )
    }
}

@Composable
private fun MainScreenContent(
    container: AppContainer,
    dismissedUpdateVersion: String?,
    sharedDocumentUri: Uri?,
    onSharedDocumentConsumed: () -> Unit,
    sharedSmsText: String?,
    onSharedSmsConsumed: () -> Unit,
    openDestinationExtra: String?,
    onOpenDestinationConsumed: () -> Unit,
    openPostIdExtra: String?,
    onOpenPostIdConsumed: () -> Unit
) {
    val vaultKeyError by container.cryptoManager.vaultKeyError.collectAsStateWithLifecycle()

    // S1: Fail-closed UI if encrypted DB key cannot be unlocked.
    if (vaultKeyError != null) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(28.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.vault_error_title), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                Text(
                    text = vaultKeyError.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.vault_error_footer),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val updateState by container.appUpdateController.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(dismissedUpdateVersion) {
        container.appUpdateController.syncDismissedVersion(dismissedUpdateVersion)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    container.circularPreloadManager.onAppResumed()
                    container.appUpdateController.refreshInstallPermissionState()
                    container.appUpdateController.checkForUpdateIfDue(source = "foreground_resume")
                }
                Lifecycle.Event.ON_STOP -> container.circularPreloadManager.onAppBackgrounded()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = { msg ->
        uiScope.launch { snackbarHostState.showSnackbar(msg) }
    }
    val backStack = rememberNavBackStack(AppDestination.Home)
    val current = backStack.lastOrNull() as? AppDestination
    val showBottomBar = current?.isTopLevel() == true
    // Pass G: Remove reload/refresh button from Applications; keep strictly on Home.
    val showScanFab = current == AppDestination.Home

    val homeListState = rememberLazyListState()
    val applicationsListState = rememberLazyListState()
    var requestedAppsTab by remember { mutableStateOf(com.getajob.tracker.domain.ApplicationsTab.SAVED) }

    val feedViewModel: FeedViewModel = viewModel(
        factory = FeedViewModel.factory(
            jobRepository = container.jobRepository,
            settingsRepository = container.settingsRepository,
            profileRepository = container.formFillKitRepository,
            preloadManager = container.circularPreloadManager,
            circularRuleCache = container.circularRuleCache,
            sharedCircularStore = container.sharedCircularStore,
            onRequestBackgroundPreload = { trigger ->
                com.getajob.tracker.worker.CircularPreloadWorker.enqueue(
                    context = context.applicationContext,
                    triggerSource = trigger
                )
            }
        )
    )
    val feedState by feedViewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        val online = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context).isConnected
        feedViewModel.refreshOnForegroundIfNeeded(isOnline = online)
        container.appUpdateController.checkForUpdateIfDue(source = "app_launch")
    }
    DisposableEffect(lifecycleOwner, feedViewModel) {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                feedViewModel.onConnectivityRestored(isOnline = true)
            }
        }
        runCatching { cm?.registerDefaultNetworkCallback(netCallback) }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val online = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context).isConnected
                feedViewModel.refreshOnForegroundIfNeeded(isOnline = online)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { cm?.unregisterNetworkCallback(netCallback) }
        }
    }

    val documentsViewModel: DocumentsViewModel = viewModel(
        factory = DocumentsViewModel.factory(
            jobRepository = container.jobRepository,
            profileRepository = container.formFillKitRepository,
            settingsRepository = container.settingsRepository,
            pendingUploadCache = container.pendingUploadCache,
            driveApiClient = container.driveApiClient,
            driveAuthManager = container.driveAuthManager,
            applicantCopyClient = container.teletalkApplicantCopyClient,
            portalDownloadService = container.portalDocumentDownloadService,
            documentTextPipeline = container.documentTextPipeline,
            documentUploadService = container.documentUploadService,
            recruitmentDeletionService = container.recruitmentDeletionService,
            uploadFailureStore = container.uploadFailureStore
        )
    )
    val kitViewModel: KitViewModel = viewModel(
        factory = KitViewModel.factory(
            repository = container.formFillKitRepository,
            settingsRepository = container.settingsRepository,
            jobRepository = container.jobRepository,
            pendingUploadCache = container.pendingUploadCache,
            driveApiClient = container.driveApiClient,
            driveAuthManager = container.driveAuthManager
        )
    )
    val settingsViewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(
            settingsRepository = container.settingsRepository,
            scanScheduler = container.scanScheduler,
            scanNotifier = container.scanNotifier,
            driveAuthManager = container.driveAuthManager,
            pendingUploadCache = container.pendingUploadCache,
            jobRepository = container.jobRepository,
            formFillKitRepository = container.formFillKitRepository,
            driveApiClient = container.driveApiClient,
            driveBackupScheduler = container.driveBackupScheduler,
            cryptoManager = container.cryptoManager,
            backupRecoveryStore = container.backupRecoveryStore,
            circularRuleCache = container.circularRuleCache,
            onDriveReconnected = {
                uiScope.launch {
                    container.resumePendingDriveWorkAfterReconnect(context.applicationContext)
                }
            }
        )
    )

    // Route shared PDF / image from Android share sheet directly to Documents Smart Import.
    LaunchedEffect(sharedDocumentUri) {
        val uri = sharedDocumentUri ?: return@LaunchedEffect
        backStack.clear()
        backStack.add(AppDestination.Home)
        backStack.add(AppDestination.Documents)
        documentsViewModel.startSmartImport(context, uri)
        onSharedDocumentConsumed()
    }

    // Route shared SMS text (e.g. Teletalk 16222 password SMS) securely to Documents credential review.
    LaunchedEffect(sharedSmsText) {
        val text = sharedSmsText ?: return@LaunchedEffect
        backStack.clear()
        backStack.add(AppDestination.Home)
        backStack.add(AppDestination.Documents)
        documentsViewModel.startSharedSmsImport(text)
        onSharedSmsConsumed()
    }

    // Route notification tap for a single new post directly to its JobDetail screen.
    LaunchedEffect(openPostIdExtra) {
        val postId = openPostIdExtra?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        backStack.clear()
        backStack.add(AppDestination.Home)
        backStack.add(AppDestination.JobDetail(postId))
        onOpenPostIdConsumed()
    }

    // Route notification tap extras (Unseen filter or Scan History).
    LaunchedEffect(openDestinationExtra) {
        when (openDestinationExtra) {
            com.getajob.tracker.worker.ScanNotifier.OPEN_DEST_UNSEEN -> {
                backStack.clear()
                backStack.add(AppDestination.Home)
                feedViewModel.selectFilter(com.getajob.tracker.domain.FeedFilter.UNSEEN)
                onOpenDestinationConsumed()
            }
            com.getajob.tracker.worker.ScanNotifier.OPEN_DEST_HISTORY -> {
                backStack.clear()
                backStack.add(AppDestination.Home)
                backStack.add(AppDestination.ScanHistory)
                onOpenDestinationConsumed()
            }
            com.getajob.tracker.worker.ScanNotifier.OPEN_DEST_UPDATES -> {
                backStack.clear()
                backStack.add(AppDestination.Home)
                backStack.add(AppDestination.More)
                backStack.add(AppDestination.Updates)
                // Avoid redundant requests if the detected release is already loaded; otherwise refresh safely.
                if (container.appUpdateController.uiState.value.availableRelease == null) {
                    container.appUpdateController.checkForUpdateIfDue(
                        minIntervalMillis = 0L,
                        source = "notification_tap"
                    )
                }
                onOpenDestinationConsumed()
            }
        }
    }

    // Concise scan completion / failure feedback from the bottom-right Scan Now FAB.
    val scanFeedback = when (val ev = feedState.bannerEvent) {
        is HomeBannerEvent.BaselineSync -> stringResource(R.string.home_scan_baseline_msg, ev.totalFetched, ev.qualifyingCount)
        is HomeBannerEvent.DeltaSync -> stringResource(R.string.home_scan_delta_msg, ev.totalFetched, ev.newQualifying)
        is HomeBannerEvent.ScanFailed -> stringResource(R.string.home_scan_failed_msg, ev.status)
        HomeBannerEvent.AllMarkedSeen -> stringResource(R.string.home_marked_seen_msg)
        HomeBannerEvent.PostHidden -> stringResource(R.string.home_hidden_msg)
        null -> null
    }
    LaunchedEffect(scanFeedback) {
        val msg = scanFeedback ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        feedViewModel.clearBannerEvent()
    }

    val popBack: () -> Unit = {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }
    val navigateTab: (AppDestination) -> Unit = { dest ->
        if (current != dest) {
            backStack.clear()
            backStack.add(AppDestination.Home)
            if (dest != AppDestination.Home) backStack.add(dest)
        }
    }
    val openDetail: (String) -> Unit = { postPrimaryId ->
        val dest = AppDestination.JobDetail(postPrimaryId)
        if (backStack.lastOrNull() != dest) {
            backStack.add(dest)
        }
    }
    val openPdfViewer: (String, String?, String?, String?, String?, Boolean, Int?, Int?) -> Unit =
        { title, postId, remoteUrl, driveFileId, localPath, isCircular, initialPage, highlightRulePage ->
            backStack.add(
                AppDestination.PdfViewer(
                    title = title,
                    postPrimaryId = postId,
                    remoteUrl = remoteUrl,
                    driveFileId = driveFileId,
                    localFilePath = localPath,
                    isCircular = isCircular,
                    initialPage = initialPage,
                    highlightRulePage = highlightRulePage
                )
            )
        }

    val fabCd = stringResource(R.string.home_scan_fab_cd)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (showScanFab) {
                FloatingActionButton(
                    onClick = {
                        if (!feedState.isScanning) {
                            feedViewModel.scanNow()
                            container.appUpdateController.checkForUpdateIfDue(
                                minIntervalMillis = 5L * 60L * 1000L,
                                source = "feed_refresh"
                            )
                        }
                    },
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    elevation = FloatingActionButtonDefaults.elevation(
                        defaultElevation = 4.dp,
                        pressedElevation = 6.dp
                    ),
                    modifier = Modifier
                        .size(56.dp)
                        .semantics { contentDescription = fabCd }
                ) {
                    AnimatedContent(
                        targetState = feedState.isScanning,
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                        label = "scan_fab_state"
                    ) { scanning ->
                        if (scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = null,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (showBottomBar) {
                Column(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    UpdateBanner(
                        state = updateState,
                        onUpdate = { container.appUpdateController.startDownload() },
                        onLater = { container.appUpdateController.dismissBannerForCurrentRelease() },
                        onInstall = { container.appUpdateController.requestInstall() },
                        onRetry = { container.appUpdateController.retryDownload() },
                        onDismissFailure = { container.appUpdateController.dismissBannerForCurrentRelease() }
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 0.dp
                    ) {
                        topLevelTabs.forEach { tab ->
                            val selected = current == tab.destination
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTab(tab.destination) },
                                icon = {
                                    Icon(
                                        painterResource(tab.iconRes),
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes), maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                    }
                }
            }
        }
    ) { outerPadding ->
        Box(
            modifier = Modifier
                .padding(outerPadding)
                .consumeWindowInsets(outerPadding)
        ) {
            NavDisplay(
                backStack = backStack,
                onBack = popBack,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                popTransitionSpec = { fadeIn() togetherWith fadeOut() },
                entryProvider = entryProvider {
                    entry<AppDestination.Home> {
                        FeedScreen(
                            viewModel = feedViewModel,
                            listState = homeListState,
                            onOpenDetail = openDetail,
                            onOpenCircularPdf = { post ->
                                openPdfViewer(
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
                            onOpenSavedApplications = {
                                requestedAppsTab = com.getajob.tracker.domain.ApplicationsTab.SAVED
                                navigateTab(AppDestination.Applications)
                            },
                            onOpenScanHistory = { backStack.add(AppDestination.ScanHistory) },
                            onShowMessage = showMessage
                        )
                    }
                    entry<AppDestination.Applications> {
                        PipelineScreen(
                            jobRepository = container.jobRepository,
                            settingsRepository = container.settingsRepository,
                            sharedCircularStore = container.sharedCircularStore,
                            circularRuleCache = container.circularRuleCache,
                            pendingUploadCache = container.pendingUploadCache,
                            recruitmentDeletionService = container.recruitmentDeletionService,
                            ruleReports = feedState.ruleReportsByPostId,
                            listState = applicationsListState,
                            selectedTab = requestedAppsTab,
                            onSelectTab = { requestedAppsTab = it },
                            onOpenDetail = openDetail,
                            onOpenCircularPdf = { post, driveFileId, localPath, initialPage ->
                                openPdfViewer(
                                    "${post.shortName ?: post.orgName} — Circular",
                                    post.postPrimaryId,
                                    post.circularPdfUrl,
                                    driveFileId,
                                    localPath,
                                    true,
                                    initialPage,
                                    initialPage
                                )
                            },
                            onShowMessage = showMessage
                        )
                    }
                    entry<AppDestination.Documents> {
                        DocumentsScreen(
                            viewModel = documentsViewModel,
                            onOpenDetail = openDetail,
                            onOpenMyProfile = { backStack.add(AppDestination.MyProfile) },
                            onOpenDriveAccount = { backStack.add(AppDestination.DriveAccount) },
                            onOpenPdfViewer = { doc ->
                                openPdfViewer(
                                    doc.fileName,
                                    doc.postPrimaryId,
                                    null,
                                    doc.driveFileId,
                                    null,
                                    doc.stage == com.getajob.tracker.domain.DocumentStage.CIRCULAR,
                                    null,
                                    null
                                )
                            },
                            onOpenLocalPdf = { title, postId, localPath ->
                                openPdfViewer(title, postId, null, null, localPath, false, null, null)
                            }
                        )
                    }
                    entry<AppDestination.PdfViewer> { key ->
                        val pdfVm: PdfViewerViewModel = viewModel(
                            key = "pdf_${key.postPrimaryId}_${key.driveFileId}_${key.remoteUrl}_${key.localFilePath}",
                            factory = PdfViewerViewModel.factory(
                                appContext = context,
                                postPrimaryId = key.postPrimaryId,
                                remoteUrl = key.remoteUrl,
                                driveFileId = key.driveFileId,
                                localFilePath = key.localFilePath,
                                isCircular = key.isCircular,
                                httpClient = container.alljobsHttpClient,
                                preloadManager = container.circularPreloadManager,
                                driveApiClient = container.driveApiClient,
                                driveAuthManager = container.driveAuthManager,
                                jobRepository = container.jobRepository,
                                bengaliOcrEngine = container.bengaliOcrEngine,
                                circularRuleCache = container.circularRuleCache,
                                sharedCircularStore = container.sharedCircularStore,
                                documentTextPipeline = container.documentTextPipeline
                            )
                        )
                        PdfViewerScreen(
                            title = key.title,
                            isCircular = key.isCircular,
                            viewModel = pdfVm,
                            initialPage = key.initialPage,
                            highlightRulePage = key.highlightRulePage,
                            onBack = popBack
                        )
                    }
                    entry<AppDestination.More> {
                        MoreScreen(
                            viewModel = settingsViewModel,
                            onOpenMyProfile = { backStack.add(AppDestination.MyProfile) },
                            onOpenScanSettings = { backStack.add(AppDestination.ScanSettings) },
                            onOpenAppearance = { backStack.add(AppDestination.AppearanceSettings) },
                            onOpenDrive = { backStack.add(AppDestination.DriveAccount) },
                            onOpenUpdates = { backStack.add(AppDestination.Updates) },
                            onOpenAbout = { backStack.add(AppDestination.About) }
                        )
                    }
                    entry<AppDestination.MyProfile> {
                        MyProfileScreen(viewModel = kitViewModel, onBack = popBack)
                    }
                    entry<AppDestination.JobDetail> { key ->
                        val detailViewModel: JobDetailViewModel = viewModel(
                            key = "job_detail_${key.postPrimaryId}",
                            factory = JobDetailViewModel.factory(
                                postPrimaryId = key.postPrimaryId,
                                jobRepository = container.jobRepository,
                                settingsRepository = container.settingsRepository,
                                pendingUploadCache = container.pendingUploadCache,
                                sharedHttpClient = container.alljobsHttpClient,
                                profileRepository = container.formFillKitRepository,
                                applicantCopyClient = container.teletalkApplicantCopyClient,
                                circularRuleCache = container.circularRuleCache,
                                bengaliOcrEngine = container.bengaliOcrEngine,
                                sharedCircularStore = container.sharedCircularStore,
                                circularPreloadManager = container.circularPreloadManager,
                                portalDownloadService = container.portalDocumentDownloadService,
                                documentUploadService = container.documentUploadService
                            )
                        )
                        JobDetailScreen(
                            viewModel = detailViewModel,
                            onOpenPdfViewer = openPdfViewer,
                            onBack = popBack
                        )
                    }
                    entry<AppDestination.ScanHistory> {
                        ScanHistoryScreen(
                            jobRepository = container.jobRepository,
                            reconciliation = feedState.reconciliation,
                            onBack = popBack
                        )
                    }
                    entry<AppDestination.ScanSettings> {
                        ScanSettingsScreen(
                            viewModel = settingsViewModel,
                            onOpenHistory = { backStack.add(AppDestination.ScanHistory) },
                            onBack = popBack
                        )
                    }
                    entry<AppDestination.DriveAccount> {
                        DriveAccountScreen(viewModel = settingsViewModel, onBack = popBack)
                    }
                    entry<AppDestination.AppearanceSettings> {
                        AppearanceSettingsScreen(viewModel = settingsViewModel, onBack = popBack)
                    }
                    entry<AppDestination.Updates> {
                        com.getajob.tracker.ui.settings.UpdatesScreen(
                            updateController = container.appUpdateController,
                            onBack = popBack
                        )
                    }
                    entry<AppDestination.About> {
                        AboutScreen(onBack = popBack)
                    }
                }
            )
        }
    }
}
