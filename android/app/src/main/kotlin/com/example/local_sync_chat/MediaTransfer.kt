package com.example.local_sync_chat

import android.os.SystemClock
import java.io.IOException
import java.io.RandomAccessFile
import com.example.local_sync_chat.ChatProtocol.Frame.Attachment

internal class MediaTransfer(
    private val peer: String,
    private val store: MediaStore,
    private val protocol: ChatProtocol,
    private val chunkBytes: Int,
    private val onChange: (Boolean) -> Unit,
) {
    private val receiving = mutableSetOf<String>()
    private val sending = mutableSetOf<String>()
    private var lastProgress = 0L

    @Synchronized fun active(item: MediaItem) = item.id in (if (item.outgoing) sending else receiving)

    @Synchronized fun offer(item: MediaItem) {
        check(item.outgoing && item.peer == peer && store.find(peer, item.id, true)?.status in listOf("offered", "transferring", "failed")) {
            "This attachment is no longer available to offer."
        }
        val file = store.savedFile(item)
        check(file.isFile && file.length() == item.info.size) { "The saved source file is unavailable." }
        protocol.write(Attachment.Offer(item.id, item.info))
        onChange(false)
    }

    @Synchronized fun start(id: String, outgoing: Boolean) {
        val item = store.find(peer, id, outgoing) ?: throw IOException("The attachment is unavailable.")
        check(!item.outgoing && item.status in listOf("offered", "transferring", "failed")) {
            "This attachment can no longer be accepted."
        }
        if (!receiving.add(item.id)) return
        val offset = store.partial(item).length()
        if (offset > item.info.size) {
            fail(item)
            return
        }
        store.update(item, "transferring", offset)
        onChange(false)
        if (offset == item.info.size || store.savedFile(item).isFile) finish(item)
        else protocol.write(Attachment.Request(item.id, offset))
    }

    @Synchronized fun stop(id: String, outgoing: Boolean, decline: Boolean) {
        val item = store.find(peer, id, outgoing) ?: throw IOException("The attachment is unavailable.")
        check(item.status in listOf("offered", "transferring", "failed")) {
            "This attachment has already ended."
        }
        check(!decline || !item.outgoing && item.status == "offered") { "Only a new offer can be declined." }
        val status = if (decline) "declined" else "canceled"
        end(item, status)
        protocol.write(Attachment.Outcome(item.id, !item.outgoing, status))
    }

    @Synchronized fun accept(frame: Attachment) {
        when (frame) {
            is Attachment.Offer -> onOffer(frame)
            is Attachment.Request -> onRequest(frame)
            is Attachment.Chunk -> onChunk(frame)
            is Attachment.Outcome -> onOutcome(frame)
        }
    }

    private fun onOffer(frame: Attachment.Offer) {
        val item = store.find(peer, frame.id, false)
        if (item == null) {
            store.insert(MediaItem(peer, frame.id, false, frame.info, "offered", 0))
            onChange(true)
            return
        }
        if (item.info != frame.info) throw IOException("The peer changed an existing attachment offer.")
        if (item.status in listOf("complete", "declined", "canceled")) {
            protocol.write(Attachment.Outcome(item.id, true, item.status))
        } else {
            onChange(true)
        }
    }

    private fun onRequest(frame: Attachment.Request) {
        val item = store.find(peer, frame.id, true) ?: return
        if (item.status == "canceled") {
            protocol.write(Attachment.Outcome(item.id, false, "canceled"))
            return
        }
        if (item.status !in listOf("offered", "transferring", "failed")) return
        if (frame.offset !in 0 until item.info.size) throw IOException("Invalid attachment offset.")
        val bytes = ByteArray(minOf(chunkBytes.toLong(), item.info.size - frame.offset).toInt())
        try {
            RandomAccessFile(store.savedFile(item), "r").use {
                it.seek(frame.offset)
                it.readFully(bytes)
            }
        } catch (_: IOException) {
            fail(item)
            return
        }
        sending.add(item.id)
        // The requested offset is the number of bytes committed by the peer.
        store.update(item, "transferring", frame.offset)
        progress()
        protocol.write(Attachment.Chunk(item.id, frame.offset, bytes))
    }

    private fun onChunk(frame: Attachment.Chunk) {
        if (frame.id !in receiving) return
        val item = store.find(peer, frame.id, false) ?: return
        val partial = store.partial(item)
        val offset = partial.length()
        if (frame.offset != offset || offset + frame.bytes.size > item.info.size) {
            fail(item)
            return
        }
        try {
            partial.parentFile?.mkdirs()
            RandomAccessFile(partial, "rw").use {
                it.seek(offset)
                it.write(frame.bytes)
                it.fd.sync()
            }
        } catch (_: IOException) {
            fail(item)
            return
        }
        val next = offset + frame.bytes.size
        store.update(item, "transferring", next)
        progress()
        if (next == item.info.size) finish(item)
        else protocol.write(Attachment.Request(item.id, next))
    }

    private fun finish(item: MediaItem) {
        val finalFile = store.savedFile(item)
        val partial = store.partial(item)
        val source = if (finalFile.isFile) finalFile else partial
        val valid = try {
            source.length() == item.info.size && store.checksum(source) == item.info.checksum
        } catch (_: IOException) { false }
        if (!valid) {
            source.delete()
            fail(item.copy(bytes = 0))
            return
        }
        if (source != finalFile) {
            finalFile.parentFile?.mkdirs()
            if (!partial.renameTo(finalFile)) {
                fail(item.copy(bytes = item.info.size))
                return
            }
        }
        end(item.copy(bytes = item.info.size), "complete")
        protocol.write(Attachment.Outcome(item.id, true, "complete"))
    }

    private fun onOutcome(frame: Attachment.Outcome) {
        val item = store.find(peer, frame.id, frame.targetOutgoing) ?: return
        if (item.status in listOf("complete", "declined", "canceled")) return
        if (!item.outgoing && frame.status in listOf("complete", "declined")) throw IOException("Invalid attachment outcome.")
        end(item, frame.status)
    }

    private fun fail(item: MediaItem) {
        end(item, "failed")
        protocol.write(Attachment.Outcome(item.id, !item.outgoing, "failed"))
    }

    private fun end(item: MediaItem, status: String) {
        (if (item.outgoing) sending else receiving).remove(item.id)
        if (status == "canceled" || status == "declined") {
            store.discardIncomplete(item, status)
        } else {
            store.update(item, status, if (status == "complete") item.info.size else item.bytes)
        }
        onChange(false)
    }

    private fun progress() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgress >= 200) {
            lastProgress = now
            onChange(false)
        }
    }
}
