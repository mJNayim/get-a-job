package com.getajob.tracker.domain

object CountdownFormatter {

    fun formatRemaining(feeDeadlineAt: Long, nowEpochMillis: Long): String {
        val remaining = feeDeadlineAt - nowEpochMillis
        if (remaining <= 0L) return "Expired"

        val totalSeconds = remaining / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return "%02dh %02dm %02ds".format(hours, minutes, seconds)
    }
}
