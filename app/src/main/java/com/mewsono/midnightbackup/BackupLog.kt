package com.mewsono.midnightbackup

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Human-readable, timestamped log shown on the main screen (last 200 lines). */
object BackupLog {

    private const val TAG = "MidnightBackup"
    private const val MAX_LINES = 200

    fun log(context: Context, message: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val line = "[$stamp] $message"
        Log.i(TAG, message)
        synchronized(this) {
            try {
                val file = file(context)
                val existing = if (file.exists()) file.readLines() else emptyList()
                val kept = (existing + line).takeLast(MAX_LINES)
                file.writeText(kept.joinToString("\n"))
            } catch (e: Exception) {
                // Logging must never crash a backup.
            }
        }
    }

    fun read(context: Context): String {
        return try {
            val file = file(context)
            if (file.exists()) file.readText() else "No runs yet."
        } catch (e: Exception) {
            "No runs yet."
        }
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, "backup_log.txt")
}

/** Shared byte-size formatter, e.g. 1536 -> "1.5 KB". */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIndex = -1
    while (value >= 1024 && unitIndex < units.lastIndex) {
        value /= 1024
        unitIndex++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unitIndex])
}
