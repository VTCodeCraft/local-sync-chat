package com.example.local_sync_chat

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

internal object PairingProtocol {
    const val VERSION = 4
    const val NEW_PAIR = 1
    const val RECONNECT = 2
    const val APPROVE = 1
    const val DECLINE = 0

    fun code(
        input: DataInputStream,
        output: DataOutputStream,
        ownId: String,
        peerId: String,
        isClient: Boolean,
    ): String {
        val ownNonce = ByteArray(32).also(SecureRandom()::nextBytes)
        val ownRole = if (isClient) "client" else "host"
        val peerRole = if (isClient) "host" else "client"

        // Both sides commit before revealing either nonce. An active peer
        // cannot choose its contribution after seeing the other side's nonce.
        output.write(commit(ownRole, ownId, ownNonce))
        output.flush()
        val peerCommit = ByteArray(32).also(input::readFully)
        output.write(ownNonce)
        output.flush()
        val peerNonce = ByteArray(32).also(input::readFully)
        if (!MessageDigest.isEqual(peerCommit, commit(peerRole, peerId, peerNonce))) {
            throw IOException("The device sent an invalid pairing confirmation.")
        }

        val digest = if (isClient) {
            hash("local-sync-chat/sas/v1", ownId.ascii(), peerId.ascii(), ownNonce, peerNonce)
        } else {
            hash("local-sync-chat/sas/v1", peerId.ascii(), ownId.ascii(), peerNonce, ownNonce)
        }
        val digits = (ByteBuffer.wrap(digest).long and Long.MAX_VALUE) % 100_000_000
        return String.format(Locale.ROOT, "%08d", digits)
    }

    fun writeName(output: DataOutputStream, name: String) {
        val bytes = name.take(32).toByteArray(Charsets.UTF_8)
        output.writeByte(bytes.size)
        output.write(bytes)
    }

    fun readName(input: DataInputStream): String {
        val size = input.readUnsignedByte()
        if (size > 128) throw IOException("The device name is too long.")
        return ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
            .trim().take(32).ifEmpty { "Nearby device" }
    }

    private fun commit(role: String, id: String, nonce: ByteArray) =
        hash("local-sync-chat/commit/v1/$role", id.ascii(), nonce)

    private fun hash(domain: String, vararg fields: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(domain.ascii())
        digest.update(0.toByte())
        fields.forEach { digest.update(it) }
        return digest.digest()
    }

    private fun String.ascii() = toByteArray(Charsets.US_ASCII)
}
