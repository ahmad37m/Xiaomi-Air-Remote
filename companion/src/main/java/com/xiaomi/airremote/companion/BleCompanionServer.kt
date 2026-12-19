package com.xiaomi.airremote.companion

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Bluetooth data channel between the phone and this companion.
 * Bluetooth is the primary path for: live Arabic typing, one-tap
 * favorites, real TV volume, assistant voice from the phone mic,
 * tap-under-cursor and real scrolling, small files, media casting,
 * TV system state and maintenance. Wi-Fi assists with screen
 * sharing/mirror, camera and large files. Both stay connected.
 *
 * Wire format: JSON command bytes chunked over the command
 * characteristic, terminated by a single 0x00 byte; the JSON response
 * returns the same way over notifications. Commands are HMAC-signed
 * ("sig", verified in CompanionService.executeBleCommand); the
 * pairing token itself never travels over BLE. Mic voice streams
 * over its own write characteristic as sequenced IMA-ADPCM packets
 * (see BleAudioCodec), decoded and reordered here before playback;
 * legacy raw-PCM writes are still accepted for older phone builds.
 * The mic characteristic has no room for a signature, so packets
 * are dropped unless the sending device address recently executed a
 * correctly signed command (CompanionService BLE auth session).
 *
 * Lifecycle: [started] becomes true only after the GATT service is
 * added AND advertising actually started. Any failure (Bluetooth
 * off, missing runtime permission, no advertiser, addService or
 * advertising failure) tears the attempt down and retries with
 * backoff while the server is desired, so turning Bluetooth on or
 * granting the permission later recovers without an app restart.
 * [stop] closes the GATT server and stops advertising.
 */
@android.annotation.SuppressLint("MissingPermission")
object BleCompanionServer {
    val SERVICE_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0001-000000000001")
    val COMMAND_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0002-000000000001")
    val RESPONSE_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0003-000000000001")
    val MIC_UUID: UUID =
        UUID.fromString("6d697265-6d6f-7465-0004-000000000001")
    private val CCC_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val lock = Object()
    private val handler = Handler(Looper.getMainLooper())

    /** True only after service-added + advertising-started success. */
    @Volatile private var started = false
    private var starting = false
    private var desiredRunning = false
    private var serviceAdded = false
    private var advertising = false
    private var appContext: Context? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var responseChar: BluetoothGattCharacteristic? = null
    private var retryDelayMs = INITIAL_RETRY_MS
    private var commandExecutor: ThreadPoolExecutor? = null

    private val buffers = mutableMapOf<String, ByteArrayOutputStream>()
    private val mtus = mutableMapOf<String, Int>()
    private val micBuffers = mutableMapOf<String, MicReorderBuffer>()

    /** ADPCM mic packets declared lost after reordering, all phones. */
    @Volatile var micLostPackets: Long = 0
        private set

    /** ADPCM mic packets dropped as late/duplicate, all phones. */
    @Volatile var micLatePackets: Long = 0
        private set

    /** Mic packets dropped: sender had no authenticated BLE session. */
    @Volatile var micDroppedUnauthenticated: Long = 0
        private set

    private val retryRunnable = Runnable {
        synchronized(lock) {
            if (!desiredRunning || started) return@Runnable
            // A start attempt that never confirmed (no service-added
            // or advertising callback) is torn down and retried.
            if (starting) {
                teardownLocked()
                starting = false
            }
        }
        tryStart()
    }

    fun start(context: Context) {
        synchronized(lock) {
            desiredRunning = true
            appContext = context.applicationContext
            if (started || starting) return
        }
        tryStart()
    }

    /** Close the GATT server, stop advertising, cancel retries. */
    fun stop() {
        synchronized(lock) {
            desiredRunning = false
            handler.removeCallbacks(retryRunnable)
            teardownLocked()
            started = false
            starting = false
            retryDelayMs = INITIAL_RETRY_MS
            commandExecutor?.shutdownNow()
            commandExecutor = null
        }
        CompanionService.clearBleAuthSessions()
        CompanionService.stopMicStream()
    }

    private fun tryStart() {
        val context: Context
        synchronized(lock) {
            if (!desiredRunning || started || starting) return
            context = appContext ?: return
            starting = true
            serviceAdded = false
            advertising = false
            if (commandExecutor == null ||
                commandExecutor?.isShutdown == true
            ) {
                // Bounded pool + queue: no thread per BLE command.
                commandExecutor = ThreadPoolExecutor(
                    2, 4, 30L, TimeUnit.SECONDS,
                    ArrayBlockingQueue(64),
                    { runnable ->
                        Thread(runnable, "ble-command").apply {
                            isDaemon = true
                        }
                    },
                    ThreadPoolExecutor.AbortPolicy()
                )
            }
        }
        val failure = runCatching { startInternal(context) }
            .exceptionOrNull()
        synchronized(lock) {
            if (failure != null) {
                failLocked(context, failure)
            } else if (!started) {
                // Waiting on service-added / advertising callbacks;
                // watchdog retries if they never confirm.
                handler.removeCallbacks(retryRunnable)
                handler.postDelayed(retryRunnable, START_TIMEOUT_MS)
            }
        }
    }

