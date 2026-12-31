package com.getajob.tracker.domain

import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ScanScheduleMode(val label: String) {
    ONCE_DAILY("Once daily"),
    TWICE_DAILY("Twice daily"),
    CUSTOM("Custom");

    companion object {
        fun fromStored(raw: String?): ScanScheduleMode =
            entries.firstOrNull { it.name == raw } ?: ONCE_DAILY
    }
}

data class ScanTimeSlot(
    val hour: Int,
    val minute: Int
) : Comparable<ScanTimeSlot> {
    init {
        require(hour in 0..23) { "hour must be in 0..23, was $hour" }
        require(minute in 0..59) { "minute must be in 0..59, was $minute" }
    }

    fun toMinutesOfDay(): Int = hour * 60 + minute
    fun toStorageToken(): String = "%02d:%02d".format(Locale.ENGLISH, hour, minute)
    fun format12h(): String = LocalTime.of(hour, minute).format(FMT_12H)

    override fun compareTo(other: ScanTimeSlot): Int = toMinutesOfDay().compareTo(other.toMinutesOfDay())

    companion object {
        private val FMT_12H: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH)
    }
}

/**
 * Pure, testable wall-clock scheduler calculation for one or multiple daily scan slots
 * in [zoneId]. Handles midnight rollover, timezone changes, and DST transitions cleanly.
 */
object ScanScheduleCalculator {

    const val MAX_CUSTOM_SLOTS = 4
    val DEFAULT_TWICE_DAILY_SLOTS: List<ScanTimeSlot> = listOf(
        ScanTimeSlot(11, 0),
        ScanTimeSlot(20, 0)
    )

    fun parseSlots(raw: String?, fallbackHour: Int = 11, fallbackMinute: Int = 0): List<ScanTimeSlot> {
        val parsed = raw.orEmpty()
            .split(',')
            .mapNotNull { token ->
                val parts = token.trim().split(':')
                if (parts.size != 2) return@mapNotNull null
                val h = parts[0].toIntOrNull() ?: return@mapNotNull null
                val m = parts[1].toIntOrNull() ?: return@mapNotNull null
                if (h in 0..23 && m in 0..59) ScanTimeSlot(h, m) else null
            }
            .distinct()
            .sorted()
            .take(MAX_CUSTOM_SLOTS)

        return parsed.ifEmpty {
            listOf(ScanTimeSlot(fallbackHour.coerceIn(0, 23), fallbackMinute.coerceIn(0, 59)))
        }
    }

    fun encodeSlots(slots: List<ScanTimeSlot>): String =
        slots.distinct().sorted().take(MAX_CUSTOM_SLOTS).joinToString(",") { it.toStorageToken() }

    fun resolveEffectiveSlots(
        mode: ScanScheduleMode,
        scanHour: Int,
        scanMinute: Int,
        customSlots: List<ScanTimeSlot>
    ): List<ScanTimeSlot> = when (mode) {
        ScanScheduleMode.ONCE_DAILY -> listOf(ScanTimeSlot(scanHour.coerceIn(0, 23), scanMinute.coerceIn(0, 59)))
        ScanScheduleMode.TWICE_DAILY -> customSlots.distinct().sorted().take(2).let { list ->
            when {
                list.size >= 2 -> list
                list.size == 1 -> (list + ScanTimeSlot(if (list[0].hour < 16) 20 else 11, 0)).distinct().sorted()
                else -> DEFAULT_TWICE_DAILY_SLOTS
            }
        }
        ScanScheduleMode.CUSTOM -> customSlots.distinct().sorted().take(MAX_CUSTOM_SLOTS)
            .ifEmpty { listOf(ScanTimeSlot(scanHour.coerceIn(0, 23), scanMinute.coerceIn(0, 59))) }
    }

    fun nextTriggerFromSlotsEpochMillis(
        nowEpochMillis: Long,
        slots: List<ScanTimeSlot>,
        zoneId: ZoneId
    ): Long {
        val normalized = slots.distinct().sorted()
        require(normalized.isNotEmpty()) { "At least one scan time slot is required" }
        return normalized.minOf { slot ->
            nextTriggerEpochMillis(nowEpochMillis, slot.hour, slot.minute, zoneId)
        }
    }

    fun nextTriggerEpochMillis(
        nowEpochMillis: Long,
        hour: Int,
        minute: Int,
        zoneId: ZoneId
    ): Long {
        require(hour in 0..23) { "hour must be in 0..23, was $hour" }
        require(minute in 0..59) { "minute must be in 0..59, was $minute" }

        val targetTime = LocalTime.of(hour, minute)
        val nowZoned = Instant.ofEpochMilli(nowEpochMillis).atZone(zoneId)
        val candidateToday = ZonedDateTime.of(
            LocalDateTime.of(nowZoned.toLocalDate(), targetTime),
            zoneId
        )

        val next = if (candidateToday.toInstant().toEpochMilli() > nowEpochMillis) {
            candidateToday
        } else {
            ZonedDateTime.of(
                LocalDateTime.of(nowZoned.toLocalDate().plusDays(1), targetTime),
                zoneId
            )
        }

        return next.toInstant().toEpochMilli()
    }

    fun delayMillisFrom(
        nowEpochMillis: Long,
        hour: Int,
        minute: Int,
        zoneId: ZoneId
    ): Long = (nextTriggerEpochMillis(nowEpochMillis, hour, minute, zoneId) - nowEpochMillis)
        .coerceAtLeast(0L)
}
