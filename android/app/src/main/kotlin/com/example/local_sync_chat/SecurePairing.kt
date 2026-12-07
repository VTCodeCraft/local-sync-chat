package com.example.local_sync_chat

import android.content.Context
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.os.Handler
import android.net.Uri
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import io.flutter.plugin.common.MethodChannel

internal class SecurePairing(
    context: Context,
    private val handler: Handler,
    private val onState: (Map<String, Any>) -> Unit,
) {
    private val app = context.applicationContext
    private val identity by lazy { PairingIdentity.load() }
    private val trust by lazy {
        app.getSharedPreferences("local_sync_chat_trust_${identity.id}", Context.MODE_PRIVATE)
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val storage = Executors.newSingleThreadExecutor()
    private val sync = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    private val messages = ChatStore(app)
    private val attachments = MediaStore(app)
    private val fileWorker = Executors.newSingleThreadExecutor()
    private var active: Session? = null // Only read and written on the activity thread.

    fun trusted(request: ProbeRequest) {
        storage.execute {
            try {
                val peers = trust.all.mapNotNull { (id, name) ->
                    (name as? String)?.let { mapOf("id" to id, "name" to it) }
                }.sortedBy { it["name"] }
                handler.post { request.succeed(peers) }
            } catch (error: Exception) {
                handler.post { request.fail("Could not load this phone's pairing identity.") }
            }
        }
    }

    fun forget(id: String, request: ProbeRequest) {
        if (active != null) return request.fail("Finish the active connection before forgetting a device.")
        storage.execute {
            val removed = runCatching { trust.edit().remove(id).commit() }.getOrDefault(false)
            handler.post {
                if (removed) request.succeed() else request.fail("Could not forget the device.")
            }
        }
    }

    fun history(peer: String, before: Long?, request: ProbeRequest) {
        storage.execute {
            try {
                check(trust.contains(peer)) { "Pair with this phone to see its conversation." }
                val page = messages.page(peer, before)
                handler.post {
                    request.succeed(mapOf("messages" to page.take(50).map(ChatMessage::asMap), "hasMore" to (page.size > 50)))
                }
            } catch (error: Exception) {
                handler.post { request.fail(error.message ?: "Could not load the conversation.") }
            }
        }
    }

    fun send(peer: String, text: String?, retryId: String?, request: ProbeRequest) {
        if (retryId != null) {
            val chat = active?.chat?.takeIf { it.peer == peer }
                ?: return request.fail("Reconnect to retry this message.")
            chat.outbox.retry(retryId)
            return request.succeed()
        }
        if (text.isNullOrBlank() || text.toByteArray(Charsets.UTF_8).size > ChatProtocol.MAX_MESSAGE_BYTES) {
            return request.fail("Enter a message of up to 4 KB.")
        }
        storage.execute {
            try {
                check(trust.contains(peer)) { "Pair with this phone before sending a message." }
                val message = messages.send(peer, text)
                handler.post {
                    request.succeed(message.asMap())
                    active?.chat?.takeIf { it.peer == peer }?.outbox?.wake()
                }
            } catch (error: Exception) {
                handler.post { request.fail(error.message ?: "Could not save the message.") }
            }
        }
    }

    fun listMedia(peer: String, result: MethodChannel.Result) {
        val transfer = currentMedia(peer)
        fileAction(result) {
            require(trust.contains(peer)) { "Pair with this phone to see its attachments." }
            attachments.list(peer).map { it.asMap(transfer?.active(it) == true) }
        }
    }

    fun offerMedia(peer: String, uri: Uri, result: MethodChannel.Result) {
        fileAction(result, completion = { item ->
            // The saved source remains available if the connection ends while
            // the system picker or the copy is open.
            val session = active
            val media = currentMedia(peer)
            if (session == null || media == null) {
                result.success(false)
            } else {
                fileAction(result) { sendOffer(session, media, item) }
            }
        }) {
            require(trust.contains(peer)) { "Pair with this phone before sharing a file." }
            attachments.stage(peer, uri)
        }
    }

    fun mediaAction(peer: String, id: String, outgoing: Boolean, action: String, result: MethodChannel.Result) {
        val session = active
        val transfer = currentMedia(peer)
        fileAction(result) {
            require(trust.contains(peer)) { "Pair with this phone before sharing a file." }
            val item = attachments.find(peer, id, outgoing) ?: throw IOException("The attachment is unavailable.")
            if (action == "cancel" && transfer == null) {
                require(item.status in listOf("offered", "transferring", "failed")) { "This attachment has already ended." }
                attachments.discardIncomplete(item, "canceled")
            } else {
                val media = transfer ?: throw IOException("Reconnect before continuing the transfer.")
                try {
                    when (action) {
                        "offer" -> media.offer(item)
                        "accept" -> media.start(id, outgoing)
                        "cancel", "decline" -> media.stop(id, outgoing, decline = action == "decline")
                    }
                } catch (error: IOException) {
                    session?.close()
                    throw error
                }
            }
            true
        }
    }

    fun mediaSource(peer: String, id: String, outgoing: Boolean, result: MethodChannel.Result, ready: (File, MediaInfo) -> Unit) {
        fileAction(result, completion = { pair -> ready(pair.first, pair.second) }) {
            require(trust.contains(peer)) { "Pair with this phone to see its attachments." }
            val item = attachments.find(peer, id, outgoing) ?: throw IOException("The attachment is unavailable.")
            val file = attachments.savedFile(item)
            require(item.status == "complete" && file.isFile && file.length() == item.info.size) {
                "Open the file after its transfer completes."
            }
            file to item.info
        }
    }

    fun saveMedia(file: File, uri: Uri, result: MethodChannel.Result) = fileAction(result) {
        val output = app.contentResolver.openOutputStream(uri) ?: throw IOException("Could not open the save destination.")
        output.use { target -> file.inputStream().use { it.copyTo(target) } }
        true
    }

    private fun currentMedia(peer: String) = active?.takeUnless { it.closed }?.chat?.takeIf { it.peer == peer }?.media

    private fun sendOffer(session: Session, transfer: MediaTransfer, item: MediaItem): Boolean {
        return try {
            transfer.offer(item)
            true
        } catch (_: IOException) {
            session.close()
            false
        }
    }

    private fun <T> fileAction(
        result: MethodChannel.Result,
        completion: (T) -> Unit = { result.success(it) },
        action: () -> T,
    ) {
        fileWorker.execute {
            try {
                val value = action()
                handler.post { completion(value) }
            } catch (error: Exception) {
                handler.post { result.error("attachment", error.message ?: "The file operation failed.", null) }
            }
        }
    }

    fun receive(wifi: Boolean, bluetooth: BluetoothChat?, expectedId: String?,
                onListening: (Int?, Int?, String) -> Unit) = start { session ->
        val lanResult = if (wifi) runCatching { ServerSocket(0, 1).also(session::track) } else null
        val radioResult = bluetooth?.let { runCatching { it.listen().also(session::track) } }
        val lan = lanResult?.getOrNull()
        val radio = radioResult?.getOrNull()
        if (lan == null && radio == null) {
            throw IOException(radioResult?.exceptionOrNull()?.message ?: "Could not start a nearby receiver.")
        }
        val candidates = listOfNotNull(
            lan?.let { listener -> { Incoming(lan = listener.accept()) } },
            radio?.let { listener -> { Incoming(radio = listener.accept(90_000)) } },
        )
        val claimed = AtomicBoolean()
        val accepted = LinkedBlockingQueue<Result<Incoming?>>()
        for (candidate in candidates) {
            thread(isDaemon = true, name = "Local Sync Chat accept") {
                accepted.offer(runCatching {
                    val link = candidate()
                    val resource = link.lan ?: checkNotNull(link.radio)
                    if (claimed.compareAndSet(false, true)) {
                        session.track(resource)
                        link
                    } else {
                        resource.close()
                        null
                    }
                })
            }
        }
        handler.post { if (active === session) onListening(lan?.localPort, radio?.psm, identity.id) }
        try {
            val deadline = android.os.SystemClock.elapsedRealtime() + 90_000
            repeat(candidates.size) {
                val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
                val link = accepted.poll(remaining, TimeUnit.MILLISECONDS)?.getOrNull() ?: return@repeat
                emit(session, mapOf("phase" to "handshake"))
                runCatching { lan?.close() }
                runCatching { radio?.close() }
                if (link.radio != null) {
                    radioExchange(session, link.radio, false, expectedId, null)
                } else {
                    val socket = secureSocket(checkNotNull(link.lan), false, expectedId)
                    session.track(socket)
                    socket.use { exchange(session, it, false, expectedId, null, "wifi") }
                }
                return@start
            }
            throw SocketTimeoutException()
        } finally {
            runCatching { lan?.close() }
            runCatching { radio?.close() }
        }
    }

    fun connect(address: String, port: Int, expectedId: String, bluetooth: BluetoothChat? = null,
                fallback: BluetoothChat.Endpoint? = null) = start { session ->
        check(expectedId != identity.id) { "Choose the other phone to pair." }
        val socket = identity.tlsContext(expectedId).socketFactory.createSocket() as SSLSocket
        session.track(socket)
        try {
            socket.connect(InetSocketAddress(address, port), if (fallback == null) 8_000 else 3_000)
        } catch (error: IOException) {
            if (bluetooth == null || fallback == null || session.closed) throw error
            socket.close()
            connectRadio(session, bluetooth, fallback, expectedId)
            return@start
        }
        socket.use { exchange(session, it, true, expectedId, null, "wifi") }
    }

    fun connectBluetooth(bluetooth: BluetoothChat, endpoint: BluetoothChat.Endpoint, expectedId: String?) = start { session ->
        connectRadio(session, bluetooth, endpoint, expectedId)
    }

    private fun connectRadio(session: Session, bluetooth: BluetoothChat, endpoint: BluetoothChat.Endpoint, expectedId: String?) {
        val pin = expectedId ?: trust.all.keys.singleOrNull { it.startsWith(endpoint.prefix) }
        check(!identity.id.startsWith(endpoint.prefix) && (pin == null || pin.startsWith(endpoint.prefix))) {
            "The Bluetooth advertisement does not match the selected phone."
        }
        val radio = bluetooth.socket(endpoint)
        session.track(radio)
        val timeout = sync.schedule({ runCatching { radio.close() } }, 12, TimeUnit.SECONDS)
        try {
            radio.connect()
        } finally {
            timeout.cancel(false)
        }
        radioExchange(session, radio, true, pin, endpoint.prefix)
    }

    private fun radioExchange(session: Session, radio: BluetoothSocket, isClient: Boolean, pin: String?, prefix: String?) {
        SocketRelay(radio, radio.inputStream, radio.outputStream).use { relay ->
            session.track(relay)
            secureSocket(relay.socket, isClient, pin).use { socket ->
                session.track(socket)
                exchange(session, socket, isClient, pin, prefix, "bluetooth")
            }
        }
    }

    private fun secureSocket(raw: Socket, isClient: Boolean, pin: String?): SSLSocket {
        val socket = identity.tlsContext(pin).socketFactory
            .createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        socket.useClientMode = isClient
        if (!isClient) socket.needClientAuth = true
        return socket
    }

    private data class Incoming(val lan: Socket? = null, val radio: BluetoothSocket? = null)

    fun decide(id: String, approved: Boolean): Boolean {
        val session = active ?: return false
        return session.id == id && session.awaitingApproval && session.decision.compareAndSet(null, approved)
    }

    fun stop() {
        val session = active
        active = null
        session?.close()
    }

    fun dispose() {
        stop()
        worker.execute {
            sync.execute {
                storage.execute { messages.close() }
                storage.shutdown()
            }
            sync.shutdown()
            fileWorker.execute { attachments.close() }
            fileWorker.shutdown()
        }
        worker.shutdown()
    }

    private fun start(action: (Session) -> Unit) {
        check(active == null) { "Another pairing session is active." }
        val session = Session()
        active = session
        worker.execute {
            try {
                action(session)
            } catch (error: Exception) {
                val message = when (error) {
                    is SocketTimeoutException -> "The connection timed out. Open pairing on both phones and try again."
                    is SSLException -> "The device could not prove its advertised identity over TLS."
                    is EOFException -> "The other phone closed the connection."
                    is IOException, is IllegalStateException -> error.message ?: "The pairing connection ended."
                    else -> "Could not start a secure pairing connection."
                }
                if (session.chat == null) {
                    emit(session, mapOf("phase" to "failed", "message" to message))
                }
            } finally {
                session.close()
                handler.post {
                    if (active === session) {
                        active = null
                        session.chat?.let { onState(mapOf("phase" to "disconnected", "id" to it.peer)) }
                    }
                }
            }
        }
    }

    private fun exchange(session: Session, socket: SSLSocket, isClient: Boolean, expectedId: String?,
                         expectedPrefix: String?, transport: String) {
        socket.enabledProtocols = protocols(socket.supportedProtocols)
        socket.soTimeout = 10_000
        socket.startHandshake()
        val peerId = PairingIdentity.fingerprint(socket.session.peerCertificates.first() as X509Certificate)
        check(peerId != identity.id && (expectedId == null || expectedId == peerId) &&
            (expectedPrefix == null || peerId.startsWith(expectedPrefix))) {
            "The connected device did not match the selected identity."
        }
        val input = DataInputStream(socket.inputStream.buffered())
        val output = DataOutputStream(socket.outputStream.buffered())
        val name = Build.MODEL.ifBlank { "Android phone" }
        val reconnect: Boolean
        val peerName: String
        if (isClient) {
            reconnect = trust.contains(peerId)
            output.writeByte(PairingProtocol.VERSION)
            output.writeByte(if (reconnect) PairingProtocol.RECONNECT else PairingProtocol.NEW_PAIR)
            PairingProtocol.writeName(output, name)
            output.flush()
            if (input.readUnsignedByte() != PairingProtocol.APPROVE) {
                throw IOException("The other phone needs to pair again. Forget it here, then compare a new code.")
            }
            peerName = PairingProtocol.readName(input)
        } else {
            if (input.readUnsignedByte() != PairingProtocol.VERSION) throw IOException("Update the app on both phones to pair.")
            val mode = input.readUnsignedByte()
            if (mode != PairingProtocol.RECONNECT && mode != PairingProtocol.NEW_PAIR) throw IOException("Unknown pairing request.")
            reconnect = mode == PairingProtocol.RECONNECT
            peerName = PairingProtocol.readName(input)
            if (reconnect && !trust.contains(peerId)) {
                output.writeByte(PairingProtocol.DECLINE)
                output.flush()
                throw IOException("This phone needs to pair again. Forget this phone on the other device and retry.")
            }
            output.writeByte(PairingProtocol.APPROVE)
            PairingProtocol.writeName(output, name)
            output.flush()
        }

        if (!reconnect) {
            val code = PairingProtocol.code(input, output, identity.id, peerId, isClient)
            session.awaitingApproval = true
            emit(session, mapOf("phase" to "compare", "session" to session.id, "name" to peerName, "code" to code))
            verifyApproval(session, socket, input, output)
            session.awaitingApproval = false
            session.remember {
                check(trust.edit().putString(peerId, peerName).commit()) { "Could not save the trusted device." }
            }
        }
        val trustedName = trust.getString(peerId, null) ?: throw IOException("The device was forgotten. Pair again.")
        socket.soTimeout = 25_000
        socket.keepAlive = true
        val protocol = ChatProtocol(input, output)
        val outbox = ChatOutbox(
            sync,
            nextPending = { messages.nextPending(peerId) },
            send = { protocol.write(ChatProtocol.Frame.Text(it.id, it.text)) },
            onProgress = { id, status ->
                val update = mutableMapOf<String, Any>("phase" to "outbox", "id" to peerId)
                if (id != null && status != null) {
                    update["messageId"] = id
                    update["status"] = status
                }
                emit(session, update)
            },
            onConnectionError = session::close,
        )
        val chunkBytes = if (transport == "bluetooth") 16 * 1024 else ChatProtocol.MEDIA_CHUNK_BYTES
        val media = MediaTransfer(peerId, attachments, protocol, chunkBytes) { offer ->
            emit(session, mapOf("phase" to "attachment", "id" to peerId, "offer" to offer))
        }
        session.connect(ConnectedChat(peerId, outbox, media))
        val heartbeat = sync.scheduleWithFixedDelay({
            if (!session.closed) {
                try {
                    protocol.write(ChatProtocol.Frame.KeepAlive)
                } catch (_: IOException) {
                    session.close()
                }
            }
        }, 5, 5, TimeUnit.SECONDS)
        session.track(Closeable { heartbeat.cancel(false) })
        emit(session, mapOf("phase" to if (reconnect) "reconnected" else "paired", "id" to peerId,
            "name" to trustedName, "transport" to transport))
        outbox.wake()
        while (!session.closed) {
            when (val frame = protocol.read()) {
                is ChatProtocol.Frame.Text -> {
                    publishMessage(session, peerId, messages.receive(peerId, frame.id, frame.body))
                    protocol.write(ChatProtocol.Frame.Acknowledgment(frame.id))
                }
                is ChatProtocol.Frame.Acknowledgment -> {
                    messages.acknowledge(peerId, frame.id)?.let {
                        publishMessage(session, peerId, it)
                        outbox.acknowledge(it.id)
                    }
                }
                is ChatProtocol.Frame.Attachment -> media.accept(frame)
                ChatProtocol.Frame.KeepAlive -> Unit
            }
        }
    }

    private fun publishMessage(session: Session, peer: String, message: ChatMessage) {
        emit(session, mapOf("phase" to "message", "id" to peer, "message" to message.asMap()))
    }

    private fun verifyApproval(session: Session, socket: SSLSocket, input: DataInputStream, output: DataOutputStream) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 60_000
        var sentApproval = false
        var peerApproved = false
        socket.soTimeout = 300
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val approved = session.decision.get()
            if (!sentApproval && approved != null) {
                output.writeByte(if (approved) PairingProtocol.APPROVE else PairingProtocol.DECLINE)
                output.flush()
                if (!approved) throw IOException("You declined the pairing request.")
                sentApproval = true
            }
            if (sentApproval && peerApproved) return
            try {
                if (peerApproved) {
                    // Once the peer has approved, wait briefly for local consent.
                    Thread.sleep(100)
                } else {
                    if (input.readUnsignedByte() != PairingProtocol.APPROVE) {
                        throw IOException("The other phone declined the pairing request.")
                    }
                    peerApproved = true
                }
            } catch (_: SocketTimeoutException) {
                // Poll so local consent can be sent while waiting for the peer.
            }
            if (session.closed) throw IOException("Pairing canceled.")
        }
        throw IOException("The pairing code expired. Start a new request.")
    }

    private fun emit(session: Session, state: Map<String, Any>) {
        handler.post { if (active === session) onState(state) }
    }

    private fun protocols(supported: Array<String>) =
        supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()

    private data class ConnectedChat(val peer: String, val outbox: ChatOutbox, val media: MediaTransfer)

    private class Session {
        val id: String = UUID.randomUUID().toString()
        val decision = AtomicReference<Boolean?>(null)
        @Volatile var awaitingApproval = false
        @Volatile var chat: ConnectedChat? = null
            private set
        @Volatile var closed = false
            private set
        private val resources = mutableListOf<Closeable>()

        @Synchronized fun connect(connection: ConnectedChat) {
            if (closed) throw IOException("Pairing canceled.")
            chat = connection
        }

        @Synchronized fun track(resource: Closeable) {
            if (closed) {
                resource.close()
                throw IOException("Pairing canceled.")
            }
            resources.add(resource)
        }

        @Synchronized fun remember(save: () -> Unit) {
            if (closed) throw IOException("Pairing canceled.")
            save()
        }

        @Synchronized fun close() {
            if (closed) return
            closed = true
            chat?.outbox?.stop()
            resources.asReversed().forEach { runCatching { it.close() } }
            resources.clear()
        }
    }
}
