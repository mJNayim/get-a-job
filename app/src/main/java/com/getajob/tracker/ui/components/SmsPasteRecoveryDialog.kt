package com.getajob.tracker.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.getajob.tracker.R
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.remote.SmsFindCorrectPostCoordinator
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.SmsPasswordParser
import com.getajob.tracker.ui.detail.FindCorrectPostUiState
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.util.ClipboardHelper
import com.getajob.tracker.ui.util.ClipboardReadResult
import kotlinx.coroutines.delay

enum class SmsPasteFailureReason {
    EMPTY_INPUT,
    MISSING_FIELDS,
    UNSUPPORTED_FORMAT,
    MALFORMED
}

data class SmsRecoveryRequest(
    val initialText: String = "",
    val reason: SmsPasteFailureReason = SmsPasteFailureReason.MALFORMED,
    val message: String = SmsPasteRecoveryHelper.messageForReason(reason)
)

/**
 * Pure-JVM helper for SMS paste recovery classification and safe clipboard insertion.
 * Never logs SMS contents, User IDs, or passwords.
 */
object SmsPasteRecoveryHelper {

    fun classifyFailure(rawText: String): SmsPasteFailureReason {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return SmsPasteFailureReason.EMPTY_INPUT
        val lower = trimmed.lowercase()
        val mentionsUser = lower.contains("user") || trimmed.contains("ইউজার")
        val mentionsPass = lower.contains("pass") || lower.contains("pwd") ||
            trimmed.contains("পাসওয়ার্ড") || trimmed.contains("পাসওয়ার্ড")
        val mentionsTeletalk = lower.contains("teletalk") || lower.contains("16222") ||
            lower.contains("payment") || trimmed.contains("পেমেন্ট")
        return when {
            (mentionsUser xor mentionsPass) -> SmsPasteFailureReason.MISSING_FIELDS
            mentionsUser && mentionsPass -> SmsPasteFailureReason.MALFORMED
            !mentionsTeletalk -> SmsPasteFailureReason.UNSUPPORTED_FORMAT
            else -> SmsPasteFailureReason.MISSING_FIELDS
        }
    }

    fun messageForReason(reason: SmsPasteFailureReason): String = when (reason) {
        SmsPasteFailureReason.EMPTY_INPUT ->
            "Enter or paste a Teletalk payment SMS to extract User ID and Password."
        SmsPasteFailureReason.MISSING_FIELDS ->
            "Could not find both User ID and Password. Edit the SMS text or tap Paste from clipboard."
        SmsPasteFailureReason.UNSUPPORTED_FORMAT ->
            "This text does not match a supported Teletalk SMS format. Edit it or paste a valid SMS."
        SmsPasteFailureReason.MALFORMED ->
            "SMS could not be parsed cleanly. Check the formatting, edit it, and retry extraction."
    }

    /**
     * Merges explicitly-pasted clipboard text into the input field without silently erasing
     * unrelated existing input when clipboard is empty, non-text, or inaccessible.
     */
    fun applyClipboardResult(
        currentInput: String,
        result: ClipboardReadResult
    ): Pair<String, String?> = when (result) {
        is ClipboardReadResult.Success -> result.text to null
        ClipboardReadResult.Empty ->
            currentInput to "Clipboard is empty. Copy the Teletalk SMS first, or type manually."
        ClipboardReadResult.NonText ->
            currentInput to "Clipboard does not contain plain text. Copy the SMS text and try again."
        is ClipboardReadResult.AccessError ->
            currentInput to "Unable to access clipboard right now. Type or long-press Paste inside the box."
    }

    fun parseOrRecover(rawText: String): Pair<ParsedSmsCredential?, SmsRecoveryRequest?> {
        val parsed = SmsPasswordParser.parse(rawText)
        return if (parsed != null && parsed.hasCredentialData &&
            (!parsed.userId.isNullOrBlank() || !parsed.password.isNullOrBlank())
        ) {
            parsed to null
        } else {
            val reason = classifyFailure(rawText)
            null to SmsRecoveryRequest(
                initialText = "",
                reason = reason,
                message = messageForReason(reason)
            )
        }
    }

