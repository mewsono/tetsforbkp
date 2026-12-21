package com.mewsono.midnightbackup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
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
 *  - One-time work anchored to the *next occurrence of the user's backup
 *    time* (default 00:00). At the start of each run the worker enqueues the
 *    following day's run (self-chaining, under a date+time-specific
 *    unique-work name), so the daily rhythm survives failures, retries and
 *    reboots with no polling.
 *  - WorkManager constraints do the heavy lifting for scheduled runs: only
 *    on unmetered Wi-Fi (configurable), battery not low, optionally idle /
 *    charging. Android batches it into the overnight maintenance window —
 *    no exact alarms, wake locks, foreground service or boot receiver.
 *  - If the phone is off or busy at the scheduled time, the persisted work
 *    simply runs at the next suitable moment and re-arms for the next day.
 *  - "Run backup now" is an *expedited* one-time job with only a CONNECTED
 *    constraint: it starts immediately (even in Doze, subject to Android's
 *    expedited quota, after which it gracefully runs as a normal job) —
 *    no waiting for idle/charging/windows, foreground or background.
 *
 * NOTE (bug found in the field): JobScheduler forbids backoff criteria on
 * "idle mode" jobs — `setBackoffCriteria` together with
 * `setRequiresDeviceIdle(true)` throws IllegalArgumentException
 * ("Cannot set backoff criteria on an idle mode job"). So backoff is only
 * configured when idle-mode is OFF; with idle-mode on, WorkManager's
 * default backoff applies.
 *
 * Every entry point is defensive: a scheduling failure is logged to the
 * in-app log instead of crashing the caller (the UI must never die because
 * WorkManager hiccuped).
 */
object Scheduler {

    const val KEY_SCHEDULED = "scheduled"
    const val KEY_FORCE = "force"

    private const val WORK_PREFIX = "backup-"
    private const val MANUAL_WORK = "manual-backup"

    /** Tag on manual ("Run backup now") work, so the UI can poll its state. */
    const val MANUAL_TAG = "manual-backup-work"

    /** Enqueues the next scheduled run (no-op if one is already pending). */
    fun scheduleNextMidnight(context: Context) {
        try {
            val prefs = Prefs(context)
            val now = Calendar.getInstance()
            var target = nextTarget(now, prefs)
            // Never schedule < 1 minute out: roll to the following day instead
            // (avoids a degenerate chain when called just before the time).
            while (target.timeInMillis - now.timeInMillis < 60_000) {
                target.add(Calendar.DAY_OF_YEAR, 1)
            }

            val builder = OneTimeWorkRequestBuilder<BackupWorker>()
                .setInitialDelay(target.timeInMillis - now.timeInMillis, TimeUnit.MILLISECONDS)
                .setConstraints(workConstraints(prefs))
                .setInputData(workDataOf(KEY_SCHEDULED to true))
            // Backoff criteria are illegal on idle-mode jobs (see class doc).
            if (!prefs.idleOnly) {
                builder.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            }
            val request = builder.build()

            workManager(context)
                .enqueueUniqueWork(nameFor(target), ExistingWorkPolicy.KEEP, request)
        } catch (e: Exception) {
            BackupLog.log(
                context,
                "Could not schedule the next run (${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    /**
     * Cancels the currently pending scheduled run, using the time currently
     * stored in prefs. Call this BEFORE changing the backup time, so the
     * old pending work (whose unique name contains the old time) is found.
     */
    fun cancelPendingNext(context: Context) {
        try {
            val prefs = Prefs(context)
            val target = nextTarget(Calendar.getInstance(), prefs)
            workManager(context).cancelUniqueWork(nameFor(target))
        } catch (e: Exception) {
            BackupLog.log(
                context,
                "Could not cancel the pending run (${e.javaClass.simpleName}: ${e.message})"
            )
        }
    }

    /** Cancels the pending scheduled run and re-enqueues it with current settings. */
    fun rescheduleMidnight(context: Context) {
        cancelPendingNext(context)
        scheduleNextMidnight(context)
    }

    /**
     * Manual "Run backup now": expedited (starts immediately, foreground or
     * background, even in Doze — falling back to a normal job if Android's
     * expedited quota is exhausted) and forces a fresh snapshot.
     */
    fun runNow(context: Context) {
        try {
            val request = OneTimeWorkRequestBuilder<BackupWorker>()
                .addTag(MANUAL_TAG)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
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

    /** "21 Dec 2026, 18:30" label for the UI, using the user's backup time. */
    fun nextRunLabel(context: Context): String {
        val prefs = Prefs(context)
        val target = nextTarget(Calendar.getInstance(), prefs)
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(target.time)
    }

    private fun nextTarget(from: Calendar, prefs: Prefs): Calendar =
        MidnightCalc.nextScheduledTime(from, prefs.backupHour, prefs.backupMinute)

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

    /** Unique-work name encodes the target date AND time, e.g. backup-2026-12-21-1830. */
    private fun nameFor(target: Calendar): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(target.time)
        val time = String.format(
            Locale.US, "%02d%02d",
            target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE)
        )
        return WORK_PREFIX + date + "-" + time
    }
}
