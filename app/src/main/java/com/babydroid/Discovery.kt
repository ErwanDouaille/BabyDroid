package com.babydroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address

data class FoundBaby(val name: String, val host: String, val compatible: Boolean = true)

/** Scans the local network (mDNS / DNS-SD) for phones running baby mode. */
class BabyFinder(context: Context) {
    val babies = MutableStateFlow<List<FoundBaby>>(emptyList())

    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val multicastLock = appContext.getSystemService(WifiManager::class.java)
        .createMulticastLock("babydroid-scan").apply { setReferenceCounted(false) }

    private val lock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        synchronized(lock) {
            if (listener != null) return
            val l = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onServiceFound(info: NsdServiceInfo) {
                    synchronized(lock) {
                        resolveQueue.addLast(info)
                        resolveNext()
                    }
                }

                override fun onServiceLost(info: NsdServiceInfo) {
                    babies.update { list -> list.filterNot { it.name == info.serviceName } }
                }
            }
            listener = l
            runCatching { multicastLock.acquire() }
            runCatching { nsd.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
        }
    }

    fun stop() {
        synchronized(lock) {
            listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            listener = null
            resolveQueue.clear()
            resolving = false
            runCatching { multicastLock.release() }
        }
        babies.value = emptyList()
    }

    // Older Android versions only allow one resolve at a time, so they are queued.
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done()

            override fun onServiceResolved(info: NsdServiceInfo) {
                val address = if (Build.VERSION.SDK_INT >= 34) {
                    info.hostAddresses.firstOrNull { it is Inet4Address } ?: info.hostAddresses.firstOrNull()
                } else {
                    info.host
                }
                val host = address?.hostAddress
                if (host != null) {
                    val version = info.attributes[Protocol.VERSION_ATTRIBUTE]?.let { String(it).toIntOrNull() }
                    val found = FoundBaby(info.serviceName, host, compatible = version == Protocol.VERSION)
                    babies.update { list -> list.filterNot { it.name == found.name } + found }
                }
                done()
            }

            private fun done() {
                synchronized(lock) {
                    resolving = false
                    resolveNext()
                }
            }
        }
        runCatching { nsd.resolveService(next, callback) }.onFailure {
            resolving = false
            resolveNext()
        }
    }
}

/** This device's IPv4 address on the active network, for manual connection. */
fun localIpAddress(context: Context): String? {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val props = cm.getLinkProperties(cm.activeNetwork ?: return null) ?: return null
    return props.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
}