    /**
     * Pure-JVM decision logic for the recovery dialog's "Paste" button:
     * - If the user already entered/pasted text manually, NEVER overwrite it with clipboard;
     *   parse the user's current text directly.
     * - If the field is empty, use the explicitly-read clipboard result and immediately
     *   attempt extraction without requiring a second Extract tap.
     */
    data class PasteActionOutcome(
        val nextInput: String,
        val parsed: ParsedSmsCredential?,
        val errorMessage: String?
    )

    fun handlePasteAction(
        currentInput: String,
        clipboardReadProvider: () -> ClipboardReadResult
    ): PasteActionOutcome {
        val trimmed = currentInput.trim()
        if (trimmed.isNotEmpty()) {
            val (res, recovery) = parseOrRecover(trimmed)
            return if (res != null) {
                PasteActionOutcome(nextInput = currentInput, parsed = res, errorMessage = null)
            } else {
                PasteActionOutcome(nextInput = currentInput, parsed = null, errorMessage = recovery?.message)
            }
        }

        val clipRes = clipboardReadProvider()
        return when (clipRes) {
            is ClipboardReadResult.Success -> {
                val (res, recovery) = parseOrRecover(clipRes.text)
                if (res != null) {
                    PasteActionOutcome(nextInput = clipRes.text, parsed = res, errorMessage = null)
                } else {
                    PasteActionOutcome(nextInput = clipRes.text, parsed = null, errorMessage = recovery?.message)
                }
            }
            else -> {
                val (nextText, msg) = applyClipboardResult(currentInput, clipRes)
                PasteActionOutcome(nextInput = nextText, parsed = null, errorMessage = msg)
            }
        }
    }
}

enum class SmsDialogMatchState {
    INPUT,
    MISMATCH,
    UNCERTAIN_MATCH,
    MATCH_AWAITING_CONFIRMATION,
    VALID_CONFIRMED
}

data class SmsDialogActionVisibility(
    val matchState: SmsDialogMatchState,
    val showFindCorrectPost: Boolean,
    val showEditSms: Boolean,
    val showSave: Boolean,
    val showSaveAndDownload: Boolean,
    val showConfirmMatch: Boolean,
    val reserveFooterSpace: Boolean
)

/**
 * Pure-JVM visibility policy guaranteeing that `Save` and `Save & Download` are completely
 * absent (never merely disabled and never reserving layout space) whenever the SMS does not
 * have a valid, confirmed recruitment association.
 */
object SmsDialogActionPolicy {

