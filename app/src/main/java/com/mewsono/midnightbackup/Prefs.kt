package com.mewsono.midnightbackup

import android.content.Context
import android.content.SharedPreferences

/**
 * Tiny SharedPreferences wrapper. Everything the midnight worker needs is read
 * from here at run time, so the app process never has to stay alive.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Tree URI of the folder the user picked (persisted via SAF). */
    var sourceTreeUri: String?
        get() = sp.getString(KEY_SOURCE_URI, null)
        set(value) = sp.edit().putString(KEY_SOURCE_URI, value).apply()

    /** Email of the signed-in Google account, used to fetch Drive tokens. */
    var accountName: String?
        get() = sp.getString(KEY_ACCOUNT, null)
        set(value) = sp.edit().putString(KEY_ACCOUNT, value).apply()

    /** Only upload on unmetered (Wi-Fi) networks. Default on. */
    var wifiOnly: Boolean
        get() = sp.getBoolean(KEY_WIFI_ONLY, true)
        set(value) = sp.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    /** Wait for an idle (device-not-in-use) moment. Default on: cheapest on battery. */
    var idleOnly: Boolean
        get() = sp.getBoolean(KEY_IDLE_ONLY, true)
        set(value) = sp.edit().putBoolean(KEY_IDLE_ONLY, value).apply()

    /** Wait until the charger is plugged in. Default off. */
    var chargingOnly: Boolean
        get() = sp.getBoolean(KEY_CHARGING_ONLY, false)
        set(value) = sp.edit().putBoolean(KEY_CHARGING_ONLY, value).apply()

    /** Scheduled backup time of day (local time). Default 00:00 (midnight). */
    var backupHour: Int
        get() = sp.getInt(KEY_BACKUP_HOUR, 0)
        set(value) = sp.edit().putInt(KEY_BACKUP_HOUR, value).apply()

    var backupMinute: Int
        get() = sp.getInt(KEY_BACKUP_MINUTE, 0)
        set(value) = sp.edit().putInt(KEY_BACKUP_MINUTE, value).apply()

    /** SHA-256 of the source-folder listing at the last *successful* backup. */
    var lastFingerprint: String?
        get() = sp.getString(KEY_FINGERPRINT, null)
        set(value) = sp.edit().putString(KEY_FINGERPRINT, value).apply()

    var lastBackupAt: Long
        get() = sp.getLong(KEY_LAST_BACKUP_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_BACKUP_AT, value).apply()

    /** Size in bytes of the ZIP from the last successful backup (0 = none yet). */
    var lastBackupSize: Long
        get() = sp.getLong(KEY_LAST_BACKUP_SIZE, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_BACKUP_SIZE, value).apply()

    var lastResult: String?
        get() = sp.getString(KEY_LAST_RESULT, null)
        set(value) = sp.edit().putString(KEY_LAST_RESULT, value).apply()

    // ---- Pending (in-progress) backup state ---------------------------------
    // Kept across WorkManager retries so an interrupted upload can resume
    // from the last confirmed byte instead of starting over.

    /** Fingerprint the pending ZIP was built from. */
    var pendingKey: String?
        get() = sp.getString(KEY_PENDING_KEY, null)
        set(value) = sp.edit().putString(KEY_PENDING_KEY, value).apply()

    /** Name the pending ZIP will have on Drive, e.g. backup-20261221-000500.zip. */
    var pendingName: String?
        get() = sp.getString(KEY_PENDING_NAME, null)
        set(value) = sp.edit().putString(KEY_PENDING_NAME, value).apply()

    var pendingZipSize: Long
        get() = sp.getLong(KEY_PENDING_ZIP_SIZE, 0L)
        set(value) = sp.edit().putLong(KEY_PENDING_ZIP_SIZE, value).apply()

    /** Drive resumable-upload session URI for the pending ZIP, if one exists. */
    var uploadSessionUri: String?
        get() = sp.getString(KEY_UPLOAD_SESSION, null)
        set(value) = sp.edit().putString(KEY_UPLOAD_SESSION, value).apply()

    fun clearPending() {
        sp.edit()
            .remove(KEY_PENDING_KEY)
            .remove(KEY_PENDING_NAME)
            .remove(KEY_PENDING_ZIP_SIZE)
            .remove(KEY_UPLOAD_SESSION)
            .apply()
    }

    companion object {
        /** Number of backups kept on Drive. Before each upload, the oldest
         *  beyond this many is deleted, so Drive ends up with the newest 10. */
        const val KEEP_COUNT = 10

        private const val PREFS_NAME = "midnight_backup"
        private const val KEY_SOURCE_URI = "source_tree_uri"
        private const val KEY_ACCOUNT = "account_name"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_IDLE_ONLY = "idle_only"
        private const val KEY_CHARGING_ONLY = "charging_only"
        private const val KEY_BACKUP_HOUR = "backup_hour"
        private const val KEY_BACKUP_MINUTE = "backup_minute"
        private const val KEY_LAST_BACKUP_SIZE = "last_backup_size"
        private const val KEY_FINGERPRINT = "last_fingerprint"
        private const val KEY_LAST_BACKUP_AT = "last_backup_at"
        private const val KEY_LAST_RESULT = "last_result"
        private const val KEY_PENDING_KEY = "pending_key"
        private const val KEY_PENDING_NAME = "pending_name"
        private const val KEY_PENDING_ZIP_SIZE = "pending_zip_size"
        private const val KEY_UPLOAD_SESSION = "upload_session_uri"
    }
}
