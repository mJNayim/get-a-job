package com.getajob.tracker.ui.util

import androidx.compose.runtime.Composable
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * English-only application UI locale (Pass C). Raw Bengali text inside Alljobs job records
 * and user-uploaded documents is preserved completely untouched.
 */
enum class AppLanguage(val tag: String) {
    EN("en")
}

@Composable
fun LocalizedAppWrapper(
    @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN,
    content: @Composable () -> Unit
) {
    content()
}

object LocaleFormatters {
    private val DATE_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH)
    private val DATE_TIME_FMT = DateTimeFormatter.ofPattern("dd MMM, hh:mm a", Locale.ENGLISH)
    private val FULL_DATE_TIME_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a", Locale.ENGLISH)

    fun formatDate(epochMillis: Long, @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(DATE_FMT)

    fun formatDateTime(epochMillis: Long, @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(DATE_TIME_FMT)

    fun formatFullDateTime(epochMillis: Long, @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(FULL_DATE_TIME_FMT)

    fun formatInt(value: Int, @Suppress("UNUSED_PARAMETER") language: AppLanguage = AppLanguage.EN): String =
        NumberFormat.getIntegerInstance(Locale.ENGLISH).apply { isGroupingUsed = false }.format(value)

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(Locale.ENGLISH, bytes / 1024.0)
        else -> "%.2f MB".format(Locale.ENGLISH, bytes / (1024.0 * 1024.0))
    }
}
