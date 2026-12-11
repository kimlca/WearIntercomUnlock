package io.github.kimlca.intercomunlock.mobile.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * Finds Wireless debugging on the local network, as `adb mdns services` does.
 *
 * adbd announces two DNS-SD services (AOSP `adb_mdns.h`):
 * - `_adb-tls-pairing._tcp`: only while "Pair new device" / "Gerät mit Kopplungscode
 *   koppeln" is open on the device; host and port to pair with.
 * - `_adb-tls-connect._tcp`: while Wireless debugging is on; the port to connect to.
 *
 * The phone's own Wireless debugging announces the same services; addresses of
 * this phone are left out. Runs only while the setup screen is open.
 */
internal class AdbDiscovery(context: Context, private val onChange: (List<Endpoint>) -> Unit) {
    enum class Kind(val serviceType: String) {
        PAIRING("_adb-tls-pairing._tcp"),
        CONNECT("_adb-tls-connect._tcp"),
    }

    data class Endpoint(val kind: Kind, val serviceName: String, val host: String, val port: Int) {
        val address: String get() = "$host:$port"
    }

    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private val endpoints = LinkedHashMap<String, Endpoint>()
    private val listeners = HashMap<Kind, NsdManager.DiscoveryListener>()
    private val infoCallbacks = HashMap<String, Any>()
    private val resolveQueue = ArrayDeque<Pair<Kind, NsdServiceInfo>>()
    private var resolving = false
    private var running = false

    fun start() {
        if (running || nsd == null) return
        running = true
        Kind.values().forEach { kind ->
            val listener = DiscoveryListener(kind)
            listeners[kind] = listener
            runCatching { nsd.discoverServices(kind.serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        listeners.values.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }
        listeners.clear()
        if (Build.VERSION.SDK_INT >= 34) {
            infoCallbacks.values.forEach {
                runCatching { nsd?.unregisterServiceInfoCallback(it as NsdManager.ServiceInfoCallback) }
            }
        }
        infoCallbacks.clear()
        resolveQueue.clear()
        resolving = false
        endpoints.clear()
    }

    private fun key(kind: Kind, name: String) = "${kind.name}/$name"

    private fun found(kind: Kind, info: NsdServiceInfo) {
        if (!running) return
        if (Build.VERSION.SDK_INT >= 34) {
            val key = key(kind, info.serviceName)
            if (infoCallbacks.containsKey(key)) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    infoCallbacks.remove(key)
                }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    resolved(kind, serviceInfo, serviceInfo.hostAddresses)
                }
                override fun onServiceLost() = lost(kind, info.serviceName)
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            infoCallbacks[key] = callback
            runCatching { nsd?.registerServiceInfoCallback(info, mainExecutor, callback) }
                .onFailure { infoCallbacks.remove(key) }
        } else {
            resolveQueue.add(kind to info)
            resolveNext()
        }
    }

    /** Before Android 14, NsdManager resolves one service at a time. */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving || !running) return
        val (kind, info) = resolveQueue.pollFirst() ?: return
        resolving = true
        nsd?.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    resolveNext()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                main.post {
                    resolving = false
                    resolved(kind, serviceInfo, listOfNotNull(serviceInfo.host))
                    resolveNext()
                }
            }
        })
    }

    private fun resolved(kind: Kind, info: NsdServiceInfo, addresses: List<InetAddress>) {
        if (!running) return
        val own = ownAddresses()
        val address = addresses.filter { it !in own }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .firstOrNull()
        val key = key(kind, info.serviceName)
        if (address == null || info.port <= 0) {
            if (endpoints.remove(key) != null) publish()
            return
        }
        val host = address.hostAddress?.substringBefore('%') ?: return
        endpoints[key] = Endpoint(kind, info.serviceName, host, info.port)
        publish()
    }

    private fun lost(kind: Kind, name: String) {
        if (endpoints.remove(key(kind, name)) != null) publish()
    }

    private fun publish() = onChange(endpoints.values.toList())

    /** InetAddress equality ignores the IPv6 scope, so "fe80::1%wlan0" matches "fe80::1". */
    private fun ownAddresses(): Set<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .toSet()
    }.getOrDefault(emptySet())

    private inner class DiscoveryListener(private val kind: Kind) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            main.post { found(kind, serviceInfo) }
        }
        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            // On Android 14+ the ServiceInfoCallback stays registered and reports the
            // service again if it comes back.
            main.post { lost(kind, serviceInfo.serviceName) }
        }
    }
}
