package com.ezviz.recorder

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

enum class ScheduleAction {
    START,
    STOP,
}

data class NextScheduleEvent(
    val action: ScheduleAction,
    val triggerAtEpochMillis: Long,
)

/**
 * Pure schedule calculator supporting same-day windows (e.g. 08:00 -> 17:00),
 * overnight wrap windows (e.g. 22:00 -> 06:00), and 24-hour continuous windows (start == end).
 */
object ScheduleCalculator {
    fun isWithinWindow(now: LocalTime, start: LocalTime, end: LocalTime): Boolean {
        if (start == end) return true
        return if (start.isBefore(end)) {
            !now.isBefore(start) && now.isBefore(end)
        } else {
            // Overnight wrap (e.g. 22:00 -> 06:00)
            !now.isBefore(start) || now.isBefore(end)
        }
    }

    fun isOvernight(start: LocalTime, end: LocalTime): Boolean = start.isAfter(end)

    fun windowDurationMinutes(start: LocalTime, end: LocalTime): Long {
        val startMin = start.hour * 60L + start.minute
        val endMin = end.hour * 60L + end.minute
        return when {
            startMin == endMin -> 24L * 60L
            startMin < endMin -> endMin - startMin
            else -> (24L * 60L - startMin) + endMin
        }
    }

    /**
     * Computes the next alarm transition (`START` if currently outside the window,
     * `STOP` if currently inside the window). Returns `null` when `start == end` (24/7 mode).
     */
    fun nextTransition(
        nowEpochMillis: Long,
        start: LocalTime,
        end: LocalTime,
        zoneId: ZoneId,
    ): NextScheduleEvent? {
        if (start == end) return null

        val nowZdt = Instant.ofEpochMilli(nowEpochMillis).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        val nowTime = nowZdt.toLocalTime()
        val inside = isWithinWindow(nowTime, start, end)

        return if (inside) {
            val stopDate: LocalDate = if (start.isBefore(end)) {
                today
            } else {
                if (!nowTime.isBefore(start)) today.plusDays(1) else today
            }
            val trigger = nextValidMillis(stopDate, end, zoneId, nowEpochMillis)
            NextScheduleEvent(ScheduleAction.STOP, trigger)
        } else {
            val startDate: LocalDate = if (start.isBefore(end)) {
                if (nowTime.isBefore(start)) today else today.plusDays(1)
            } else {
                today
            }
            val trigger = nextValidMillis(startDate, start, zoneId, nowEpochMillis)
            NextScheduleEvent(ScheduleAction.START, trigger)
        }
    }

    private fun nextValidMillis(
        date: LocalDate,
        time: LocalTime,
        zoneId: ZoneId,
        nowEpochMillis: Long,
    ): Long {
        var candidate = ZonedDateTime.of(date, time, zoneId).toInstant().toEpochMilli()
        if (candidate <= nowEpochMillis) {
            candidate = ZonedDateTime.of(date.plusDays(1), time, zoneId).toInstant().toEpochMilli()
        }
        return candidate
    }
}
