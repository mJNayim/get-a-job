package com.getajob.tracker.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.BuildConfig
import com.getajob.tracker.R
import com.getajob.tracker.data.update.AppUpdateController
import com.getajob.tracker.data.update.AppUpdateUiState
import com.getajob.tracker.data.update.GitHubUpdateValidator
import com.getajob.tracker.data.update.UpdateCheckResult
import com.getajob.tracker.ui.components.AppGhostActionButton
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.SectionHeader
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge
import java.text.DateFormat
import java.util.Date
import java.util.Locale

enum class UpdatesHeroKind {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    DOWNLOAD_ERROR,
    VALIDATION_ERROR,
    INSTALL_ERROR,
    CHECK_ERROR,
    NOT_CONFIGURED
}

/** Resolves the single authoritative visual state for the Updates screen. */
fun resolveUpdatesHeroKind(state: AppUpdateUiState): UpdatesHeroKind = when {
    state.isChecking -> UpdatesHeroKind.CHECKING
    state.isDownloading && state.availableRelease != null -> UpdatesHeroKind.DOWNLOADING
    state.verifiedApk != null && state.availableRelease != null && !state.errorMessage.isNullOrBlank() &&
        state.failureStage == com.getajob.tracker.data.update.UpdateFailureStage.INSTALL -> UpdatesHeroKind.INSTALL_ERROR
    state.verifiedApk != null && state.availableRelease != null -> UpdatesHeroKind.READY_TO_INSTALL
    state.availableRelease != null && !state.errorMessage.isNullOrBlank() &&
        state.failureStage == com.getajob.tracker.data.update.UpdateFailureStage.VALIDATION -> UpdatesHeroKind.VALIDATION_ERROR
    state.availableRelease != null && !state.errorMessage.isNullOrBlank() &&
        state.failureStage == com.getajob.tracker.data.update.UpdateFailureStage.INSTALL -> UpdatesHeroKind.INSTALL_ERROR
    state.availableRelease != null && !state.errorMessage.isNullOrBlank() -> UpdatesHeroKind.DOWNLOAD_ERROR
    state.availableRelease != null -> UpdatesHeroKind.UPDATE_AVAILABLE
    state.checkResult is UpdateCheckResult.UpToDate -> UpdatesHeroKind.UP_TO_DATE
    state.checkResult is UpdateCheckResult.NotConfigured -> UpdatesHeroKind.NOT_CONFIGURED
    !state.errorMessage.isNullOrBlank() || state.checkResult is UpdateCheckResult.Error -> UpdatesHeroKind.CHECK_ERROR
    else -> UpdatesHeroKind.IDLE
}

/**
 * Maps internal update engine messages to plain, non-technical consumer wording.
 * Never exposes hashes, package IDs, versionCode, filenames, API URLs, HTTP codes, or exceptions.
 */
fun formatUserFriendlyUpdateError(rawMessage: String?): String {
    val msg = rawMessage.orEmpty().lowercase(Locale.ENGLISH)
    return when {
        msg.contains("rate limit") || msg.contains("too many") ->
            "Too many checks right now. Please try again later."
        msg.contains("sha-256") || msg.contains("signature") || msg.contains("signing") ||
            msg.contains("certificate") || msg.contains("signer") ||
            msg.contains("size mismatch") || msg.contains("package") ||
            msg.contains("not a valid android apk") || msg.contains("corrupted") ||
            msg.contains("versioncode") || msg.contains("manifest") ||
            msg.contains("untrusted") || msg.contains("checksum") ->
            "The update couldn't be verified and was removed."
        msg.contains("requires android api") ->
            "This update isn't compatible with your Android version."
        msg.contains("unable to reach") || msg.contains("timeout") ||
            msg.contains("connect") || msg.contains("network") || msg.contains("ioexception") ->
            "Couldn't connect. Check your internet and try again."
        msg.contains("not configured") ->
            "Updates are turned off for this build."
        msg.contains("no published releases") ->
            "No updates are available yet."
        else ->
            "Something went wrong. Please try again."
    }
}

/**
 * Extracts concise, user-facing release highlights from GitHub/manifest release notes.
 * Strips markdown formatting/links and ignores installation/verification/technical sections.
 */
