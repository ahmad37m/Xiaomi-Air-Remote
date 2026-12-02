package com.xiaomi.airremote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Finds Android Wireless Debugging ports through the ADB mDNS advertisements.
 * Pairing and TLS-connect ports are separate services and are discovered independently.
 */
class AdbMdnsDiscovery(context: Context) {
    private val appContext = context.applicationContext

    suspend fun discoverPairingPort(host: String): Int =
        discoverPort(host, "_adb-tls-pairing._tcp.")

    suspend fun discoverConnectPort(host: String): Int =
        discoverPort(host, "_adb-tls-connect._tcp.")

    private suspend fun discoverPort(
        host: String,
        serviceType: String
    ): Int = withContext(Dispatchers.Main.immediate) {
        try {
            withTimeout(15_000L) {
                suspendCancellableCoroutine { continuation ->
                    val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
                    val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val multicastLock = wifi.createMulticastLock("XiaomiAirRemote-ADB-mDNS").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    val completed = AtomicBoolean(false)
                    val resolving = AtomicBoolean(false)
                    var discoveryListener: NsdManager.DiscoveryListener? = null

                    fun finish(port: Int?, error: Throwable?) {
                        if (!completed.compareAndSet(false, true)) return
                        discoveryListener?.let {
                            try {
                                nsd.stopServiceDiscovery(it)
                            } catch (_: Exception) {
                            }
                        }
                        try {
                            if (multicastLock.isHeld) multicastLock.release()
                        } catch (_: Exception) {
                        }
                        if (!continuation.isActive) return
                        if (port != null) {
                            continuation.resume(port)
                        } else {
                            continuation.resumeWithException(
                                error ?: IllegalStateException("تعذر اكتشاف منفذ ADB")
                            )
                        }
                    }

                    discoveryListener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(type: String) = Unit

                        override fun onServiceFound(service: NsdServiceInfo) {
                            if (completed.get() || resolving.get()) return
                            if (!service.serviceType.trimEnd('.').equals(
                                    serviceType.trimEnd('.'),
                                    ignoreCase = true
                                )
                            ) return

                            resolving.set(true)
                            try {
                                nsd.resolveService(service, object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(
                                        serviceInfo: NsdServiceInfo,
                                        errorCode: Int
                                    ) {
                                        resolving.set(false)
                                    }

                                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                        val resolvedHost = serviceInfo.host?.hostAddress
                                            ?.substringBefore('%')
                                        if (resolvedHost == host.substringBefore('%')) {
                                            finish(serviceInfo.port, null)
                                        } else {
                                            resolving.set(false)
                                        }
                                    }
                                })
                            } catch (_: Exception) {
                                resolving.set(false)
                            }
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
                                try {
                                    nsd.stopServiceDiscovery(it)
                                } catch (_: Exception) {
                                }
                            }
                            try {
                                if (multicastLock.isHeld) multicastLock.release()
                            } catch (_: Exception) {
                            }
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
            val label = if (serviceType.contains("pairing")) "الإقران" else "الاتصال"
            throw IllegalStateException(
                "لم يتم العثور على منفذ $label. تأكد من تشغيل التصحيح اللاسلكي وظهور التلفزيون على الشبكة."
            )
        }
    }
}
