package com.mewsono.midnightbackup

import java.util.Calendar

/**
 * Pure date math for "next midnight, local time".
 * Kept free of Android APIs so it can be unit-tested on the JVM.
 */
object MidnightCalc {

    /**
     * Returns the next 00:00:00.000 local time strictly after [from].
     * If [from] is exactly midnight, the result is tomorrow's midnight.
     * Daylight-saving transitions are handled by [Calendar].
     */
    fun nextMidnight(from: Calendar): Calendar {
        val result = from.clone() as Calendar
        result.set(Calendar.HOUR_OF_DAY, 0)
        result.set(Calendar.MINUTE, 0)
        result.set(Calendar.SECOND, 0)
        result.set(Calendar.MILLISECOND, 0)
        result.add(Calendar.DAY_OF_YEAR, 1)
        return result
    }

    /**
     * Returns the next occurrence of [hour]:[minute] local time strictly
     * after [from] — today if that time is still ahead, otherwise tomorrow.
     * Used for the user-configurable daily backup time (00:00 = midnight,
     * which makes this equivalent to [nextMidnight]).
     */
    fun nextScheduledTime(from: Calendar, hour: Int, minute: Int): Calendar {
        val result = from.clone() as Calendar
        result.set(Calendar.HOUR_OF_DAY, hour)
        result.set(Calendar.MINUTE, minute)
        result.set(Calendar.SECOND, 0)
        result.set(Calendar.MILLISECOND, 0)
        if (result.timeInMillis <= from.timeInMillis) {
            result.add(Calendar.DAY_OF_YEAR, 1)
        }
        return result
    }
}