    fun resolveForJobDetail(
        hasParsedSms: Boolean,
        hasCurrentPost: Boolean,
        isMismatchWithCurrentPost: Boolean,
        findCorrectPostState: FindCorrectPostUiState,
        selectedMatchedPostId: String?,
        matchConfirmed: Boolean,
        showDownloadApplicantCopy: Boolean
    ): SmsDialogActionVisibility {
        if (!hasParsedSms) {
            return SmsDialogActionVisibility(
                matchState = SmsDialogMatchState.INPUT,
                showFindCorrectPost = false,
                showEditSms = false,
                showSave = false,
                showSaveAndDownload = false,
                showConfirmMatch = false,
                reserveFooterSpace = true
            )
        }

        // If user is in a Find Correct Post flow, NEVER allow saving until an exact non-conflicting
        // match is selected AND explicitly confirmed by the user.
        when (findCorrectPostState) {
            is FindCorrectPostUiState.Searching -> {
                return SmsDialogActionVisibility(
                    matchState = SmsDialogMatchState.MISMATCH,
                    showFindCorrectPost = true,
                    showEditSms = true,
                    showSave = false,
                    showSaveAndDownload = false,
                    showConfirmMatch = false,
                    reserveFooterSpace = false
                )
            }
            is FindCorrectPostUiState.Matched -> {
                return if (matchConfirmed && !selectedMatchedPostId.isNullOrBlank()) {
                    SmsDialogActionVisibility(
                        matchState = SmsDialogMatchState.VALID_CONFIRMED,
                        showFindCorrectPost = false,
                        showEditSms = true,
                        showSave = true,
                        showSaveAndDownload = showDownloadApplicantCopy,
                        showConfirmMatch = false,
                        reserveFooterSpace = true
                    )
                } else {
                    SmsDialogActionVisibility(
                        matchState = SmsDialogMatchState.MATCH_AWAITING_CONFIRMATION,
                        showFindCorrectPost = false,
                        showEditSms = true,
                        showSave = false,
                        showSaveAndDownload = false,
                        showConfirmMatch = true,
                        reserveFooterSpace = false
                    )
                }
            }
            is FindCorrectPostUiState.Multiple -> {
                return if (matchConfirmed && !selectedMatchedPostId.isNullOrBlank()) {
                    SmsDialogActionVisibility(
                        matchState = SmsDialogMatchState.VALID_CONFIRMED,
                        showFindCorrectPost = false,
                        showEditSms = true,
                        showSave = true,
                        showSaveAndDownload = showDownloadApplicantCopy,
                        showConfirmMatch = false,
                        reserveFooterSpace = true
                    )
                } else {
                    SmsDialogActionVisibility(
                        matchState = SmsDialogMatchState.UNCERTAIN_MATCH,
                        showFindCorrectPost = false,
                        showEditSms = true,
                        showSave = false,
                        showSaveAndDownload = false,
                        showConfirmMatch = true,
                        reserveFooterSpace = false
                    )
                }
            }
            is FindCorrectPostUiState.Blocked -> {
                // When the exact matching recruitment is pending Google Drive cleanup, do NOT offer
                // Save, Save & Download, or a futile Find correct post recovery search!
                return SmsDialogActionVisibility(
                    matchState = SmsDialogMatchState.MISMATCH,
                    showFindCorrectPost = false,
                    showEditSms = true,
                    showSave = false,
                    showSaveAndDownload = false,
                    showConfirmMatch = false,
                    reserveFooterSpace = false
                )
            }
            is FindCorrectPostUiState.NotFound,
            is FindCorrectPostUiState.Error -> {
                return SmsDialogActionVisibility(
                    matchState = SmsDialogMatchState.MISMATCH,
                    showFindCorrectPost = true,
                    showEditSms = true,
                    showSave = false,
                    showSaveAndDownload = false,
                    showConfirmMatch = false,
                    reserveFooterSpace = false
                )
            }
            is FindCorrectPostUiState.Idle -> Unit
        }

        if (!hasCurrentPost || isMismatchWithCurrentPost) {
            return SmsDialogActionVisibility(
                matchState = SmsDialogMatchState.MISMATCH,
                showFindCorrectPost = true,
                showEditSms = true,
                showSave = false,
                showSaveAndDownload = false,
                showConfirmMatch = false,
                reserveFooterSpace = false
            )
        }

        return SmsDialogActionVisibility(
            matchState = SmsDialogMatchState.VALID_CONFIRMED,
            showFindCorrectPost = false,
            showEditSms = true,
            showSave = true,
            showSaveAndDownload = showDownloadApplicantCopy,
            showConfirmMatch = false,
            reserveFooterSpace = true
        )
    }

