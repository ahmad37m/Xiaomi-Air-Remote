package com.xiaomi.airremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Finds the TV on the home network with no address/port/code entry.
 *
 * The old pairing flow only listened 4 seconds for the companion's own
 * mDNS service, without a multicast lock, and gave up on the first
 * resolve failure -- on Samsung phones that routinely misses the TV
 * (multicast is filtered while the radio dozes), and it can never find
 * a TV whose companion is not advertising yet. This discovery listens
 * for every service a Xiaomi/Google TV advertises (ADB pairing/connect,
 * Android TV Remote, Cast, and the Mi Remote companion), holds a
 * multicast lock, retries, and finally falls back to probing the local
 * subnet for the companion/remote ports.
 */
object TvDiscovery {

    val SERVICE_TYPES = listOf(
        "_mi-remote._tcp",
        "_adb-tls-pairing._tcp",
        "_adb-tls-connect._tcp",
        "_androidtvremote2._tcp",
        "_googlecast._tcp"
    )

    /** Ports that identify a TV/companion when mDNS is filtered. */
    val PROBE_PORTS = listOf(8765, 6466, 6467)

    data class Found(val host: String, val viaCompanion: Boolean)

    /**
     * Extended automatic discovery: two mDNS rounds, then a subnet
     * probe. Returns the best host (companion service wins), or null.
     */
    suspend fun discover(context: Context): Found? {
        repeat(2) {
            discoverViaMdns(context, timeoutMs = 12_000)?.let { return it }
        }
        return discoverViaSubnetScan(context)
    }

    private suspend fun discoverViaMdns(
        context: Context,
        timeoutMs: Long
    ): Found? = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val appContext = context.applicationContext
                val nsd = appContext.getSystemService(Context.NSD_SERVICE)
                    as? NsdManager
                if (nsd == null) {
                    continuation.resume(null)
                    return@suspendCancellableCoroutine
                }
                val wifi = appContext.getSystemService(Context.WIFI_SERVICE)
                    as? WifiManager
                val multicastLock = runCatching {
                    wifi?.createMulticastLock("MiRemote-TvDiscovery")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.getOrNull()
                val completed = AtomicBoolean(false)
                val pending = ArrayDeque<NsdServiceInfo>()
                val seen = mutableSetOf<String>()
                var resolving = false
                var fallback: Found? = null
                val listeners = mutableListOf<NsdManager.DiscoveryListener>()

                fun finish(found: Found?) {
                    if (!completed.compareAndSet(false, true)) return
                    listeners.forEach {
                        runCatching { nsd.stopServiceDiscovery(it) }
                    }
                    runCatching {
                        if (multicastLock?.isHeld == true) {
                            multicastLock.release()
                        }
                    }
                    if (continuation.isActive) continuation.resume(found)
                }

                fun resolveNext() {
                    if (completed.get() || resolving || pending.isEmpty()) {
                        return
                    }
                    resolving = true
                    val candidate = pending.removeFirst()
                    val viaCompanion =
                        candidate.serviceType.contains("mi-remote")
                    runCatching {
                        nsd.resolveService(
                            candidate,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(
                                    info: NsdServiceInfo,
                                    error: Int
                                ) {
                                    // One failed resolve must not end
                                    // discovery; keep draining the queue.
                                    resolving = false
                                    resolveNext()
                                }

                                override fun onServiceResolved(
                                    info: NsdServiceInfo
                                ) {
                                    resolving = false
                                    val host = info.host?.hostAddress
                                        ?.substringBefore('%')
                                    if (!host.isNullOrBlank()) {
                                        val found = Found(host, viaCompanion)
                                        if (viaCompanion) {
                                            finish(found)
                                            return
                                        }
                                        if (fallback == null) {
                                            fallback = found
                                        }
                                    }
                                    resolveNext()
                                }
                            }
                        )
                    }.onFailure {
                        resolving = false
                        resolveNext()
                    }
                }

                SERVICE_TYPES.forEach { type ->
                    val listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(t: String) = Unit
                        override fun onDiscoveryStopped(t: String) = Unit
                        override fun onStartDiscoveryFailed(
                            t: String,
                            error: Int
                        ) = Unit

                        override fun onStopDiscoveryFailed(
                            t: String,
                            error: Int
                        ) = Unit

                        override fun onServiceLost(info: NsdServiceInfo) =
                            Unit

                        override fun onServiceFound(info: NsdServiceInfo) {
                            if (completed.get()) return
                            val key = "${info.serviceName}|${info.serviceType}"
                            synchronized(seen) {
                                if (!seen.add(key)) return
                                // Companion first: it can also supply
                                // the pairing code automatically.
                                if (info.serviceType.contains("mi-remote")) {
                                    pending.addFirst(info)
                                } else {
                                    pending.addLast(info)
                                }
                            }
                            resolveNext()
                        }
                    }
                    listeners += listener
                    runCatching {
                        nsd.discoverServices(
                            type,
                            NsdManager.PROTOCOL_DNS_SD,
                            listener
                        )
                    }
                }

                continuation.invokeOnCancellation { finish(fallback) }

                // If only a non-companion service answered, give the
                // companion a grace period, then accept the fallback.
                Thread({
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (!completed.get() &&
                        System.currentTimeMillis() < deadline
                    ) {
                        if (fallback != null) {
                            Thread.sleep(3_000)
                            finish(fallback)
                            return@Thread
                        }
                        Thread.sleep(250)
                    }
                    finish(fallback)
                }, "MiRemote-TvDiscovery").start()
            }
        }
    }

    /**
     * mDNS is filtered on some routers/Samsung builds; probing the
     * phone's own /24 for the companion and Android TV Remote ports
     * still finds the TV with no user-entered address.
     */
    private suspend fun discoverViaSubnetScan(context: Context): Found? =
        withContext(Dispatchers.IO) {
            val local = localIpv4(context) ?: return@withContext null
            val candidates = subnetCandidates(local)
            coroutineScope {
                val results = candidates.chunked(32).flatMap { chunk ->
                    chunk.map { host ->
                        async(Dispatchers.IO) { probe(host) }
                    }.awaitAll()
                }
                results.firstOrNull { it?.viaCompanion == true }
                    ?: results.firstOrNull { it != null }
            }
        }

    private fun probe(host: String): Found? {
        for (port in PROBE_PORTS) {
            val open = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 350)
                    true
                }
            }.getOrDefault(false)
            if (open) return Found(host, viaCompanion = port == 8765)
        }
        return null
    }

    /** All other addresses in the phone's /24, nearest first. */
    fun subnetCandidates(localIpv4: String): List<String> {
        val parts = localIpv4.split('.')
        if (parts.size != 4) return emptyList()
        val own = parts[3].toIntOrNull() ?: return emptyList()
        val prefix = parts.take(3).joinToString(".")
        return (1..254)
            .filter { it != own }
            .sortedBy { kotlin.math.abs(it - own) }
            .map { "$prefix.$it" }
    }

    private fun localIpv4(context: Context): String? {
        val connectivity = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as? ConnectivityManager
        val fromLink: LinkProperties? = connectivity?.activeNetwork?.let {
            connectivity.getLinkProperties(it)
        }
        fromLink?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
            ?.let { return it }
        return runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .flatMap { Collections.list(it.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }

    /** Small delay helper kept for callers pacing retries. */
    suspend fun pause(ms: Long) = delay(ms)
}
