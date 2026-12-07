package com.example.local_sync_chat

import android.app.Activity
import android.content.Intent
import android.os.Handler
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

internal class PairingChannel(
    context: Activity,
    handler: Handler,
    messenger: BinaryMessenger,
    private val prepareBluetooth: (MethodChannel.Result) -> Unit,
) {
    private val channel = MethodChannel(messenger, "local_sync_chat/pairing")
    private val lan = LanDiscovery(context, handler, "_lsc-pair._tcp.")
    private val bluetooth = BluetoothChat(context, handler)
    private val pairing = SecurePairing(context, handler) { state ->
        when (state["phase"]) {
            "handshake", "paired", "reconnected", "failed" -> {
                lan.stop()
                bluetooth.stop()
            }
        }
        if (state["phase"] == "failed") request?.fail(state["message"].toString())
        channel.invokeMethod("state", state)
    }
    private var request: ProbeRequest? = null
    private val main = handler
    private val picker = AttachmentPicker(context)

    init {
        channel.setMethodCallHandler(::handle)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "prepareBluetooth" -> return prepareBluetooth(result)
            "stop" -> {
                stop()
                return result.success(null)
            }
            "decide" -> {
                val session = call.argument<String>("session").orEmpty()
                val approved = call.argument<Boolean>("approved") == true
                if (pairing.decide(session, approved)) return result.success(null)
                return result.error("session", "This pairing request has ended.", null)
            }
            "history", "send", "retry" -> {
                handleChat(call, result)
                return
            }
            "listMedia", "pickMedia", "acceptMedia", "declineMedia", "cancelMedia", "offerMedia",
            "viewMedia", "saveMedia", "shareMedia" -> {
                handleMedia(call, result)
                return
            }
            "list", "forget", "receive", "find", "resolve", "connect", "connectBluetooth" -> Unit
            else -> return result.notImplemented()
        }
        if (request?.pending == true) return result.error("busy", "A pairing action is already running.", null)
        val current = ProbeRequest(result, main, ::stop)
        request = current
        try {
            when (call.method) {
                "list" -> pairing.trusted(current)
                "forget" -> pairing.forget(call.argument<String>("id").orEmpty(), current)
                "receive", "find" -> {
                    val mode = call.argument<String>("mode") ?: "wifi"
                    require(mode in setOf("auto", "wifi", "bluetooth")) { "Choose a connection type." }
                    val wifi = mode != "bluetooth"
                    val problem = if (mode == "wifi") null else bluetooth.problem()
                    if (!wifi && problem != null) return current.fail(problem)
                    val radio = bluetooth.takeIf { mode != "wifi" && problem == null }
                    if (call.method == "find") {
                        find(current, wifi, radio)
                    } else {
                        val peer = expectedPeer(call)
                        pairing.receive(wifi, radio, peer) { port, psm, id ->
                            advertise(current, port, psm, id)
                        }
                    }
                }
                "resolve" -> lan.resolve(call.argument<String>("id").orEmpty(), current)
                "connect" -> {
                    val address = call.argument<String>("address").orEmpty()
                    val port = call.argument<Int>("port")
                    val identity = call.argument<String>("identity").orEmpty()
                    require(address.isNotEmpty() && port != null && port in 1..65535 && DEVICE_ID.matches(identity)) {
                        "The device did not advertise a pairing identity. Update the app on both phones."
                    }
                    require(expectedPeer(call)?.let { it == identity } != false) { "The advertised phone is different." }
                    val fallback = call.argument<String>("fallback")?.let(bluetooth::endpoint)
                        ?.takeIf { identity.startsWith(it.prefix) && bluetooth.problem() == null }
                    pairing.connect(address, port, identity, bluetooth, fallback)
                    current.succeed()
                }
                "connectBluetooth" -> {
                    bluetooth.problem()?.let { return current.fail(it) }
                    val endpoint = bluetooth.endpoint(call.argument<String>("id").orEmpty())
                        ?: return current.fail("Find the phone again before connecting over Bluetooth.")
                    pairing.connectBluetooth(bluetooth, endpoint, expectedPeer(call))
                    current.succeed()
                }
            }
        } catch (error: RuntimeException) {
            current.fail(error.message ?: "Could not start pairing.")
            stop()
        }
    }

    private fun expectedPeer(call: MethodCall): String? = call.argument<String>("peer")?.also {
        require(DEVICE_ID.matches(it)) { "Choose a trusted phone." }
    }

    private fun advertise(current: ProbeRequest, port: Int?, psm: Int?, identity: String) {
        if (!current.pending) return
        var remaining = listOfNotNull(port, psm).size
        fun branch(start: (ProbeRequest) -> Unit) = runProbe(start) { name, error ->
            if (error == null) {
                current.succeed(name)
            } else if (--remaining == 0 && current.pending) {
                current.fail(error)
                stop()
            }
        }
        if (port != null) branch { lan.host(port, it, deviceId = identity) }
        if (psm != null) branch { bluetooth.host(psm, identity, it) }
    }

    private fun find(current: ProbeRequest, wifi: Boolean, radio: BluetoothChat?) {
        var remaining = (if (wifi) 1 else 0) + (if (radio != null) 1 else 0)
        val results = linkedMapOf<String, List<*>>()
        fun branch(transport: String, start: (ProbeRequest) -> Unit) = runProbe(start) { peers, error ->
            if (error == null) results[transport] = peers as? List<*> ?: emptyList<Any>()
            if (--remaining == 0 && current.pending) {
                if (results.isEmpty()) current.fail(error ?: "Could not find nearby phones.")
                else current.succeed(results["wifi"].orEmpty() + results["bluetooth"].orEmpty())
            }
        }
        if (wifi) branch("wifi", lan::find)
        if (radio != null) branch("bluetooth", radio::find)
    }

    private fun runProbe(start: (ProbeRequest) -> Unit, complete: (Any?, String?) -> Unit) {
        val child = ProbeRequest(object : MethodChannel.Result {
            override fun success(result: Any?) = complete(result, null)
            override fun error(code: String, message: String?, details: Any?) =
                complete(null, message ?: "The nearby connection failed.")
            override fun notImplemented() = complete(null, "This connection is unavailable.")
        }, main) {}
        try {
            start(child)
        } catch (error: RuntimeException) {
            child.fail(error.message ?: "Could not start discovery.")
        }
    }

    private fun handleMedia(call: MethodCall, result: MethodChannel.Result) {
        val peer = call.argument<String>("id").orEmpty()
        if (!DEVICE_ID.matches(peer)) return result.error("device", "Select a trusted phone.", null)
        if (call.method == "listMedia") return pairing.listMedia(peer, result)
        if (call.method == "pickMedia") return picker.pick(result) { pairing.offerMedia(peer, it, result) }
        val file = call.argument<String>("file").orEmpty()
        if (!FILE_ID.matches(file)) return result.error("attachment", "Choose an attachment.", null)
        val outgoing = call.argument<Boolean>("outgoing") == true
        when (call.method) {
            "viewMedia", "saveMedia", "shareMedia" -> pairing.mediaSource(peer, file, outgoing, result) { source, info ->
                if (call.method == "saveMedia") picker.save(info, result) { pairing.saveMedia(source, it, result) }
                else picker.open(source, info, call.method == "shareMedia", result)
            }
            else -> pairing.mediaAction(peer, file, outgoing, call.method.removeSuffix("Media"), result)
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) = picker.deliver(requestCode, resultCode, data)

    private fun handleChat(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id").orEmpty()
        if (!DEVICE_ID.matches(id)) return result.error("device", "Select a trusted phone.", null)
        val chatRequest = ProbeRequest(result, main) {}
        when (call.method) {
            "history" -> pairing.history(id, (call.argument<Number>("before"))?.toLong(), chatRequest)
            "send" -> pairing.send(id, call.argument<String>("text"), null, chatRequest)
            "retry" -> {
                val message = call.argument<String>("message")
                if (message == null) chatRequest.fail("Select a saved message to retry.")
                else pairing.send(id, null, message, chatRequest)
            }
        }
    }

    fun stop() {
        request?.fail("The pairing action stopped.")
        request = null
        lan.stop()
        bluetooth.stop()
        pairing.stop()
    }

    fun dispose() {
        stop()
        picker.dispose()
        pairing.dispose()
        channel.setMethodCallHandler(null)
    }

    private companion object {
        val DEVICE_ID = Regex("[0-9a-f]{64}")
        val FILE_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
