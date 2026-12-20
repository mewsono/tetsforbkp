package com.mewsono.midnightbackup

/**
 * Pure retention policy: which existing backups on Drive must be deleted so
 * that, after the new backup is uploaded, only the newest [keep] remain.
 *
 * Example with keep = 10: if Drive already has 10 backups, the single oldest
 * is selected for deletion; uploading the new one brings the total back to 10.
 */
object Retention {

    data class BackupRef(
        val id: String,
        val name: String,
        val createdTimeMillis: Long
    )

    /**
     * Returns the oldest backups to delete (oldest first).
     *
     * @param backups     backups currently on Drive
     * @param keep        how many backups to keep in total, including the new one
     * @param excludeName name of the backup currently being uploaded, if any;
     *                    it is never counted or deleted (it may already be
     *                    visible on Drive during a resumed upload)
     */
    fun selectToDelete(
        backups: List<BackupRef>,
        keep: Int,
        excludeName: String?
    ): List<BackupRef> {
        if (keep < 1) return backups

        val eligible = backups
            .filter { it.name != excludeName }
            .sortedWith(compareBy<BackupRef> { it.createdTimeMillis }.thenBy { it.name })

        // We delete BEFORE uploading, so make room for the new backup:
        // after deletion there must be at most (keep - 1) old backups left.
        val excess = eligible.size - (keep - 1)
        return if (excess <= 0) emptyList() else eligible.take(excess)
    }
}
