package com.mewsono.midnightbackup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.auth.UserRecoverableAuthException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The nightly backup job. One run does, in order:
 *
 *  1. Re-arm tomorrow's midnight run (scheduled runs only) — first, so the
 *     daily chain survives anything below failing.
 *  2. Fingerprint the source folder. Unchanged => stop immediately:
 *     no network, no ZIP, no upload. This is the common, near-free path.
 *  3. Ensure the Drive "AutoBackup" folder exists.
 *  4. Build (or reuse the interrupted run's) ZIP of the folder.
 *  5. Retention: list Drive backups; if there are already [Prefs.KEEP_COUNT],
 *     delete the oldest so the new backup becomes the 10th.
 *  6. Upload the ZIP with a resumable session (retries resume mid-file).
 *  7. Record the fingerprint so future unchanged nights are skipped.
 *
 * Transient failures return [Result.retry] (bounded attempts, exponential
 * backoff); permanent problems (no folder, signed out) fail loudly.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) { runBackup() }

    private fun runBackup(): Result {
        val context = applicationContext
        val prefs = Prefs(context)
        val scheduled = inputData.getBoolean(Scheduler.KEY_SCHEDULED, false)
        val force = inputData.getBoolean(Scheduler.KEY_FORCE, false)

        // Chain the NEXT midnight first. Its unique-work name is date-based and
        // differs from today's (currently running) work, so KEEP enqueues it
        // without disturbing this run.
        if (scheduled) Scheduler.scheduleNextMidnight(context)

        val startedAt = System.currentTimeMillis()
        try {
            BackupLog.log(
                context,
                "Run started (${describe(scheduled, force)}, attempt ${runAttemptCount + 1})"
            )

            val treeUri = prefs.sourceTreeUri
                ?: return fail(
                    context, prefs,
                    "No source folder selected yet — open Midnight Backup and pick a folder."
                )
            val account = prefs.accountName
                ?: return fail(
                    context, prefs,
                    "Not signed in to Google — open Midnight Backup and sign in."
                )

            // Cheap local change detection — before touching the network at all.
            val entries = BackupEngine.collect(context, treeUri)
            if (entries.isEmpty()) {
                return succeed(context, prefs, "Folder is empty — nothing to back up.")
            }
            val fingerprint = BackupEngine.fingerprint(entries)
            if (!force && fingerprint == prefs.lastFingerprint) {
                return succeed(
                    context, prefs,
                    "No changes since the last backup (${entries.size} files) — " +
                        "upload skipped, zero data and almost zero battery used."
                )
            }

            val token = try {
                Auth.accessToken(context, account)
            } catch (e: UserRecoverableAuthException) {
                return fail(
                    context, prefs,
                    "Google sign-in needs attention — open Midnight Backup and sign in again."
                )
            }
            val client = DriveClient(token) { message -> BackupLog.log(context, message) }
            val folderId = client.ensureFolderId()

            // Build the ZIP once and keep it (plus its Drive name/session) across
            // retries, so a failed night resumes instead of repacking/reuploading.
            val zipFile = File(context.cacheDir, "pending-backup.zip")
            if (force || prefs.pendingKey != fingerprint || !zipFile.exists()) {
                val sourceBytes = entries.sumOf { it.size }
                BackupLog.log(
                    context,
                    "Packing ${entries.size} files (${formatBytes(sourceBytes)}) into a ZIP…"
                )
                BackupEngine.buildZip(context, entries, zipFile)
                prefs.pendingKey = fingerprint
                prefs.pendingName =
                    "backup-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".zip"
                prefs.pendingZipSize = zipFile.length()
                prefs.uploadSessionUri = null
                BackupLog.log(context, "ZIP ready: ${prefs.pendingName} (${formatBytes(zipFile.length())})")
            } else {
                BackupLog.log(context, "Reusing ZIP from the interrupted run (${formatBytes(zipFile.length())})")
            }
            val backupName = prefs.pendingName
                ?: throw IOException("Backup state was lost — will rebuild on retry")
            val zipSize = zipFile.length()

            // Retention first (per the design): if Drive already holds KEEP_COUNT
            // backups, delete the oldest one(s) BEFORE uploading the new backup.
            // The in-progress upload (if visible) is excluded from counting.
            val remote = client.listBackups(folderId)
            val toDelete = Retention.selectToDelete(
                remote.map { Retention.BackupRef(it.id, it.name, it.createdTimeMillis) },
                Prefs.KEEP_COUNT,
                backupName
            )
            for (old in toDelete) {
                BackupLog.log(
                    context,
                    "Retention: deleting oldest backup ${old.name} " +
                        "(keeping the newest ${Prefs.KEEP_COUNT})"
                )
                client.deleteFile(old.id)
            }
            if (remote.isEmpty()) {
                BackupLog.log(context, "No previous backups on Drive yet.")
            } else {
                BackupLog.log(
                    context,
                    "Drive had ${remote.size} backup(s); keeping the newest ${Prefs.KEEP_COUNT}."
                )
            }

            // Resumable upload. A dead session is recreated (bounded); a dropped
            // connection propagates as IOException and WorkManager retries, at
            // which point uploadFile resumes from the server-confirmed offset.
            var sessionUri = prefs.uploadSessionUri
            var recreations = 0
            var lastProgressLog = 0L
            while (true) {
                if (sessionUri == null) {
                    sessionUri = client.createUploadSession(folderId, backupName, zipSize)
                    prefs.uploadSessionUri = sessionUri
                    BackupLog.log(
                        context,
                        "Uploading ${formatBytes(zipSize)} to Drive folder '${DriveClient.FOLDER_NAME}'…"
                    )
                }
                try {
                    client.uploadFile(sessionUri, zipFile) { done, total ->
                        if (done == total || done - lastProgressLog >= 50L * 1024L * 1024L) {
                            lastProgressLog = done
                            BackupLog.log(
                                context,
                                "Upload progress: ${formatBytes(done)} / ${formatBytes(total)}"
                            )
                        }
                    }
                    break
                } catch (e: DriveClient.SessionExpiredException) {
                    prefs.uploadSessionUri = null
                    sessionUri = null
                    recreations++
                    if (recreations > 2) throw e
                    BackupLog.log(context, "Upload session expired — starting a fresh resumable session.")
                }
            }

            // Success: remember the fingerprint (unchanged nights become free),
            // drop the pending state and the temp ZIP.
            val keptCount = remote.size - toDelete.size + 1
            prefs.lastFingerprint = fingerprint
            prefs.lastBackupAt = System.currentTimeMillis()
            prefs.lastBackupSize = zipSize
            prefs.clearPending()
            zipFile.delete()

            val seconds = (System.currentTimeMillis() - startedAt) / 1000
            val message = "Backup complete: $backupName (${formatBytes(zipSize)}) · " +
                "$keptCount of ${Prefs.KEEP_COUNT} slots used · took ${seconds}s."
            BackupLog.log(context, message)
            prefs.lastResult = message
            Notify.show(context, "Backup complete", message, success = true)
            return Result.success()

        } catch (e: DriveClient.DriveException) {
            val detail = e.message ?: ""
            when {
                // Something named AutoBackup in Drive is a file, not a folder.
                detail.contains("parentNotAfolder") -> {
                    return fail(
                        context, prefs,
                        "Drive rejected the '${DriveClient.FOLDER_NAME}' folder: something " +
                            "named AutoBackup in your Drive is a file, not a folder " +
                            "(parentNotAfolder). Open the Google Drive app and rename or " +
                            "delete the FILE named 'AutoBackup' (keep the folder), then " +
                            "tap Run backup now again."
                    )
                }
                // Drive storage full: retrying won't help until space is freed.
                detail.contains("storageQuotaExceeded") -> {
                    return fail(
                        context, prefs,
                        "Google Drive storage is full (HTTP 403). Free up space in your " +
                            "Drive storage (drive.google.com → Storage), then tap " +
                            "“Run backup now” again. Nothing was uploaded."
                    )
                }
                // Rate limits clear on their own: retry with backoff.
                e.code == 429 || e.code >= 500 ||
                    detail.contains("rateLimitExceeded") ||
                    detail.contains("userRateLimitExceeded") -> {
                    if (runAttemptCount < MAX_ATTEMPTS - 1) {
                        BackupLog.log(context, "Drive error (HTTP ${e.code}) — will retry with backoff: $detail")
                        return Result.retry()
                    }
                    return fail(context, prefs, "Drive error (HTTP ${e.code}) after retries: $detail")
                }
                else -> return fail(context, prefs, "Drive error (HTTP ${e.code}): $detail")
            }

        } catch (e: IOException) {
            if (runAttemptCount < MAX_ATTEMPTS - 1) {
                BackupLog.log(context, "Temporary problem (${e.message}) — will retry with backoff.")
                return Result.retry()
            }
            return fail(context, prefs, "Failed after $MAX_ATTEMPTS attempts: ${e.message}")

        } catch (e: Exception) {
            BackupLog.log(context, "Unexpected error (${e.javaClass.simpleName}: ${e.message})")
            if (runAttemptCount < 1) return Result.retry()
            return fail(context, prefs, "Unexpected error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun succeed(context: Context, prefs: Prefs, message: String): Result {
        BackupLog.log(context, message)
        prefs.lastResult = message
        return Result.success()
    }

    private fun fail(context: Context, prefs: Prefs, message: String): Result {
        BackupLog.log(context, "FAILED: $message")
        prefs.lastResult = "Failed: $message"
        Notify.show(context, "Backup failed", message, success = false)
        return Result.failure()
    }

    private fun describe(scheduled: Boolean, force: Boolean): String {
        val kind = if (scheduled) "scheduled run" else "manual run"
        return if (force && !scheduled) "$kind, forced" else kind
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
    }
}
