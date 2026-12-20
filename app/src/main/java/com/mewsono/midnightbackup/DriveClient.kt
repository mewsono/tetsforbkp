package com.mewsono.midnightbackup

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Minimal Google Drive API v3 REST client built on [HttpURLConnection]
 * (no heavy SDK dependency).
 *
 * Uploads use Drive's *resumable* protocol in 8 MB chunks (a multiple of the
 * 256 KB block size Drive requires): if the upload is interrupted, the next
 * run asks the server how many bytes it already holds and continues there,
 * instead of re-uploading the whole file and wasting radio/battery.
 *
 * All calls assume the caller runs on a background thread.
 */
class DriveClient(private val token: String) {

    data class RemoteBackup(
        val id: String,
        val name: String,
        val createdTimeMillis: Long,
        val sizeBytes: Long
    )

    /** HTTP error from Drive. [code] is the HTTP status code. */
    class DriveException(val code: Int, message: String) : Exception(message)

    /** The resumable-upload session is gone (expired); start a new one. */
    class SessionExpiredException(
        message: String = "Upload session expired"
    ) : Exception(message)

    private sealed class ChunkResult {
        data class InProgress(val nextOffset: Long) : ChunkResult()
        object Done : ChunkResult()
    }

    // ------------------------------------------------------------------ API

    /** Returns the id of our "AutoBackup" folder, or null if it does not exist yet. */
    fun findFolderId(): String? {
        val query = "name = '$FOLDER_NAME' and mimeType = 'application/folder' and trashed = false"
        val url = "$FILES_URL?q=${Uri.encode(query)}&spaces=drive&fields=files(id,name)&pageSize=10"
        val (code, text) = getText(url)
        if (code !in 200..299) throw DriveException(code, "Listing Drive folders failed (HTTP $code)")
        val files = JSONObject(text).optJSONArray("files") ?: return null
        for (i in 0 until files.length()) {
            val obj = files.getJSONObject(i)
            if (obj.optString("name") == FOLDER_NAME) return obj.optString("id")
        }
        return null
    }

    /** Returns the "AutoBackup" folder id, creating the folder if needed. */
    fun ensureFolderId(): String {
        findFolderId()?.let { return it }
        val body = JSONObject()
            .put("name", FOLDER_NAME)
            .put("mimeType", "application/folder")
            .toString()
        val (code, text) = jsonRequest(FILES_URL, "POST", body)
        if (code !in 200..299) throw DriveException(code, "Creating $FOLDER_NAME folder failed (HTTP $code)")
        return JSONObject(text).getString("id")
    }

    /** Lists our backup ZIPs inside [folderId], oldest name order first. */
    fun listBackups(folderId: String): List<RemoteBackup> {
        val query = "'$folderId' in parents and trashed = false"
        val url = "$FILES_URL?q=${Uri.encode(query)}&spaces=drive" +
            "&fields=files(id,name,createdTime,size)&orderBy=name&pageSize=1000"
        val (code, text) = getText(url)
        if (code !in 200..299) throw DriveException(code, "Listing backups failed (HTTP $code)")
        val files = JSONObject(text).optJSONArray("files") ?: return emptyList()
        val result = mutableListOf<RemoteBackup>()
        for (i in 0 until files.length()) {
            val obj = files.getJSONObject(i)
            val name = obj.optString("name")
            if (name.startsWith("backup-") && name.endsWith(".zip")) {
                result.add(
                    RemoteBackup(
                        id = obj.optString("id"),
                        name = name,
                        createdTimeMillis = parseRfc3339(obj.optString("createdTime")),
                        sizeBytes = obj.optString("size").toLongOrNull() ?: 0L
                    )
                )
            }
        }
        return result
    }

    /** Permanently deletes a file; falls back to trashing if Drive refuses. */
    fun deleteFile(fileId: String) {
        val conn = openConnection("$FILES_URL/$fileId", "DELETE")
        val code = conn.responseCode
        conn.disconnect()
        if (code in 200..299 || code == 404) return

        // Some accounts reject hard-delete under the drive.file scope; trashing
        // the file achieves the same retention result from the user's view.
        val (trashCode, _) = jsonRequest(
            "$FILES_URL/$fileId", "PATCH",
            JSONObject().put("trashed", true).toString()
        )
        if (trashCode !in 200..299) {
            throw DriveException(trashCode, "Deleting backup $fileId failed (HTTP $code/$trashCode)")
        }
    }

