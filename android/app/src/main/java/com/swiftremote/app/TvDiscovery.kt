package com.swiftremote.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class TvEndpoint(val name: String, val host: String, val port: Int)

class TvDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    suspend fun discover(timeoutMs: Long = 7_000): List<TvEndpoint> = suspendCancellableCoroutine { continuation ->
        val found = linkedMapOf<String, TvEndpoint>()
        val stopped = AtomicBoolean(false)
        val lock = runCatching { wifi.createMulticastLock("SwiftRemote-mdns").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        val handler = Handler(Looper.getMainLooper())
        lateinit var listener: NsdManager.DiscoveryListener

        fun finish() {
            if (!stopped.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            runCatching { nsd.stopServiceDiscovery(listener) }
            runCatching { if (lock?.isHeld == true) lock.release() }
            if (continuation.isActive) continuation.resume(synchronized(found) { found.values.toList().sortedBy { it.name } })
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (stopped.get() || !service.serviceType.contains("androidtvremote2")) return
                runCatching {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            synchronized(found) { found[info.serviceName] = TvEndpoint(info.serviceName, host, info.port) }
                        }
                    })
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) { synchronized(found) { found.remove(service.serviceName) } }
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { finish() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { finish() }
        }

        try {
            nsd.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            handler.postDelayed({ finish() }, timeoutMs)
        } catch (_: Throwable) { finish() }
        continuation.invokeOnCancellation { finish() }
    }
}
