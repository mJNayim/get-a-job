package com.getajob.tracker.ui.util

import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import com.getajob.tracker.domain.ApplicationUrlResult
import com.getajob.tracker.domain.ApplicationUrlValidator

sealed class OpenUrlResult {
    data object Opened : OpenUrlResult()
    data class Invalid(val reason: String) : OpenUrlResult()
    data object NoBrowserAvailable : OpenUrlResult()
}

object ExternalLinks {
    /**
     * Opens ONLY a validated job-specific http/https application URL in the default browser
     * (Chrome Custom Tabs when HTTPS is available, falling back to standard ACTION_VIEW).
     * Never silently falls back to an unrelated organization homepage.
     */
    fun openApplicationUrl(context: Context, rawUrl: String?): OpenUrlResult {
        val validated = ApplicationUrlValidator.validate(rawUrl)
        if (validated is ApplicationUrlResult.Invalid) {
            return OpenUrlResult.Invalid(validated.reason)
        }
        val url = (validated as ApplicationUrlResult.Valid).normalizedUrl
        val uri = url.toUri()
        val scheme = uri.scheme?.lowercase()

        // Prefer default browser VIEW intent so Chrome opens natively when set as default;
        // fall back to Custom Tabs if needed.
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openedView = runCatching { context.startActivity(viewIntent) }.isSuccess
        if (openedView) return OpenUrlResult.Opened

        if (scheme == "https") {
            val customTabsOk = runCatching {
                CustomTabsIntent.Builder().build().launchUrl(context, uri)
            }.isSuccess
            if (customTabsOk) return OpenUrlResult.Opened
        }

        return OpenUrlResult.NoBrowserAvailable
    }

    /**
     * Opens a verified general http/https link (circular PDF, Drive webViewLink, notice/result).
     * Returns true if launched cleanly.
     */
    fun openUrl(context: Context, rawUrl: String?): Boolean {
        val validated = ApplicationUrlValidator.validate(rawUrl)
        if (validated !is ApplicationUrlResult.Valid) return false
        val uri = validated.normalizedUrl.toUri()
        val scheme = uri.scheme?.lowercase()

        if (scheme == "https") {
            val customTabsOk = runCatching {
                CustomTabsIntent.Builder().build().launchUrl(context, uri)
            }.isSuccess
            if (customTabsOk) return true
        }

        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(viewIntent) }.isSuccess
    }
}
