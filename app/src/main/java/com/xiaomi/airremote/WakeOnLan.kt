package com.xiaomi.airremote

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Wake-on-LAN for the saved TV: when the box sleeps it stops
 * answering discovery, so the phone sends the standard magic
 * packet (6x 0xFF then the TV MAC repeated 16 times) as a UDP
 * broadcast. The MAC is learned from the companion's status
 * reply while the TV is awake and remembered; nothing is typed
 * by the user. Pure helpers are unit-tested; [send] is the only
 * socket code and must run off the main thread.
 */
object WakeOnLan {

    /** Ports TVs listen on for magic packets. */
    val PORTS = listOf(9, 7)

    /** Normalizes "aa-bb-cc-dd-ee-ff" / "aabbccddeeff" to colon form. */
    fun normalizeMac(raw: String?): String? {
        val hex = raw?.trim()?.replace(":", "")?.replace("-", "")
            ?.replace(".", "") ?: return null
        if (hex.length != 12) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        val upper = hex.uppercase()
        // All-zero and broadcast addresses are never a real TV.
        if (upper == "000000000000" || upper == "FFFFFFFFFFFF") return null
        return upper.chunked(2).joinToString(":")
    }

    fun macBytes(mac: String): ByteArray? {
        val normalized = normalizeMac(mac) ?: return null
        return normalized.split(":")
            .map { it.toInt(16).toByte() }
            .toByteArray()
    }

    /** 102-byte magic packet for [mac], or null for a bad MAC. */
    fun magicPacket(mac: String): ByteArray? {
        val address = macBytes(mac) ?: return null
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (repeat in 0 until 16) {
            address.copyInto(packet, 6 + repeat * 6)
        }
        return packet
    }

    /**
     * Broadcast targets for a phone address: the limited broadcast
     * plus the /24 directed broadcast, which some routers forward
     * when they drop 255.255.255.255.
     */
    fun broadcastTargets(localIpv4: String?): List<String> {
        val targets = mutableListOf("255.255.255.255")
        val parts = localIpv4?.split('.')
        if (parts != null && parts.size == 4 &&
            parts.all { it.toIntOrNull() in 0..255 }
        ) {
            targets += "${parts[0]}.${parts[1]}.${parts[2]}.255"
        }
        return targets.distinct()
    }

    /**
     * Sends the magic packet a few times to each broadcast target
     * and port. Returns true when at least one packet left the
     * phone; waking itself is the TV's decision, so callers then
     * rediscover instead of assuming success.
     */
    fun send(mac: String, localIpv4: String? = localIpv4()): Boolean {
        val payload = magicPacket(mac) ?: return false
        var sent = false
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(3) {
                    for (target in broadcastTargets(localIpv4)) {
                        val address = InetAddress.getByName(target)
                        for (port in PORTS) {
                            runCatching {
                                socket.send(
                                    DatagramPacket(
                                        payload, payload.size,
                                        address, port
                                    )
                                )
                                sent = true
                            }
                        }
                    }
                    if (it < 2) Thread.sleep(120)
                }
            }
        }
        return sent
    }

    private fun localIpv4(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull {
                it is java.net.Inet4Address && !it.isLoopbackAddress &&
                    it.isSiteLocalAddress
            }
            ?.hostAddress
    }.getOrNull()
}