    fun resolveForDocumentsReview(
        isSearching: Boolean,
        hasSelectedPost: Boolean,
        selectedPostConflicts: Boolean,
        isExactReliableMatch: Boolean,
        selectionConfirmed: Boolean
    ): SmsDialogActionVisibility {
        if (isSearching || selectedPostConflicts) {
            return SmsDialogActionVisibility(
                matchState = SmsDialogMatchState.MISMATCH,
                showFindCorrectPost = true,
                showEditSms = false,
                showSave = false,
                showSaveAndDownload = false,
                showConfirmMatch = false,
                reserveFooterSpace = false
            )
        }
        if (!hasSelectedPost) {
            return SmsDialogActionVisibility(
                matchState = SmsDialogMatchState.UNCERTAIN_MATCH,
                showFindCorrectPost = true,
                showEditSms = false,
                showSave = false,
                showSaveAndDownload = false,
                showConfirmMatch = false,
                reserveFooterSpace = false
            )
        }
        if (!isExactReliableMatch && !selectionConfirmed) {
            return SmsDialogActionVisibility(
                matchState = SmsDialogMatchState.MATCH_AWAITING_CONFIRMATION,
                showFindCorrectPost = true,
                showEditSms = false,
                showSave = false,
                showSaveAndDownload = false,
                showConfirmMatch = true,
                reserveFooterSpace = false
            )
        }
        return SmsDialogActionVisibility(
            matchState = SmsDialogMatchState.VALID_CONFIRMED,
            showFindCorrectPost = false,
            showEditSms = false,
            showSave = true,
            showSaveAndDownload = true,
            showConfirmMatch = false,
            reserveFooterSpace = true
        )
    }
}

/**
 * Shared SMS Paste & Failure-Recovery dialog used by both Job Detail and Documents.
 *
 * Privacy & UX guarantees:
 * - Opens with an EMPTY focused input field and shows the soft keyboard.
 * - Instruction text is strictly a placeholder (`"Paste Teletalk SMS here"`), never input content.
 * - `"Paste"` button explicitly reads clipboard when the field is empty and immediately extracts,
 *   OR parses the user's manually entered/pasted text without overwriting it.
 * - Never exposes `Save` or `Save & Download` when the SMS mismatches or lacks confirmation.
 * - Uses compact layout with zero reserved space when save actions are hidden.
 * - Never saves credentials before confirmation.
 * - Displays User ID and Password in plain readable text (zero masking).
 */
