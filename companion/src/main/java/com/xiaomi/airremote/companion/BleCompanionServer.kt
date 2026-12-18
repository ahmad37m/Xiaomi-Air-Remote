package com.xiaomi.airremote.companion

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
import android.content.Context
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.concurrent.thread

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

    @Volatile private var started = false
    private var gattServer: BluetoothGattServer? = null
    private var responseChar: BluetoothGattCharacteristic? = null
    private val buffers = mutableMapOf<String, ByteArrayOutputStream>()
    private val mtus = mutableMapOf<String, Int>()
    private val micBuffers = mutableMapOf<String, MicReorderBuffer>()

    /** ADPCM mic packets declared lost after reordering, all phones. */
    @Volatile var micLostPackets: Long = 0
        private set

    /** ADPCM mic packets dropped as late/duplicate, all phones. */
    @Volatile var micLatePackets: Long = 0
        private set

    fun start(context: Context) {
        if (started) return
        started = true
        runCatching { startInternal(context.applicationContext) }
            .onFailure {
                started = false
                CompanionPrefs.recordError(
                    context, "قناة بيانات البلوتوث", it
                )
            }
    }

    private fun startInternal(context: Context) {
        val manager = context.getSystemService(BluetoothManager::class.java)
            ?: return
        val adapter = manager.adapter ?: return
        if (!adapter.isEnabled) return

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
        responseChar = response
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
            override fun onMtuChanged(
                device: BluetoothDevice, mtu: Int
            ) {
                mtus[device.address] = mtu
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice, status: Int, newState: Int
            ) {
                if (newState != BluetoothGatt.STATE_CONNECTED) {
                    buffers.remove(device.address)
                    mtus.remove(device.address)
                    micBuffers.remove(device.address)?.reset()
                    CompanionService.stopMicStream()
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
                        val buffer = buffers.getOrPut(device.address) {
                            ByteArrayOutputStream()
                        }
                        val end = value.indexOf(0.toByte())
                        if (end >= 0) {
                            buffer.write(value, 0, end)
                            val body = buffer.toString("UTF-8")
                            buffers.remove(device.address)
                            thread(isDaemon = true) {
                                val reply = runCatching {
                                    CompanionService.executeBleCommand(
                                        context, body
                                    )
                                }.getOrElse {
                                    Protocol.errorJson(
                                        it.message ?: "خطأ"
                                    )
                                }
                                notifyResponse(device, reply)
                            }
                        } else {
                            buffer.write(value)
                            if (buffer.size() > 512 * 1024) {
                                buffers.remove(device.address)
                            }
                        }
                    }
                }
            }
        }
        gattServer = manager.openGattServer(context, callback)
        gattServer?.addService(service)

        val advertiser = adapter.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        advertiser.startAdvertising(
            settings, data,
            object : AdvertiseCallback() {
                override fun onStartFailure(errorCode: Int) {
                    CompanionPrefs.recordError(
                        context, "إعلان قناة البلوتوث",
                        IllegalStateException("رمز $errorCode")
                    )
                }
            }
        )
    }

    /**
     * One mic write: ADPCM packets are decoded and reordered
     * (late frames dropped, gaps counted as lost) before playback;
     * anything without the ADPCM magic is legacy raw PCM from an
     * older phone build and plays as-is.
     */
    private fun onMicWrite(address: String, value: ByteArray) {
        if (!BleAudioCodec.isAdpcmPacket(value)) {
            CompanionService.playMicChunk(value)
            return
        }
        val buffer = synchronized(micBuffers) {
            micBuffers.getOrPut(address) { MicReorderBuffer() }
        }
        val lostBefore = buffer.lostPackets
        val lateBefore = buffer.latePackets
        val ready = buffer.offer(value)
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
        val chunk = ((mtus[device.address] ?: 23) - 3).coerceAtLeast(20)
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
}
