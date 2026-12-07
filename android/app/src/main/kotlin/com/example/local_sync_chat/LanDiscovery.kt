package com.example.local_sync_chat

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import java.net.Inet4Address

@Suppress("DEPRECATION")
internal class LanDiscovery(
    context: Context,
    private val handler: Handler,
    private val serviceType: String = "_localsyncchat._tcp.",
) {
    private val nsd = requireNotNull(context.getSystemService(NsdManager::class.java))
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val peers = linkedMapOf<String, NsdServiceInfo>()
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var scanEnd: Runnable? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun host(port: Int, request: ProbeRequest, deviceId: String? = null) {
        stop()
        lockMulticastIfNeeded()
        val service = NsdServiceInfo().apply {
            serviceName = "Local Sync Chat (${Build.MODEL})"
            serviceType = this@LanDiscovery.serviceType
            setPort(port)
            if (deviceId != null) setAttribute("identity", deviceId)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                handler.post {
                    if (registration === this) request.succeed(info.serviceName)
                    else runCatching { nsd.unregisterService(this) }
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                handler.post {
                    if (registration === this) {
                        stop()
                        request.fail("Could not advertise on the local network ($error).")
                    }
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        registration = listener
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun find(request: ProbeRequest) {
        stop()
        lockMulticastIfNeeded()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                handler.post {
                    if (discovery !== this) return@post
                    val finish = Runnable {
                        stopDiscovery()
                        request.succeed(peers.keys.map { mapOf("id" to it, "name" to it) })
                    }
                    scanEnd = finish
                    handler.postDelayed(finish, 5_000)
                }
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                handler.post {
                    if (discovery === this && peers.size < 32) peers[info.serviceName] = info
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                handler.post { if (discovery === this) peers.remove(info.serviceName) }
            }

            override fun onStartDiscoveryFailed(type: String, error: Int) {
                handler.post {
                    if (discovery === this) {
                        stopDiscovery()
                        request.fail("Could not search the local network ($error).")
                    }
                }
            }

            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        discovery = listener
        nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun resolve(id: String, request: ProbeRequest) {
        val service = peers[id] ?: return request.fail("Find the device again before testing it.")
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                handler.post { request.fail("Could not reach the advertised device ($error).") }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                handler.post {
                    val address = if (Build.VERSION.SDK_INT >= 34) {
                        info.hostAddresses.firstOrNull { it is Inet4Address }
                    } else {
                        info.host as? Inet4Address
                    }
                    if (address == null || info.port !in 1..65535) {
                        request.fail("This device did not advertise an IPv4 TCP address.")
                    } else {
                        request.succeed(mapOf(
                            "address" to address.hostAddress,
                            "port" to info.port,
                            "identity" to info.attributes["identity"]?.toString(Charsets.US_ASCII),
                        ))
                    }
                }
            }
        })
    }

    private fun lockMulticastIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) return
        multicastLock = wifi?.createMulticastLock("local-sync-chat-discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun stopDiscovery() {
        scanEnd?.let(handler::removeCallbacks)
        scanEnd = null
        val listener = discovery
        discovery = null
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    fun stop() {
        stopDiscovery()
        val listener = registration
        registration = null
        listener?.let { runCatching { nsd.unregisterService(it) } }
        peers.clear()
    }

}
