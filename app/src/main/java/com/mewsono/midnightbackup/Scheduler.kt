package com.mewsono.midnightbackup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Scheduling strategy — the heart of the battery efficiency:
 *
 *  - One-time work anchored to the *next midnight* (00:00 local time). At the
 *    start of each run the worker enqueues the following midnight's run
 *    (self-chaining, under a date-specific unique-work name), so the daily
 *    rhythm survives failures, retries and reboots with no polling.
 *  - WorkManager constraints do the heavy lifting: the job only executes on
 *    unmetered Wi-Fi (configurable), with battery not low, optionally idle /
 *    charging. Android batches it into the overnight maintenance window —
 *    no exact alarms, wake locks, foreground service or boot receiver.
 *  - If the phone is off or busy at midnight, the persisted work simply runs
 *    at the next suitable moment and then re-arms for the next midnight.
 *
 * Every entry point is defensive: a scheduling failure is logged to the
 * in-app log instead of crashing the caller (the UI must never die because
 * WorkManager hiccuped).
 */
object Scheduler {

    const val KEY_SCHEDULED = "scheduled"
    const val KEY_FORCE = "force"

    private const val MIDNIGHT_PREFIX = "midnight-backup-"
    private const val MANUAL_WORK = "manual-backup"

    /** Enqueues the next midnight run (no-op if one is already pending). */
    fun scheduleNextMidnight(context: Context) {
        try {
            val prefs = Prefs(context)
            val now = Calendar.getInstance()
            var target = MidnightCalc.nextMidnight(now)
            // Never schedule < 1 minute out: roll to the following midnight instead
            // (avoids a degenerate chain when called a few seconds before 00:00).
            while (target.timeInMillis - now.timeInMillis < 60_000) {
                target.add(Calendar.DAY_OF_YEAR, 1)
            }

            val request = OneTimeWorkRequestBuilder<BackupWorker>()
                .setInitialDelay(target.timeInMillis - now.timeInMillis, TimeUnit.MILLISECONDS)
                .setConstraints(workConstraints(prefs))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_SCHEDULED to true))
                .build()

            workManager(context)
                .enqueueUniqueWork(nameFor(target), ExistingWorkPolicy.KEEP, request)
        } catch (e: Exception) {
            BackupLog.log(
                context,
                "Could not schedule the midnight run (${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    /** Cancels the pending midnight run and re-enqueues it with current settings. */
    fun rescheduleMidnight(context: Context) {
        try {
            val target = MidnightCalc.nextMidnight(Calendar.getInstance())
            workManager(context).cancelUniqueWork(nameFor(target))
        } catch (e: Exception) {
            BackupLog.log(context, "Could not cancel the pending run (${e.javaClass.simpleName}: ${e.message})")
        }
        scheduleNextMidnight(context)
    }

    /** Manual "Run backup now": runs as soon as the phone is online, forces an upload. */
    fun runNow(context: Context) {
        try {
            val request = OneTimeWorkRequestBuilder<BackupWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_SCHEDULED to false, KEY_FORCE to true))
                .build()
            workManager(context)
                .enqueueUniqueWork(MANUAL_WORK, ExistingWorkPolicy.REPLACE, request)
        } catch (e: Exception) {
            BackupLog.log(
                context,
                "Could not queue a manual backup (${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    /** "21 Dec 2026, 00:00" label for the UI. */
    fun nextMidnightLabel(): String {
        val target = MidnightCalc.nextMidnight(Calendar.getInstance())
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(target.time)
    }

    /**
     * Returns the WorkManager instance, initializing it manually if the
     * default startup initializer has not run (or failed). This guards against
     * the classic "WorkManager is not initialised" crash on some devices.
     */
    private fun workManager(context: Context): WorkManager {
        val appContext = context.applicationContext
        return try {
            WorkManager.getInstance(appContext)
        } catch (e: IllegalStateException) {
            try {
                WorkManager.initialize(appContext, Configuration.Builder().build())
            } catch (ignored: IllegalStateException) {
                // Already initialized (e.g. by the startup provider just now).
            }
            WorkManager.getInstance(appContext)
        }
    }

    private fun workConstraints(prefs: Prefs): Constraints {
        val network = if (prefs.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        return Constraints.Builder()
            .setRequiredNetworkType(network)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .setRequiresDeviceIdle(prefs.idleOnly)
            .setRequiresCharging(prefs.chargingOnly)
            .build()
    }

    private fun nameFor(target: Calendar): String =
        MIDNIGHT_PREFIX + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(target.time)
}
