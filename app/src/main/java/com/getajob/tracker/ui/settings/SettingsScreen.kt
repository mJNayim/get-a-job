package com.getajob.tracker.ui.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.BuildConfig
import com.getajob.tracker.R
import com.getajob.tracker.ui.components.AppGhostActionButton
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.components.AppSecondaryActionButton
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.MenuNavigationRow
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import com.getajob.tracker.ui.theme.ThemeMode
import com.getajob.tracker.ui.util.LocaleFormatters
import com.getajob.tracker.worker.DriveBackupFrequency
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_LABEL_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH)

/**
 * Slim, low-friction More hub (Pass C):
 * Only genuinely useful destinations, with diagnostics tucked under their parent pages.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreScreen(
    viewModel: SettingsViewModel,
    onOpenMyProfile: () -> Unit,
    onOpenScanSettings: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenDrive: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenAbout: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val context = LocalContext.current
    val updateController = remember(context) {
        (context.applicationContext as? com.getajob.tracker.GetAJobApp)?.container?.appUpdateController
    }
    val fallbackUpdateFlow = remember {
        kotlinx.coroutines.flow.MutableStateFlow(com.getajob.tracker.data.update.AppUpdateUiState())
    }
    val updateState by (updateController?.uiState ?: fallbackUpdateFlow).collectAsStateWithLifecycle()
    val slots = s.effectiveScanSlots()
    val timeLabel = if (slots.size == 1) {
        slots.first().format12h()
    } else {
        "${slots.size}× daily · ${slots.first().format12h()}"
    }
    val themeLabel = stringResource(
        when (s.themeMode) {
            ThemeMode.SYSTEM -> R.string.settings_theme_system
            ThemeMode.LIGHT -> R.string.settings_theme_light
            ThemeMode.DARK -> R.string.settings_theme_dark
            ThemeMode.AMOLED -> R.string.settings_theme_amoled
        }
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.more_title)) },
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
                .verticalScroll(rememberScrollState())
                .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.xxl + Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            AppCard {
                MenuNavigationRow(
                    iconRes = R.drawable.ic_person,
                    title = stringResource(R.string.more_profile_title),
                    subtitle = stringResource(R.string.more_profile_sub),
                    onClick = onOpenMyProfile
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                MenuNavigationRow(
                    iconRes = R.drawable.ic_scan,
                    title = stringResource(R.string.more_scan_title),
                    subtitle = if (s.scanEnabled) {
                        stringResource(R.string.more_scan_sub_on, timeLabel, s.minVacancyThreshold)
                    } else {
                        stringResource(R.string.more_scan_sub_off, s.minVacancyThreshold)
                    },
                    onClick = onOpenScanSettings
                )
            }

            AppCard {
                MenuNavigationRow(
                    iconRes = R.drawable.ic_palette,
                    title = stringResource(R.string.more_appearance_title),
                    subtitle = stringResource(R.string.more_appearance_sub, themeLabel),
                    onClick = onOpenAppearance
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                MenuNavigationRow(
                    iconRes = R.drawable.ic_cloud_upload,
                    title = "Backup & Restore",
                    subtitle = when {
                        s.driveNeedsReconnect -> "Reconnect Google Drive"
                        s.driveConnected && s.autoBackupEnabled -> "Auto backup (${s.autoBackupFrequency.label}) · Drive"
                        s.driveConnected -> "Connected to Google Drive"
                        else -> "Portable & Google Drive backups"
                    },
                    onClick = onOpenDrive
                )
            }

            AppCard {
                if (updateController != null) {
                    MenuNavigationRow(
                        iconRes = R.drawable.ic_download,
                        title = stringResource(R.string.more_check_updates_title),
                        subtitle = when {
                            updateState.isDownloading ->
                                stringResource(
                                    R.string.update_downloading_banner,
                                    updateState.availableRelease?.versionName.orEmpty(),
                                    updateState.downloadProgress
                                )
                            updateState.verifiedApk != null && updateState.availableRelease != null ->
                                stringResource(R.string.update_ready_title)
                            updateState.isChecking -> stringResource(R.string.update_checking)
                            updateState.availableRelease != null ->
                                stringResource(
                                    R.string.update_available_title,
                                    updateState.availableRelease!!.versionName
                                )
                            updateState.checkResult is com.getajob.tracker.data.update.UpdateCheckResult.UpToDate ->
                                stringResource(R.string.update_up_to_date_heading)
                            updateState.checkResult is com.getajob.tracker.data.update.UpdateCheckResult.NotConfigured ->
                                stringResource(R.string.update_not_configured)
                            updateState.checkResult is com.getajob.tracker.data.update.UpdateCheckResult.Error ->
                                stringResource(R.string.update_check_failed_title)
                            else -> stringResource(R.string.more_check_updates_sub)
                        },
                        onClick = onOpenUpdates
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                MenuNavigationRow(
                    iconRes = R.drawable.ic_description,
                    title = stringResource(R.string.more_about_title),
                    subtitle = stringResource(R.string.more_about_sub, BuildConfig.VERSION_NAME),
                    onClick = onOpenAbout
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanSettingsScreen(
    viewModel: SettingsViewModel,
    onOpenHistory: () -> Unit,
    onBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val slots = s.effectiveScanSlots()

    var editingSlotIndex by remember { mutableStateOf<Int?>(null) }
    var addingNewSlot by remember { mutableStateOf(false) }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshPermissions() }

    LaunchedEffect(Unit) { viewModel.refreshPermissions() }
    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Scan Settings") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            // 1. Schedule card (Once daily / Twice daily / Custom up to 4 slots)
            AppCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_daily_scan_toggle), style = MaterialTheme.typography.titleMedium)
                        s.nextScheduledEpochMillis?.takeIf { s.scanEnabled }?.let { next ->
                            Text(
                                text = stringResource(R.string.home_next_scan, LocaleFormatters.formatDateTime(next)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Switch(checked = s.scanEnabled, onCheckedChange = viewModel::setScanEnabled)
                }

                if (s.scanEnabled) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        com.getajob.tracker.domain.ScanScheduleMode.entries.forEach { mode ->
                            FilterChip(
                                selected = s.scanScheduleMode == mode,
                                onClick = {
                                    val nextSlots = when (mode) {
                                        com.getajob.tracker.domain.ScanScheduleMode.ONCE_DAILY -> listOf(slots.first())
                                        com.getajob.tracker.domain.ScanScheduleMode.TWICE_DAILY ->
                                            com.getajob.tracker.domain.ScanScheduleCalculator.resolveEffectiveSlots(mode, s.scanHour, s.scanMinute, slots)
                                        com.getajob.tracker.domain.ScanScheduleMode.CUSTOM -> slots
                                    }
                                    viewModel.setScanSchedule(mode, nextSlots)
                                },
                                label = { Text(mode.label, maxLines = 1) }
                            )
                        }
                    }
                    Spacer(Modifier.height(Spacing.xs))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        slots.forEachIndexed { idx, slot ->
                            FilterChip(
                                selected = true,
                                onClick = { editingSlotIndex = idx },
                                label = { Text(slot.format12h(), maxLines = 1) },
                                trailingIcon = if (s.scanScheduleMode == com.getajob.tracker.domain.ScanScheduleMode.CUSTOM && slots.size > 1) {
                                    {
                                        Icon(
                                            painterResource(R.drawable.ic_close),
                                            contentDescription = "Remove ${slot.format12h()}",
                                            modifier = Modifier
                                                .clickable {
                                                    val updated = slots.toMutableList().apply { removeAt(idx) }
                                                    viewModel.setScanSchedule(s.scanScheduleMode, updated)
                                                }
                                                .padding(start = 2.dp)
                                        )
                                    }
                                } else null
                            )
                        }
                        if (s.scanScheduleMode == com.getajob.tracker.domain.ScanScheduleMode.CUSTOM &&
                            slots.size < com.getajob.tracker.domain.ScanScheduleCalculator.MAX_CUSTOM_SLOTS
                        ) {
                            OutlinedButton(
                                onClick = { addingNewSlot = true },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                            ) {
                                Text("+ Add time")
                            }
                        }
                    }
                    Text(
                        text = "Times use Bangladesh Standard Time (Asia/Dhaka).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 2. Notifications & Alerts card
            AppCard {
                Text("Notifications", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Spacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Permission", style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(if (state.hasNotificationPermission) R.string.settings_notifications_on else R.string.settings_notifications_off),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!state.hasNotificationPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        TextButton(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text(stringResource(R.string.settings_enable_notifications))
                        }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.xs), color = MaterialTheme.colorScheme.outlineVariant)
                CompactToggleRow("New qualifying posts", s.notifyNewPosts) {
                    viewModel.setNotificationPreferences(notifyNewPosts = it)
                }
                CompactToggleRow("Deadline extensions", s.notifyDeadlineExtensions) {
                    viewModel.setNotificationPreferences(notifyDeadlineExtensions = it)
                }
                CompactToggleRow("Saved job 48h reminders", s.notifySavedReminders) {
                    viewModel.setNotificationPreferences(notifySavedReminders = it)
                }
                CompactToggleRow("Exam reminders (48h before)", s.notifyExamReminders) {
                    viewModel.setNotificationPreferences(notifyExamReminders = it)
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.xs), color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_exact_alarm_title), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(if (state.canScheduleExactAlarms) R.string.settings_exact_alarm_on else R.string.settings_exact_alarm_off),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!state.canScheduleExactAlarms && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        TextButton(onClick = {
                            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            runCatching { context.startActivity(intent) }
                        }) { Text(stringResource(R.string.settings_allow_exact_alarm)) }
                    }
                }
            }

            // 3. Jobs Feed visibility setting (independent of background scan rules)
            AppCard {
                Text("Jobs Feed", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Spacing.xs))
                CompactToggleRow(stringResource(R.string.settings_hide_expired), s.hideExpiredInFeed) {
                    viewModel.setHideExpiredInFeed(it)
                }
            }

            AppCard {
                MenuNavigationRow(
                    iconRes = R.drawable.ic_history,
                    title = stringResource(R.string.history_title),
                    subtitle = stringResource(R.string.settings_view_full_history),
                    onClick = onOpenHistory
                )
            }
        }
    }

    editingSlotIndex?.let { idx ->
        val existing = slots.getOrNull(idx) ?: com.getajob.tracker.domain.ScanTimeSlot(s.scanHour, s.scanMinute)
        val tpState = rememberTimePickerState(initialHour = existing.hour, initialMinute = existing.minute, is24Hour = false)
        AlertDialog(
            onDismissRequest = { editingSlotIndex = null },
            title = { Text(stringResource(R.string.settings_scan_time)) },
            text = { TimePicker(state = tpState) },
            confirmButton = {
                TextButton(onClick = {
                    val updated = slots.toMutableList().apply {
                        if (idx in indices) {
                            this[idx] = com.getajob.tracker.domain.ScanTimeSlot(tpState.hour, tpState.minute)
                        }
                    }
                    viewModel.setScanSchedule(s.scanScheduleMode, updated)
                    editingSlotIndex = null
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = { TextButton(onClick = { editingSlotIndex = null }) { Text(stringResource(R.string.action_cancel)) } }
        )
    }

    if (addingNewSlot) {
        val tpState = rememberTimePickerState(initialHour = 18, initialMinute = 0, is24Hour = false)
        AlertDialog(
            onDismissRequest = { addingNewSlot = false },
            title = { Text("Add scan time") },
            text = { TimePicker(state = tpState) },
            confirmButton = {
                TextButton(onClick = {
                    val updated = (slots + com.getajob.tracker.domain.ScanTimeSlot(tpState.hour, tpState.minute)).distinct().sorted()
                    viewModel.setScanSchedule(com.getajob.tracker.domain.ScanScheduleMode.CUSTOM, updated)
                    addingNewSlot = false
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = { TextButton(onClick = { addingNewSlot = false }) { Text(stringResource(R.string.action_cancel)) } }
        )
    }
}

@Composable
private fun CompactToggleRow(
    label: String,
    checked: Boolean,
    subtitle: String? = null,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun android.content.Context.findActivity(): android.app.Activity? {
    var ctx = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveAccountScreen(viewModel: SettingsViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showLegacyRestoreDialog by remember { mutableStateOf(false) }
    var showRestoreConfirmDialog by remember { mutableStateOf(false) }
    var showDisconnectConfirmDialog by remember { mutableStateOf(false) }
    var showMeteredBackupConfirm by remember { mutableStateOf(false) }
    var showMeteredRestoreConfirm by remember { mutableStateOf(false) }
    var showFrequencyPicker by remember { mutableStateOf(false) }
    var pendingFileRestoreBundle by remember { mutableStateOf<com.getajob.tracker.domain.PortableFileBackupBundle?>(null) }
    var pendingLegacyFileRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var pendingCompleteFileRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var pendingCompleteRestorePayload by remember { mutableStateOf<com.getajob.tracker.domain.CompleteBackupPayload?>(null) }
    var showReplaceConfirmPayload by remember { mutableStateOf<com.getajob.tracker.domain.CompleteBackupPayload?>(null) }
    var showCompleteDriveRestoreDialog by remember { mutableStateOf(false) }
    var showLegacyV2DriveRestoreDialog by remember { mutableStateOf(false) }
    var showUnencryptedFileExportConfirmDialog by remember { mutableStateOf(false) }
    var pendingLegacyDeviceKeyPayload by remember { mutableStateOf<com.getajob.tracker.domain.GetAJobBackupPayload?>(null) }
    val scope = rememberCoroutineScope()

    val authLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_CANCELED && result.data == null) {
            viewModel.handleDriveResolution(null)
        } else {
            viewModel.handleDriveResolution(result.data)
        }
    }

    val fileBackupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.exportPortablePlainBackupToFile(context, uri)
        }
    }
    val fileBackupRestoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                when (val inspected = viewModel.inspectSelectedBackupFile(context, uri)) {
                    is SettingsViewModel.FileRestoreInspection.ReadyPortablePlainV5 ->
                        pendingCompleteRestorePayload = inspected.payload
                    is SettingsViewModel.FileRestoreInspection.ReadyPrivateV4 -> {
                        when (val decoded = viewModel.decodePrivateV4BackupFile(context, inspected.uri)) {
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                                viewModel.reportMessage(decoded.reason)
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success ->
                                pendingCompleteRestorePayload = decoded.payload
                        }
                    }
                    is SettingsViewModel.FileRestoreInspection.ReadyAccountManaged -> {
                        when (
                            val decoded = viewModel.decryptAccountBackupFile(context, inspected.uri) { pendingIntent ->
                                authLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build())
                            }
                        ) {
                            null -> Unit
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                                viewModel.reportMessage(decoded.reason)
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success ->
                                pendingCompleteRestorePayload = decoded.payload
                        }
                    }
                    is SettingsViewModel.FileRestoreInspection.NeedsCompleteRecoveryKey ->
                        pendingCompleteFileRestoreUri = inspected.uri
                    is SettingsViewModel.FileRestoreInspection.ReadyPortable ->
                        pendingFileRestoreBundle = inspected.bundle
                    is SettingsViewModel.FileRestoreInspection.NeedsLegacyPassphrase ->
                        pendingLegacyFileRestoreUri = inspected.uri
                    is SettingsViewModel.FileRestoreInspection.ReadyLegacyDeviceKey ->
                        pendingLegacyDeviceKeyPayload = inspected.payload
                    is SettingsViewModel.FileRestoreInspection.Rejected ->
                        viewModel.reportMessage(inspected.reason)
                }
            }
        }
    }

    val accountPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.handleDriveAccountPicked(result.data) { pendingIntent ->
                authLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build())
            }
        } else {
            viewModel.handleDriveAccountPickerCancelled()
        }
    }

    LaunchedEffect(Unit) { viewModel.refreshCacheSize() }
    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    val isDriveReady = s.driveConnected && !s.driveNeedsReconnect
    // Show only the latest successful FULL backup timestamp (never a legacy settings-only snapshot).
    val lastSuccessMillis = s.lastDriveVaultBackupAt

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.backup_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    // Red text-only Disconnect in the top bar (matches previous spacious look).
                    if (isDriveReady) {
                        TextButton(onClick = { showDisconnectConfirmDialog = true }) {
                            Text(
                                text = stringResource(R.string.action_disconnect),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // A. Google Drive account connection (Disconnect lives in top bar actions)
            AppCard(contentPadding = Spacing.md) {
                if (isDriveReady) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.backup_section_drive),
                            style = MaterialTheme.typography.titleMedium
                        )
                        // Smaller green Change account matching prior AppGhostActionButton typography (labelMedium).
                        AppGhostActionButton(
                            text = if (state.isConnectingDrive) "Verifying…" else "Change account",
                            enabled = !state.isConnectingDrive,
                            onClick = {
                                val activity = context.findActivity()
                                if (activity != null) {
                                    viewModel.startInteractiveDriveConnect(
                                        activity = activity,
                                        isExplicitAccountChange = true,
                                        onResolution = { pi ->
                                            authLauncher.launch(IntentSenderRequest.Builder(pi).build())
                                        }
                                    )
                                } else {
                                    viewModel.reportMessage("Unable to open Google account chooser.")
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(Spacing.xxs))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xxs)
                    ) {
                        // Email address ONLY — never display Google profile display name.
                        Text(
                            text = s.driveAccountEmail?.takeIf { it.isNotBlank() } ?: "Connected account",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (s.driveAccountVerified) {
                                "Verified with Google Drive"
                            } else {
                                "Reconnect once to verify account identity"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (s.driveAccountVerified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    state.driveConnectionError?.let { err ->
                        Spacer(Modifier.height(Spacing.xs))
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.backup_section_drive), style = MaterialTheme.typography.titleMedium)
                        val (badgeText, badgeBg, badgeFg) = when {
                            state.isConnectingDrive -> Triple(
                                "Connecting",
                                MaterialTheme.colorScheme.secondaryContainer,
                                MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            s.driveNeedsReconnect -> Triple(
                                "Reauthorize",
                                MaterialTheme.colorScheme.errorContainer,
                                MaterialTheme.colorScheme.error
                            )
                            !state.driveConnectionError.isNullOrBlank() -> Triple(
                                "Error",
                                MaterialTheme.colorScheme.errorContainer,
                                MaterialTheme.colorScheme.error
                            )
                            else -> Triple(
                                "Not connected",
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusBadge(label = badgeText, containerColor = badgeBg, contentColor = badgeFg)
                    }
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = when {
                            state.isConnectingDrive -> "Verifying selected Google account with Drive…"
                            s.driveNeedsReconnect -> "Google Drive authorization expired — reconnect to resume backups."
                            else -> "Connect a Google account for backups and documents."
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    state.driveConnectionError?.let { err ->
                        Spacer(Modifier.height(Spacing.xs))
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Spacer(Modifier.height(Spacing.sm))
                    AppPrimaryActionButton(
                        text = if (state.isConnectingDrive) "Connecting…" else if (s.driveNeedsReconnect) "Reconnect Drive" else "Connect Drive",
                        iconRes = R.drawable.ic_cloud_upload,
                        enabled = !state.isConnectingDrive,
                        loading = state.isConnectingDrive,
                        onClick = {
                            val activity = context.findActivity()
                            if (activity != null) {
                                viewModel.startInteractiveDriveConnect(
                                    activity = activity,
                                    isExplicitAccountChange = false,
                                    onResolution = { pi ->
                                        authLauncher.launch(IntentSenderRequest.Builder(pi).build())
                                    }
                                )
                            } else {
                                viewModel.reportMessage("Unable to open Google account chooser.")
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // B. Private Google Drive Backup (GAJP4 — no Recovery Key or app-layer encryption)
            if (isDriveReady) {
                AppCard(contentPadding = Spacing.md) {
                    Text(stringResource(R.string.backup_section_unified), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(Spacing.xxs))
                    GoogleDriveBackupStatusContent(
                        lastBackupAtMillis = lastSuccessMillis,
                        rawStatus = s.lastBackupStatus,
                        summary = s.lastBackupSummary
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        AppPrimaryActionButton(
                            text = stringResource(R.string.backup_now),
                            iconRes = R.drawable.ic_cloud_upload,
                            onClick = {
                                val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
                                when (com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateBackup(net, s.allowBackupsOverMobileData, isManualAction = true)) {
                                    com.getajob.tracker.data.prefs.NetworkTransferDecision.NEEDS_CONFIRMATION ->
                                        showMeteredBackupConfirm = true
                                    com.getajob.tracker.data.prefs.NetworkTransferDecision.BLOCKED_UNMETERED_ONLY ->
                                        viewModel.reportMessage(context.getString(R.string.network_blocked_wifi_only))
                                    else -> viewModel.backupStandardToDrive { pendingIntent ->
                                        authLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build())
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        AppSecondaryActionButton(
                            text = stringResource(R.string.backup_restore_action),
                            iconRes = R.drawable.ic_download,
                            onClick = {
                                val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
                                if (com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateCloudRestore(net) ==
                                    com.getajob.tracker.data.prefs.NetworkTransferDecision.NEEDS_CONFIRMATION
                                ) {
                                    showMeteredRestoreConfirm = true
                                } else {
                                    showCompleteDriveRestoreDialog = true
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // C. Automatic backup (proportionate compact settings card; schedule settings only)
                AppCard(contentPadding = Spacing.md) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.backup_section_auto),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = stringResource(
                                    R.string.backup_next_scheduled,
                                    s.nextAutoBackupAt?.takeIf { s.autoBackupEnabled }?.let { LocaleFormatters.formatDateTime(it) }
                                        ?: stringResource(R.string.backup_not_scheduled)
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = s.autoBackupEnabled,
                            onCheckedChange = viewModel::setAutoBackupEnabled
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = Spacing.xs + 2.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = s.autoBackupEnabled) { showFrequencyPicker = true }
                            .padding(vertical = Spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.backup_frequency_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (s.autoBackupEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = s.autoBackupFrequency.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = if (s.autoBackupEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // D. Network preferences (independent mobile-data permissions, both default OFF!)
            AppCard(contentPadding = Spacing.md) {
                Text(stringResource(R.string.network_prefs_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Spacing.xs))
                CompactToggleRow(
                    label = stringResource(R.string.network_allow_uploads_mobile),
                    subtitle = stringResource(
                        if (s.allowUploadsOverMobileData) R.string.network_mobile_data_enabled_note
                        else R.string.network_allow_uploads_mobile_sub
                    ),
                    checked = s.allowUploadsOverMobileData,
                    onCheckedChange = viewModel::setAllowUploadsOverMobileData
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = Spacing.xs),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
                CompactToggleRow(
                    label = stringResource(R.string.network_allow_backups_mobile),
                    subtitle = stringResource(
                        if (s.allowBackupsOverMobileData) R.string.network_mobile_data_enabled_note
                        else R.string.network_allow_backups_mobile_sub
                    ),
                    checked = s.allowBackupsOverMobileData,
                    onCheckedChange = viewModel::setAllowBackupsOverMobileData
                )
            }

            // E. Local Backup File (unencrypted, portable, offline-capable, no Google account required)
            AppCard(contentPadding = Spacing.md) {
                Text(
                    text = stringResource(R.string.file_backup_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.file_backup_unencrypted_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Spacing.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    AppSecondaryActionButton(
                        text = stringResource(R.string.file_backup_export),
                        iconRes = R.drawable.ic_description,
                        onClick = {
                            showUnencryptedFileExportConfirmDialog = true
                        },
                        modifier = Modifier.weight(1f)
                    )
                    AppSecondaryActionButton(
                        text = stringResource(R.string.file_backup_restore),
                        iconRes = R.drawable.ic_download,
                        onClick = {
                            fileBackupRestoreLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    if (showUnencryptedFileExportConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showUnencryptedFileExportConfirmDialog = false },
            title = { Text(stringResource(R.string.file_backup_export_warn_title)) },
            text = {
                Text(
                    text = stringResource(R.string.file_backup_export_warn_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnencryptedFileExportConfirmDialog = false
                        fileBackupExportLauncher.launch(
                            com.getajob.tracker.domain.CompleteBackupCodec.suggestedPortableFileName()
                        )
                    }
                ) {
                    Text(stringResource(R.string.file_backup_export_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnencryptedFileExportConfirmDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showDisconnectConfirmDialog) {
        val pendingSummaryParts = buildList {
            if (state.pendingDeletionsCount > 0) add("${state.pendingDeletionsCount} folder deletion(s)")
            if (state.pendingUploadsCount > 0) add("${state.pendingUploadsCount} upload(s)")
            if (state.failedUploadsCount > 0) add("${state.failedUploadsCount} failed upload(s)")
        }
        AlertDialog(
            onDismissRequest = { showDisconnectConfirmDialog = false },
            title = { Text(stringResource(R.string.drive_disconnect_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        text = stringResource(R.string.drive_disconnect_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (pendingSummaryParts.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.drive_disconnect_pending_summary,
                                pendingSummaryParts.joinToString(", ")
                            ),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDisconnectConfirmDialog = false
                        viewModel.disconnectDrive(context.findActivity())
                    }
                ) {
                    Text(
                        text = stringResource(R.string.action_disconnect),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectConfirmDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showMeteredBackupConfirm) {
        AlertDialog(
            onDismissRequest = { showMeteredBackupConfirm = false },
            title = { Text(stringResource(R.string.network_confirm_backup_title)) },
            text = {
                Text(stringResource(R.string.network_confirm_backup_body, LocaleFormatters.formatBytes(viewModel.estimateVaultBackupBytes())))
            },
            confirmButton = {
                TextButton(onClick = {
                    showMeteredBackupConfirm = false
                    viewModel.backupStandardToDrive(bypassMeteredCheck = true) { pendingIntent ->
                        authLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build())
                    }
                }) { Text(stringResource(R.string.backup_now)) }
            },
            dismissButton = {
                TextButton(onClick = { showMeteredBackupConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showMeteredRestoreConfirm) {
        AlertDialog(
            onDismissRequest = { showMeteredRestoreConfirm = false },
            title = { Text(stringResource(R.string.network_confirm_restore_title)) },
            text = {
                Text(stringResource(R.string.network_confirm_restore_body, " (approx. ${LocaleFormatters.formatBytes(viewModel.estimateVaultBackupBytes())})"))
            },
            confirmButton = {
                TextButton(onClick = {
                    showMeteredRestoreConfirm = false
                    showCompleteDriveRestoreDialog = true
                }) { Text(stringResource(R.string.backup_restore_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showMeteredRestoreConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showRestoreConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirmDialog = false },
            title = { Text("Restore from Google Drive?") },
            text = {
                Text(
                    "This merges saved application statuses, encrypted credentials, and document metadata " +
                        "from your Google Drive backup into matching jobs on this device. Existing recruitments " +
                        "you permanently deleted will not be recreated."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreConfirmDialog = false
                        viewModel.restoreStandardFromDrive(
                            onLegacyPassphraseRequired = { showLegacyRestoreDialog = true }
                        )
                    }
                ) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirmDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showFrequencyPicker) {
        AlertDialog(
            onDismissRequest = { showFrequencyPicker = false },
            title = { Text("Backup frequency") },
            text = {
                Column {
                    DriveBackupFrequency.entries.forEach { freq ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setAutoBackupFrequency(freq)
                                    showFrequencyPicker = false
                                }
                                .padding(vertical = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = s.autoBackupFrequency == freq,
                                onClick = {
                                    viewModel.setAutoBackupFrequency(freq)
                                    showFrequencyPicker = false
                                }
                            )
                            Spacer(Modifier.width(Spacing.sm))
                            Text(freq.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showFrequencyPicker = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    pendingFileRestoreBundle?.let { bundle ->
        AlertDialog(
            onDismissRequest = { pendingFileRestoreBundle = null },
            title = { Text(stringResource(R.string.file_backup_restore_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.file_backup_restore_confirm_body,
                        bundle.payload.applicationStates.size,
                        bundle.payload.credentials.size,
                        bundle.payload.documents.size
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingFileRestoreBundle = null
                    viewModel.applyPortableFileRestore(bundle)
                }) { Text(stringResource(R.string.backup_restore_action)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingFileRestoreBundle = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    pendingLegacyDeviceKeyPayload?.let { legacyPayload ->
        AlertDialog(
            onDismissRequest = { pendingLegacyDeviceKeyPayload = null },
            title = { Text(stringResource(R.string.file_backup_restore_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.file_backup_restore_confirm_body,
                        legacyPayload.applicationStates.size,
                        legacyPayload.credentials.size,
                        legacyPayload.documents.size
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingLegacyDeviceKeyPayload = null
                    viewModel.applyLegacyDeviceKeyPayloadRestore(legacyPayload)
                }) { Text(stringResource(R.string.backup_restore_action)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingLegacyDeviceKeyPayload = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    pendingLegacyFileRestoreUri?.let { uri ->
        BackupPassphraseDialog(
            title = stringResource(R.string.file_backup_legacy_gajbak_title),
            description = stringResource(R.string.file_backup_legacy_gajbak_desc),
            confirmLabel = stringResource(R.string.backup_restore_action),
            onDismiss = { pendingLegacyFileRestoreUri = null },
            onConfirm = { pw ->
                pendingLegacyFileRestoreUri = null
                viewModel.restoreEncryptedBackup(context, uri, pw)
            }
        )
    }

    pendingCompleteFileRestoreUri?.let { uri ->
        BackupPassphraseDialog(
            title = "Restore Encrypted Backup",
            description = "Enter the Recovery Key or passphrase used when this cross-device backup was created.",
            confirmLabel = "Decrypt",
            onDismiss = { pendingCompleteFileRestoreUri = null },
            onConfirm = { secret ->
                pendingCompleteFileRestoreUri = null
                scope.launch {
                    when (val decoded = viewModel.decryptCompleteBackupFile(context, uri, secret)) {
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                            viewModel.reportMessage(decoded.reason)
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success ->
                            pendingCompleteRestorePayload = decoded.payload
                    }
                }
            }
        )
    }

    pendingCompleteRestorePayload?.let { payload ->
        val summary = remember(payload) { com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload) }
        val categoryLine = buildString {
            append("Saved: ${summary.savedJobsCount} · Applied: ${summary.appliedJobsCount}")
            if (summary.savedAndAppliedOverlapCount > 0) append(" (${summary.savedAndAppliedOverlapCount} overlap)")
            if (summary.otherUserJobsCount > 0) append(" · Other: ${summary.otherUserJobsCount}")
            if (summary.publicDiscoveredCount > 0) append(" · Public: ${summary.publicDiscoveredCount}")
        }
        AlertDialog(
            onDismissRequest = { pendingCompleteRestorePayload = null },
            title = { Text("Choose Restore Mode") },
            text = {
                Text(
                    "$categoryLine\n" +
                        "Unique jobs: ${summary.uniqueJobsCount} · Logins: ${summary.credentialsCount} · Docs: ${summary.totalDocumentsCount}\n" +
                        "Profile: ${if (summary.hasProfile) "Included" else "None"} · Settings: ${if (summary.hasSettings) "Included" else "None"}\n\n" +
                        "Merge keeps newer local data and adds missing records. Replace wipes local records first."
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    TextButton(onClick = {
                        showReplaceConfirmPayload = payload
                        pendingCompleteRestorePayload = null
                    }) { Text("Replace", color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = {
                        val p = payload
                        pendingCompleteRestorePayload = null
                        viewModel.applyCompleteBackupRestore(p, com.getajob.tracker.domain.RestoreMode.MERGE)
                    }) { Text("Merge") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCompleteRestorePayload = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    showReplaceConfirmPayload?.let { payload ->
        AlertDialog(
            onDismissRequest = { showReplaceConfirmPayload = null },
            title = { Text("Replace all local data?") },
            text = {
                Text("This replaces local jobs, logins, document metadata, profile, settings, and rule reports. Database writes run in a transaction, with snapshot rollback if another step fails. Drive files are not deleted.")
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = payload
                    showReplaceConfirmPayload = null
                    viewModel.applyCompleteBackupRestore(p, com.getajob.tracker.domain.RestoreMode.REPLACE)
                }) { Text("Confirm Replace", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showReplaceConfirmPayload = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showCompleteDriveRestoreDialog) {
        var selectedMode by remember { mutableStateOf(com.getajob.tracker.domain.RestoreMode.MERGE) }
        var confirmDriveReplace by remember { mutableStateOf(false) }
        var isInspecting by remember { mutableStateOf(true) }
        var previewInfo by remember { mutableStateOf<com.getajob.tracker.domain.PrivateV4BackupInfo?>(null) }
        var previewPayload by remember { mutableStateOf<com.getajob.tracker.domain.CompleteBackupPayload?>(null) }
        var previewNote by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(Unit) {
            isInspecting = true
            when (
                val preview = viewModel.inspectDriveBackupForRestore { pendingIntent ->
                    showCompleteDriveRestoreDialog = false
                    authLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build())
                }
            ) {
                is SettingsViewModel.DriveRestorePreview.PrivateV4Ready -> {
                    previewInfo = preview.info
                    previewPayload = preview.payload
                    previewNote = if (preview.info.usedPrevFallback) {
                        "Using previous backup copy (.prev) because the latest file could not be validated."
                    } else null
                }
                SettingsViewModel.DriveRestorePreview.LegacyFormatFound -> {
                    showCompleteDriveRestoreDialog = false
                    viewModel.restoreCompleteFromDrive(
                        mode = selectedMode,
                        onResolution = { pi -> authLauncher.launch(IntentSenderRequest.Builder(pi).build()) },
                        onLegacyV2PassphraseRequired = { showLegacyV2DriveRestoreDialog = true },
                        onLegacyFallback = { showRestoreConfirmDialog = true }
                    )
                }
                SettingsViewModel.DriveRestorePreview.LegacyV2PassphraseFound -> {
                    showCompleteDriveRestoreDialog = false
                    showLegacyV2DriveRestoreDialog = true
                }
                is SettingsViewModel.DriveRestorePreview.Error -> {
                    previewNote = preview.message
                }
                null -> Unit
            }
            isInspecting = false
        }

        AlertDialog(
            onDismissRequest = { showCompleteDriveRestoreDialog = false },
            title = { Text(if (confirmDriveReplace) "Replace all local data?" else "Restore from Google Drive") },
            text = {
                if (confirmDriveReplace) {
                    Text(
                        "This replaces local jobs, logins, document metadata, profile, settings, and rule reports. Database writes run in a transaction, with snapshot rollback if another step fails. Google Drive files are not deleted.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (isInspecting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.height(18.dp).width(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text("Checking Google Drive backups…", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        previewInfo?.let { info ->
                            val jobBreakdown = buildString {
                                append("Saved: ${info.savedJobsCount} · Applied: ${info.appliedJobsCount}")
                                if (info.savedAndAppliedOverlapCount > 0) append(" (${info.savedAndAppliedOverlapCount} overlap)")
                                if (info.otherUserJobsCount > 0) append(" · Other: ${info.otherUserJobsCount}")
                                if (info.publicDiscoveredCount > 0) append(" · Public: ${info.publicDiscoveredCount}")
                            }
                            Text(
                                text = "Created: ${LocaleFormatters.formatDateTime(info.createdAtEpochMillis)}",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = jobBreakdown,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Unique jobs: ${info.jobsCount} · Logins: ${info.credentialsCount} · Docs: ${info.documentsCount}" +
                                    (if (info.hasProfile) " · Profile" else "") +
                                    (if (info.hasSettings) " · Settings" else "") +
                                    if (info.pendingDeletionsCount > 0) " · ${info.pendingDeletionsCount} deletion record(s)" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        previewNote?.let { note ->
                            Text(
                                text = note,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (previewPayload == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
                            )
                        }
                        if (previewPayload != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                FilterChip(
                                    selected = selectedMode == com.getajob.tracker.domain.RestoreMode.MERGE,
                                    onClick = { selectedMode = com.getajob.tracker.domain.RestoreMode.MERGE },
                                    label = { Text("Merge") }
                                )
                                FilterChip(
                                    selected = selectedMode == com.getajob.tracker.domain.RestoreMode.REPLACE,
                                    onClick = { selectedMode = com.getajob.tracker.domain.RestoreMode.REPLACE },
                                    label = { Text("Replace") }
                                )
                            }
                            Text(
                                text = if (selectedMode == com.getajob.tracker.domain.RestoreMode.MERGE) {
                                    "Keeps newer local records and adds missing items."
                                } else {
                                    "Replaces local records with the backup (Drive files are kept)."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (!isInspecting && previewPayload != null) {
                    TextButton(
                        onClick = {
                            if (selectedMode == com.getajob.tracker.domain.RestoreMode.REPLACE && !confirmDriveReplace) {
                                confirmDriveReplace = true
                                return@TextButton
                            }
                            val p = previewPayload!!
                            val mode = selectedMode
                            showCompleteDriveRestoreDialog = false
                            viewModel.applyCompleteBackupRestore(p, mode)
                        }
                    ) {
                        Text(
                            if (confirmDriveReplace) "Confirm Replace" else "Restore",
                            color = if (confirmDriveReplace) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (confirmDriveReplace) confirmDriveReplace = false
                    else showCompleteDriveRestoreDialog = false
                }) {
                    Text(if (confirmDriveReplace) "Back" else stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showLegacyV2DriveRestoreDialog) {
        BackupPassphraseDialog(
            title = "Restore Legacy v2 Backup",
            description = "An older passphrase-protected Drive backup was found. Enter its original Recovery Key or passphrase to restore.",
            confirmLabel = "Restore",
            onDismiss = { showLegacyV2DriveRestoreDialog = false },
            onConfirm = { secret ->
                showLegacyV2DriveRestoreDialog = false
                viewModel.restoreLegacyV2FromDrive(secret, com.getajob.tracker.domain.RestoreMode.MERGE)
            }
        )
    }

    if (showLegacyRestoreDialog) {
        BackupPassphraseDialog(
            title = "Restore Legacy Backup",
            description = "A password-protected legacy backup was found. Enter its original password to restore.",
            confirmLabel = "Restore",
            onDismiss = { showLegacyRestoreDialog = false },
            onConfirm = { pw ->
                showLegacyRestoreDialog = false
                viewModel.restoreVaultFromDrive(pw)
            }
        )
    }
}

@Composable
private fun BackupPassphraseDialog(
    title: String,
    description: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {
            pass = ""
            onDismiss()
        },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(description, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("Recovery Passphrase") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val value = pass
                    pass = ""
                    onConfirm(value)
                },
                enabled = pass.length >= com.getajob.tracker.domain.EncryptedBackupCodec.MIN_PASSPHRASE_LENGTH
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = {
                pass = ""
                onDismiss()
            }) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceSettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val currentTheme = state.settings.themeMode

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.more_appearance_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            AppCard {
                Text(stringResource(R.string.settings_theme_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Spacing.sm))
                listOf(
                    ThemeMode.SYSTEM to R.string.settings_theme_system,
                    ThemeMode.LIGHT to R.string.settings_theme_light,
                    ThemeMode.DARK to R.string.settings_theme_dark,
                    ThemeMode.AMOLED to R.string.settings_theme_amoled
                ).forEach { (mode, labelRes) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.setThemeMode(mode) }
                            .padding(vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = currentTheme == mode, onClick = { viewModel.setThemeMode(mode) })
                        Spacer(Modifier.width(Spacing.sm))
                        Text(stringResource(labelRes), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.more_about_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            AppCard(contentPadding = Spacing.md) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                Text(
                    stringResource(R.string.more_about_sub, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(Spacing.md))
                Text(
                    stringResource(R.string.settings_about_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Official website and legal links
            AppCard {
                Text(stringResource(R.string.about_links_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Spacing.xs))
                MenuNavigationRow(
                    iconRes = R.drawable.ic_open_browser,
                    title = stringResource(R.string.about_website),
                    subtitle = "https://keep.bg5.net/get-a-job/",
                    onClick = { com.getajob.tracker.ui.util.ExternalLinks.openUrl(context, "https://keep.bg5.net/get-a-job/") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                MenuNavigationRow(
                    iconRes = R.drawable.ic_description,
                    title = stringResource(R.string.about_privacy_policy),
                    subtitle = "https://keep.bg5.net/get-a-job/privacy/",
                    onClick = { com.getajob.tracker.ui.util.ExternalLinks.openUrl(context, "https://keep.bg5.net/get-a-job/privacy/") }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                MenuNavigationRow(
                    iconRes = R.drawable.ic_description,
                    title = stringResource(R.string.about_terms),
                    subtitle = "https://keep.bg5.net/get-a-job/terms/",
                    onClick = { com.getajob.tracker.ui.util.ExternalLinks.openUrl(context, "https://keep.bg5.net/get-a-job/terms/") }
                )
            }
        }
    }
}

private data class BackupSummaryTileItem(
    val iconRes: Int,
    val valueText: String,
    val label: String,
    val compactLabel: String = label,
    val isActive: Boolean,
    val showCheckBadge: Boolean = false,
    val accessibilityDescription: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GoogleDriveBackupStatusContent(
    lastBackupAtMillis: Long?,
    rawStatus: String?,
    summary: PersistedBackupSummary?
) {
    val badge = remember(lastBackupAtMillis, rawStatus) {
        BackupStatusFormatter.resolveBadge(lastBackupAtMillis, rawStatus)
    }
    val timestampText = if (lastBackupAtMillis != null) {
        "Last backup · ${LocaleFormatters.formatDateTime(lastBackupAtMillis)}"
    } else {
        "No backup yet"
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = timestampText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (badge != null) {
            BackupStatusPill(badge = badge)
        }
    }

    val cleanRawStatus = rawStatus?.trim().orEmpty()
    val showDetailLine = badge != null &&
        (badge.tone == BackupResultTone.ERROR || badge.tone == BackupResultTone.WARNING) &&
        cleanRawStatus.isNotEmpty() &&
        !cleanRawStatus.equals(badge.label, ignoreCase = true)
    if (showDetailLine) {
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = cleanRawStatus,
            style = MaterialTheme.typography.labelSmall,
            color = if (badge.tone == BackupResultTone.ERROR) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }

    Spacer(Modifier.height(Spacing.sm))

    if (summary == null) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Text(
                text = "Summary available after next backup",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
            )
        }
    } else {
        val items = remember(summary) {
            listOf(
                BackupSummaryTileItem(
                    iconRes = R.drawable.ic_bookmark_outline,
                    valueText = summary.savedCount.toString(),
                    label = "Saved",
                    isActive = summary.savedCount > 0,
                    accessibilityDescription = "Saved jobs in latest backup: ${summary.savedCount}"
                ),
                BackupSummaryTileItem(
                    iconRes = R.drawable.ic_check_circle,
                    valueText = summary.appliedCount.toString(),
                    label = "Applied",
                    isActive = summary.appliedCount > 0,
                    accessibilityDescription = "Applied jobs in latest backup: ${summary.appliedCount}"
                ),
                BackupSummaryTileItem(
                    iconRes = R.drawable.ic_description,
                    valueText = summary.documentsCount.toString(),
                    label = "Documents",
                    compactLabel = "Docs",
                    isActive = summary.documentsCount > 0,
                    accessibilityDescription = "Documents in latest backup: ${summary.documentsCount}"
                ),
                BackupSummaryTileItem(
                    iconRes = R.drawable.ic_key_round,
                    valueText = summary.credentialsCount.toString(),
                    label = "Login",
                    isActive = summary.credentialsCount > 0,
                    accessibilityDescription = "Login credentials in latest backup: ${summary.credentialsCount}"
                ),
                BackupSummaryTileItem(
                    iconRes = if (summary.hasProfile) R.drawable.ic_user_check else R.drawable.ic_person,
                    valueText = if (summary.hasProfile) "✓" else "—",
                    label = "Profile",
                    isActive = summary.hasProfile,
                    accessibilityDescription = if (summary.hasProfile) {
                        "Profile information: included in latest backup"
                    } else {
                        "Profile information: not included in latest backup"
                    }
                ),
                BackupSummaryTileItem(
                    iconRes = R.drawable.ic_settings,
                    valueText = if (summary.hasSettings) "✓" else "—",
                    label = "Settings",
                    isActive = summary.hasSettings,
                    showCheckBadge = summary.hasSettings,
                    accessibilityDescription = if (summary.hasSettings) {
                        "Settings: included in latest backup"
                    } else {
                        "Settings: not included in latest backup"
                    }
                )
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = Spacing.sm)
            ) {
                val useCompactLabels = maxWidth < 310.dp
                val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items.forEachIndexed { index, item ->
                        if (index > 0) {
                            Box(
                                modifier = Modifier
                                    .width(0.5.dp)
                                    .height(34.dp)
                                    .background(dividerColor)
                            )
                        }
                        BackupSummaryCompactCell(
                            item = item,
                            useCompactLabel = useCompactLabels,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupStatusPill(
    badge: BackupResultBadge,
    modifier: Modifier = Modifier
) {
    val (bg, fg) = when (badge.tone) {
        BackupResultTone.SUCCESS ->
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f) to MaterialTheme.colorScheme.onPrimaryContainer
        BackupResultTone.WARNING ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        BackupResultTone.ERROR ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        BackupResultTone.NEUTRAL ->
            MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraSmall,
        color = bg
    ) {
        Text(
            text = badge.label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 3.dp)
        )
    }
}

@Composable
private fun BackupSummaryCompactCell(
    item: BackupSummaryTileItem,
    useCompactLabel: Boolean,
    modifier: Modifier = Modifier
) {
    val cellBg = MaterialTheme.colorScheme.surfaceContainerLow
    val iconTint = if (item.isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    }
    val valueColor = if (item.isActive) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val checkColor = MaterialTheme.colorScheme.primary
    val onCheckColor = MaterialTheme.colorScheme.onPrimary
    val displayLabel = if (useCompactLabel) item.compactLabel else item.label

    Column(
        modifier = modifier
            .clearAndSetSemantics { contentDescription = item.accessibilityDescription }
            .padding(horizontal = 1.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Box(
            modifier = Modifier.size(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(item.iconRes),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(15.dp)
            )
            if (item.showCheckBadge) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-2).dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(cellBg),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(checkColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.size(4.5.dp)) {
                            val path = Path().apply {
                                moveTo(size.width * 0.14f, size.height * 0.52f)
                                lineTo(size.width * 0.42f, size.height * 0.80f)
                                lineTo(size.width * 0.86f, size.height * 0.22f)
                            }
                            drawPath(
                                path = path,
                                color = onCheckColor,
                                style = Stroke(
                                    width = 1.1.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round
                                )
                            )
                        }
                    }
                }
            }
        }
        Box(
            modifier = Modifier.height(16.dp),
            contentAlignment = Alignment.Center
        ) {
            if (item.valueText == "✓") {
                val checkTint = MaterialTheme.colorScheme.primary
                Canvas(modifier = Modifier.size(11.dp)) {
                    val path = Path().apply {
                        moveTo(size.width * 0.14f, size.height * 0.54f)
                        lineTo(size.width * 0.40f, size.height * 0.80f)
                        lineTo(size.width * 0.86f, size.height * 0.22f)
                    }
                    drawPath(
                        path = path,
                        color = checkTint,
                        style = Stroke(
                            width = 1.8.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }
            } else {
                Text(
                    text = item.valueText,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp)
                    ),
                    color = valueColor,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Center
                )
            }
        }
        Text(
            text = displayLabel,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = androidx.compose.ui.unit.TextUnit(
                    if (useCompactLabel) 9f else 9.5f,
                    androidx.compose.ui.unit.TextUnitType.Sp
                ),
                letterSpacing = androidx.compose.ui.unit.TextUnit(-0.2f, androidx.compose.ui.unit.TextUnitType.Sp),
                lineHeight = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp)
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            textAlign = TextAlign.Center
        )
    }
}

