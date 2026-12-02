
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
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
    private var retryCount = 0
    private val maxRetries = 3
    private var connectionRetryCount = 0
    private val maxConnectionRetries = 3
    private var destroyed = false

    private val retryHandler = Handler(Looper.getMainLooper())

    private val profileRequestTimeout = Runnable {
        if (!destroyed && hid == null && profileRequested) {
            profileRequested = false
            scheduleRetry()
        }
    }

    private val retryRunnable = Runnable {
        if (!destroyed && !registered && retryCount < maxRetries) {
            retryCount++

            if (hid == null) {
                openHidProfile()
            } else {
                descriptor?.let { register(it) }
            }
        }
    }

    private val connectionRetryRunnable = Runnable {
        val device = pendingDevice

        if (!destroyed &&
            registered &&
            device != null &&
            connectionRetryCount < maxConnectionRetries
        ) {
            connectionRetryCount++
            attemptConnection(device)
        }
    }

    private fun scheduleRetry() {
        if (destroyed || registered || retryCount >= maxRetries) return

        retryHandler.removeCallbacks(retryRunnable)
        retryHandler.postDelayed(retryRunnable, 2000)
    }

    private fun resetRetries() {
        retryHandler.removeCallbacks(retryRunnable)
        retryCount = 0
    }

    private fun scheduleConnectionRetry() {
        if (destroyed ||
            !registered ||
            pendingDevice == null ||
            connectionRetryCount >= maxConnectionRetries
        ) return

        retryHandler.removeCallbacks(connectionRetryRunnable)
        retryHandler.postDelayed(connectionRetryRunnable, 2000)
    }

    private fun resetConnectionRetries() {
        retryHandler.removeCallbacks(connectionRetryRunnable)
        connectionRetryCount = 0
    }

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
                resetRetries()
                pendingDevice?.let {
                    resetConnectionRetries()
                    attemptConnection(it)
                }
            } else {
                scheduleRetry()
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            listener?.onConnectionChanged(device, state)

            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (pendingDevice?.address == device.address) {
                        resetConnectionRetries()
                    }
                    startForegroundNotification()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (pendingDevice?.address == device.address) {
                        scheduleConnectionRetry()
                    }
                }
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

                retryHandler.removeCallbacks(profileRequestTimeout)
                profileRequested = false

                val newHid = proxy as BluetoothHidDevice

                if (hid != null && hid !== newHid) {
                    try {
                        val adapter =
                            getSystemService(BluetoothManager::class.java)?.adapter
                        adapter?.closeProfileProxy(
                            BluetoothProfile.HID_DEVICE,
                            newHid
                        )
                    } catch (_: Exception) {
                    }
                    return
                }

                hid = newHid

                descriptor?.let {
                    register(it)
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    retryHandler.removeCallbacks(profileRequestTimeout)
                    hid = null
                    registered = false
                    profileRequested = false
                    listener?.onRegistrationChanged(false)
                    scheduleRetry()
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
        if (profileRequested || hid != null || destroyed) return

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

            if (profileRequested) {
                retryHandler.removeCallbacks(profileRequestTimeout)
                retryHandler.postDelayed(profileRequestTimeout, 10000)
            } else {
                listener?.onError("ملف Bluetooth HID غير متاح")
                scheduleRetry()
            }

        } catch (e: SecurityException) {
            profileRequested = false
            listener?.onError("صلاحية Bluetooth غير متاحة")
        } catch (e: Exception) {
            profileRequested = false
            listener?.onError(
                e.message ?: "تعذر تهيئة Bluetooth"
            )
            scheduleRetry()
        }
    }

    fun setListener(value: Listener?) {
        listener = value
    }

    fun startRegistration(reportDescriptor: ByteArray) {
        descriptor = reportDescriptor

        if (hid == null) {
            openHidProfile()
            if (profileRequested) {
                scheduleRetry()
            }
        } else {
            register(reportDescriptor)
        }
    }

    private fun register(reportDescriptor: ByteArray) {
        if (destroyed || registered) return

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
                scheduleRetry()
            }

        } catch (e: SecurityException) {
            listener?.onError("تحقق من صلاحيات Bluetooth")
            scheduleRetry()
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "فشل تسجيل HID"
            )
            scheduleRetry()
        }
    }

    fun connect(device: BluetoothDevice): Boolean {
        pendingDevice = device
        resetConnectionRetries()

        if (!registered) {
            return false
        }

        return attemptConnection(device)
    }

    private fun attemptConnection(device: BluetoothDevice): Boolean {
        if (destroyed || !registered) return false

        return try {
            val connected = hid?.connect(device) ?: false

            if (!connected) {
                listener?.onError("تعذر بدء الاتصال بالتلفزيون")
                scheduleConnectionRetry()
            }

            connected
        } catch (e: Exception) {
            listener?.onError(
                e.message ?: "تعذر الاتصال بالتلفزيون"
            )
            scheduleConnectionRetry()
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
        if (pendingDevice?.address == device.address) {
            pendingDevice = null
            resetConnectionRetries()
        }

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
        destroyed = true
        retryHandler.removeCallbacksAndMessages(null)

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
        pendingDevice = null
        listener = null
        super.onDestroy()
    }
}
