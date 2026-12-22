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
    // Dedicated callback thread, kept alive for the service's whole
    // life. Callbacks used to be posted to the main handler; if the
    // main thread is busy (or the executor is garbage), the stack's
    // onAppStatusChanged can be delayed past every timeout and the
    // report shows "accepted, then silence" forever.
    private val callbackExecutor: Executor =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hid-callback").apply { isDaemon = true }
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
    private var registrationAttempt = 0
    private var connectionRetryCount = 0
    private var registrationRetryScheduled = false
    private var connectionRetryScheduled = false
    private var registrationCycleActive = false
    // True between our unregisterApp() and its callback (or the
    // grace timeout): no new registerApp() may be issued meanwhile,
    // because the stack still records this app as the HID holder
    // and would refuse instantly.
    private var unregistering = false
    // After a final failure, automatic restarts cool down; only an
    // explicit user retry clears this early.
    private var exhaustedUntilMs = 0L
    // Last registration stage, recorded in the error report so a
    // failure names exactly where it stopped instead of guessing.
    private var lastRegistrationStage = "لم يبدأ التسجيل بعد"

    private val maxConnectionRetries = 2

    private val profileRequestTimeout = Runnable {
        if (!destroyed && hid == null && profileRequested) {
            profileRequested = false
            Log.w(TAG, "HID profile proxy timed out; retrying cycle")
            failRegistrationAttempt()
        }
    }

    private val registrationTimeout = Runnable {
        if (!destroyed && registrationPending && !registered) {
            switching = false
            logStage(
                "انتهت مهلة محاولة التسجيل $registrationAttempt " +
                    "دون رد من النظام؛ ألغي الطلب مرة واحدة " +
                    "وأنتظر رد الإلغاء"
            )
            beginUnregisterThenRetry()
        }
    }

    private val unregisterTimeout = Runnable {
        if (destroyed) return@Runnable
        if (switching) {
            // The system never confirmed the unregistration; try
            // registering the new descriptor anyway instead of
            // staying stuck.
            switching = false
            registered = false
            registrationPending = false
            descriptor?.let { register(it) }
        } else if (unregistering) {
            logStage(
                "لم يصل رد إلغاء التسجيل خلال المهلة؛ " +
                    "أتابع دون هدم محاولة جديدة"
            )
            proceedAfterUnregister()
        }
    }

    private val registrationRetry = Runnable {
        registrationRetryScheduled = false
        if (destroyed || registered || registrationPending ||
            unregistering || switching
        ) return@Runnable
        beginRegistrationAttempt()
    }

    /**
     * Unregister exactly once and wait for the system's
     * onAppStatusChanged(false) (bounded by a grace timeout) before
     * any re-register. The stack records the holder by UID, so
     * re-registering while our own request is still recorded is
     * refused instantly -- the false bursts in the user's report.
     */
    private fun beginUnregisterThenRetry() {
        if (destroyed || unregistering) return
        registrationPending = false
        mainHandler.removeCallbacks(registrationTimeout)
        val accepted = try {
            hid?.unregisterApp() ?: false
        } catch (e: Exception) {
            Log.w(TAG, "unregisterApp failed", e)
            false
        }
        logStage("أُرسل إلغاء التسجيل وقبله النظام مبدئياً=$accepted")
        if (!accepted) {
            // No holder recorded for this app (or another app holds
            // it): nothing to wait for.
            proceedAfterUnregister()
            return
        }
        unregistering = true
        mainHandler.removeCallbacks(unregisterTimeout)
        mainHandler.postDelayed(
            unregisterTimeout,
            HidRegistrationPolicy.UNREGISTER_WAIT_MS
        )
    }

    private fun proceedAfterUnregister() {
        unregistering = false
        mainHandler.removeCallbacks(unregisterTimeout)
        failRegistrationAttempt()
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

    /**
     * One registration attempt failed (timeout, refusal, profile
     * loss). Clear any stale registration and retry with growing
     * backoff; only the final failure reaches the user, as one
     * clear Arabic message with a retry action in the UI.
     */
    private fun failRegistrationAttempt() {
        if (destroyed || registered) return
        registrationPending = false
        mainHandler.removeCallbacks(registrationTimeout)
        if (!HidRegistrationPolicy.shouldRetry(registrationAttempt)) {
            registrationCycleActive = false
            exhaustedUntilMs = System.currentTimeMillis() +
                HidRegistrationPolicy.AUTO_RETRY_COOLDOWN_MS
            logStage(
                "فشل التسجيل بعد $registrationAttempt محاولات؛ " +
                    "آخر مرحلة: $lastRegistrationStage"
            )
            reportError(HidRegistrationPolicy.FINAL_ERROR)
            return
        }
        if (registrationRetryScheduled) return
        registrationRetryScheduled = true
        mainHandler.postDelayed(
            registrationRetry,
            HidRegistrationPolicy.backoffMs(
                registrationAttempt.coerceAtLeast(1)
            )
        )
    }

    /**
     * Start an attempt by registering directly, exactly as the
     * original flow that connected on the user's phone. The previous
     * round called unregisterApp() before every registerApp() to
     * clear a "stale" holder; on the S24 Ultra that broke
     * registration entirely -- the late onAppStatusChanged(false)
     * from that unregister landed after registerApp() and tore the
     * pending registration down, so every attempt timed out and
     * the final error blamed another remote app.
     */
    private fun beginRegistrationAttempt() {
        if (destroyed || registered || registrationPending ||
            unregistering || switching
        ) return
        if (!hasHidPermissions()) {
            registrationCycleActive = false
            logStage("صلاحية BLUETOOTH_CONNECT غير ممنوحة")
            reportError("صلاحيات الأجهزة القريبة غير مكتملة")
            return
        }
        registrationAttempt++
        if (hid == null) {
            logStage("محاولة $registrationAttempt: فتح ملف HID")
            openHidProfile()
            return
        }
        descriptor?.let { register(it) }
            ?: logStage("محاولة $registrationAttempt: لا واصف HID بعد")
    }

    private fun logStage(stage: String) {
        lastRegistrationStage = stage
        Log.i(TAG, "HID registration: $stage")
        ErrorLog.record(this, "تسجيل HID", stage)
    }

    /**
     * Reset counters only. This must never clear registrationPending
     * or unregistering: the stack still records this app as holder,
     * and forgetting that locally is what produced instant-refusal
     * bursts when a retry re-registered over our own request.
     */
    private fun resetRegistrationRetries() {
        mainHandler.removeCallbacks(registrationRetry)
        registrationRetryScheduled = false
        registrationAttempt = 0
        registrationCycleActive = false
    }

    private fun hasHidPermissions(): Boolean {
        // registerApp() requires BLUETOOTH_CONNECT only. Requiring
        // BLUETOOTH_ADVERTISE too (added in the hardening round)
        // could block HID for a permission it never uses.
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Explicit retry from the UI. While a request is pending or an
     * unregister is being awaited this is a no-op: the in-flight
     * attempt is left undisturbed instead of being torn down and
     * re-asked over our own holder record.
     */
    fun retryRegistration() {
        runOnMain {
            if (destroyed || registered || registrationPending ||
                unregistering || switching
            ) return@runOnMain
            exhaustedUntilMs = 0L
            resetRegistrationRetries()
            registrationCycleActive = true
            beginRegistrationAttempt()
        }
    }

    /** True while one registration request owns the process. */
    fun isRegistrationInFlight(): Boolean =
        registrationPending || unregistering || switching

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
            // Log arrival on the callback thread itself, before
            // hopping to main: if this line ever appears, the stack
            // DID answer and any remaining fault is downstream.
            logStage("وصل رد النظام عن التسجيل: مسجل=$isRegistered")
            mainHandler.post {
                handleAppStatusChanged(pluggedDevice, isRegistered)
            }
        }

        private fun handleAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            isRegistered: Boolean
        ) {
            if (destroyed) return

            if (!isRegistered && unregistering) {
                logStage("وصل رد إلغاء التسجيل من النظام")
                proceedAfterUnregister()
                return
            }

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

            if (!isRegistered && registrationPending) {
                // Late unregister callback from an earlier request.
                // It must not tear down the registration now in
                // flight; the register callback (or the timeout)
                // decides this attempt.
                logStage(
                    "وصل رد إلغاء متأخر أثناء انتظار التسجيل؛ " +
                        "تم تجاهله"
                )
                return
            }

            if (!isRegistered && !registered) {
                logStage("وصل رد إلغاء دون تسجيل قائم؛ تم تجاهله")
                return
            }

            registered = isRegistered
            registrationPending = false
            mainHandler.removeCallbacks(registrationTimeout)
            listener?.onRegistrationChanged(isRegistered)

            if (isRegistered) {
                logStage("تم التسجيل في المحاولة $registrationAttempt")
                resetRegistrationRetries()
                registrationCycleActive = false
                val target = pendingReconnect ?: pendingDevice
                pendingReconnect = null
                target?.let {
                    pendingDevice = it
                    connectionRetryCount = 0
                    attemptConnection(it)
                }
            } else {
                connectedDevice = null
                logStage("ألغى النظام التسجيل القائم")
                // Unsolicited unregister (e.g. app left foreground):
                // the holder record is already cleared by the
                // system, so one re-register may follow.
                if (registrationCycleActive) failRegistrationAttempt()
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { onConnectionStateChanged(device, state) }
                return
            }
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
            logStage("تم الحصول على وكيل ملف HID من النظام")
            // Same attempt that requested the profile: register
            // directly instead of counting a second attempt.
            if (descriptor != null && registrationCycleActive &&
                !registered && !registrationPending &&
                !unregistering && !switching
            ) {
                descriptor?.let { register(it) }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            mainHandler.removeCallbacks(profileRequestTimeout)
            mainHandler.removeCallbacks(registrationTimeout)
            profileRequested = false
            registrationPending = false
            unregistering = false
            registered = false
            switching = false
            connectedDevice = null
            hid = null
            logStage("انقطع ملف HID من النظام")
            listener?.onRegistrationChanged(false)
            if (registrationCycleActive) failRegistrationAttempt()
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

        if (!hasHidPermissions()) {
            registrationCycleActive = false
            reportError("صلاحيات الأجهزة القريبة غير مكتملة")
            return
        }

        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                logStage("البلوتوث غير متاح أو مغلق")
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
                logStage("رفض النظام فتح ملف HID")
                failRegistrationAttempt()
            }
        } catch (e: SecurityException) {
            profileRequested = false
            registrationCycleActive = false
            reportError("صلاحيات الأجهزة القريبة غير مكتملة")
        } catch (e: Exception) {
            profileRequested = false
            logStage(
                "فشل فتح ملف HID: ${e.javaClass.simpleName} " +
                    (e.message ?: "")
            )
            failRegistrationAttempt()
        }
    }

    fun setListener(value: Listener?) {
        runOnMain {
            listener = value
            // Only report a real registration. Reporting the initial
            // false here looked like an unregister at every app open
            // in the error report and reset UI state needlessly.
            if (registered) value?.onRegistrationChanged(true)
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
        mouseEnabled: Boolean = true,
        explicit: Boolean = false
    ) {
        runOnMain {
            val changed = descriptor?.contentEquals(reportDescriptor) != true ||
                this.subclass != subclass || this.mouseEnabled != mouseEnabled
            if (!changed && (registered || registrationPending ||
                    unregistering || switching)
            ) {
                // Single-flight: one registration request per
                // process. Repeated automatic calls (heartbeat,
                // reopening, device list) must not disturb it.
                Log.i(TAG, "Duplicate HID registration request ignored")
                return@runOnMain
            }
            if (changed && (registered || registrationPending ||
                    unregistering || switching)
            ) {
                switchRegistration(reportDescriptor, subclass, mouseEnabled, null)
                return@runOnMain
            }
            if (!explicit &&
                System.currentTimeMillis() < exhaustedUntilMs
            ) {
                Log.i(TAG, "HID registration cooling down after failure")
                return@runOnMain
            }
            if (explicit) exhaustedUntilMs = 0L
            descriptor = reportDescriptor.copyOf()
            this.subclass = subclass
            this.mouseEnabled = mouseEnabled
            if (!registrationCycleActive) {
                registrationAttempt = 0
                registrationCycleActive = true
            }
            beginRegistrationAttempt()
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
            val wasRegisteredOrPending =
                registered || registrationPending || unregistering
            unregistering = false
            mainHandler.removeCallbacks(unregisterTimeout)
            resetConnectionRetries()
            resetRegistrationRetries()
            registrationCycleActive = true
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
        if (destroyed || registered || registrationPending ||
            unregistering || hid == null
        ) return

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

            // Null QoS = stack defaults, exactly as the version
            // that connected on this phone. The custom QoS added in
            // the stability round (tokenBucketSize=21, latency=
            // 11250) is the prime suspect for the stack accepting
            // registerApp and then never answering on Samsung /
            // Android 17: an L2CAP QoS the stack cannot honour can
            // stall registration silently.
            val importance = runCatching {
                val am = getSystemService(
                    android.app.ActivityManager::class.java
                )
                am?.runningAppProcesses
                    ?.firstOrNull { it.pid == android.os.Process.myPid() }
                    ?.importance
            }.getOrNull()
            logStage(
                "طلب التسجيل: وكيل HID موجود=${hid != null}، " +
                    "أهمية العملية=$importance، " +
                    "حجم الواصف=${reportDescriptor.size}، " +
                    "الفئة الفرعية=$subclass"
            )
            val accepted = hid?.registerApp(
                settings,
                null,
                null,
                callbackExecutor,
                callback
            ) ?: false

            logStage(
                "محاولة $registrationAttempt: أُرسل طلب التسجيل " +
                    "وقبله النظام مبدئياً=$accepted"
            )
            if (accepted) {
                registrationPending = true
                mainHandler.removeCallbacks(registrationTimeout)
                mainHandler.postDelayed(
                    registrationTimeout,
                    HidRegistrationPolicy.timeoutMs(registrationAttempt.coerceAtLeast(1))
                )
            } else {
                // Instant refusal means a holder is already recorded
                // (possibly this app's own earlier request whose
                // callback never arrived) or the app is not
                // foreground. Clear our own holder once and wait
                // for the unregister callback before one re-register;
                // never burst retries over the recorded holder.
                logStage(
                    "رفض النظام طلب التسجيل فوراً؛ تسجيل قائم " +
                        "مسجل، ألغيه مرة واحدة وأنتظر الرد"
                )
                beginUnregisterThenRetry()
            }
        } catch (e: SecurityException) {
            registrationCycleActive = false
            logStage("رفض التسجيل لصلاحية ناقصة: ${e.message ?: ""}")
            reportError("صلاحيات الأجهزة القريبة غير مكتملة")
        } catch (e: Exception) {
            logStage(
                "فشل طلب التسجيل: ${e.javaClass.simpleName} " +
                    (e.message ?: "")
            )
            failRegistrationAttempt()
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
            // HID registration requires a foreground app; record
            // this stage so the report names it if it ever fails.
            Log.e(TAG, "Foreground start failed", e)
            logStage(
                "فشل تشغيل الخدمة الأمامية: " +
                    e.javaClass.simpleName
            )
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
            if (registered || registrationPending || unregistering) {
                try {
                    currentHid.unregisterApp()
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to unregister HID app", e)
                }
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
        const val CONNECTION_TIMEOUT_MS = 12000L
        const val UNREGISTER_TIMEOUT_MS = 5000L
    }
}
