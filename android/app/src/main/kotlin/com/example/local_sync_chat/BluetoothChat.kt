package com.example.local_sync_chat

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import java.io.IOException
import java.util.Locale
import java.util.UUID

@SuppressLint("MissingPermission") // Checked at pairing entry and by Android at each call.
internal class BluetoothChat(private val context: Context, private val handler: Handler) {
    data class Endpoint(val device: BluetoothDevice, val psm: Int, val prefix: String)

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val peers = linkedMapOf<String, Endpoint>()
    private val names = mutableMapOf<String, String>()
    private var stopAdvertising: (() -> Unit)? = null
    private var stopScanning: (() -> Unit)? = null
    private var scanGeneration = 0

    fun problem(): String? {
        if (Build.VERSION.SDK_INT < 29) return "Bluetooth chat needs Android 10 or newer."
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (permissions.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            return "Allow Nearby devices access for Bluetooth chat."
        }
        if (adapter?.isEnabled != true) return "Turn on Bluetooth on both phones."
        return null
    }

    fun listen(): BluetoothServerSocket {
        // TLS authenticates and encrypts the app connection without OS bonding.
        if (Build.VERSION.SDK_INT < 29) throw IOException("Bluetooth chat needs Android 10 or newer.")
        return adapter?.listenUsingInsecureL2capChannel() ?: throw IOException("Bluetooth is unavailable.")
    }

    fun socket(endpoint: Endpoint): BluetoothSocket {
        if (Build.VERSION.SDK_INT < 29) throw IOException("Bluetooth chat needs Android 10 or newer.")
        return endpoint.device.createInsecureL2capChannel(endpoint.psm)
    }

    fun host(psm: Int, identity: String, request: ProbeRequest) {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return request.fail("Bluetooth advertising is unavailable.")
        val prefix = identity.take(PREFIX_BYTES * 2).chunked(2).map { it.toInt(16).toByte() }
        val service = byteArrayOf((psm ushr 8).toByte(), psm.toByte()) + prefix
        // 31 bytes including flags and the 128-bit service-data UUID.
        val advertisement = AdvertiseData.Builder().addServiceData(SERVICE, service).build()
        val label = Build.MODEL.trim().take(13).map { if (it.code in 32..126) it else '_' }
            .joinToString("").toByteArray(Charsets.US_ASCII)
        val response = AdvertiseData.Builder().addServiceData(NAME, label).build()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                handler.post { request.succeed("Local Sync Chat (${Build.MODEL})") }
            }

            override fun onStartFailure(errorCode: Int) {
                handler.post { request.fail("Could not advertise on Bluetooth ($errorCode).") }
            }
        }
        stopAdvertising = { advertiser.stopAdvertising(callback) }
        advertiser.startAdvertising(settings, advertisement, response, callback)
    }

    fun find(request: ProbeRequest) {
        stop()
        val generation = scanGeneration
        val scanner = adapter?.bluetoothLeScanner ?: return request.fail("Bluetooth scanning is unavailable.")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post { if (generation == scanGeneration && request.pending) addPeer(result) }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (generation == scanGeneration && request.pending) {
                        endScan()
                        request.fail("Could not search Bluetooth ($errorCode).")
                    }
                }
            }
        }
        val finish = Runnable {
            endScan()
            request.succeed(peers.map { (id, peer) ->
                mapOf("id" to id, "name" to (names[id] ?: "Bluetooth phone · ${peer.prefix.takeLast(4)}"),
                    "transport" to "bluetooth", "prefix" to peer.prefix)
            })
        }
        stopScanning = {
            handler.removeCallbacks(finish)
            scanner.stopScan(callback)
        }
        val filter = ScanFilter.Builder().setServiceData(SERVICE, byteArrayOf()).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        handler.postDelayed(finish, 5_000)
    }

    fun endpoint(id: String): Endpoint? = peers[id]

    private fun addPeer(result: ScanResult) {
        val record = result.scanRecord ?: return
        val service = record.getServiceData(SERVICE) ?: return
        if (service.size != 2 + PREFIX_BYTES) return
        val psm = ((service[0].toInt() and 255) shl 8) or (service[1].toInt() and 255)
        if (psm == 0) return
        val prefix = service.drop(2).joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 255) }
        val id = "bt:$prefix@${result.device.address}"
        if (peers.size >= 32 && id !in peers) return
        peers[id] = Endpoint(result.device, psm, prefix)
        record.getServiceData(NAME)?.toString(Charsets.US_ASCII)?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= 13 && it.all { character -> character.code in 32..126 }
        }?.let { names[id] = it }
    }

    private fun endScan() {
        ++scanGeneration
        val stop = stopScanning
        stopScanning = null
        runCatching { stop?.invoke() }
    }

    fun stop() {
        endScan()
        runCatching { stopAdvertising?.invoke() }
        stopAdvertising = null
        peers.clear()
        names.clear()
    }

    private companion object {
        const val PREFIX_BYTES = 8
        val SERVICE = ParcelUuid(UUID.fromString("c2bf131e-1929-4a72-a1df-9959d0b4b362"))
        val NAME = ParcelUuid(UUID.fromString("7da3a970-891b-4631-bcaf-ee14bc82454e"))
    }
}
