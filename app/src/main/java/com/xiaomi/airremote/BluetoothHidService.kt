package com.xiaomi.airremote

import android.Manifest
import android.annotation.SuppressLint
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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executor

// Bluetooth permissions are requested by MainActivity before this service
// is started; openHidProfile() re-checks BLUETOOTH_CONNECT on Android 12+.
@SuppressLint("MissingPermission")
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackExecutor = Executor { command ->
        mainHandler.post(command)
    }

    private var hid: BluetoothHidDevice? = null
    private var listener: Listener? = null
    private var descriptor: ByteArray? = null
    private var subclass: Byte = BluetoothHidDevice.SUBCLASS1_COMBO
    private var mouseEnabled = true
    private var pendingDevice: BluetoothDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var pendingReconnect: BluetoothDevice? = null
    private var switching = false

    private var registered = false
    private var profileRequested = false
    private var registrationPending = false
    private var destroyed = false
    private var retryCount = 0
    private var connectionRetryCount = 0
    private var registrationRetryScheduled = false
    private var connectionRetryScheduled = false

    private val maxRegistrationRetries = 3
    private val maxConnectionRetries = 2

    private val profileRequestTimeout = Runnable {
        if (!destroyed && hid == null && profileRequested) {
            profileRequested = false
            reportError("انتهت مهلة تهيئة Bluetooth HID")
            scheduleRegistrationRetry()
        }
    }

    private val registrationTimeout = Runnable {
        if (!destroyed && registrationPending && !registered) {
            registrationPending = false
            switching = false
            try {
                hid?.unregisterApp()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to clear timed-out HID registration", e)
            }
            reportError("لم يستجب النظام لطلب تسجيل HID")
            scheduleRegistrationRetry()
        }
    }

    private val unregisterTimeout = Runnable {
        if (!destroyed && switching) {
            // The system never confirmed the unregistration; try registering
            // the new descriptor anyway instead of staying stuck.
            switching = false
            registered = false
            registrationPending = false
            descriptor?.let { register(it) }
        }
    }

    private val registrationRetry = Runnable {
        registrationRetryScheduled = false
        if (destroyed || registered || registrationPending) return@Runnable
        if (hid == null) {
            openHidProfile()
        } else {
            descriptor?.let { register(it) }
        }
    }

    private val connectionTimeout = Runnable {
        val device = pendingDevice ?: return@Runnable
        if (destroyed || connectedDevice?.address == device.address) return@Runnable
        reportError("انتهت مهلة الاتصال بالتلفزيون")
        retryConnection(device)
    }

    private val connectionRetry = Runnable {
        connectionRetryScheduled = false
        val device = pendingDevice ?: return@Runnable
        if (destroyed || !registered || connectedDevice?.address == device.address) return@Runnable
        attemptConnection(device)
    }

    private fun scheduleRegistrationRetry() {
        if (destroyed || registered || registrationRetryScheduled ||
            retryCount >= maxRegistrationRetries
        ) return
        registrationRetryScheduled = true
        retryCount++
        mainHandler.postDelayed(registrationRetry, 2500L)
    }

    private fun resetRegistrationRetries() {
        mainHandler.removeCallbacks(registrationRetry)
        registrationRetryScheduled = false
        mainHandler.removeCallbacks(registrationTimeout)
        retryCount = 0
        registrationPending = false
    }

    private fun scheduleConnectionTimeout() {
        mainHandler.removeCallbacks(connectionTimeout)
        mainHandler.postDelayed(connectionTimeout, CONNECTION_TIMEOUT_MS)
    }

    private fun retryConnection(device: BluetoothDevice) {
        mainHandler.removeCallbacks(connectionTimeout)
        if (pendingDevice?.address != device.address ||
            connectionRetryCount >= maxConnectionRetries
        ) {
            reportError("تعذر الاتصال بالتلفزيون. أعد المحاولة.")
            return
        }
        connectionRetryCount++
        if (connectionRetryScheduled) return
        connectionRetryScheduled = true
        mainHandler.postDelayed(connectionRetry, 1800L)
    }

    private fun resetConnectionRetries() {
        mainHandler.removeCallbacks(connectionTimeout)
        mainHandler.removeCallbacks(connectionRetry)
        connectionRetryScheduled = false
        connectionRetryCount = 0
    }

    private fun reportError(message: String) {
        if (!destroyed) listener?.onError(message)
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post(action)
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onGetReport(
            device: BluetoothDevice,
            type: Byte,
            id: Byte,
            bufferSize: Int
        ) {
            if (destroyed || type != BluetoothHidDevice.REPORT_TYPE_INPUT) return
            val report = when (id) {
                1.toByte() -> if (mouseEnabled) ByteArray(5) else return
                2.toByte() -> ByteArray(8)
                3.toByte() -> ByteArray(2)
                else -> return
            }
            val response = report.copyOf(maxOf(report.size, bufferSize.coerceAtLeast(0)))
            try {
                hid?.replyReport(device, type, id, response)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to reply to HID GET_REPORT", e)
            }
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            if (destroyed) return
            if (connectedDevice?.address == device.address) connectedDevice = null
            if (pendingDevice?.address == device.address) {
                pendingDevice = null
                resetConnectionRetries()
            }
            listener?.onConnectionChanged(device, BluetoothProfile.STATE_DISCONNECTED)
        }

        override fun onAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            isRegistered: Boolean
        ) {
            if (destroyed) return

            if (!isRegistered && switching) {
                // Expected unregistration while switching descriptors:
                // register the new descriptor immediately.
                switching = false
                registered = false
                registrationPending = false
                connectedDevice = null
                mainHandler.removeCallbacks(unregisterTimeout)
                mainHandler.removeCallbacks(registrationTimeout)
                listener?.onRegistrationChanged(false)
                descriptor?.let { register(it) }
                return
            }

            registered = isRegistered
            registrationPending = false
            mainHandler.removeCallbacks(registrationTimeout)
            listener?.onRegistrationChanged(isRegistered)

            if (isRegistered) {
                resetRegistrationRetries()
                val target = pendingReconnect ?: pendingDevice
                pendingReconnect = null
                target?.let {
                    pendingDevice = it
                    connectionRetryCount = 0
                    attemptConnection(it)
                }
            } else {
                connectedDevice = null
                scheduleRegistrationRetry()
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            if (destroyed) return

            listener?.onConnectionChanged(device, state)

            when (state) {
                BluetoothProfile.STATE_CONNECTING -> {
                    if (pendingDevice?.address == device.address) {
                        scheduleConnectionTimeout()
                    }
                }

                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    if (pendingDevice?.address == device.address) {
                        resetConnectionRetries()
                    }
                    startForegroundNotification()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedDevice?.address == device.address) {
                        connectedDevice = null
                    }
                    if (pendingDevice?.address == device.address) {
                        retryConnection(device)
                    }
                }
            }
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            mainHandler.removeCallbacks(profileRequestTimeout)
            profileRequested = false

            val newHid = proxy as? BluetoothHidDevice ?: return
            if (destroyed) {
                closeProxy(newHid)
                return
            }

            val oldHid = hid
            if (oldHid != null && oldHid !== newHid) {
                closeProxy(newHid)
                return
            }

            hid = newHid
            descriptor?.let { register(it) }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            mainHandler.removeCallbacks(profileRequestTimeout)
            mainHandler.removeCallbacks(registrationTimeout)
            profileRequested = false
            registrationPending = false
            registered = false
            switching = false
            connectedDevice = null
            hid = null
            listener?.onRegistrationChanged(false)
            scheduleRegistrationRetry()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundNotification()
        openHidProfile()
    }

    private fun openHidProfile() {
        if (destroyed || profileRequested || hid != null) return

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            reportError("صلاحية Bluetooth غير متاحة")
            return
        }

        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                reportError("تحقق من تشغيل Bluetooth")
                return
            }

            profileRequested = adapter.getProfileProxy(
                this,
                profileListener,
                BluetoothProfile.HID_DEVICE
            )

            if (profileRequested) {
                mainHandler.removeCallbacks(profileRequestTimeout)
                mainHandler.postDelayed(profileRequestTimeout, PROFILE_TIMEOUT_MS)
            } else {
                reportError("ملف Bluetooth HID غير متاح على هذا الهاتف")
                scheduleRegistrationRetry()
            }
        } catch (e: SecurityException) {
            profileRequested = false
            reportError("صلاحية Bluetooth غير متاحة")
        } catch (e: Exception) {
            profileRequested = false
            reportError(e.message ?: "تعذر تهيئة Bluetooth")
            scheduleRegistrationRetry()
        }
    }

    fun setListener(value: Listener?) {
        runOnMain {
            listener = value
            value?.onRegistrationChanged(registered)
            connectedDevice?.let {
                value?.onConnectionChanged(it, BluetoothProfile.STATE_CONNECTED)
            }
        }
    }

    fun getConnectedDevice(): BluetoothDevice? = connectedDevice

    fun isMouseEnabled(): Boolean = mouseEnabled

    fun startRegistration(
        reportDescriptor: ByteArray,
        subclass: Byte = BluetoothHidDevice.SUBCLASS1_COMBO,
        mouseEnabled: Boolean = true
    ) {
        runOnMain {
            val changed = descriptor?.contentEquals(reportDescriptor) != true ||
                this.subclass != subclass || this.mouseEnabled != mouseEnabled
            if (changed && (registered || registrationPending || switching)) {
                switchRegistration(reportDescriptor, subclass, mouseEnabled, null)
                return@runOnMain
            }
            descriptor = reportDescriptor.copyOf()
            this.subclass = subclass
            this.mouseEnabled = mouseEnabled
            if (hid == null) openHidProfile() else register(reportDescriptor)
        }
    }

    /**
     * Safely re-register with a different descriptor (e.g. Shahid mode
     * without a mouse): disconnect, unregister, register the new
     * descriptor, then reconnect to the previous device once registered.
     */
    fun switchRegistration(
        reportDescriptor: ByteArray,
        subclass: Byte,
        mouseEnabled: Boolean,
        reconnectDevice: BluetoothDevice?
    ) {
        runOnMain {
            if (destroyed) return@runOnMain
            val target = reconnectDevice ?: connectedDevice ?: pendingDevice
            descriptor = reportDescriptor.copyOf()
            this.subclass = subclass
            this.mouseEnabled = mouseEnabled
            pendingReconnect = target
            pendingDevice = null
            val wasRegisteredOrPending = registered || registrationPending
            resetConnectionRetries()
            resetRegistrationRetries()
            mainHandler.removeCallbacks(registrationRetry)
            registrationRetryScheduled = false

            val current = connectedDevice
            connectedDevice = null
            if (current != null) {
                try {
                    hid?.disconnect(current)
                } catch (e: Exception) {
                    Log.w(TAG, "Disconnect before descriptor switch failed", e)
                }
            }

            if (hid == null) {
                switching = false
                openHidProfile()
                return@runOnMain
            }

            if (wasRegisteredOrPending) {
                switching = true
                registered = false
                registrationPending = false
                val accepted = try {
                    hid?.unregisterApp() ?: false
                } catch (e: Exception) {
                    Log.w(TAG, "unregisterApp before descriptor switch failed", e)
                    false
                }
                if (accepted) {
                    mainHandler.removeCallbacks(unregisterTimeout)
                    mainHandler.postDelayed(unregisterTimeout, UNREGISTER_TIMEOUT_MS)
                } else {
                    switching = false
                    register(reportDescriptor)
                }
            } else {
                switching = false
                register(reportDescriptor)
            }
        }
    }

    private fun register(reportDescriptor: ByteArray) {
        if (destroyed || registered || registrationPending || hid == null) return

        try {
            val settings = BluetoothHidDeviceAppSdpSettings(
                "Mi Remote",
                if (mouseEnabled) {
                    "Mi Remote - Wireless Remote, Mouse and Keyboard"
                } else {
                    "Wireless Remote and Keyboard"
                },
                "Mi Remote",
                subclass,
                reportDescriptor
            )

            val accepted = hid?.registerApp(
                settings,
                null,
                null,
                callbackExecutor,
                callback
            ) ?: false

            if (accepted) {
                registrationPending = true
                mainHandler.removeCallbacks(registrationTimeout)
                mainHandler.postDelayed(registrationTimeout, REGISTRATION_TIMEOUT_MS)
            } else {
                reportError("رفض النظام طلب تسجيل HID")
                scheduleRegistrationRetry()
            }
        } catch (e: SecurityException) {
            reportError("تحقق من صلاحيات Bluetooth")
            scheduleRegistrationRetry()
        } catch (e: Exception) {
            reportError(e.message ?: "فشل تسجيل HID")
            scheduleRegistrationRetry()
        }
    }

    fun connect(device: BluetoothDevice): Boolean {
        if (destroyed) return false
        pendingDevice = device
        resetConnectionRetries()
        if (!registered) return false
        if (connectedDevice?.address == device.address) {
            listener?.onConnectionChanged(device, BluetoothProfile.STATE_CONNECTED)
            return true
        }
        return attemptConnection(device)
    }

    private fun attemptConnection(device: BluetoothDevice): Boolean {
        if (destroyed || !registered || hid == null) return false
        if (connectedDevice?.address == device.address) return true

        return try {
            val accepted = hid?.connect(device) ?: false
            if (accepted) {
                scheduleConnectionTimeout()
            } else {
                reportError("تعذر بدء الاتصال بالتلفزيون")
                retryConnection(device)
            }
            accepted
        } catch (e: SecurityException) {
            reportError("تحقق من صلاحيات Bluetooth للاتصال")
            retryConnection(device)
            false
        } catch (e: Exception) {
            reportError(e.message ?: "تعذر الاتصال بالتلفزيون")
            retryConnection(device)
            false
        }
    }

    fun isRegistered(): Boolean = registered

    fun isConnected(device: BluetoothDevice? = null): Boolean {
        val connected = connectedDevice ?: return false
        return device == null || connected.address == device.address
    }

    fun sendReport(
        device: BluetoothDevice,
        reportId: Int,
        data: ByteArray
    ): Boolean {
        if (destroyed || !registered ||
            connectedDevice?.address != device.address
        ) return false
        // Never send mouse reports (report 1) in keyboard-only mode.
        if (reportId == 1 && !mouseEnabled) return false

        return try {
            hid?.sendReport(device, reportId, data) ?: false
        } catch (e: SecurityException) {
            Log.e(TAG, "Bluetooth permission missing while sending HID report", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "sendReport failed", e)
            false
        }
    }

    private fun releaseAllReports(device: BluetoothDevice) {
        if (mouseEnabled) {
            sendReport(device, 1, byteArrayOf(0, 0, 0, 0, 0))
        }
        sendReport(device, 2, ByteArray(8))
        sendReport(device, 3, byteArrayOf(0, 0))
    }

    fun disconnect(device: BluetoothDevice) {
        if (pendingDevice?.address == device.address) {
            pendingDevice = null
            resetConnectionRetries()
        }

        if (connectedDevice?.address == device.address) {
            releaseAllReports(device)
        }

        try {
            hid?.disconnect(device)
        } catch (e: Exception) {
            Log.e(TAG, "disconnect failed", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Minimum importance: silent, minimized, no badge, and
            // not pinned in the notification shade. A new channel id
            // is required because an existing channel's importance
            // cannot be lowered programmatically.
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Mi Remote",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun startForegroundNotification() {
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mi Remote")
                .setContentText("خدمة Bluetooth HID نشطة")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Mi Remote")
                .setContentText("خدمة Bluetooth HID نشطة")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .build()
        }

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Foreground start failed", e)
            reportError("تعذر تشغيل خدمة التحكم في الخلفية")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        openHidProfile()
        return START_STICKY
    }

    private fun closeProxy(proxy: BluetoothHidDevice) {
        try {
            getSystemService(BluetoothManager::class.java)?.adapter
                ?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to close HID profile proxy", e)
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)

        val currentHid = hid
        val currentDevice = connectedDevice
        if (currentHid != null) {
            if (currentDevice != null) {
                try {
                    if (mouseEnabled) {
                        currentHid.sendReport(
                            currentDevice, 1, byteArrayOf(0, 0, 0, 0, 0)
                        )
                    }
                    currentHid.sendReport(currentDevice, 2, ByteArray(8))
                    currentHid.sendReport(currentDevice, 3, byteArrayOf(0, 0))
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to release HID reports during shutdown", e)
                }
            }
            try {
                currentHid.unregisterApp()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to unregister HID app", e)
            }
            closeProxy(currentHid)
        }

        hid = null
        registered = false
        registrationPending = false
        switching = false
        profileRequested = false
        pendingDevice = null
        pendingReconnect = null
        connectedDevice = null
        listener = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "XiaomiAirRemote"
        const val CHANNEL_ID = "xiaomi_hid_channel_min"
        const val NOTIFICATION_ID = 1001
        const val PROFILE_TIMEOUT_MS = 10000L
        const val REGISTRATION_TIMEOUT_MS = 10000L
        const val CONNECTION_TIMEOUT_MS = 12000L
        const val UNREGISTER_TIMEOUT_MS = 5000L
    }
}