    /**
     * Starts a resumable upload session for [name] and returns its session URI.
     * The file only becomes visible in Drive once the upload is finalized.
     */
    fun createUploadSession(folderId: String, name: String, sizeBytes: Long): String {
        val metadata = JSONObject()
            .put("name", name)
            .put("parents", JSONArray().put(folderId))
            .put("description", "Automatic nightly backup created by Midnight Backup")
            .put(
                "appProperties",
                JSONObject().put("app", "midnight-backup").put("format", "zip-v1")
            )

        val conn = openConnection(UPLOAD_URL, "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.setRequestProperty("X-Upload-Content-Type", "application/zip")
        conn.setRequestProperty("X-Upload-Content-Length", sizeBytes.toString())
        conn.outputStream.use { it.write(metadata.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val location = conn.getHeaderField("Location")
        val text = bodyText(conn)
        conn.disconnect()

        if (code !in 200..299) {
            throw DriveException(code, "Creating upload session failed (HTTP $code): $text")
        }
        return location ?: throw DriveException(code, "Drive did not return an upload session URL")
    }

    /**
     * Uploads [file] through an existing resumable session, first asking the
     * server how many bytes it already has (so retries resume, not restart).
     * Throws [SessionExpiredException] if the session is gone.
     */
    fun uploadFile(sessionUri: String, file: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = file.length()
        if (total <= 0L) throw IOException("Backup ZIP is empty")

        var offset = when (val state = queryState(sessionUri, total)) {
            is ChunkResult.Done -> {
                onProgress(total, total)
                return
            }
            is ChunkResult.InProgress -> state.nextOffset
        }

        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { raf ->
            while (offset < total) {
                val endExclusive = minOf(offset + CHUNK_SIZE, total)
                when (val result = uploadChunk(sessionUri, raf, offset, endExclusive, total, buffer)) {
                    is ChunkResult.Done -> {
                        onProgress(total, total)
                        return
                    }
                    is ChunkResult.InProgress -> {
                        if (result.nextOffset <= offset) {
                            throw IOException("Drive made no upload progress; will resume later")
                        }
                        offset = result.nextOffset
                        onProgress(offset, total)
                    }
                }
            }
        }

        // All bytes sent but the last chunk wasn't acknowledged as final:
        // ask once more. If the server still says "in progress", fail
        // transiently — the retry will resume and finalize correctly.
        when (val final = queryState(sessionUri, total)) {
            is ChunkResult.Done -> onProgress(total, total)
            is ChunkResult.InProgress -> {
                if (final.nextOffset < total) {
                    throw IOException("Upload incomplete (${final.nextOffset}/$total bytes); will resume")
                }
                onProgress(total, total)
            }
        }
    }

    // ------------------------------------------------------------- internals

    /** Asks Drive how many bytes of this session it already holds. */
    private fun queryState(sessionUri: String, total: Long): ChunkResult {
        val conn = openConnection(sessionUri, "PUT")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(0)
        conn.setRequestProperty("Content-Range", "bytes */$total")
        val code = conn.responseCode
        val range = conn.getHeaderField("Range")
        // Capture Drive's error reason (quota, rate-limit, permission, ...)
        // before disconnecting — the bare HTTP code is not diagnosable.
        val errorText = if (code !in 200..299 && code != 308) bodyText(conn) else ""
        conn.disconnect()
        return when (code) {
            308 -> ChunkResult.InProgress(parseResumeOffset(range) ?: 0L)
            200, 201 -> ChunkResult.Done
            404, 410 -> throw SessionExpiredException()
            else -> throw DriveException(
                code,
                "Checking upload progress failed (HTTP $code): ${trimError(errorText)}"
            )
        }
    }

    /** Uploads one chunk [start, endExclusive) of the file. */
    private fun uploadChunk(
        sessionUri: String,
        raf: RandomAccessFile,
        start: Long,
        endExclusive: Long,
        total: Long,
        buffer: ByteArray
    ): ChunkResult {
        val length = endExclusive - start
        val conn = openConnection(sessionUri, "PUT")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(length)
        conn.setRequestProperty("Content-Range", "bytes $start-${endExclusive - 1}/$total")
        conn.setRequestProperty("Content-Type", "application/octet-stream")

        raf.seek(start)
        conn.outputStream.use { out ->
            var remaining = length
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = raf.read(buffer, 0, toRead)
                if (read < 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }

        val code = conn.responseCode
        val range = conn.getHeaderField("Range")
        // Capture Drive's error reason (quota, rate-limit, permission, ...)
        // before disconnecting — the bare HTTP code is not diagnosable.
        val errorText = if (code !in 200..299 && code != 308) bodyText(conn) else ""
        conn.disconnect()
        return when (code) {
            308 -> ChunkResult.InProgress(parseResumeOffset(range) ?: endExclusive)
            200, 201 -> ChunkResult.Done
            404, 410 -> throw SessionExpiredException()
            else -> throw DriveException(
                code,
                "Upload chunk failed (HTTP $code): ${trimError(errorText)}"
            )
        }
    }

    // --------------------------------------------------------------- helpers

    private fun openConnection(url: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 180_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        return conn
    }

    private fun bodyText(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    private fun getText(url: String): Pair<Int, String> {
        val conn = openConnection(url, "GET")
        val code = conn.responseCode
        val text = bodyText(conn)
        conn.disconnect()
        return code to text
    }

    private fun jsonRequest(url: String, method: String, json: String): Pair<Int, String> {
        val conn = openConnection(url, method)
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = bodyText(conn)
        conn.disconnect()
        return code to text
    }

    /** Trims a Drive JSON error body for inclusion in log messages. */
    private fun trimError(text: String): String {
        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        return if (cleaned.length > 300) cleaned.substring(0, 300) + "…" else cleaned
    }

    /** Parses a Drive "Range: bytes=0-12345" header into the next offset (12346). */
    private fun parseResumeOffset(rangeHeader: String?): Long? {
        if (rangeHeader.isNullOrBlank()) return null
        val afterDash = rangeHeader.substringAfter('-', "")
        return afterDash.trim().toLongOrNull()?.plus(1)
    }

    /** Parses Drive's RFC 3339 timestamps, e.g. 2026-12-21T00:05:00.000Z. */
    private fun parseRfc3339(value: String): Long {
        if (value.isBlank()) return 0L
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                format.isLenient = false
                return format.parse(value)?.time ?: 0L
            } catch (e: Exception) {
                // try the next pattern
            }
        }
        return 0L
    }

    companion object {
        const val FOLDER_NAME = "AutoBackup"
        private const val FILES_URL = "https://www.googleapis.com/drive/v3/files"
        private const val UPLOAD_URL =
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,name,size,createdTime"

        /** 8 MB — a multiple of Drive's required 256 KB chunk block size. */
        private const val CHUNK_SIZE = 8L * 1024L * 1024L
    }
}
