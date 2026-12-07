package com.example.local_sync_chat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class ChatMessage(
    val sequence: Long,
    val id: String,
    val text: String,
    val outgoing: Boolean,
    val delivered: Boolean,
) {
    fun asMap() = mapOf(
        "sequence" to sequence, "id" to id, "text" to text,
        "outgoing" to outgoing, "delivered" to delivered,
    )
}

internal class ChatStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    File(context.noBackupFilesDir, "local_sync_chat.db").absolutePath,
    null,
    2,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                peer TEXT NOT NULL,
                message_id TEXT NOT NULL,
                body TEXT NOT NULL,
                outgoing INTEGER NOT NULL,
                delivered INTEGER NOT NULL,
                UNIQUE (peer, outgoing, message_id)
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX messages_by_peer ON messages (peer, sequence DESC)")
        createOutboxIndex(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) {
            "Missing message database migration from $oldVersion to $newVersion."
        }
        createOutboxIndex(db)
    }

    private fun createOutboxIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX pending_by_peer ON messages (peer, sequence) WHERE outgoing = 1 AND delivered = 0")
    }

    fun send(peer: String, text: String): ChatMessage {
        val id = UUID.randomUUID().toString()
        val seq = writableDatabase.insertOrThrow("messages", null, values(peer, id, text, true))
        return ChatMessage(seq, id, text, outgoing = true, delivered = false)
    }

    fun receive(peer: String, id: String, text: String): ChatMessage {
        val db = writableDatabase
        val seq = db.insertWithOnConflict("messages", null, values(peer, id, text, false), SQLiteDatabase.CONFLICT_IGNORE)
        if (seq != -1L) return ChatMessage(seq, id, text, outgoing = false, delivered = true)
        val saved = find(peer, id, outgoing = false)
        if (saved?.text != text) throw IOException("The peer reused a message ID with different text.")
        return saved
    }

    fun nextPending(peer: String): ChatMessage? = readableDatabase.query(
        "messages", columns, "peer = ? AND outgoing = 1 AND delivered = 0",
        arrayOf(peer), null, null, "sequence ASC", "1",
    ).use { if (it.moveToFirst()) it.message() else null }

    fun acknowledge(peer: String, id: String): ChatMessage? {
        val values = ContentValues().apply { put("delivered", 1) }
        val changed = writableDatabase.update(
            "messages", values, "peer = ? AND message_id = ? AND outgoing = 1 AND delivered = 0", arrayOf(peer, id),
        )
        return if (changed == 0) null else find(peer, id, outgoing = true)
    }

    fun page(peer: String, before: Long?): List<ChatMessage> {
        val selection = if (before == null) "peer = ?" else "peer = ? AND sequence < ?"
        val args = if (before == null) arrayOf(peer) else arrayOf(peer, before.toString())
        return readableDatabase.query("messages", columns, selection, args, null, null, "sequence DESC", "51").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.message()) }
        }
    }

    private fun find(peer: String, id: String, outgoing: Boolean): ChatMessage? = readableDatabase.query(
        "messages", columns, "peer = ? AND message_id = ? AND outgoing = ?",
        arrayOf(peer, id, if (outgoing) "1" else "0"), null, null, null, "1",
    ).use { if (it.moveToFirst()) it.message() else null }

    private fun values(peer: String, id: String, text: String, outgoing: Boolean) = ContentValues().apply {
        put("peer", peer)
        put("message_id", id)
        put("body", text)
        put("outgoing", if (outgoing) 1 else 0)
        put("delivered", if (outgoing) 0 else 1)
    }

    private fun Cursor.message() = ChatMessage(getLong(0), getString(1), getString(2), getInt(3) == 1, getInt(4) == 1)

    private companion object {
        val columns = arrayOf("sequence", "message_id", "body", "outgoing", "delivered")
    }
}
