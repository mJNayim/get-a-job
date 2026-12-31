package com.getajob.tracker.ui.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

sealed interface ClipboardReadResult {
    data class Success(val text: String) : ClipboardReadResult
    data object Empty : ClipboardReadResult
    data object NonText : ClipboardReadResult
    data class AccessError(val reason: String) : ClipboardReadResult
}

object ClipboardHelper {

    private const val SENSITIVE_CLEAR_DELAY_MS = 60_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingClearRunnable: Runnable? = null

    /**
     * Copies text to clipboard. Marks sensitive values (passwords, NID, Birth Reg) with
     * ClipDescription.EXTRA_IS_SENSITIVE = true on API 33+ so keyboards/previews hide them,
     * and schedules a safe 60 s auto-clear ONLY if the clipboard still holds that exact value.
     * Never logs copied values.
     */
    fun copy(context: Context, label: String, value: String, sensitive: Boolean = false) {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, value)
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        manager.setPrimaryClip(clip)

        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearRunnable = null
        if (sensitive) {
            val clearTask = Runnable {
                runCatching {
                    val current = readText(appContext)
                    if (current == value) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            manager.clearPrimaryClip()
                        } else {
                            manager.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                }
            }
            pendingClearRunnable = clearTask
            mainHandler.postDelayed(clearTask, SENSITIVE_CLEAR_DELAY_MS)
        }
    }

    /**
     * Safely reads current plain-text clipboard content ONLY when invoked by an explicit
     * user Paste action. Handles empty, non-text, and restricted clipboard access gracefully.
     * Never logs clipboard content.
     */
    fun readTextResult(context: Context): ClipboardReadResult = runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@runCatching ClipboardReadResult.AccessError("Clipboard service unavailable")
        val clip = manager.primaryClip ?: return@runCatching ClipboardReadResult.Empty
        if (clip.itemCount <= 0) return@runCatching ClipboardReadResult.Empty
        val item = clip.getItemAt(0) ?: return@runCatching ClipboardReadResult.Empty
        val textField = item.text
        val hasUriOnly = textField == null && item.uri != null
        if (hasUriOnly) return@runCatching ClipboardReadResult.NonText
        val resolved = (textField ?: item.coerceToText(context))?.toString()?.trim()
        when {
            resolved.isNullOrEmpty() -> {
                val desc = clip.description
                if (desc != null &&
                    !desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
                    !desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
                ) {
                    ClipboardReadResult.NonText
                } else {
                    ClipboardReadResult.Empty
                }
            }
            else -> ClipboardReadResult.Success(resolved)
        }
    }.getOrElse { err ->
        ClipboardReadResult.AccessError(err.javaClass.simpleName)
    }

    /** Convenience wrapper returning text when available, or null. Never logs clipboard content. */
    fun readText(context: Context): String? =
        (readTextResult(context) as? ClipboardReadResult.Success)?.text
}
