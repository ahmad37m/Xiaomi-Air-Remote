
package com.xiaomi.airremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import android.util.Log
import java.util.concurrent.Executor

class BluetoothHidService : Service() {

    interface Listener {
        fun onRegistrationChanged(registered: Boolean)
        fun onConnectionChanged(device: BluetoothDevice, state: Int)
        fun onError(message: String)
    }

    inner class LocalBinder : Binder() {
        fun getService() = this@BluetoothHidService
    }

    private val binder = LocalBinder()
    private var hid: BluetoothHidDevice? = null
    private var listener: Listener? = null
    private var descriptor: ByteArray? = null
    private var pendingDevice: BluetoothDevice? = null
    private var registered = false
    private var profileRequested = false

    private val executor = Executor { command ->
        command.run()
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

            if (state == BluetoothProfile.STATE_CONNECTED) {
                startForegroundNotification()
            }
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

                descriptor?.let {
                    register(it)
                }
            }

                        override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hid = null
                    registered = false
                    profileRequested = false
                    listener?.onRegistrationChanged(false)
                }
            }
        }
        }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundNotification()
        openHidProfile()
    }

    private fun openHidProfile() {
        if (profileRequested) return

        try {
            val manager = getSystemService(BluetoothManager::class.java)
            val adapter = manager?.adapter

            if (adapter == null || !adapter.isEnabled) {
                listener?.onError("تحقق من تشغيل Bluetooth")
                return
            }

            profileRequested = adapter.getProfileProxy(
                this,
                profileListener,
                BluetoothProfile.HID_DEVICE
            )

            if (!profileRequested) {
                listener?.onError("ملف Bluetooth HID غير متاح")
            }

        } catch (e: SecurityException) {
            listener?.onError("صلاحية Bluetooth غير متاحة")
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "تعذر تهيئة Bluetooth"
            )
        }
    }

    fun setListener(value: Listener?) {
        listener = value
    }

    fun startRegistration(reportDescriptor: ByteArray) {
        descriptor = reportDescriptor

        if (hid == null) {
            openHidProfile()
        } else {
            register(reportDescriptor)
        }
    }

    private fun register(reportDescriptor: ByteArray) {
        try {
            val settings = BluetoothHidDeviceAppSdpSettings(
                "Xiaomi Air Remote",
                "Wireless Remote, Mouse and Keyboard",
                "Xiaomi Air Remote",
                BluetoothHidDevice.SUBCLASS1_COMBO,
                reportDescriptor
            )

            val accepted = hid?.registerApp(
                settings,
                null,
                null,
                executor,
                callback
            ) ?: false

            if (!accepted) {
                listener?.onError("رفض النظام طلب تسجيل HID")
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
        if (!registered) return false

        return try {
            hid?.sendReport(device, reportId, data) ?: false
        } catch (e: Exception) {
            Log.e("XiaomiAirRemote", "sendReport failed", e)
            false
        }
    }

    fun isRegistered(): Boolean = registered

    fun disconnect(device: BluetoothDevice) {
        try {
            hid?.disconnect(device)
        } catch (e: Exception) {
            Log.e("XiaomiAirRemote", "disconnect failed", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                "xiaomi_hid_channel",
                "Xiaomi Air Remote",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun startForegroundNotification() {
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, "xiaomi_hid_channel")
                .setContentTitle("Xiaomi Air Remote")
                .setContentText("خدمة Bluetooth HID نشطة")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Xiaomi Air Remote")
                .setContentText("خدمة Bluetooth HID نشطة")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .build()
        }

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    1001,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(1001, notification)
            }
        } catch (e: Exception) {
            Log.e("XiaomiAirRemote", "Foreground start failed", e)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        openHidProfile()
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            hid?.unregisterApp()
        } catch (_: Exception) {
        }

        try {
            val adapter =
                getSystemService(BluetoothManager::class.java)?.adapter

            hid?.let {
                adapter?.closeProfileProxy(
                    BluetoothProfile.HID_DEVICE,
                    it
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
