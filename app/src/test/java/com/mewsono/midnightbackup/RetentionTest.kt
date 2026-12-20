package com.mewsono.midnightbackup

import org.junit.Assert.assertEquals
import org.junit.Test

class RetentionTest {

    private fun backups(n: Int): List<Retention.BackupRef> =
        (1..n).map { i ->
            Retention.BackupRef(
                id = "id$i",
                name = "backup-202601%02d-000000.zip".format(i),
                createdTimeMillis = i.toLong()
            )
        }

    @Test
    fun `no deletion when fewer than ten exist`() {
        assertEquals(
            emptyList<Retention.BackupRef>(),
            Retention.selectToDelete(backups(9), keep = 10, excludeName = null)
        )
    }

    @Test
    fun `exactly ten deletes only the oldest`() {
        val result = Retention.selectToDelete(backups(10), keep = 10, excludeName = null)
        assertEquals(listOf("id1"), result.map { it.id })
    }

    @Test
    fun `more than ten deletes the excess oldest ones`() {
        val result = Retention.selectToDelete(backups(13), keep = 10, excludeName = null)
        assertEquals(listOf("id1", "id2", "id3", "id4"), result.map { it.id })
    }

    @Test
    fun `in-progress upload is never counted or deleted`() {
        val withPending = backups(10) + Retention.BackupRef(
            id = "idNew",
            name = "backup-new.zip",
            createdTimeMillis = 999L
        )
        val result = Retention.selectToDelete(withPending, keep = 10, excludeName = "backup-new.zip")
        assertEquals(listOf("id1"), result.map { it.id })
    }

    @Test
    fun `unsorted input still deletes the oldest by time`() {
        val shuffled = backups(10).reversed()
        val result = Retention.selectToDelete(shuffled, keep = 10, excludeName = null)
        assertEquals(listOf("id1"), result.map { it.id })
    }
}
