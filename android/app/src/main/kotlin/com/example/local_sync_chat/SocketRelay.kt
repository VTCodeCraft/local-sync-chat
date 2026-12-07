package com.example.local_sync_chat

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// Adapt a reliable, ordered Bluetooth stream for the platform's SSLSocket.
// Relay bytes stay encrypted and the listener only accepts our own loopback socket.
internal class SocketRelay(
    private val transport: Closeable,
    input: InputStream,
    output: OutputStream,
) : Closeable {
    private val closed = AtomicBoolean()
    val socket = Socket()
    private val peer: Socket

    init {
        val loopback = InetAddress.getByName("127.0.0.1")
        try {
            peer = ServerSocket(0, 1, loopback).use { listener ->
                socket.bind(InetSocketAddress(loopback, 0))
                socket.connect(listener.localSocketAddress, 2_000)
                listener.soTimeout = 2_000
                listener.accept().also {
                    if (it.port != socket.localPort || it.inetAddress != loopback) {
                        it.close()
                        throw IOException("Could not establish Bluetooth's local TLS relay.")
                    }
                }
            }
        } catch (error: Exception) {
            runCatching { socket.close() }
            runCatching { transport.close() }
            throw error
        }
        pump(input, peer.getOutputStream())
        pump(peer.getInputStream(), output)
    }

    private fun pump(source: InputStream, target: OutputStream) {
        thread(isDaemon = true, name = "Bluetooth TLS relay") {
            try {
                source.copyTo(target, 4_096)
            } catch (_: IOException) {
                // Closing either side wakes the other pump and TLS reader.
            } finally {
                close()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        runCatching { peer.close() }
        runCatching { transport.close() }
    }
}