    /** Caller holds [lock]. Tear down, stay unstarted, retry later. */
    private fun failLocked(context: Context, error: Throwable) {
        teardownLocked()
        started = false
        starting = false
        CompanionPrefs.recordError(context, "قناة بيانات البلوتوث", error)
        // Permanent failures (no adapter, no BLE advertiser on this
        // box) never heal by retrying: an endless retry loop churns
        // the TV, overwrites the error record and starves other
        // apps. Stop until the next explicit start() call.
        val permanent = error is IllegalStateException &&
            (error.message?.contains("لا محوّل بلوتوث") == true ||
                error.message?.contains("لا خدمة بلوتوث") == true ||
                error.message?.contains("لا يدعم إعلان BLE") == true)
        if (permanent) {
            desiredRunning = false
            return
        }
        if (desiredRunning) {
            handler.removeCallbacks(retryRunnable)
            handler.postDelayed(retryRunnable, retryDelayMs)
            retryDelayMs = minOf(retryDelayMs * 2, MAX_RETRY_MS)
        }
    }

    /** Caller holds [lock]. Idempotent partial teardown. */
    private fun teardownLocked() {
        val callback = advertiseCallback
        if (callback != null) {
            runCatching { advertiser?.stopAdvertising(callback) }
        }
        advertiseCallback = null
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        responseChar = null
        serviceAdded = false
        advertising = false
        synchronized(buffers) { buffers.clear() }
        synchronized(mtus) { mtus.clear() }
        synchronized(micBuffers) {
            micBuffers.values.forEach { it.reset() }
            micBuffers.clear()
        }
    }

    /** Caller holds [lock]. Both halves confirmed: really started. */
    private fun maybeStartedLocked() {
        if (serviceAdded && advertising && desiredRunning) {
            started = true
            starting = false
            retryDelayMs = INITIAL_RETRY_MS
            handler.removeCallbacks(retryRunnable)
        }
    }

    private fun startInternal(context: Context) {
        if (Build.VERSION.SDK_INT >= 31) {
            val missing = listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ).filter {
                context.checkSelfPermission(it) !=
                    PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                throw IllegalStateException(
                    "أذونات البلوتوث غير ممنوحة بعد: " +
                        missing.joinToString()
                )
            }
        }
        val manager = context.getSystemService(BluetoothManager::class.java)
            ?: throw IllegalStateException("لا خدمة بلوتوث على الجهاز")
        val adapter = manager.adapter
            ?: throw IllegalStateException("لا محوّل بلوتوث على الجهاز")
        if (!adapter.isEnabled) {
            throw IllegalStateException("البلوتوث مغلق على الشاشة")
        }
        val leAdvertiser = adapter.bluetoothLeAdvertiser
            ?: throw IllegalStateException("الجهاز لا يدعم إعلان BLE")

        val command = BluetoothGattCharacteristic(
            COMMAND_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val response = BluetoothGattCharacteristic(
            RESPONSE_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    CCC_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or
                        BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
        }
        val mic = BluetoothGattCharacteristic(
            MIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val service = BluetoothGattService(
            SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
        ).apply {
            addCharacteristic(command)
            addCharacteristic(response)
            addCharacteristic(mic)
        }

        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(
                status: Int, service: BluetoothGattService
            ) {
                synchronized(lock) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        serviceAdded = true
                        maybeStartedLocked()
                    } else if (desiredRunning) {
                        failLocked(
                            context,
                            IllegalStateException(
                                "تعذر إضافة خدمة GATT: رمز $status"
                            )
                        )
                    }
                }
            }

