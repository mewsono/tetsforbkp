package com.mewsono.midnightbackup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Reads the user-picked folder (via Storage Access Framework), decides whether
 * anything changed, and packs changed folders into a ZIP on disk.
 *
 * The change check is deliberately cheap — file path + size + last-modified,
 * never a full content read/hash — so an unchanged night costs a few seconds
 * of local file listing and zero network/battery-hungry work.
 */
object BackupEngine {

    data class SourceEntry(
        val relPath: String,
        val uri: Uri,
        val size: Long,
        val lastModified: Long
    )

    /** Recursively lists every file under the picked folder tree, sorted by path. */
    fun collect(context: Context, treeUri: String): List<SourceEntry> {
        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: throw IOException("Saved folder could not be opened")
        if (!root.canRead()) {
            throw IOException(
                "Saved folder is no longer accessible. " +
                    "Open Midnight Backup and choose the folder again."
            )
        }
        val out = mutableListOf<SourceEntry>()

        fun walk(dir: DocumentFile, prefix: String) {
            val children = dir.listFiles().sortedBy { it.name ?: "" }
            for (child in children) {
                val name = child.name ?: continue
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    walk(child, rel)
                } else if (child.isFile) {
                    out.add(SourceEntry(rel, child.uri, child.length(), child.lastModified()))
                }
            }
        }

        walk(root, "")
        return out.sortedBy { it.relPath }
    }

    /**
     * Fast fingerprint of the folder listing. Comparing this against the value
     * stored after the last successful backup tells us whether to upload.
     * (Same-size, same-timestamp edits in between are the accepted trade-off
     * for not re-reading every byte every night.)
     */
    fun fingerprint(entries: List<SourceEntry>): String {
        val sb = StringBuilder()
        for (e in entries) {
            sb.append(e.relPath).append('|')
                .append(e.size).append('|')
                .append(e.lastModified).append('\n')
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Streams [entries] into a ZIP file at [dest] and returns its size.
     * Already-compressed media (photos, videos, ...) is stored uncompressed
     * (level 0) to save CPU/battery; everything else gets default DEFLATE.
     */
    fun buildZip(context: Context, entries: List<SourceEntry>, dest: File): Long {
        if (dest.exists()) dest.delete()
        val buffer = ByteArray(64 * 1024)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(dest), 64 * 1024)).use { zos ->
            for (entry in entries) {
                // ZipOutputStream.setLevel applies to subsequent entries.
                zos.setLevel(
                    if (isAlreadyCompressed(entry.relPath)) 0
                    else java.util.zip.Deflater.DEFAULT_COMPRESSION
                )
                val zipEntry = ZipEntry(entry.relPath)
                if (entry.lastModified > 0) zipEntry.time = entry.lastModified
                zos.putNextEntry(zipEntry)
                val input = context.contentResolver.openInputStream(entry.uri)
                    ?: throw IOException("Could not read ${entry.relPath}")
                input.use { inp ->
                    while (true) {
                        val read = inp.read(buffer)
                        if (read < 0) break
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
        return dest.length()
    }

    fun isAlreadyCompressed(relPath: String): Boolean {
        val ext = relPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in ALREADY_COMPRESSED_EXTENSIONS
    }

    private val ALREADY_COMPRESSED_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp",
        "mp4", "mkv", "mov", "avi", "webm",
        "mp3", "aac", "ogg", "opus", "flac",
        "zip", "gz", "tgz", "bz2", "xz", "7z", "rar",
        "apk", "jar", "woff2"
    )
}