private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)]\([^)]+\)""")

fun extractReleaseHighlights(rawNotes: String?, maxItems: Int = 5): List<String> {
    if (rawNotes.isNullOrBlank()) return emptyList()
    val result = mutableListOf<String>()
    var skipSection = false
    for (rawLine in rawNotes.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        if (trimmed.startsWith("#")) {
            val heading = trimmed.trimStart('#', ' ').lowercase(Locale.ENGLISH)
            skipSection = heading.startsWith("installation") ||
                heading.startsWith("verification") ||
                heading.startsWith("checksums") ||
                heading.startsWith("technical")
            continue
        }
        if (skipSection) continue
        if (trimmed.startsWith("Download `") || trimmed.startsWith("Checksums are provided") ||
            trimmed.startsWith("Verify the download checksum")
        ) continue
        val isBullet = trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")
        val cleaned = trimmed
            .removePrefix("- ")
            .removePrefix("* ")
            .removePrefix("• ")
            .replace(MARKDOWN_LINK_REGEX, "$1")
            .replace("**", "")
            .replace("`", "")
            .trim()
        if (cleaned.length < 6) continue
        if (isBullet) {
            result.add(cleaned.take(160))
        } else if (result.isEmpty() && !cleaned.startsWith("##")) {
            result.add(cleaned.take(160))
        }
        if (result.size >= maxItems) break
    }
    return result
}

internal fun shouldShowGitHubReleaseFallback(kind: UpdatesHeroKind, releasePageUrl: String?): Boolean =
    !releasePageUrl.isNullOrBlank() &&
        (kind == UpdatesHeroKind.DOWNLOAD_ERROR ||
            kind == UpdatesHeroKind.VALIDATION_ERROR ||
            kind == UpdatesHeroKind.INSTALL_ERROR)

/**
 * Dedicated Updates screen matching Get a Job's native typography, color tokens, spacing,
 * cards, and button components. Content order:
 * App Bar -> Status Hero -> Version Info -> What's New (when available) -> Primary Action -> Safety Footer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatesScreen(
    updateController: AppUpdateController,
    onBack: () -> Unit,
    currentVersionName: String = BuildConfig.VERSION_NAME
) {
    val state by updateController.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val trustedReleasePageUrl = remember(state.availableRelease) {
        GitHubUpdateValidator.resolveTrustedReleasePageUrl(
            release = state.availableRelease,
            owner = BuildConfig.GITHUB_REPO_OWNER,
            repo = BuildConfig.GITHUB_REPO_NAME
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                updateController.refreshInstallPermissionState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    UpdatesScreenContent(
        state = state,
        currentVersionName = currentVersionName,
        trustedReleasePageUrl = trustedReleasePageUrl,
        onBack = onBack,
        onCheckForUpdates = { updateController.checkForUpdate(manual = true) },
        onDownloadUpdate = { updateController.startDownload() },
        onCancelDownload = { updateController.cancelDownload() },
        onRetryDownload = { updateController.retryDownload() },
        onInstallUpdate = { updateController.requestInstall() },
        onOpenGitHubRelease = { url ->
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdatesScreenContent(
    state: AppUpdateUiState,
    currentVersionName: String,
    trustedReleasePageUrl: String? = null,
    onBack: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetryDownload: () -> Unit,
    onInstallUpdate: () -> Unit,
    onOpenGitHubRelease: (String) -> Unit = {}
) {
    val heroKind = resolveUpdatesHeroKind(state)
    val notCheckedLabel = stringResource(R.string.updates_not_checked_placeholder)
    val latestVersionDisplay = state.latestKnownVersionName ?: notCheckedLabel
    val lastCheckedDisplay = state.lastCheckedAtEpochMillis?.let { millis ->
        remember(millis) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                .format(Date(millis))
        }
    } ?: notCheckedLabel

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.more_check_updates_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.updates_appbar_subtitle),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.action_back)
                        )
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
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            // B. Update status hero (matches More screen icon container & native titleMedium/labelMedium scale)
            AnimatedContent(
                targetState = heroKind,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "updates_hero_state"
            ) { kind ->
                UpdatesStatusHeroCard(
                    kind = kind,
                    state = state,
                    currentVersionName = currentVersionName,
                    onCancelDownload = onCancelDownload
                )
            }

            // C. Version info section (ALWAYS above the primary action button)
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
                SectionHeader(title = stringResource(R.string.updates_version_section_title))
                AppCard(contentPadding = Spacing.md) {
                    VersionInfoRow(
                        label = stringResource(R.string.updates_installed_label),
                        value = currentVersionName,
                        valueColor = MaterialTheme.colorScheme.onSurface
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = Spacing.sm)
                    )
                    VersionInfoRow(
                        label = stringResource(R.string.updates_latest_label),
                        value = latestVersionDisplay,
                        valueColor = when {
                            heroKind == UpdatesHeroKind.UPDATE_AVAILABLE ||
                                heroKind == UpdatesHeroKind.DOWNLOADING ||
                                heroKind == UpdatesHeroKind.READY_TO_INSTALL ->
                                MaterialTheme.colorScheme.primary
                            state.latestKnownVersionName != null ->
                                MaterialTheme.colorScheme.onSurface
                            else ->
                                MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = Spacing.sm)
                    )
                    VersionInfoRow(
                        label = stringResource(R.string.updates_last_checked_label),
                        value = lastCheckedDisplay,
                        valueColor = if (state.lastCheckedAtEpochMillis != null) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }

            // C2. Concise, plain-language What's New summary when an update is available
            val showHighlights = heroKind == UpdatesHeroKind.UPDATE_AVAILABLE ||
                heroKind == UpdatesHeroKind.DOWNLOADING ||
                heroKind == UpdatesHeroKind.READY_TO_INSTALL
            val highlights = remember(state.availableRelease?.releaseNotes) {
                extractReleaseHighlights(state.availableRelease?.releaseNotes)
            }
            if (showHighlights && state.availableRelease != null) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
                    SectionHeader(title = stringResource(R.string.updates_whats_new_title))
                    AppCard(contentPadding = Spacing.md) {
                        if (highlights.isEmpty()) {
                            Text(
                                text = stringResource(R.string.updates_whats_new_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
                                highlights.forEach { item ->
                                    Row(
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                                    ) {
                                        Text(
                                            text = "•",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = item,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // D. Primary action button (reuses Get a Job's native AppPrimaryActionButton, immediately below Version info)
            UpdatesPrimaryAction(
                kind = heroKind,
                needsInstallPermission = state.needsInstallPermission,
                onCheckForUpdates = onCheckForUpdates,
                onDownloadUpdate = onDownloadUpdate,
                onRetryDownload = onRetryDownload,
                onInstallUpdate = onInstallUpdate
            )

            // Understated secondary GitHub Release fallback strictly on genuine update errors
            if (shouldShowGitHubReleaseFallback(heroKind, trustedReleasePageUrl)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    AppGhostActionButton(
                        text = stringResource(R.string.updates_view_github_release),
                        iconRes = R.drawable.ic_open_browser,
                        onClick = { onOpenGitHubRelease(trustedReleasePageUrl!!) },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.updates_manual_download_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Quiet secondary re-check action only when an update is already available
            if (heroKind == UpdatesHeroKind.UPDATE_AVAILABLE) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    AppGhostActionButton(
                        text = stringResource(R.string.update_check_button),
                        iconRes = R.drawable.ic_refresh,
                        onClick = onCheckForUpdates
                    )
                }
            }

            // E. Short security reassurance footer
            Text(
                text = stringResource(R.string.updates_safety_footer),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs)
            )
        }
    }
}

@Composable
private fun UpdatesStatusHeroCard(
    kind: UpdatesHeroKind,
    state: AppUpdateUiState,
    currentVersionName: String,
    onCancelDownload: () -> Unit
) {
    val availableVersion = state.availableRelease?.versionName.orEmpty()
    val borderColor = when (kind) {
        UpdatesHeroKind.DOWNLOAD_ERROR,
        UpdatesHeroKind.VALIDATION_ERROR,
        UpdatesHeroKind.INSTALL_ERROR,
        UpdatesHeroKind.CHECK_ERROR ->
            MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
        UpdatesHeroKind.UPDATE_AVAILABLE, UpdatesHeroKind.READY_TO_INSTALL ->
            MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    AppCard(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        borderColor = borderColor,
        contentPadding = Spacing.md
    ) {
        when (kind) {
            UpdatesHeroKind.IDLE -> HeroHeader(
                iconRes = R.drawable.ic_refresh,
                accentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = stringResource(R.string.updates_idle_heading),
                subtitle = stringResource(R.string.updates_idle_body)
            )

            UpdatesHeroKind.CHECKING -> HeroHeader(
                iconRes = null,
                accentColor = MaterialTheme.colorScheme.primary,
                title = stringResource(R.string.updates_checking_heading),
                subtitle = stringResource(R.string.updates_checking_body),
                showSpinner = true
            )

            UpdatesHeroKind.UP_TO_DATE -> HeroHeader(
                iconRes = R.drawable.ic_check_circle,
                accentColor = MaterialTheme.colorScheme.primary,
                title = stringResource(R.string.update_up_to_date_heading),
                subtitle = stringResource(R.string.updates_up_to_date_body, currentVersionName),
                badgeLabel = stringResource(R.string.updates_badge_up_to_date),
                badgeBg = MaterialTheme.colorScheme.secondaryContainer,
                badgeFg = MaterialTheme.colorScheme.onSecondaryContainer
            )

            UpdatesHeroKind.UPDATE_AVAILABLE -> HeroHeader(
                iconRes = R.drawable.ic_download,
                accentColor = MaterialTheme.colorScheme.primary,
                title = stringResource(R.string.updates_available_heading),
                subtitle = stringResource(R.string.updates_available_body, availableVersion),
                badgeLabel = stringResource(R.string.updates_badge_available),
                badgeBg = MaterialTheme.colorScheme.primaryContainer,
                badgeFg = MaterialTheme.colorScheme.onPrimaryContainer
            )

            UpdatesHeroKind.DOWNLOADING -> {
                val pct = state.downloadProgress.coerceIn(0, 100)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    HeroIconBox(
                        iconRes = R.drawable.ic_download,
                        accentColor = MaterialTheme.colorScheme.primary,
                        showSpinner = false
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.updates_downloading_heading),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.update_download_background_hint),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "$pct%",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(Spacing.sm + 2.dp))
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
                Spacer(Modifier.height(Spacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    AppGhostActionButton(
                        text = stringResource(R.string.action_cancel),
                        iconRes = R.drawable.ic_close,
                        onClick = onCancelDownload,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            UpdatesHeroKind.READY_TO_INSTALL -> HeroHeader(
                iconRes = R.drawable.ic_check_circle,
                accentColor = MaterialTheme.colorScheme.primary,
                title = stringResource(R.string.updates_ready_heading),
                subtitle = stringResource(
                    if (state.needsInstallPermission) R.string.update_ready_permission_hint
                    else R.string.update_ready_body,
                    availableVersion
                ),
                badgeLabel = stringResource(R.string.updates_badge_ready),
                badgeBg = MaterialTheme.colorScheme.secondaryContainer,
                badgeFg = MaterialTheme.colorScheme.onSecondaryContainer
            )

            UpdatesHeroKind.DOWNLOAD_ERROR -> HeroHeader(
                iconRes = R.drawable.ic_warning,
                accentColor = MaterialTheme.colorScheme.error,
                title = stringResource(R.string.updates_download_error_heading),
                subtitle = formatUserFriendlyUpdateError(state.errorMessage),
                badgeLabel = stringResource(R.string.updates_badge_error),
                badgeBg = MaterialTheme.colorScheme.errorContainer,
                badgeFg = MaterialTheme.colorScheme.onErrorContainer
            )

            UpdatesHeroKind.VALIDATION_ERROR -> HeroHeader(
                iconRes = R.drawable.ic_warning,
                accentColor = MaterialTheme.colorScheme.error,
                title = stringResource(R.string.updates_validation_error_heading),
                subtitle = formatUserFriendlyUpdateError(state.errorMessage),
                badgeLabel = stringResource(R.string.updates_badge_error),
                badgeBg = MaterialTheme.colorScheme.errorContainer,
                badgeFg = MaterialTheme.colorScheme.onErrorContainer
            )

            UpdatesHeroKind.INSTALL_ERROR -> HeroHeader(
                iconRes = R.drawable.ic_warning,
                accentColor = MaterialTheme.colorScheme.error,
                title = stringResource(R.string.updates_install_error_heading),
                subtitle = "Couldn't open Android's installer. Please try again.",
                badgeLabel = stringResource(R.string.updates_badge_error),
                badgeBg = MaterialTheme.colorScheme.errorContainer,
                badgeFg = MaterialTheme.colorScheme.onErrorContainer
            )

            UpdatesHeroKind.CHECK_ERROR -> {
                val raw = state.errorMessage ?: (state.checkResult as? UpdateCheckResult.Error)?.message
                HeroHeader(
                    iconRes = R.drawable.ic_warning,
                    accentColor = MaterialTheme.colorScheme.error,
                    title = stringResource(R.string.update_check_failed_title),
                    subtitle = formatUserFriendlyUpdateError(raw),
                    badgeLabel = stringResource(R.string.updates_badge_error),
                    badgeBg = MaterialTheme.colorScheme.errorContainer,
                    badgeFg = MaterialTheme.colorScheme.onErrorContainer
                )
            }

            UpdatesHeroKind.NOT_CONFIGURED -> HeroHeader(
                iconRes = R.drawable.ic_help_circle,
                accentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = stringResource(R.string.update_not_configured),
                subtitle = stringResource(R.string.updates_not_configured_body)
            )
        }
    }
}

@Composable
private fun HeroHeader(
    @DrawableRes iconRes: Int?,
    accentColor: Color,
    title: String,
    subtitle: String,
    showSpinner: Boolean = false,
    badgeLabel: String? = null,
    badgeBg: Color = Color.Transparent,
    badgeFg: Color = Color.Transparent
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        HeroIconBox(
            iconRes = iconRes,
            accentColor = accentColor,
            showSpinner = showSpinner
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (badgeLabel != null) {
                    StatusBadge(
                        label = badgeLabel,
                        containerColor = badgeBg,
                        contentColor = badgeFg
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HeroIconBox(
    @DrawableRes iconRes: Int?,
    accentColor: Color,
    showSpinner: Boolean
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(MaterialTheme.shapes.small)
            .background(accentColor.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center
    ) {
        when {
            showSpinner -> CircularProgressIndicator(
                color = accentColor,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp)
            )
            iconRes != null -> Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun UpdatesPrimaryAction(
    kind: UpdatesHeroKind,
    needsInstallPermission: Boolean,
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onRetryDownload: () -> Unit,
    onInstallUpdate: () -> Unit
) {
    if (kind == UpdatesHeroKind.CHECKING || kind == UpdatesHeroKind.DOWNLOADING) return

    val (labelRes, iconRes, action) = when (kind) {
        UpdatesHeroKind.UPDATE_AVAILABLE ->
            Triple(R.string.update_download_simple_action, R.drawable.ic_download, onDownloadUpdate)
        UpdatesHeroKind.READY_TO_INSTALL ->
            Triple(
                if (needsInstallPermission) R.string.update_allow_and_install_action
                else R.string.updates_install_update_action,
                R.drawable.ic_check_circle,
                onInstallUpdate
            )
        UpdatesHeroKind.DOWNLOAD_ERROR,
        UpdatesHeroKind.VALIDATION_ERROR ->
            Triple(R.string.action_retry, R.drawable.ic_refresh, onRetryDownload)
        UpdatesHeroKind.INSTALL_ERROR ->
            Triple(R.string.updates_install_update_action, R.drawable.ic_check_circle, onInstallUpdate)
        UpdatesHeroKind.CHECK_ERROR ->
            Triple(R.string.action_retry, R.drawable.ic_refresh, onCheckForUpdates)
        UpdatesHeroKind.IDLE,
        UpdatesHeroKind.UP_TO_DATE,
        UpdatesHeroKind.NOT_CONFIGURED ->
            Triple(R.string.update_check_button, R.drawable.ic_refresh, onCheckForUpdates)
        UpdatesHeroKind.CHECKING,
        UpdatesHeroKind.DOWNLOADING -> return
    }

    AppPrimaryActionButton(
        text = stringResource(labelRes),
        iconRes = iconRes,
        enabled = kind != UpdatesHeroKind.NOT_CONFIGURED,
        onClick = action,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun VersionInfoRow(
    label: String,
    value: String,
    valueColor: Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(Spacing.md))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
