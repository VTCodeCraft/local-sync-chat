package com.example.local_sync_chat

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID

internal class ChatProtocol(
    private val input: DataInputStream,
    private val output: DataOutputStream,
) {
    sealed interface Frame {
        val id: String
        data class Text(override val id: String, val body: String) : Frame
        data class Acknowledgment(override val id: String) : Frame
        data object KeepAlive : Frame {
            override val id = "00000000-0000-0000-0000-000000000000"
        }
        sealed interface Attachment : Frame {
            data class Offer(override val id: String, val info: MediaInfo) : Attachment
            data class Request(override val id: String, val offset: Long) : Attachment
            data class Chunk(override val id: String, val offset: Long, val bytes: ByteArray) : Attachment
            data class Outcome(override val id: String, val targetOutgoing: Boolean, val status: String) : Attachment
        }
    }

    fun read(): Frame {
        val type = input.readUnsignedByte()
        val id = UUID(input.readLong(), input.readLong()).toString()
        return when (type) {
            TEXT -> readText(id)
            ACK -> Frame.Acknowledgment(id)
            KEEP_ALIVE -> Frame.KeepAlive
            OFFER -> Frame.Attachment.Offer(id, MediaInfo(input.readUTF(), input.readUTF(), input.readLong(), input.readUTF()))
            REQUEST -> Frame.Attachment.Request(id, input.readLong())
            CHUNK -> {
                val offset = input.readLong()
                val size = input.readInt()
                if (size !in 1..MEDIA_CHUNK_BYTES) throw IOException("Invalid attachment block size.")
                Frame.Attachment.Chunk(id, offset, ByteArray(size).also(input::readFully))
            }
            OUTCOME -> {
                val outgoing = input.readBoolean()
                val status = when (input.readUnsignedByte()) {
                    1 -> "complete"
                    2 -> "declined"
                    3 -> "canceled"
                    4 -> "failed"
                    else -> throw IOException("Invalid attachment outcome.")
                }
                Frame.Attachment.Outcome(id, outgoing, status)
            }
            else -> throw IOException("Unsupported chat frame.")
        }
    }

    private fun readText(id: String): Frame.Text {
        val size = input.readUnsignedShort()
        if (size !in 1..MAX_MESSAGE_BYTES) throw IOException("The incoming text is too long.")
        val bytes = ByteArray(size).also(input::readFully)
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        if (text.isBlank()) throw IOException("The peer sent an empty message.")
        return Frame.Text(id, text)
    }

    @Synchronized fun write(frame: Frame) {
        val id = UUID.fromString(frame.id)
        output.writeByte(when (frame) {
            is Frame.Text -> TEXT
            is Frame.Acknowledgment -> ACK
            Frame.KeepAlive -> KEEP_ALIVE
            is Frame.Attachment.Offer -> OFFER
            is Frame.Attachment.Request -> REQUEST
            is Frame.Attachment.Chunk -> CHUNK
            is Frame.Attachment.Outcome -> OUTCOME
        })
        output.writeLong(id.mostSignificantBits)
        output.writeLong(id.leastSignificantBits)
        when (frame) {
            is Frame.Text -> {
                val bytes = frame.body.toByteArray(Charsets.UTF_8)
                require(bytes.size in 1..MAX_MESSAGE_BYTES)
                output.writeShort(bytes.size)
                output.write(bytes)
            }
            is Frame.Acknowledgment, Frame.KeepAlive -> Unit
            is Frame.Attachment.Offer -> {
                output.writeUTF(frame.info.name)
                output.writeUTF(frame.info.mime)
                output.writeLong(frame.info.size)
                output.writeUTF(frame.info.checksum)
            }
            is Frame.Attachment.Request -> output.writeLong(frame.offset)
            is Frame.Attachment.Chunk -> {
                require(frame.bytes.size in 1..MEDIA_CHUNK_BYTES)
                output.writeLong(frame.offset)
                output.writeInt(frame.bytes.size)
                output.write(frame.bytes)
            }
            is Frame.Attachment.Outcome -> {
                output.writeBoolean(frame.targetOutgoing)
                output.writeByte(when (frame.status) {
                    "complete" -> 1
                    "declined" -> 2
                    "canceled" -> 3
                    "failed" -> 4
                    else -> error("Invalid attachment outcome.")
                })
            }
        }
        output.flush()
    }

    companion object {
        const val MAX_MESSAGE_BYTES = 4_096
        const val MEDIA_CHUNK_BYTES = 65_536
        private const val TEXT = 1
        private const val ACK = 2
        private const val OFFER = 3
        private const val REQUEST = 4
        private const val CHUNK = 5
        private const val OUTCOME = 6
        private const val KEEP_ALIVE = 7
    }
}
