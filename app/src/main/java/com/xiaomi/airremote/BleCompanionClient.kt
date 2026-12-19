package com.xiaomi.airremote

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs BLE commands instead of putting the pairing token on the
 * wire. The companion verifies the same construction:
 *
 *   key = SHA-256(token as UTF-8)
 *   sig = lowercase hex of HMAC-SHA256(key, "ble-v2\n" + body)
 *
 * where body is the complete canonical JSON command exactly as sent
 * minus the sig field itself, so every field (text, app, volume...)
 * is covered and tampering with any of them invalidates the
 * signature. Bodies
 * from CompanionClient.buildCommand carry id and ts; when either is
 * missing it is added here before signing (id: monotonic number,
 * ts: current time in millis). Any pre-existing "token"/"sig" field
 * is removed so the token never travels over BLE.
 */
internal object BleCommandSigner {
    private val fallbackIds = AtomicLong(System.currentTimeMillis())

    private fun field(body: String, name: String): String? {
        Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(body)?.let { return it.groupValues[1] }
        return Regex("\"$name\"\\s*:\\s*(-?\\d+)")
            .find(body)?.groupValues?.get(1)
    }

    private fun stripField(body: String, name: String): String {
        var out = Regex(
            "\"$name\"\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\"|-?\\d+)\\s*,?"
        ).replace(body, "")
        // Removing the last field can leave "{... ,}"; fix that.
        out = out.replace(Regex(",\\s*}"), "}")
        out = out.replace(Regex("\\{\\s*,"), "{")
        return out
    }

    fun sign(body: String, token: String): String? {
        if (token.isEmpty()) return null
        var out = body.trim()
        if (!out.startsWith("{") || !out.endsWith("}")) return null
        val cmd = field(out, "cmd") ?: return null
        out = stripField(stripField(out, "token"), "sig")
        val additions = mutableListOf<String>()
        var id = field(out, "id")
        if (id == null) {
            id = fallbackIds.incrementAndGet().toString()
            additions += "\"id\":$id"
        }
        var ts = field(out, "ts")
        if (ts == null) {
            ts = System.currentTimeMillis().toString()
            additions += "\"ts\":$ts"
        }
        // Canonical body: everything that will be sent except sig.
        val inner = out.removeSuffix("}").trimEnd()
        val separator = if (inner.endsWith("{")) "" else ","
        val canonical = if (additions.isEmpty()) out else
            inner + separator + additions.joinToString(",") + "}"
        val key = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val sig = mac.doFinal(
            ("ble-v2\n" + canonical).toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }
        val signedInner = canonical.removeSuffix("}").trimEnd()
        val sigSeparator = if (signedInner.endsWith("{")) "" else ","
        return signedInner + sigSeparator + "\"sig\":\"$sig\"}"
    }
}

/**
 * Bluetooth data channel to the companion on the TV.
 *
 * Explicit GATT state machine:
 *   DISCONNECTED -> SCANNING -> CONNECTING -> MTU -> DISCOVERING ->
 *   ENABLING_NOTIFICATIONS -> VERIFYING -> READY   (FAILED on error)
 * The channel is usable ([isConnected]) only in READY, which is
 * reached after MTU negotiation (or its timeout, falling back to
 * 23), service discovery, notification enablement confirmed by
 * onDescriptorWrite, and a real signed ping exchange. A periodic
 * heartbeat re-pings while READY; failure tears the GATT down and
 * reconnects with exponential backoff.
 *
 * Commands are HMAC-signed (see [BleCommandSigner]); the token
 * itself never travels over BLE. Assistant voice is IMA-ADPCM
 * (4:1) in sequenced packets (see [BleAudioCodec]).
 */
@android.annotation.SuppressLint("MissingPermission")
object BleCompanionClient {
    enum class State {
        DISCONNECTED, SCANNING, CONNECTING, MTU, DISCOVERING,
        ENABLING_NOTIFICATIONS, VERIFYING, READY, FAILED
    }

