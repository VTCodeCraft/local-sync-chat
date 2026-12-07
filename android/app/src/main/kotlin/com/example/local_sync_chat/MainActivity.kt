package com.example.local_sync_chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private val lan by lazy { LanDiscovery(this, handler) }
    private lateinit var channel: MethodChannel
    private var pairingChannel: PairingChannel? = null
    private val bluetooth by lazy {
        BluetoothProbe(this, handler) { channel.invokeMethod("bluetoothProbeReceived", null) }
    }
    private var currentRequest: ProbeRequest? = null
    private var permissionRequest: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "local_sync_chat/connection_test")
        channel.setMethodCallHandler(::handleTestCall)
        pairingChannel = PairingChannel(this, handler, flutterEngine.dartExecutor.binaryMessenger, ::requestBluetoothPermissions)
    }

    private fun handleTestCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "prepareBluetooth" -> return requestBluetoothPermissions(result)
            "stop" -> {
                stopTests()
                return result.success(null)
            }
            "hostLan", "findLan", "resolveLan", "hostBluetooth", "findBluetooth", "testBluetooth" -> Unit
            else -> return result.notImplemented()
        }
        if (currentRequest?.pending == true) {
            return result.error("busy", "A connection test is already running.", null)
        }
        if (call.method.endsWith("Bluetooth") && missingBluetoothPermissions().isNotEmpty()) {
            return result.error("permission", "Allow Nearby devices access to test Bluetooth.", null)
        }
        val request = ProbeRequest(result, handler, ::stopTests)
        currentRequest = request
        try {
            when (call.method) {
                "hostLan" -> {
                    val port = call.argument<Int>("port")
                    require(port != null && port in 1..65535) { "The TCP test port is invalid." }
                    lan.host(port, request)
                }
                "findLan" -> lan.find(request)
                "resolveLan" -> lan.resolve(call.argument<String>("id").orEmpty(), request)
                "hostBluetooth" -> bluetooth.host(request)
                "findBluetooth" -> bluetooth.find(request)
                "testBluetooth" -> bluetooth.ping(call.argument<String>("id").orEmpty(), request)
            }
        } catch (error: SecurityException) {
            request.fail("Allow the required device permissions and try again.")
            stopTests()
        } catch (error: IllegalArgumentException) {
            request.fail(error.message ?: "Invalid connection test settings.")
            stopTests()
        } catch (error: IllegalStateException) {
            request.fail(error.message ?: "The device cannot start this connection test.")
            stopTests()
        }
    }

    private fun missingBluetoothPermissions(): List<String> {
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun requestBluetoothPermissions(result: MethodChannel.Result) {
        val missing = missingBluetoothPermissions()
        if (missing.isEmpty()) return result.success(true)
        if (permissionRequest != null) return result.error("busy", "A permission request is already open.", null)
        permissionRequest = result
        requestPermissions(missing.toTypedArray(), BLUETOOTH_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != BLUETOOTH_PERMISSIONS) return
        val result = permissionRequest
        permissionRequest = null
        result?.success(missingBluetoothPermissions().isEmpty())
    }

    private fun stopTests() {
        currentRequest?.fail("The connection test stopped.")
        currentRequest = null
        lan.stop()
        bluetooth.stop()
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        stopTests()
        pairingChannel?.dispose()
        pairingChannel = null
        permissionRequest?.success(false)
        permissionRequest = null
        channel.setMethodCallHandler(null)
        super.cleanUpFlutterEngine(flutterEngine)
    }

    @Deprecated("FlutterActivity uses the platform activity result callback.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        pairingChannel?.onActivityResult(requestCode, resultCode, data)
    }

    private companion object {
        const val BLUETOOTH_PERMISSIONS = 1
    }
}
