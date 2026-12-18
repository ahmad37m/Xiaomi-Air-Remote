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
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bluetooth data channel to the companion on the TV. Bluetooth is
 * primary for live Arabic typing, one-tap favorites, real volume,
 * assistant voice, tap-under-cursor/real scrolling, small files,
 * media casting, TV state and maintenance. Wi-Fi assists with
 * screen sharing/mirror, camera and large files. Both together.
 */
@android.annotation.SuppressLint("MissingPermission")
object BleCompanionClient {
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

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var commandChar: BluetoothGattCharacteristic? = null
    @Volatile private var micChar: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    @Volatile private var connecting = false
    private val responseBuffer = ByteArrayOutputStream()
    @Volatile private var responseLatch: CountDownLatch? = null
    @Volatile private var responseText: String? = null
    private val writeLock = Object()

    val isConnected: Boolean get() = gatt != null && commandChar != null

    /** Scan + connect in background; safe to call repeatedly. */
    fun ensureConnected(context: Context) {
        if (isConnected || connecting) return
        connecting = true
        runCatching {
            val manager =
                context.getSystemService(BluetoothManager::class.java)
                    ?: run { connecting = false; return }
            val adapter = manager.adapter
                ?: run { connecting = false; return }
            if (!adapter.isEnabled) {
                connecting = false
                return
            }
            val scanner = adapter.bluetoothLeScanner
                ?: run { connecting = false; return }
            val callback = object : ScanCallback() {
                override fun onScanResult(
                    callbackType: Int, result: ScanResult
                ) {
                    runCatching { scanner.stopScan(this) }
                    runCatching {
                        result.device.connectGatt(
                            context.applicationContext, true,
                            gattCallback
                        )
                    }.onFailure { connecting = false }
                }

                override fun onScanFailed(errorCode: Int) {
                    connecting = false
                }
            }
            scanner.startScan(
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
            // Bounded scan: retry on the next ensureConnected call.
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (!isConnected) {
                        runCatching { scanner.stopScan(callback) }
                        connecting = false
                    }
                }, 12_000)
        }.onFailure { connecting = false }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            g: BluetoothGatt, status: Int, newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt = g
                runCatching { g.requestMtu(247) }
                runCatching { g.discoverServices() }
            } else {
                if (gatt === g) {
                    gatt = null
                    commandChar = null
                    micChar = null
                }
                connecting = false
                responseLatch?.countDown()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            mtu = newMtu
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(SERVICE_UUID) ?: run {
                connecting = false
                return
            }
            commandChar = service.getCharacteristic(COMMAND_UUID)
            micChar = service.getCharacteristic(MIC_UUID)
            val response = service.getCharacteristic(RESPONSE_UUID)
            if (response != null) {
                runCatching {
                    g.setCharacteristicNotification(response, true)
                    response.getDescriptor(CCC_UUID)?.let { descriptor ->
                        @Suppress("DEPRECATION")
                        descriptor.value =
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(descriptor)
                    }
                }
            }
            connecting = false
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid != RESPONSE_UUID) return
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

    /**
     * Send one JSON command (token injected) and await the JSON
     * response. Blocking: call from IO. Null when unavailable.
     */
    fun command(body: String, token: String): String? {
        val g = gatt ?: return null
        val characteristic = commandChar ?: return null
        synchronized(writeLock) {
            val withToken = if (body.contains("\"token\"")) body else
                body.trimEnd().removeSuffix("}") +
                    ",\"token\":\"$token\"}"
            val bytes = withToken.toByteArray(Charsets.UTF_8) +
                byteArrayOf(0)
            val chunk = (mtu - 3).coerceAtLeast(20)
            responseText = null
            synchronized(responseBuffer) { responseBuffer.reset() }
            val latch = CountDownLatch(1)
            responseLatch = latch
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunk, bytes.size)
                @Suppress("DEPRECATION")
                characteristic.value = bytes.copyOfRange(offset, end)
                @Suppress("DEPRECATION")
                val ok = runCatching {
                    g.writeCharacteristic(characteristic)
                }.getOrDefault(false)
                if (!ok) return null
                offset = end
                runCatching { Thread.sleep(14) }
            }
            val done = latch.await(8, TimeUnit.SECONDS)
            responseLatch = null
            return if (done) responseText else null
        }
    }

    /** Assistant voice PCM chunk over Bluetooth. */
    fun sendMicChunk(chunk: ByteArray): Boolean {
        val g = gatt ?: return false
        val characteristic = micChar ?: return false
        val max = (mtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < chunk.size) {
            val end = minOf(offset + max, chunk.size)
            @Suppress("DEPRECATION")
            characteristic.value = chunk.copyOfRange(offset, end)
            characteristic.writeType =
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            val ok = runCatching {
                g.writeCharacteristic(characteristic)
            }.getOrDefault(false)
            if (!ok) return false
            offset = end
        }
        return true
    }
}
