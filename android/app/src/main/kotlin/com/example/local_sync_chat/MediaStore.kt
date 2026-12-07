package com.example.local_sync_chat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal data class MediaInfo(val name: String, val mime: String, val size: Long, val checksum: String) {
    init {
        require(name == safeName(name) && MIME.matches(mime) && mime != "image/svg+xml") { "Choose a photo or video." }
        require(size in 1..MAX_SIZE && HASH.matches(checksum)) { "The file must be between 1 byte and 256 MiB." }
    }

    companion object {
        const val MAX_SIZE = 256L * 1024 * 1024
        private val MIME = Regex("(image|video)/[a-z0-9.+-]{1,72}")
        private val HASH = Regex("[0-9a-f]{64}")
        fun safeName(value: String) = value.map {
            if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it in "/\\:") '_' else it
        }.joinToString("").trim { it.isWhitespace() || it == '.' }.take(80)
            .trimEnd { it.isWhitespace() || it == '.' || it.isHighSurrogate() }.ifBlank { "attachment" }
    }
}

internal data class MediaItem(
    val peer: String, val id: String, val outgoing: Boolean, val info: MediaInfo,
    val status: String, val bytes: Long,
) {
    fun asMap(active: Boolean) = mapOf(
        "id" to id, "outgoing" to outgoing, "name" to info.name, "mime" to info.mime,
        "size" to info.size, "status" to (if (status == "transferring" && !active) "paused" else status), "bytes" to bytes,
    )
}

internal class MediaStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext, File(context.noBackupFilesDir, "chat_media.db").absolutePath, null, 1,
) {
    private val root = File(context.filesDir, "chat_media")
    private val resolver = context.contentResolver

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE media (
            peer TEXT NOT NULL, file_id TEXT NOT NULL, outgoing INTEGER NOT NULL,
            name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL, checksum TEXT NOT NULL,
            status TEXT NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(peer, file_id, outgoing)
        )""".trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Missing attachment database migration from $oldVersion to $newVersion.")
    }

    fun list(peer: String): List<MediaItem> = readableDatabase.query(
        "media", null, "peer = ?", arrayOf(peer), null, null, "rowid DESC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.item()) } }

    fun find(peer: String, id: String, outgoing: Boolean): MediaItem? = readableDatabase.query(
        "media", null, "peer = ? AND file_id = ? AND outgoing = ?", keys(peer, id, outgoing), null, null, null,
    ).use { if (it.moveToFirst()) it.item() else null }

    fun insert(item: MediaItem) {
        val row = ContentValues().apply {
            put("peer", item.peer); put("file_id", item.id); put("outgoing", if (item.outgoing) 1 else 0)
            put("name", item.info.name); put("mime", item.info.mime); put("size", item.info.size)
            put("checksum", item.info.checksum); put("status", item.status); put("bytes", item.bytes)
        }
        writableDatabase.insertOrThrow("media", null, row)
    }

    fun update(item: MediaItem, status: String, bytes: Long = item.bytes) {
        val values = ContentValues().apply { put("status", status); put("bytes", bytes) }
        writableDatabase.update("media", values, "peer = ? AND file_id = ? AND outgoing = ?", keys(item.peer, item.id, item.outgoing))
    }

    fun partial(item: MediaItem) = File(root, "partials/${item.peer}/${item.id}.part")

    fun savedFile(item: MediaItem): File {
        val direction = if (item.outgoing) "sent" else "received"
        return File(root, "files/$direction/${item.peer}/${item.id}/${item.info.name}")
    }

    fun discardIncomplete(item: MediaItem, status: String) {
        update(item, status, bytes = 0)
        val file = if (item.outgoing) savedFile(item) else partial(item)
        if (file.delete() && item.outgoing) file.parentFile?.delete()
    }

    fun stage(peer: String, uri: Uri): MediaItem {
        val originalName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    require(cursor.getLong(sizeIndex) <= MediaInfo.MAX_SIZE) { "Choose a file up to 256 MiB." }
                }
                cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
            }
        val name = MediaInfo.safeName(originalName ?: "attachment")
        val mime = (resolver.getType(uri) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)))
            ?.lowercase(Locale.ROOT) ?: throw IOException("Android could not identify this file as a photo or video.")
        val item = MediaItem(peer, UUID.randomUUID().toString(), true, MediaInfo(name, mime, 1, "0".repeat(64)), "offered", 0)
        val target = savedFile(item)
        target.parentFile?.mkdirs()
        var size = 0L
        val hash = MessageDigest.getInstance("SHA-256")
        try {
            val opened = resolver.openInputStream(uri) ?: throw IOException("Could not open the selected file.")
            opened.use { input ->
                target.outputStream().buffered().use { output ->
                    val bytes = ByteArray(ChatProtocol.MEDIA_CHUNK_BYTES)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        size += count
                        require(size <= MediaInfo.MAX_SIZE) { "Choose a file up to 256 MiB." }
                        hash.update(bytes, 0, count)
                        output.write(bytes, 0, count)
                    }
                }
            }
            val staged = item.copy(info = MediaInfo(name, mime, size, hash.digest().hex()))
            insert(staged)
            return staged
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    fun checksum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(ChatProtocol.MEDIA_CHUNK_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 255) }
    private fun keys(peer: String, id: String, outgoing: Boolean) = arrayOf(peer, id, if (outgoing) "1" else "0")

    private fun Cursor.item() = MediaItem(
        getString(0), getString(1), getInt(2) == 1,
        MediaInfo(getString(3), getString(4), getLong(5), getString(6)), getString(7), getLong(8),
    )
}
