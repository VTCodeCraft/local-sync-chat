package com.example.local_sync_chat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import java.util.UUID

@SuppressLint("MissingPermission") // The activity checks runtime permissions before operations.
@Suppress("DEPRECATION") // Keep GATT writes and callbacks available below Android 13.
internal class BluetoothProbe(
    private val context: Context,
    private val handler: Handler,
    private val onProbe: () -> Unit,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val peers = linkedMapOf<String, Pair<String, BluetoothDevice>>()
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var scanEnd: Runnable? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertisement: AdvertiseCallback? = null
    private var server: BluetoothGattServer? = null
    private var hostSession: Any? = null
    private var client: BluetoothGatt? = null

    private fun enabledAdapter(): BluetoothAdapter {
        val adapter = checkNotNull(manager?.adapter) { "Bluetooth is unavailable on this device." }
        check(adapter.isEnabled) { "Turn on Bluetooth, then try again." }
        return adapter
    }

    fun host(request: ProbeRequest) {
        stop()
        val radio = checkNotNull(enabledAdapter().bluetoothLeAdvertiser) {
            "This device cannot advertise a Bluetooth LE test service."
        }
        val session = Any()
        hostSession = session
        advertiser = radio
        val received = mutableSetOf<String>()
        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                handler.post {
                    if (hostSession !== session) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        stop()
                        request.fail("Could not start the Bluetooth test service ($status).")
                        return@post
                    }
                    val listener = object : AdvertiseCallback() {
                        override fun onStartSuccess(settings: AdvertiseSettings) {
                            handler.post { if (hostSession === session) request.succeed() }
                        }

                        override fun onStartFailure(error: Int) {
                            handler.post {
                                if (hostSession === session) {
                                    stop()
                                    request.fail("Bluetooth advertising failed ($error).")
                                }
                            }
                        }
                    }
                    advertisement = listener
                    try {
                        radio.startAdvertising(
                            AdvertiseSettings.Builder().setConnectable(true).build(),
                            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
                            listener,
                        )
                    } catch (error: SecurityException) {
                        stop()
                        request.fail("Allow Nearby devices access to host a Bluetooth test.")
                    }
                }
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                handler.post {
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) received.remove(device.address)
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
            ) {
                handler.post {
                    if (hostSession !== session) return@post
                    val valid = characteristic.uuid == PROBE && !preparedWrite && offset == 0 &&
                        value.contentEquals(PING)
                    if (valid) received.add(device.address)
                    if (responseNeeded) runCatching {
                        server?.sendResponse(
                            device, requestId,
                            if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                            0, null,
                        )
                    }
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                handler.post {
                    if (hostSession !== session) return@post
                    val valid = characteristic.uuid == PROBE && offset == 0 &&
                        received.remove(device.address)
                    val sent = runCatching {
                        server?.sendResponse(
                            device, requestId,
                            if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                            0, if (valid) PONG else null,
                        )
                    }.getOrNull()
                    if (valid && sent == true) onProbe()
                }
            }
        }
        val gattServer = checkNotNull(manager?.openGattServer(context, callback)) {
            "Could not open a Bluetooth test service on this device."
        }
        server = gattServer
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(
            PROBE,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        ))
        check(gattServer.addService(service)) { "Could not register the Bluetooth test service." }
    }

    fun find(request: ProbeRequest) {
        stop()
        val radio = checkNotNull(enabledAdapter().bluetoothLeScanner) { "Bluetooth scanning is unavailable." }
        val listener = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scanCallback !== this || peers.size >= 32) return@post
                    val device = result.device
                    val name = runCatching { device.name }.getOrNull()
                        ?: "Nearby device ${device.address.takeLast(5)}"
                    peers[device.address] = name to device
                }
            }

            override fun onScanFailed(error: Int) {
                handler.post {
                    if (scanCallback === this) {
                        stopScan()
                        request.fail("Bluetooth scan failed ($error).")
                    }
                }
            }
        }
        scanner = radio
        scanCallback = listener
        radio.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            listener,
        )
        val finish = Runnable {
            stopScan()
            request.succeed(peers.map { (id, peer) -> mapOf("id" to id, "name" to peer.first) })
        }
        scanEnd = finish
        handler.postDelayed(finish, 6_000)
    }

    fun ping(id: String, request: ProbeRequest) {
        enabledAdapter()
        val device = peers[id]?.second ?: return request.fail("Find the device again before testing it.")
        fun finish(gatt: BluetoothGatt, message: String?) {
            if (client !== gatt) return
            client = null
            runCatching { gatt.close() }
            if (message == null) request.succeed() else request.fail(message)
        }

        client = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (client !== gatt) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                        finish(gatt, "The Bluetooth device disconnected ($status).")
                    } else if (newState == BluetoothProfile.STATE_CONNECTED &&
                        !runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                        finish(gatt, "Could not discover the Bluetooth test service.")
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                handler.post {
                    if (client !== gatt) return@post
                    val characteristic = gatt.getService(SERVICE)?.getCharacteristic(PROBE)
                    if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                        finish(gatt, "The peer's Bluetooth test service is unavailable.")
                        return@post
                    }
                    val written = runCatching {
                        if (Build.VERSION.SDK_INT >= 33) {
                            gatt.writeCharacteristic(characteristic, PING, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                                BluetoothStatusCodes.SUCCESS
                        } else {
                            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            characteristic.value = PING
                            gatt.writeCharacteristic(characteristic)
                        }
                    }.getOrDefault(false)
                    if (!written) finish(gatt, "Could not write the Bluetooth test payload.")
                }
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                handler.post {
                    if (client !== gatt) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS ||
                        !runCatching { gatt.readCharacteristic(characteristic) }.getOrDefault(false)) {
                        finish(gatt, "The peer did not accept the Bluetooth test payload.")
                    }
                }
            }

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                onCharacteristicRead(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
            }

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                handler.post {
                    finish(gatt, if (status == BluetoothGatt.GATT_SUCCESS && value.contentEquals(PONG)) null
                    else "The Bluetooth reply did not match the test payload.")
                }
            }
        }, BluetoothDevice.TRANSPORT_LE)
        checkNotNull(client) { "Could not connect to the Bluetooth test device." }
    }

    private fun stopScan() {
        scanEnd?.let(handler::removeCallbacks)
        scanEnd = null
        scanCallback?.let { runCatching { scanner?.stopScan(it) } }
        scanner = null
        scanCallback = null
    }

    fun stop() {
        hostSession = null
        stopScan()
        advertisement?.let { runCatching { advertiser?.stopAdvertising(it) } }
        advertisement = null
        advertiser = null
        server?.let { runCatching { it.close() } }
        server = null
        client?.let { runCatching { it.close() } }
        client = null
        peers.clear()
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("5f0bb17c-3684-464b-8fd9-237bd4381489")
        val PROBE: UUID = UUID.fromString("7cbc026f-b21a-49bf-bf7c-56a19ed1b52c")
        val PING = "SYNC_PING".toByteArray(Charsets.US_ASCII)
        val PONG = "SYNC_PONG".toByteArray(Charsets.US_ASCII)
    }
}