            override fun onMtuChanged(
                device: BluetoothDevice, mtu: Int
            ) {
                synchronized(mtus) { mtus[device.address] = mtu }
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice, status: Int, newState: Int
            ) {
                if (newState != BluetoothGatt.STATE_CONNECTED) {
                    synchronized(buffers) { buffers.remove(device.address) }
                    synchronized(mtus) { mtus.remove(device.address) }
                    synchronized(micBuffers) {
                        micBuffers.remove(device.address)?.reset()
                    }
                    // The authenticated session dies with the
                    // connection; only its owner stops the mic.
                    val wasAuthenticated =
                        CompanionService.isBleAuthenticated(device.address)
                    CompanionService.clearBleAuthSession(device.address)
                    if (wasAuthenticated) CompanionService.stopMicStream()
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device, requestId, BluetoothGatt.GATT_SUCCESS,
                        offset, value
                    )
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device, requestId, BluetoothGatt.GATT_SUCCESS,
                        offset, value
                    )
                }
                when (characteristic.uuid) {
                    MIC_UUID -> onMicWrite(device.address, value)
                    COMMAND_UUID -> {
                        val body: String? = synchronized(buffers) {
                            val buffer = buffers.getOrPut(device.address) {
                                ByteArrayOutputStream()
                            }
                            val end = value.indexOf(0.toByte())
                            if (end >= 0) {
                                buffer.write(value, 0, end)
                                val complete = buffer.toString("UTF-8")
                                buffers.remove(device.address)
                                complete
                            } else {
                                buffer.write(value)
                                if (buffer.size() > 512 * 1024) {
                                    buffers.remove(device.address)
                                }
                                null
                            }
                        }
                        if (body != null) {
                            val executor = synchronized(lock) {
                                commandExecutor
                            }
                            try {
                                if (executor == null) {
                                    notifyResponse(
                                        device,
                                        Protocol.errorJson("المرافق مشغول")
                                    )
                                } else {
                                    executor.execute {
                                        val reply = runCatching {
                                            CompanionService
                                                .executeBleCommand(
                                                    context, body,
                                                    device.address
                                                )
                                        }.getOrElse {
                                            Protocol.errorJson(
                                                it.message ?: "خطأ"
                                            )
                                        }
                                        notifyResponse(device, reply)
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                notifyResponse(
                                    device,
                                    Protocol.errorJson(
                                        "طلبات بلوتوث كثيرة؛ انتظر قليلاً"
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
        val server = manager.openGattServer(context, callback)
            ?: throw IllegalStateException("تعذر فتح خادم GATT")
        synchronized(lock) {
            gattServer = server
            responseChar = response
            advertiser = leAdvertiser
        }
        if (!server.addService(service)) {
            throw IllegalStateException("رفض النظام إضافة خدمة GATT")
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val advCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(
                settingsInEffect: AdvertiseSettings?
            ) {
                synchronized(lock) {
                    advertising = true
                    maybeStartedLocked()
                }
            }

            override fun onStartFailure(errorCode: Int) {
                synchronized(lock) {
                    if (desiredRunning) {
                        failLocked(
                            context,
                            IllegalStateException(
                                "فشل إعلان قناة البلوتوث: رمز $errorCode"
                            )
                        )
                    }
                }
            }
        }
        synchronized(lock) { advertiseCallback = advCallback }
        leAdvertiser.startAdvertising(settings, data, advCallback)
    }

    /**
     * One mic write, accepted only from an authenticated device
     * address (recent correctly signed BLE command). Unauthenticated
     * packets are dropped before decoding/playback. ADPCM packets
     * are decoded and reordered (late frames dropped, gaps counted
     * as lost); anything without the ADPCM magic is legacy raw PCM
     * from an older phone build and plays as-is.
     */
    private fun onMicWrite(address: String, value: ByteArray) {
        // Every packet must carry the HMAC tag of a session opened
        // by a signed mic_begin command; legacy unsigned raw PCM is
        // rejected outright.
        val ctx = appContext
        val packet = if (ctx == null) null else
            CompanionService.verifyMicPacket(ctx, address, value)
        if (packet == null || !BleAudioCodec.isAdpcmPacket(packet)) {
            micDroppedUnauthenticated++
            return
        }
        val buffer = synchronized(micBuffers) {
            micBuffers.getOrPut(address) { MicReorderBuffer() }
        }
        val lostBefore = buffer.lostPackets
        val lateBefore = buffer.latePackets
        val ready = buffer.offer(packet)
        micLostPackets += buffer.lostPackets - lostBefore
        micLatePackets += buffer.latePackets - lateBefore
        for (pcm in ready) {
            CompanionService.playMicChunk(pcm)
        }
    }

    private fun notifyResponse(device: BluetoothDevice, reply: String) {
        val server = gattServer ?: return
        val characteristic = responseChar ?: return
        val bytes = reply.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val chunk = ((synchronized(mtus) { mtus[device.address] } ?: 23) - 3)
            .coerceAtLeast(20)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunk, bytes.size)
            characteristic.value = bytes.copyOfRange(offset, end)
            @Suppress("DEPRECATION")
            runCatching {
                server.notifyCharacteristicChanged(
                    device, characteristic, false
                )
            }
            offset = end
            runCatching { Thread.sleep(12) }
        }
    }

    private const val INITIAL_RETRY_MS = 5_000L
    private const val MAX_RETRY_MS = 60_000L
    private const val START_TIMEOUT_MS = 15_000L
}
