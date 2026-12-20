package com.mewsono.midnightbackup

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class MidnightCalcTest {

    private fun cal(year: Int, month: Int, day: Int, hour: Int, minute: Int): Calendar {
        val c = Calendar.getInstance()
        c.clear()
        c.set(year, month - 1, day, hour, minute, 0)
        return c
    }

    private fun assertMidnight(c: Calendar, year: Int, month: Int, day: Int) {
        assertEquals(year, c.get(Calendar.YEAR))
        assertEquals(month - 1, c.get(Calendar.MONTH))
        assertEquals(day, c.get(Calendar.DAY_OF_MONTH))
        assertEquals(0, c.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, c.get(Calendar.MINUTE))
        assertEquals(0, c.get(Calendar.SECOND))
        assertEquals(0, c.get(Calendar.MILLISECOND))
    }

    @Test
    fun `before midnight rolls to tonight`() {
        val next = MidnightCalc.nextMidnight(cal(2026, 12, 20, 23, 59))
        assertMidnight(next, 2026, 12, 21)
    }

    @Test
    fun `shortly after midnight rolls to the next night`() {
        val next = MidnightCalc.nextMidnight(cal(2026, 12, 20, 0, 30))
        assertMidnight(next, 2026, 12, 21)
    }

    @Test
    fun `exactly midnight schedules tomorrow`() {
        val next = MidnightCalc.nextMidnight(cal(2026, 12, 20, 0, 0))
        assertMidnight(next, 2026, 12, 21)
    }

    @Test
    fun `midday schedules tonight`() {
        val next = MidnightCalc.nextMidnight(cal(2026, 12, 20, 12, 0))
        assertMidnight(next, 2026, 12, 21)
    }

    @Test
    fun `year rollover`() {
        val next = MidnightCalc.nextMidnight(cal(2026, 12, 31, 12, 0))
        assertMidnight(next, 2027, 1, 1)
    }

    @Test
    fun `custom time later today stays today`() {
        val next = MidnightCalc.nextScheduledTime(cal(2026, 12, 20, 10, 0), 18, 30)
        assertEquals(2026, next.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, next.get(Calendar.MONTH))
        assertEquals(20, next.get(Calendar.DAY_OF_MONTH))
        assertEquals(18, next.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, next.get(Calendar.MINUTE))
        assertEquals(0, next.get(Calendar.SECOND))
        assertEquals(0, next.get(Calendar.MILLISECOND))
    }

    @Test
    fun `custom time already passed rolls to tomorrow`() {
        val next = MidnightCalc.nextScheduledTime(cal(2026, 12, 20, 20, 0), 18, 30)
        assertEquals(21, next.get(Calendar.DAY_OF_MONTH))
        assertEquals(18, next.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, next.get(Calendar.MINUTE))
    }

    @Test
    fun `exactly at custom time rolls to tomorrow`() {
        val next = MidnightCalc.nextScheduledTime(cal(2026, 12, 20, 18, 30), 18, 30)
        assertEquals(21, next.get(Calendar.DAY_OF_MONTH))
        assertEquals(18, next.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, next.get(Calendar.MINUTE))
    }

    @Test
    fun `custom midnight matches nextMidnight`() {
        val next = MidnightCalc.nextScheduledTime(cal(2026, 12, 20, 12, 0), 0, 0)
        assertMidnight(next, 2026, 12, 21)
    }
}