    private val SERVICE_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0001-000000000001")
    private val COMMAND_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0002-000000000001")
    private val RESPONSE_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0003-000000000001")
    private val MIC_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0004-000000000001")
    private val CCC_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private const val REQUESTED_MTU = 247
    private const val SCAN_TIMEOUT_MS = 12_000L
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val MTU_TIMEOUT_MS = 3_000L
    private const val DISCOVER_TIMEOUT_MS = 6_000L
    private const val DESCRIPTOR_TIMEOUT_MS = 6_000L
    private const val VERIFY_TIMEOUT_MS = 5_000L
    private const val HEARTBEAT_INTERVAL_MS = 5_000L
    private const val HEARTBEAT_TIMEOUT_MS = 3_000L
    private const val WRITE_ACK_TIMEOUT_MS = 2_000L
    private const val COMMAND_TIMEOUT_MS = 8_000L
    private const val MAX_BACKOFF_MS = 30_000L
    // Below this MTU an ADPCM frame holds so few samples that the
    // write rate cannot sustain 16 kHz voice; report unstable so
    // the caller can move voice to Wi-Fi.
    private const val MIN_STABLE_MTU = 185

    @Volatile var state: State = State.DISCONNECTED
        private set

    /** True only when every bring-up stage + signed ping passed. */
    val isConnected: Boolean get() = state == State.READY

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var commandChar: BluetoothGattCharacteristic? = null
    @Volatile private var micChar: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    val negotiatedMtu: Int get() = mtu

