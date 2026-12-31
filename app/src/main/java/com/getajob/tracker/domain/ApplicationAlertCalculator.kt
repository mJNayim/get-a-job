package com.getajob.tracker.domain

enum class ApplicationAlertType(val workTagPrefix: String, val label: String) {
    FEE_24H("fee_24h", "Legacy 24h fee deadline"),
    FEE_6H("fee_6h", "Legacy 6h fee deadline"),
    FEE_1H("fee_1h", "Legacy 1h fee deadline"),
    SAVED_48H("saved_48h", "48h application deadline"),
    EXAM_48H("exam_48h", "Exam reminder (48 hours before)"),
    @Deprecated("Retired — kept solely to cancel legacy persisted WorkManager jobs")
    EXAM_3H("exam_3h", "Legacy exam reminder (retired)")
}

data class PlannedApplicationAlert(
    val postPrimaryId: String,
    val type: ApplicationAlertType,
    val triggerAtEpochMillis: Long,
    val delayMillis: Long,
    val uniqueWorkName: String
)

/**
 * Pure alert offset planner:
 * - Exam / Admit Card reminder: strictly 48 hours before exam start (`EXAM_3H` retired).
 * - Saved job reminder: 48 hours before deadline.
 * - Skips any trigger already in the past.
 */
object ApplicationAlertCalculator {

    const val HOUR_MILLIS = 60L * 60L * 1000L
    const val FEE_WINDOW_MILLIS = 72L * HOUR_MILLIS

    fun calculateFeeDeadline(formSubmittedAtEpochMillis: Long): Long =
        formSubmittedAtEpochMillis + FEE_WINDOW_MILLIS

    fun uniqueWorkName(postPrimaryId: String, type: ApplicationAlertType): String =
        "app_alert_${type.workTagPrefix}_$postPrimaryId"

    fun planFeeAlerts(
        postPrimaryId: String,
        feeDeadlineAtEpochMillis: Long,
        nowEpochMillis: Long
    ): List<PlannedApplicationAlert> = buildAlerts(
        postPrimaryId = postPrimaryId,
        targetEpochMillis = feeDeadlineAtEpochMillis,
        nowEpochMillis = nowEpochMillis,
        offsets = listOf(
            ApplicationAlertType.FEE_24H to 24L * HOUR_MILLIS,
            ApplicationAlertType.FEE_6H to 6L * HOUR_MILLIS,
            ApplicationAlertType.FEE_1H to 1L * HOUR_MILLIS
        )
    )

    fun planSavedDeadlineAlerts(
        postPrimaryId: String,
        deadlineAtEpochMillis: Long,
        nowEpochMillis: Long
    ): List<PlannedApplicationAlert> = buildAlerts(
        postPrimaryId = postPrimaryId,
        targetEpochMillis = deadlineAtEpochMillis,
        nowEpochMillis = nowEpochMillis,
        offsets = listOf(
            ApplicationAlertType.SAVED_48H to 48L * HOUR_MILLIS
        )
    )

    fun planExamAlerts(
        postPrimaryId: String,
        examDateAtEpochMillis: Long,
        nowEpochMillis: Long,
        firstOffsetHours: Int = 48
    ): List<PlannedApplicationAlert> = buildAlerts(
        postPrimaryId = postPrimaryId,
        targetEpochMillis = examDateAtEpochMillis,
        nowEpochMillis = nowEpochMillis,
        offsets = listOf(
            ApplicationAlertType.EXAM_48H to firstOffsetHours.coerceAtLeast(1) * HOUR_MILLIS
        )
    )

    private fun buildAlerts(
        postPrimaryId: String,
        targetEpochMillis: Long,
        nowEpochMillis: Long,
        offsets: List<Pair<ApplicationAlertType, Long>>
    ): List<PlannedApplicationAlert> {
        return offsets.mapNotNull { (type, offsetBefore) ->
            val triggerAt = targetEpochMillis - offsetBefore
            val delay = triggerAt - nowEpochMillis
            if (delay <= 0L) {
                null
            } else {
                PlannedApplicationAlert(
                    postPrimaryId = postPrimaryId,
                    type = type,
                    triggerAtEpochMillis = triggerAt,
                    delayMillis = delay,
                    uniqueWorkName = uniqueWorkName(postPrimaryId, type)
                )
            }
        }
    }
}