@Composable
fun SmsPasteRecoveryDialog(
    initialError: String? = null,
    initialParsed: ParsedSmsCredential? = null,
    initialRawText: String = "",
    currentPost: JobPostEntity? = null,
    existingCredential: JobCredentialEntity? = null,
    showDownloadApplicantCopy: Boolean = false,
    findCorrectPostState: FindCorrectPostUiState = FindCorrectPostUiState.Idle,
    onFindCorrectPost: ((parsed: ParsedSmsCredential, rawText: String) -> Unit)? = null,
    onResetFindCorrectPost: (() -> Unit)? = null,
    onSaveForConfirmedPost: ((targetPostId: String, parsed: ParsedSmsCredential, downloadApplicantCopyAfter: Boolean, confirmOverwrite: Boolean) -> Unit)? = null,
    onDismiss: () -> Unit,
    onExtractedForReview: ((rawText: String, parsed: ParsedSmsCredential) -> Unit)? = null,
    onSaveForJob: ((parsed: ParsedSmsCredential, downloadApplicantCopyAfter: Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    var rawSms by remember { mutableStateOf("") }
    var retainedRawForSearch by remember(initialRawText) { mutableStateOf(initialRawText) }
    var parsed by remember(initialParsed) { mutableStateOf(initialParsed) }
    var parseError by remember(initialError) { mutableStateOf(initialError) }
    var focusTick by remember { mutableStateOf(0) }
    var isSubmitting by remember { mutableStateOf(false) }
    var selectedMatchedPostId by remember(findCorrectPostState, parsed) {
        mutableStateOf(
            when (findCorrectPostState) {
                is FindCorrectPostUiState.Matched -> findCorrectPostState.result.candidate.post.postPrimaryId
                is FindCorrectPostUiState.Multiple -> null
                else -> null
            }
        )
    }
    var matchConfirmed by remember(findCorrectPostState, parsed) { mutableStateOf(false) }
    var confirmOverwriteTargetId by remember(findCorrectPostState, selectedMatchedPostId, parsed) {
        mutableStateOf<String?>(null)
    }
    var confirmOverwriteCurrent by remember(initialParsed, currentPost?.postPrimaryId) {
        mutableStateOf(false)
    }

    val mismatch = if (currentPost != null) parsed?.conflictsWithJob(currentPost) == true else false
    val actionVisibility = SmsDialogActionPolicy.resolveForJobDetail(
        hasParsedSms = parsed != null,
        hasCurrentPost = currentPost != null,
        isMismatchWithCurrentPost = mismatch,
        findCorrectPostState = findCorrectPostState,
        selectedMatchedPostId = selectedMatchedPostId,
        matchConfirmed = matchConfirmed,
        showDownloadApplicantCopy = showDownloadApplicantCopy
    )
    val isFromConfirmedFindPost = (findCorrectPostState is FindCorrectPostUiState.Matched ||
        findCorrectPostState is FindCorrectPostUiState.Multiple) &&
        matchConfirmed &&
        selectedMatchedPostId != null

    val selectedMatchedPost: JobPostEntity? = when (findCorrectPostState) {
        is FindCorrectPostUiState.Matched ->
            findCorrectPostState.result.candidate.post.takeIf { it.postPrimaryId == selectedMatchedPostId }
        is FindCorrectPostUiState.Multiple ->
            findCorrectPostState.result.candidates.firstOrNull { it.post.postPrimaryId == selectedMatchedPostId }?.post
        else -> null
    }
    val selectedTargetExistingCred: JobCredentialEntity? = when (findCorrectPostState) {
        is FindCorrectPostUiState.Matched ->
            if (selectedMatchedPostId == findCorrectPostState.result.candidate.post.postPrimaryId) {
                findCorrectPostState.result.existingCredential
            } else null
        is FindCorrectPostUiState.Multiple ->
            selectedMatchedPostId?.let { findCorrectPostState.result.existingCredentialsByPostId[it] }
        else -> null
    }
    val selectedTargetHasConflict = parsed != null &&
        SmsFindCorrectPostCoordinator.hasCredentialConflict(selectedTargetExistingCred, parsed!!)
    val currentPostHasConflict = parsed != null &&
        SmsFindCorrectPostCoordinator.hasCredentialConflict(existingCredential, parsed!!)

    val clearAndDismiss: () -> Unit = {
        rawSms = ""
        retainedRawForSearch = ""
        parsed = null
        matchConfirmed = false
        selectedMatchedPostId = null
        confirmOverwriteTargetId = null
        confirmOverwriteCurrent = false
        onResetFindCorrectPost?.invoke()
        onDismiss()
    }

    val resetToEditSms: () -> Unit = {
        parsed = null
        matchConfirmed = false
        selectedMatchedPostId = null
        confirmOverwriteTargetId = null
        confirmOverwriteCurrent = false
        onResetFindCorrectPost?.invoke()
        focusTick++
    }

    // Focus input & open keyboard cleanly WITHOUT touching the clipboard!
    LaunchedEffect(focusTick, parsed == null) {
        if (parsed == null) {
            delay(80L)
            runCatching {
                focusRequester.requestFocus()
                keyboardController?.show()
            }
        }
    }

    Dialog(onDismissRequest = clearAndDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.lg + 4.dp, vertical = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = "Paste Teletalk SMS",
                    style = MaterialTheme.typography.headlineSmall,
                    color = AlertDialogDefaults.titleContentColor
                )

                when (actionVisibility.matchState) {
                    SmsDialogMatchState.INPUT -> {
                        OutlinedTextField(
                            value = rawSms,
                            onValueChange = {
                                rawSms = it
                                parseError = null
                            },
                            placeholder = { Text("Paste Teletalk SMS here") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                        )
                        parseError?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (existingCredential != null) {
                            Text(
                                text = "Existing saved credentials remain unchanged until you confirm a valid extraction.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.xs),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppGhostActionButton(
                                text = stringResource(R.string.action_cancel),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                onClick = clearAndDismiss
                            )
                            AppPrimaryActionButton(
                                text = "Paste",
                                onClick = {
                                    val outcome = SmsPasteRecoveryHelper.handlePasteAction(
                                        currentInput = rawSms,
                                        clipboardReadProvider = { ClipboardHelper.readTextResult(context) }
                                    )
                                    rawSms = outcome.nextInput
                                    if (outcome.parsed == null) {
                                        parseError = outcome.errorMessage
                                        focusTick++
                                    } else if (onExtractedForReview != null) {
                                        val textForReview = outcome.nextInput.trim()
                                        rawSms = ""
                                        retainedRawForSearch = ""
                                        onExtractedForReview(textForReview, outcome.parsed)
                                    } else {
                                        retainedRawForSearch = outcome.nextInput.trim()
                                        matchConfirmed = false
                                        selectedMatchedPostId = null
                                        confirmOverwriteTargetId = null
                                        confirmOverwriteCurrent = false
                                        onResetFindCorrectPost?.invoke()
                                        parsed = outcome.parsed
                                        parseError = null
                                    }
                                }
                            )
                        }
                    }

                    SmsDialogMatchState.MISMATCH -> {
                        val p = parsed!!
                        val isSearching = findCorrectPostState is FindCorrectPostUiState.Searching
                        SmsExtractedCredentialsCard(
                            parsed = p,
                            badgeLabel = if (findCorrectPostState is FindCorrectPostUiState.Blocked) "Pending cleanup" else "Mismatch"
                        )

                        if (mismatch && currentPost != null) {
                            Text(
                                text = "Warning: Detected post/organization does not match ${currentPost.shortName ?: currentPost.orgName} · ${currentPost.postTitle}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else if (currentPost == null) {
                            Text(
                                text = "No recruitment is currently selected for these extracted credentials.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        when (val lookup = findCorrectPostState) {
                            is FindCorrectPostUiState.Blocked -> Text(
                                text = lookup.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            is FindCorrectPostUiState.NotFound -> Text(
                                text = lookup.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            is FindCorrectPostUiState.Error -> Text(
                                text = lookup.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            else -> Unit
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            if (actionVisibility.showFindCorrectPost && onFindCorrectPost != null) {
                                AppPrimaryActionButton(
                                    text = if (isSearching) "Finding correct post…" else "Find correct post",
                                    loading = isSearching,
                                    enabled = !isSearching,
                                    onClick = { onFindCorrectPost.invoke(p, retainedRawForSearch) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (actionVisibility.showEditSms) {
                                AppSecondaryActionButton(
                                    text = "Edit SMS",
                                    onClick = resetToEditSms,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    SmsDialogMatchState.MATCH_AWAITING_CONFIRMATION,
                    SmsDialogMatchState.UNCERTAIN_MATCH -> {
                        val p = parsed!!
                        SmsExtractedCredentialsCard(parsed = p, badgeLabel = "Extracted credentials")

                        when (val lookup = findCorrectPostState) {
                            is FindCorrectPostUiState.Matched -> {
                                val matched = lookup.result.candidate
                                Text(
                                    text = if (lookup.result.recoveredFromAlljobs) {
                                        "Recovered matching recruitment from Alljobs. Confirm to link:"
                                    } else {
                                        "Matching recruitment found. Confirm to link:"
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )
                                RecruitmentMatchSelector(
                                    options = listOf(
                                        RecruitmentMatchOption(
                                            post = matched.post,
                                            scorePercent = matched.score,
                                            matchEvidence = matched.matchReason,
                                            isExactMatch = matched.isExactMatch,
                                            orgConfidencePercent = matched.orgConfidencePercent,
                                            postConfidencePercent = matched.postConfidencePercent,
                                            hasOrgConflict = matched.hasOrgConflict
                                        )
                                    ),
                                    selectedPostId = selectedMatchedPostId,
                                    onSelectPost = { id ->
                                        selectedMatchedPostId = id
                                        matchConfirmed = false
                                        confirmOverwriteTargetId = null
                                    },
                                    includeNeedsReviewOption = false
                                )
                            }
                            is FindCorrectPostUiState.Multiple -> {
                                Text(
                                    text = lookup.result.reason,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )
                                RecruitmentMatchSelector(
                                    options = lookup.result.candidates.map { c ->
                                        RecruitmentMatchOption(
                                            post = c.post,
                                            scorePercent = c.score,
                                            matchEvidence = c.matchReason,
                                            isExactMatch = c.isExactMatch,
                                            orgConfidencePercent = c.orgConfidencePercent,
                                            postConfidencePercent = c.postConfidencePercent,
                                            hasOrgConflict = c.hasOrgConflict
                                        )
                                    },
                                    selectedPostId = selectedMatchedPostId,
                                    onSelectPost = { id ->
                                        selectedMatchedPostId = id
                                        matchConfirmed = false
                                        confirmOverwriteTargetId = null
                                    },
                                    includeNeedsReviewOption = false
                                )
                            }
                            else -> Unit
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                        ) {
                            if (actionVisibility.showConfirmMatch) {
                                AppPrimaryActionButton(
                                    text = "Confirm match",
                                    enabled = selectedMatchedPostId != null,
                                    onClick = {
                                        if (selectedMatchedPostId != null) {
                                            matchConfirmed = true
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (actionVisibility.showEditSms) {
                                AppSecondaryActionButton(
                                    text = "Edit SMS",
                                    onClick = resetToEditSms,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    SmsDialogMatchState.VALID_CONFIRMED -> {
                        val p = parsed!!
                        SmsExtractedCredentialsCard(
                            parsed = p,
                            badgeLabel = if (isFromConfirmedFindPost) "Confirmed match" else "Best match"
                        )

                        if (isFromConfirmedFindPost && selectedMatchedPost != null) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary)
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs + 2.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = selectedMatchedPost.shortName ?: selectedMatchedPost.orgName,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = selectedMatchedPost.postTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                            if (selectedTargetHasConflict) {
                                Text(
                                    text = "Different credentials already exist for this post. Tap ${if (confirmOverwriteTargetId == selectedMatchedPostId) "Replace" else "Save"} again to confirm replacing them.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.error
                                )
                            } else if (selectedTargetExistingCred != null) {
                                Text(
                                    text = "Existing credentials for this post will be updated.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else if (existingCredential != null) {
                            Text(
                                text = if (currentPostHasConflict && confirmOverwriteCurrent) {
                                    "Different credentials already exist for this job. Tap again to confirm replacing them."
                                } else {
                                    "Existing credentials for this job will be updated."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (currentPostHasConflict && confirmOverwriteCurrent) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.xs),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (actionVisibility.showEditSms) {
                                AppGhostActionButton(
                                    text = "Edit SMS",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = resetToEditSms
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                if (isFromConfirmedFindPost && onSaveForConfirmedPost != null) {
                                    val targetId = selectedMatchedPostId
                                    val needsOverwriteAck = targetId != null && selectedTargetHasConflict && confirmOverwriteTargetId != targetId
                                    if (actionVisibility.showSaveAndDownload) {
                                        AppSecondaryActionButton(
                                            text = "Save & Download",
                                            iconRes = R.drawable.ic_download,
                                            enabled = !isSubmitting && targetId != null,
                                            onClick = {
                                                if (isSubmitting || targetId == null) return@AppSecondaryActionButton
                                                val toSave = parsed ?: return@AppSecondaryActionButton
                                                if (needsOverwriteAck) {
                                                    confirmOverwriteTargetId = targetId
                                                    return@AppSecondaryActionButton
                                                }
                                                isSubmitting = true
                                                val overwrite = confirmOverwriteTargetId == targetId
                                                parsed = null
                                                rawSms = ""
                                                retainedRawForSearch = ""
                                                matchConfirmed = false
                                                onSaveForConfirmedPost(targetId, toSave, true, overwrite)
                                            }
                                        )
                                    }
                                    if (actionVisibility.showSave) {
                                        AppPrimaryActionButton(
                                            text = when {
                                                targetId != null && selectedTargetHasConflict && confirmOverwriteTargetId == targetId -> "Replace"
                                                parsed?.password.isNullOrBlank() -> "Save User ID"
                                                else -> stringResource(R.string.action_save)
                                            },
                                            enabled = !isSubmitting && targetId != null,
                                            onClick = {
                                                if (isSubmitting || targetId == null) return@AppPrimaryActionButton
                                                val toSave = parsed ?: return@AppPrimaryActionButton
                                                if (needsOverwriteAck) {
                                                    confirmOverwriteTargetId = targetId
                                                    return@AppPrimaryActionButton
                                                }
                                                isSubmitting = true
                                                val overwrite = confirmOverwriteTargetId == targetId
                                                parsed = null
                                                rawSms = ""
                                                retainedRawForSearch = ""
                                                matchConfirmed = false
                                                onSaveForConfirmedPost(targetId, toSave, false, overwrite)
                                            }
                                        )
                                    }
                                } else {
                                    if (actionVisibility.showSaveAndDownload) {
                                        AppSecondaryActionButton(
                                            text = "Save & Download",
                                            iconRes = R.drawable.ic_download,
                                            enabled = !isSubmitting,
                                            onClick = {
                                                if (isSubmitting) return@AppSecondaryActionButton
                                                val toSave = parsed ?: return@AppSecondaryActionButton
                                                if (currentPostHasConflict && !confirmOverwriteCurrent) {
                                                    confirmOverwriteCurrent = true
                                                    return@AppSecondaryActionButton
                                                }
                                                isSubmitting = true
                                                parsed = null
                                                rawSms = ""
                                                retainedRawForSearch = ""
                                                onResetFindCorrectPost?.invoke()
                                                onSaveForJob?.invoke(toSave, true)
                                            }
                                        )
                                    }
                                    if (actionVisibility.showSave) {
                                        AppPrimaryActionButton(
                                            text = when {
                                                currentPostHasConflict && confirmOverwriteCurrent -> "Replace"
                                                parsed?.password.isNullOrBlank() -> "Save User ID"
                                                else -> stringResource(R.string.action_save)
                                            },
                                            enabled = !isSubmitting,
                                            onClick = {
                                                if (isSubmitting) return@AppPrimaryActionButton
                                                val toSave = parsed ?: return@AppPrimaryActionButton
                                                if (currentPostHasConflict && !confirmOverwriteCurrent) {
                                                    confirmOverwriteCurrent = true
                                                    return@AppPrimaryActionButton
                                                }
                                                isSubmitting = true
                                                parsed = null
                                                rawSms = ""
                                                retainedRawForSearch = ""
                                                onResetFindCorrectPost?.invoke()
                                                onSaveForJob?.invoke(toSave, false)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmsExtractedCredentialsCard(
    parsed: ParsedSmsCredential,
    badgeLabel: String
) {
    val primaryItems = buildList {
        parsed.userId?.let { add(ExtractionDetailItem("User ID", it)) }
        parsed.password?.let { add(ExtractionDetailItem("Password", it)) }
    }
    val altItems = buildList {
        parsed.postTitleHint?.let { add(ExtractionDetailItem("Post", it)) }
        parsed.orgHint?.let { add(ExtractionDetailItem("Organization", it)) }
        parsed.referenceHint?.let { add(ExtractionDetailItem("Ref", it)) }
        parsed.portalHost?.let { add(ExtractionDetailItem("Portal", it)) }
    }
    ExtractionResultCard(
        badgeLabel = badgeLabel,
        primaryItems = primaryItems,
        alternativeItems = altItems,
        alwaysShowDetails = true
    )
}