    // Incremented on every attempt/teardown so stale callbacks and
    // timers from a previous GATT can never move the machine.
    @Volatile private var generation = 0L
    @Volatile private var appContext: Context? = null
    @Volatile private var token: String? = null
    @Volatile private var userStopped = false
    @Volatile private var failures = 0
    @Volatile private var nextRetryAt = 0L
    @Volatile private var lastResponseAt = 0L
    @Volatile private var lastHeartbeatRttMs = -1L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ble-companion").apply { isDaemon = true }
    }
    private val writeLock = ReentrantLock()
    private val responseBuffer = ByteArrayOutputStream()
    @Volatile private var responseLatch: CountDownLatch? = null
    @Volatile private var responseText: String? = null
    @Volatile private var writeLatch: CountDownLatch? = null
    @Volatile private var writeOk = false

    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    // Mic stream state, serialized by micLock.
    private val micLock = Object()
    private val micEncoder = BleAudioCodec.Encoder()
    private var micSeq = 0
    private var lastMicSendAt = 0L
    // Authenticated mic session: opened by a signed mic_begin
    // command; every packet carries an 8-byte HMAC tag bound to it.
    private var micSessionId: String? = null
    private var micSessionExpiresAt = 0L
    @Volatile private var micFailuresRecent = 0
    @Volatile private var lastMicFailureAt = 0L

    /**
     * Voice-over-BLE quality signal for the caller: READY, a large
     * enough MTU for ADPCM frames, no recent mic write failures and
     * a responsive heartbeat. When false during a voice stream the
     * caller should switch voice to Wi-Fi.
     */
    val bleAudioStable: Boolean
        get() {
            if (state != State.READY || mtu < MIN_STABLE_MTU) return false
            val now = System.currentTimeMillis()
            if (micFailuresRecent >= 3 &&
                now - lastMicFailureAt < 5_000
            ) return false
            if (lastHeartbeatRttMs > 1_000) return false
            return true
        }

    /** Scan + connect in background; safe to call repeatedly. */
    fun ensureConnected(context: Context) =
        ensureConnected(context, null)

    /**
     * As [ensureConnected], with the pairing token used to sign the
     * verification ping and heartbeats. Without it, the token last
     * seen by [command] or stored by the app is used; with no token
     * at all the link cannot reach READY (verification is signed).
     */
    fun ensureConnected(context: Context, pairingToken: String?) {
        appContext = context.applicationContext
        if (!pairingToken.isNullOrEmpty()) token = pairingToken
        userStopped = false
        when (state) {
            State.SCANNING, State.CONNECTING, State.MTU,
            State.DISCOVERING, State.ENABLING_NOTIFICATIONS,
            State.VERIFYING, State.READY -> return
            State.FAILED ->
                if (System.currentTimeMillis() < nextRetryAt) return
            State.DISCONNECTED -> Unit
        }
        startScan()
    }

    /** Explicit teardown; stops auto-reconnect until next ensure. */
    fun disconnect() {
        userStopped = true
        teardown(State.DISCONNECTED, scheduleRetry = false)
    }

    private fun storedToken(): String? {
        token?.takeIf { it.isNotEmpty() }?.let { return it }
        // Fallback: the token the app already persisted for Wi-Fi,
        // so verification works without new wiring in MainActivity.
        val prefs = appContext?.getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        return prefs?.getString("companion_token", null)
            ?.takeIf { it.isNotEmpty() }
            ?.also { token = it }
    }

    private fun startScan() {
        val context = appContext ?: return
        val gen = ++generation
        closeGatt()
        mtu = 23
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        val leScanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || leScanner == null) {
            fail(gen)
            return
        }
        state = State.SCANNING
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (gen != generation || state != State.SCANNING) return
                stopScan()
                state = State.CONNECTING
                closeGatt()
                val connected = runCatching {
                    result.device.connectGatt(
                        context, false, gattCallback,
                        android.bluetooth.BluetoothDevice.TRANSPORT_LE
                    )
                }.getOrNull()
                if (connected == null) {
                    fail(gen)
                } else {
                    gatt = connected
                    postStageTimeout(gen, CONNECT_TIMEOUT_MS) {
                        state == State.CONNECTING
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (gen == generation && state == State.SCANNING) {
                    fail(gen)
                }
            }
        }
        scanner = leScanner
        scanCallback = callback
        val started = runCatching {
            leScanner.startScan(
                listOf(
                    ScanFilter.Builder()
                        .setServiceUuid(ParcelUuid(SERVICE_UUID))
                        .build()
                ),
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build(),
                callback
            )
        }.isSuccess
        if (!started) {
            fail(gen)
            return
        }
        postStageTimeout(gen, SCAN_TIMEOUT_MS) { state == State.SCANNING }
    }

    private fun stopScan() {
        val callback = scanCallback ?: return
        runCatching { scanner?.stopScan(callback) }
        scanCallback = null
    }

    /** Fail the attempt if still in the expected stage at deadline. */
    private fun postStageTimeout(
        gen: Long,
        delayMs: Long,
        stillWaiting: () -> Boolean
    ) {
        mainHandler.postDelayed({
            if (gen == generation && stillWaiting()) fail(gen)
        }, delayMs)
    }

    private fun closeGatt() {
        val old = gatt
        gatt = null
        commandChar = null
        micChar = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
        responseLatch?.countDown()
        writeLatch?.countDown()
    }

    /** Tear down, mark FAILED (or [endState]) and back off. */
    private fun teardown(endState: State, scheduleRetry: Boolean) {
        generation++
        stopScan()
        closeGatt()
        state = endState
        if (!scheduleRetry || userStopped || appContext == null) return
        failures++
        val backoff = minOf(
            MAX_BACKOFF_MS,
            1_000L shl minOf(failures - 1, 5)
        )
        nextRetryAt = System.currentTimeMillis() + backoff
        val gen = generation
        mainHandler.postDelayed({
            if (gen == generation && state == State.FAILED &&
                !userStopped
            ) {
                startScan()
            }
        }, backoff)
    }

    private fun fail(gen: Long) {
        if (gen != generation) return
        teardown(State.FAILED, scheduleRetry = true)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            g: BluetoothGatt, status: Int, newState: Int
        ) {
            if (g !== gatt) {
                // Stale GATT from a previous attempt: never let it
                // move the machine, just release it.
                runCatching { g.close() }
                return
            }
            val gen = generation
            if (newState == BluetoothProfile.STATE_CONNECTED &&
                status == BluetoothGatt.GATT_SUCCESS
            ) {
                if (state != State.CONNECTING) return
                state = State.MTU
                val requested = runCatching {
                    g.requestMtu(REQUESTED_MTU)
                }.getOrDefault(false)
                if (!requested) {
                    mtu = 23
                    beginDiscovery(g, gen)
                } else {
                    // No onMtuChanged within the deadline: continue
                    // at the default 23 instead of hanging.
                    mainHandler.postDelayed({
                        if (gen == generation && state == State.MTU &&
                            gatt === g
                        ) {
                            mtu = 23
                            beginDiscovery(g, gen)
                        }
                    }, MTU_TIMEOUT_MS)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail(gen)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (g !== gatt || state != State.MTU) return
            mtu = if (status == BluetoothGatt.GATT_SUCCESS) {
                newMtu.coerceAtLeast(23)
            } else {
                23
            }
            beginDiscovery(g, generation)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt || state != State.DISCOVERING) return
            val gen = generation
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gen)
                return
            }
            val service = g.getService(SERVICE_UUID)
            val command = service?.getCharacteristic(COMMAND_UUID)
            val mic = service?.getCharacteristic(MIC_UUID)
            val response = service?.getCharacteristic(RESPONSE_UUID)
            val descriptor = response?.getDescriptor(CCC_UUID)
            if (command == null || mic == null || response == null ||
                descriptor == null
            ) {
                fail(gen)
                return
            }
            commandChar = command
            micChar = mic
            state = State.ENABLING_NOTIFICATIONS
            val enabled = runCatching {
                g.setCharacteristicNotification(response, true)
            }.getOrDefault(false)
            @Suppress("DEPRECATION")
            descriptor.value =
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            val writing = enabled && runCatching {
                g.writeDescriptor(descriptor)
            }.getOrDefault(false)
            if (!writing) {
                fail(gen)
                return
            }
            postStageTimeout(gen, DESCRIPTOR_TIMEOUT_MS) {
                state == State.ENABLING_NOTIFICATIONS
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (g !== gatt || state != State.ENABLING_NOTIFICATIONS) return
            if (descriptor.uuid != CCC_UUID) return
            val gen = generation
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gen)
                return
            }
            state = State.VERIFYING
            worker.execute { verify(gen) }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != COMMAND_UUID) return
            writeOk = status == BluetoothGatt.GATT_SUCCESS
            writeLatch?.countDown()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (g !== gatt || characteristic.uuid != RESPONSE_UUID) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            val end = value.indexOf(0.toByte())
            synchronized(responseBuffer) {
                if (end >= 0) {
                    responseBuffer.write(value, 0, end)
                    responseText = responseBuffer.toString("UTF-8")
                    responseBuffer.reset()
                    responseLatch?.countDown()
                } else {
                    responseBuffer.write(value)
                }
            }
        }
    }

    private fun beginDiscovery(g: BluetoothGatt, gen: Long) {
        if (gen != generation || gatt !== g) return
        state = State.DISCOVERING
        val started = runCatching { g.discoverServices() }
            .getOrDefault(false)
        if (!started) {
            fail(gen)
            return
        }
        postStageTimeout(gen, DISCOVER_TIMEOUT_MS) {
            state == State.DISCOVERING
        }
    }

    /** Signed ping exchange; READY only on a real ok response. */
    private fun verify(gen: Long) {
        val pairingToken = storedToken()
        val response = if (pairingToken == null) {
            null
        } else {
            writeLock.lock()
            try {
                if (gen == generation && state == State.VERIFYING) {
                    exchangeLocked(
                        "{\"cmd\":\"ping\"}", pairingToken,
                        VERIFY_TIMEOUT_MS
                    )
                } else {
                    null
                }
            } finally {
                writeLock.unlock()
            }
        }
        if (gen != generation || state != State.VERIFYING) return
        if (response != null && isOk(response)) {
            failures = 0
            lastResponseAt = System.currentTimeMillis()
            state = State.READY
            scheduleHeartbeat(gen)
        } else {
            fail(gen)
        }
    }

    private fun isOk(response: String): Boolean =
        Regex("\"ok\"\\s*:\\s*true").containsMatchIn(response)

    private fun scheduleHeartbeat(gen: Long) {
        mainHandler.postDelayed({
            if (gen != generation || state != State.READY) return@postDelayed
            worker.execute { heartbeat(gen) }
        }, HEARTBEAT_INTERVAL_MS)
    }

    private fun heartbeat(gen: Long) {
        if (gen != generation || state != State.READY) return
        val idleFor = System.currentTimeMillis() - lastResponseAt
        if (idleFor < HEARTBEAT_INTERVAL_MS) {
            // A user command just proved the link; check again later.
            scheduleHeartbeat(gen)
            return
        }
        val pairingToken = storedToken()
        if (pairingToken == null) {
            fail(gen)
            return
        }
        if (!writeLock.tryLock()) {
            // A user command is in flight; it is the liveness proof
            // (or its own timeout will surface). Recheck shortly.
            mainHandler.postDelayed({
                if (gen == generation && state == State.READY) {
                    worker.execute { heartbeat(gen) }
                }
            }, 1_000)
            return
        }
        val startedAt = System.currentTimeMillis()
        val response = try {
            if (gen == generation && state == State.READY) {
                exchangeLocked(
                    "{\"cmd\":\"ping\"}", pairingToken,
                    HEARTBEAT_TIMEOUT_MS
                )
            } else {
                null
            }
        } finally {
            writeLock.unlock()
        }
        if (gen != generation || state != State.READY) return
        if (response != null && isOk(response)) {
            lastHeartbeatRttMs = System.currentTimeMillis() - startedAt
            scheduleHeartbeat(gen)
        } else {
            fail(gen)
        }
    }

    /**
     * Send one signed JSON command and await the JSON response.
     * Blocking: call from IO. Null when not READY or on failure;
     * the caller falls back to Wi-Fi.
     */
    fun command(body: String, pairingToken: String): String? {
        if (state != State.READY) return null
        if (pairingToken.isNotEmpty()) token = pairingToken
        writeLock.lock()
        try {
            if (state != State.READY) return null
            return exchangeLocked(body, pairingToken, COMMAND_TIMEOUT_MS)
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * One request/response round trip. Caller holds [writeLock].
     * Write failures tear the link down (the GATT queue is wedged);
     * a response timeout only fails this exchange and lets the
     * heartbeat judge the link.
     */
    private fun exchangeLocked(
        body: String,
        pairingToken: String,
        timeoutMs: Long
    ): String? {
        val g = gatt ?: return null
        val characteristic = commandChar ?: return null
        val signed = BleCommandSigner.sign(body, pairingToken)
            ?: return null
        val bytes = signed.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val chunk = (mtu - 3).coerceAtLeast(20)
        responseText = null
        synchronized(responseBuffer) { responseBuffer.reset() }
        val latch = CountDownLatch(1)
        responseLatch = latch
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunk, bytes.size)
            val ack = CountDownLatch(1)
            writeOk = false
            writeLatch = ack
            @Suppress("DEPRECATION")
            characteristic.value = bytes.copyOfRange(offset, end)
            characteristic.writeType =
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            val initiated = runCatching {
                g.writeCharacteristic(characteristic)
            }.getOrDefault(false)
            val acked = initiated && runCatching {
                ack.await(WRITE_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            writeLatch = null
            if (!acked || !writeOk) {
                responseLatch = null
                fail(generation)
                return null
            }
            offset = end
        }
        val done = runCatching {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        responseLatch = null
        val result = if (done) responseText else null
        if (result != null) {
            lastResponseAt = System.currentTimeMillis()
        }
        return result
    }

    /**
     * Assistant voice PCM16 chunk over Bluetooth, IMA-ADPCM encoded
     * into sequenced packets sized to fit one BLE write each.
     * Same external contract as before: false when not READY or a
     * write ultimately fails. Check [bleAudioStable] for quality.
     */
    fun sendMicChunk(chunk: ByteArray): Boolean {
        if (state != State.READY) return false
        val g = gatt ?: return false
        val characteristic = micChar ?: return false
        synchronized(micLock) {
            val now = System.currentTimeMillis()
            val streamStart = now - lastMicSendAt > 1_000
            if (streamStart) {
                micEncoder.reset()
                micFailuresRecent = 0
            }
            // Open/refresh the authenticated mic session before the
            // first packet of a stream (and before it expires).
            val pairingToken = token
            if (pairingToken.isNullOrEmpty()) return false
            if (streamStart || micSessionId == null ||
                now >= micSessionExpiresAt
            ) {
                val sessionId = java.util.UUID.randomUUID().toString()
                val reply = command(
                    "{\"cmd\":\"mic_begin\",\"session\":\"$sessionId\"}",
                    pairingToken
                ) ?: return false
                if (!reply.contains("\"ok\":true")) return false
                micSessionId = sessionId
                micSessionExpiresAt = now + 4 * 60_000L
            }
            lastMicSendAt = now
            val samples = chunk.size / 2
            if (samples == 0) return true
            val maxPacket = (mtu - 3).coerceAtLeast(20)
            // Reserve room for the 8-byte HMAC tag on every packet.
            val samplesPerFrame =
                ((maxPacket - BleAudioCodec.HEADER_SIZE - 8) * 2)
                    .coerceAtLeast(2)
            var sentSamples = 0
            var firstFrame = true
            while (sentSamples < samples) {
                val count = minOf(samplesPerFrame, samples - sentSamples)
                val packet = micEncoder.encodeFrame(
                    chunk, sentSamples * 2, count,
                    micSeq, streamStart && firstFrame
                )
                micSeq = (micSeq + 1) and 0xFFFF
                firstFrame = false
                val tagged = packet + HmacAuth.micTag(
                    pairingToken, micSessionId!!, packet
                )
                if (!writeMicPacket(g, characteristic, tagged)) {
                    micFailuresRecent++
                    lastMicFailureAt = System.currentTimeMillis()
                    return false
                }
                sentSamples += count
            }
            return true
        }
    }

    private fun writeMicPacket(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        packet: ByteArray
    ): Boolean {
        // Write-without-response returns false when the stack queue
        // is full; brief retries ride out transient congestion.
        repeat(3) { attempt ->
            @Suppress("DEPRECATION")
            characteristic.value = packet
            characteristic.writeType =
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            val ok = runCatching {
                g.writeCharacteristic(characteristic)
            }.getOrDefault(false)
            if (ok) return true
            if (attempt < 2) runCatching { Thread.sleep(6) }
        }
        return false
    }
}
