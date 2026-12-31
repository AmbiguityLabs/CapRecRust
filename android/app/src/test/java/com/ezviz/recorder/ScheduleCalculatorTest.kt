package com.ezviz.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

class ScheduleCalculatorTest {
    private val dhaka = ZoneOffset.ofHours(6)

    private fun ms(date: String, time: String): Long =
        ZonedDateTime.of(LocalDate.parse(date), LocalTime.parse(time), dhaka).toInstant().toEpochMilli()

    @Test
    fun overnightWindowBoundaries_22to06() {
        val start = LocalTime.of(22, 0)
        val end = LocalTime.of(6, 0)

        assertTrue(ScheduleCalculator.isOvernight(start, end))
        assertEquals(480L, ScheduleCalculator.windowDurationMinutes(start, end))

        assertFalse(ScheduleCalculator.isWithinWindow(LocalTime.of(21, 59, 59), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(22, 0, 0), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(23, 30), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(0, 0), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(5, 59, 59), start, end))
        assertFalse(ScheduleCalculator.isWithinWindow(LocalTime.of(6, 0, 0), start, end))
        assertFalse(ScheduleCalculator.isWithinWindow(LocalTime.of(14, 0), start, end))
    }

    @Test
    fun sameDayWindowBoundaries_08to17() {
        val start = LocalTime.of(8, 0)
        val end = LocalTime.of(17, 0)

        assertFalse(ScheduleCalculator.isOvernight(start, end))
        assertEquals(540L, ScheduleCalculator.windowDurationMinutes(start, end))

        assertFalse(ScheduleCalculator.isWithinWindow(LocalTime.of(7, 59), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(8, 0), start, end))
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(12, 30), start, end))
        assertFalse(ScheduleCalculator.isWithinWindow(LocalTime.of(17, 0), start, end))
    }

    @Test
    fun equalStartAndEndMeansContinuous24h() {
        val t = LocalTime.of(22, 0)
        assertTrue(ScheduleCalculator.isWithinWindow(LocalTime.of(3, 0), t, t))
        assertEquals(1440L, ScheduleCalculator.windowDurationMinutes(t, t))
        assertNull(ScheduleCalculator.nextTransition(ms("2026-12-31", "10:00"), t, t, dhaka))
    }

    @Test
    fun nextTransitionOvernightAndMidnightRollover() {
        val start = LocalTime.of(22, 0)
        val end = LocalTime.of(6, 0)

        val daytime = ScheduleCalculator.nextTransition(ms("2026-12-31", "14:00"), start, end, dhaka)
        assertNotNull(daytime)
        assertEquals(ScheduleAction.START, daytime!!.action)
        assertEquals(ms("2026-12-31", "22:00"), daytime.triggerAtEpochMillis)

        val lateNight = ScheduleCalculator.nextTransition(ms("2026-12-31", "23:15"), start, end, dhaka)
        assertNotNull(lateNight)
        assertEquals(ScheduleAction.STOP, lateNight!!.action)
        assertEquals(ms("2027-01-01", "06:00"), lateNight.triggerAtEpochMillis)

        val earlyMorning = ScheduleCalculator.nextTransition(ms("2027-01-01", "02:30"), start, end, dhaka)
        assertNotNull(earlyMorning)
        assertEquals(ScheduleAction.STOP, earlyMorning!!.action)
        assertEquals(ms("2027-01-01", "06:00"), earlyMorning.triggerAtEpochMillis)

        val exactEnd = ScheduleCalculator.nextTransition(ms("2027-01-01", "06:00"), start, end, dhaka)
        assertNotNull(exactEnd)
        assertEquals(ScheduleAction.START, exactEnd!!.action)
        assertEquals(ms("2027-01-01", "22:00"), exactEnd.triggerAtEpochMillis)
    }

    @Test
    fun nextTransitionSameDay() {
        val start = LocalTime.of(8, 0)
        val end = LocalTime.of(17, 0)

        val before = ScheduleCalculator.nextTransition(ms("2026-12-31", "06:00"), start, end, dhaka)
        assertEquals(ScheduleAction.START, before!!.action)
        assertEquals(ms("2026-12-31", "08:00"), before.triggerAtEpochMillis)

        val inside = ScheduleCalculator.nextTransition(ms("2026-12-31", "10:00"), start, end, dhaka)
        assertEquals(ScheduleAction.STOP, inside!!.action)
        assertEquals(ms("2026-12-31", "17:00"), inside.triggerAtEpochMillis)

        val after = ScheduleCalculator.nextTransition(ms("2026-12-31", "19:00"), start, end, dhaka)
        assertEquals(ScheduleAction.START, after!!.action)
        assertEquals(ms("2027-01-01", "08:00"), after.triggerAtEpochMillis)
    }
}
