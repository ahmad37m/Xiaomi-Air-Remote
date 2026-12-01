
package com.xiaomi.airremote

import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Build
import android.content.pm.PackageManager
import java.util.concurrent.Executor

class BluetoothHidService : Service() {

    interface Listener {
        fun onRegistrationChanged(registered: Boolean)
        fun onConnectionChanged(device: BluetoothDevice, state: Int)
        fun onError(message: String)
    }

    private val binder = LocalBinder()
    private var hid: BluetoothHidDevice? = null
    private var listener: Listener? = null
    private var pendingDescriptor: ByteArray? = null
    private var pendingDevice: BluetoothDevice? = null
    private var registered = false

    private val executor = Executor { command ->
        command.run()
    }

    inner class LocalBinder : Binder() {
        fun getService(): BluetoothHidService = this@BluetoothHidService
    }

    private val callback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            isRegistered: Boolean
        ) {
            registered = isRegistered
            listener?.onRegistrationChanged(isRegistered)

            if (isRegistered) {
                pendingDevice?.let { connect(it) }
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            listener?.onConnectionChanged(device, state)
        }
    }

    private val profileListener =
        object : BluetoothProfile.ServiceListener {

            override fun onServiceConnected(
                profile: Int,
                proxy: BluetoothProfile
            ) {
                if (profile != BluetoothProfile.HID_DEVICE) return

                hid = proxy as BluetoothHidDevice
                val descriptor = pendingDescriptor ?: return

                register(descriptor)
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hid = null
                    registered = false
                    listener?.onRegistrationChanged(false)
                }
            }
        }

    override fun onCreate() {
        super.onCreate()

        if (Build.VERSION.SDK_INT < 28) {
            listener?.onError("يتطلب Android 9 أو أحدث")
            return
        }

        try {
            val manager =
                getSystemService(BluetoothManager::class.java)

            val adapter = manager?.adapter
            if (adapter == null) {
                listener?.onError("Bluetooth غير متاح")
                return
            }

            if (!adapter.isEnabled) {
                listener?.onError("Bluetooth متوقف")
                return
            }

            val opened = adapter.getProfileProxy(
                this,
                profileListener,
                BluetoothProfile.HID_DEVICE
            )

            if (!opened) {
                listener?.onError("ملف Bluetooth HID غير متاح")
            }

        } catch (e: SecurityException) {
            listener?.onError("لا توجد صلاحية Bluetooth")
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "تعذر تهيئة Bluetooth"
            )
        }
    }

    fun setListener(value: Listener?) {
        listener = value
    }

    fun startRegistration(
        descriptor: ByteArray,
        device: BluetoothDevice? = null
    ) {
        pendingDescriptor = descriptor
        pendingDevice = device

        val current = hid
        if (current != null) {
            register(descriptor)
        }
    }

    private fun register(descriptor: ByteArray) {
        try {
            val settings = BluetoothHidDeviceAppSdpSettings(
                "Xiaomi Air Remote",
                "Wireless Remote, Mouse and Keyboard",
                "Xiaomi Air Remote",
                BluetoothHidDevice.SUBCLASS1_COMBO,
                descriptor
            )

            val accepted = hid?.registerApp(
                settings,
                null,
                null,
                executor,
                callback
            ) ?: false

            if (!accepted) {
                listener?.onError(
                    "رفض النظام طلب تسجيل HID"
                )
            }

        } catch (e: SecurityException) {
            listener?.onError("تحقق من صلاحيات Bluetooth")
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "فشل تسجيل HID"
            )
        }
    }

    fun connect(device: BluetoothDevice): Boolean {
        if (!registered) {
            pendingDevice = device
            return false
        }

        return try {
            pendingDevice = device
            hid?.connect(device) ?: false
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "تعذر الاتصال بالتلفزيون"
            )
            false
        }
    }

    fun sendReport(
        device: BluetoothDevice,
        reportId: Int,
        data: ByteArray
    ): Boolean {
        return try {
            hid?.sendReport(device, reportId, data) ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun isRegistered(): Boolean = registered

    fun disconnect(device: BluetoothDevice) {
        try {
            hid?.disconnect(device)
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onDestroy() {
        try {
            hid?.unregisterApp()
        } catch (_: Exception) {
        }

        try {
            val adapter =
                getSystemService(BluetoothManager::class.java)?.adapter

            if (hid != null) {
                adapter?.closeProfileProxy(
                    BluetoothProfile.HID_DEVICE,
                    hid
                )
            }
        } catch (_: Exception) {
        }

        hid = null
        registered = false
        listener = null

        super.onDestroy()
    }
}
