package com.xiaomi.airremote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Finds Android Wireless Debugging ports through ADB mDNS advertisements.
 * Services are resolved sequentially so one unrelated device cannot block
 * advertisements for the requested TV.
 */
class AdbMdnsDiscovery(context: Context) {
    private val appContext = context.applicationContext

    suspend fun discoverPairingPort(host: String): Int =
        discoverWithRetry(host, "_adb-tls-pairing._tcp.")

    suspend fun discoverConnectPort(host: String): Int =
        discoverWithRetry(host, "_adb-tls-connect._tcp.")

    /**
     * TVs can be slow to advertise (and mDNS packets get lost), so retry the
     * whole discovery instead of failing on the first timeout.
     */
    private suspend fun discoverWithRetry(host: String, serviceType: String): Int {
        var lastError: Throwable? = null
        repeat(ATTEMPTS) {
            try {
                return discoverPort(host, serviceType)
            } catch (e: IllegalStateException) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("تعذر اكتشاف منفذ ADB")
    }

    private suspend fun discoverPort(host: String, serviceType: String): Int =
        withContext(Dispatchers.Main.immediate) {
            // Any resolved ADB service, even if its advertised address does
            // not match the entered IP (TV on Ethernet + Wi-Fi, stale IP…).
            // The pairing code from the TV screen still validates the
            // device, so its port is a safe fallback instead of a timeout.
            var fallbackPort: Int? = null
            try {
                withTimeout(30_000L) {
                    suspendCancellableCoroutine { continuation ->
                        val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
                        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        val multicastLock = wifi.createMulticastLock("XiaomiAirRemote-ADB-mDNS").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                        val completed = AtomicBoolean(false)
                        val pending = ArrayDeque<NsdServiceInfo>()
                        val seen = mutableSetOf<String>()
                        val resolveFailures = mutableMapOf<String, Int>()
                        var resolving = false
                        var discoveryListener: NsdManager.DiscoveryListener? = null

                        fun finish(port: Int?, error: Throwable?) {
                            if (!completed.compareAndSet(false, true)) return
                            discoveryListener?.let {
                                try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {}
                            }
                            try {
                                if (multicastLock.isHeld) multicastLock.release()
                            } catch (_: Exception) {}
                            if (!continuation.isActive) return
                            if (port != null) continuation.resume(port)
                            else continuation.resumeWithException(
                                error ?: IllegalStateException("تعذر اكتشاف منفذ ADB")
                            )
                        }

                        fun matchesAddress(resolved: InetAddress?): Boolean {
                            if (resolved == null) return false
                            val requested = try {
                                InetAddress.getByName(host.substringBefore('%'))
                            } catch (_: Exception) {
                                return resolved.hostAddress.substringBefore('%')
                                    .equals(host.substringBefore('%'), ignoreCase = true)
                            }
                            return resolved.address.contentEquals(requested.address)
                        }

                        fun resolveNext() {
                            if (completed.get() || resolving || pending.isEmpty()) return
                            resolving = true
                            val candidate = pending.removeFirst()
                            try {
                                nsd.resolveService(candidate, object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(
                                        serviceInfo: NsdServiceInfo,
                                        errorCode: Int
                                    ) {
                                        resolving = false
                                        val key = serviceInfo.serviceName.orEmpty()
                                        val failures =
                                            (resolveFailures[key] ?: 0) + 1
                                        resolveFailures[key] = failures
                                        if (failures < 3) pending.addLast(candidate)
                                        resolveNext()
                                    }

                                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                        resolving = false
                                        if (fallbackPort == null) {
                                            fallbackPort = serviceInfo.port
                                        }
                                        if (host.isBlank() ||
                                            matchesAddress(serviceInfo.host)
                                        ) {
                                            finish(serviceInfo.port, null)
                                        } else {
                                            resolveNext()
                                        }
                                    }
                                })
                            } catch (_: Exception) {
                                resolving = false
                                resolveNext()
                            }
                        }

                        discoveryListener = object : NsdManager.DiscoveryListener {
                            override fun onDiscoveryStarted(type: String) = Unit

                            override fun onServiceFound(service: NsdServiceInfo) {
                                if (completed.get()) return
                                if (!service.serviceType.trimEnd('.').equals(
                                        serviceType.trimEnd('.'),
                                        ignoreCase = true
                                    )
                                ) return
                                val key = "${service.serviceName}|${service.serviceType}"
                                if (seen.add(key)) pending.addLast(service)
                                resolveNext()
                            }

                            override fun onServiceLost(service: NsdServiceInfo) = Unit
                            override fun onDiscoveryStopped(type: String) = Unit

                            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                                finish(
                                    null,
                                    IllegalStateException("تعذر بدء اكتشاف خدمات ADB (رمز $errorCode)")
                                )
                            }

                            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
                        }

                        continuation.invokeOnCancellation {
                            if (completed.compareAndSet(false, true)) {
                                discoveryListener?.let {
                                    try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {}
                                }
                                try {
                                    if (multicastLock.isHeld) multicastLock.release()
                                } catch (_: Exception) {}
                            }
                        }

                        try {
                            nsd.discoverServices(
                                serviceType,
                                NsdManager.PROTOCOL_DNS_SD,
                                discoveryListener
                            )
                        } catch (error: Exception) {
                            finish(null, error)
                        }
                    }
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                fallbackPort?.let { return@withContext it }
                val label = if (serviceType.contains("pairing")) "الإقران" else "الاتصال"
                throw IllegalStateException(
                    "لم يتم العثور على خدمة $label عبر الاكتشاف التلقائي. " +
                        "أبقِ شاشة «الإقران برمز» مفتوحة على التلفزيون " +
                        "وتأكد أن الجوال والتلفزيون على Wi-Fi نفسها، ثم أعد المحاولة."
                )
            }
        }
}


private const val ATTEMPTS = 2
