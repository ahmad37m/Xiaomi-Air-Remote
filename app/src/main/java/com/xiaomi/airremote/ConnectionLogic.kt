package com.xiaomi.airremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.*

import android.text.Editable
import android.text.TextWatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Connection logic extracted verbatim from MainActivity: Bluetooth
 * and Wi-Fi stay independent, neither is forced to accompany the
 * other, and only a feature needing the missing one shows a notice.
 * Extension functions on MainActivity; behaviour is unchanged.
 */

internal fun MainActivity.currentDescriptor(): ByteArray =
    if (shahidMode) {
        HidDescriptors.keyboardConsumerDescriptor()
    } else {
        HidDescriptors.fullDescriptor()
    }

internal fun MainActivity.currentSubclass(): Byte =
    if (shahidMode) {
        BluetoothHidDevice.SUBCLASS1_KEYBOARD
    } else {
        BluetoothHidDevice.SUBCLASS1_COMBO
    }

/**
 * Single header status for the one connection. It names Bluetooth
 * explicitly whenever the HID link is up or missing, so the user
 * can always tell whether Bluetooth actually connected.
 */
/** The one connection status, identical in header and settings. */
internal fun MainActivity.connectionStatusText(): String =
    ConnectionStatus.text(
        bluetooth = hidConnected(),
        wifi = companionConnected || atvRemote.isPaired
    )

internal fun MainActivity.renderConnectionState() {
    if (!headerViewsInitialized()) return
    if (voiceTalking) return
    val anyConnected = hidConnected() ||
        companionConnected || atvRemote.isPaired
    // Two lines like the approved picture: state, then the TV
    // name when one is saved (never an invented model name).
    val tvName = getSharedPreferences(
        "xiaomi_air_remote", android.content.Context.MODE_PRIVATE
    ).getString("tv_name", null)?.takeIf { it.isNotBlank() }
    val stateLine = if (anyConnected) {
        "● " + ConnectionStatus.shortText(
            bluetooth = hidConnected(),
            wifi = companionConnected || atvRemote.isPaired
        ) + " ▾"
    } else {
        "● اتصال ▾"
    }
    status.text = if (tvName != null) "$stateLine\n$tvName" else stateLine
    status.setTextColor(
        when {
            (companionConnected || atvRemote.isPaired) &&
                hidConnected() -> greenColor
            companionConnected || atvRemote.isPaired ||
                hidConnected() -> accentColor
            else -> mutedColor
        }
    )
    // The header pill is the connection button: always visible,
    // one tap shows the two independent options (Bluetooth first,
    // then Wi-Fi), each with its state. Neither is forced.
    connectButton.visibility = View.VISIBLE
}

/** One clear notice naming only the connection a feature needs. */
internal fun MainActivity.needBluetooth() = show("اتصل بالبلوتوث")
internal fun MainActivity.needWifi() = show("اتصل بالوايفاي")
internal fun MainActivity.needEither() = show("اتصل بالبلوتوث أو الوايفاي")

internal fun MainActivity.loadWantedConnections() {
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    bluetoothWanted = prefs.getBoolean(
        "bluetooth_wanted",
        prefs.getString("saved_tv_address", null) != null
    )
    wifiWanted = prefs.getBoolean(
        "wifi_wanted",
        prefs.getString("wifi_host", null) != null ||
            prefs.getString("companion_token", null) != null
    )
}

internal fun MainActivity.setWanted(bluetooth: Boolean? = null, wifi: Boolean? = null) {
    val editor = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    ).edit()
    bluetooth?.let {
        bluetoothWanted = it
        editor.putBoolean("bluetooth_wanted", it)
    }
    wifi?.let {
        wifiWanted = it
        editor.putBoolean("wifi_wanted", it)
    }
    editor.apply()
}

internal fun MainActivity.ensureBothConnected() {
    if (userDisconnected) return
    val now = System.currentTimeMillis()
    if (now - lastMaintainAt < 10_000) return
    lastMaintainAt = now
    if (bluetoothWanted && !hidConnected()) {
        if (registered) showBondedDevices(autoOnly = true)
        else if (hasBluetoothPermissions()) registerHid()
    }
    // BLE scan waits for HID registration so it never competes
    // with it; it starts from the registration callback, or
    // after a final registration failure.
    if (bluetoothWanted && registered &&
        hasBluetoothPermissions()
    ) {
        BleCompanionClient.ensureConnected(this)
    }
    if (wifiWanted && !companionConnected) {
        discoverCompanionHost { ready ->
            if (ready) {
                companionConnected = true
                renderConnectionState()
            }
        }
    }
    if (wifiWanted && atvRemote.isPaired) {
        activityScope.launch(Dispatchers.IO) {
            runCatching { atvRemote.ensureConnected() }
            runOnUiThread { renderConnectionState() }
        }
    }
}

internal fun MainActivity.autoConnectOnOpen(retry: Boolean = true) {
    ensureBothConnected()
    lastAutoConnectAt = System.currentTimeMillis()
    if (!wifiWanted) return
    discoverCompanionHost {
        val target = companionTarget()
        if (target == null) {
            // Saved TV not answering: it may be asleep. Wake it
            // silently (rate-limited) and rediscover; no notice.
            wakeSavedTv(explicit = false)
            if (retry) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!companionConnected) {
                        autoConnectOnOpen(retry = false)
                    }
                }, 6_000)
            }
            return@discoverCompanionHost
        }
        activityScope.launch {
            val ok = runCatching {
                val response = withContext(Dispatchers.IO) {
                    CompanionClient.commandWithRetry(
                        target.first, target.second,
                        CompanionClient.buildCommand("ping"),
                        attempts = 1
                    )
                }
                if (CompanionClient.isOk(response)) {
                    rememberTvFromStatus(response)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            companionConnected = ok
            renderConnectionState()
            if (!ok) wakeSavedTv(explicit = false)
            if (!ok && retry) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!companionConnected) {
                        autoConnectOnOpen(retry = false)
                    }
                }, 6_000)
            }
        }
    }
}

/**
 * Pairing code read automatically from the TV screen through the
 * companion: the user never types a code or a port, like Google
 * Home. Blocking; call from IO. Null when no code appears in time.
 */
internal fun MainActivity.fetchPairingCodeFromCompanion(
    timeoutMs: Long = 60_000
): String? {
    val target = companionTarget() ?: return null
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        runCatching {
            val response = CompanionClient.command(
                target.first, target.second,
                CompanionClient.buildCommand("pairing_code")
            )
            CompanionClient.stringField(response, "code")
                ?.takeIf { it.matches(Regex("\\d{6}")) }
        }.getOrNull()?.let { return it }
        Thread.sleep(1_500)
    }
    return null
}

/** Assistant pairing behind the one connection: host is automatic. */
internal fun MainActivity.showAtvPairingDialog() {
    val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
    val host = atvRemote.pairedHost ?: prefs.getString("wifi_host", null)
    if (host.isNullOrBlank()) {
        themedBuilder()
            .setTitle("اتصال وايفاي")
            .setMessage(
                "مساعد Google الصوتي يحتاج الوايفاي؛ " +
                    "اتصل بالوايفاي دون إدخال أي بيانات يدوياً."
            )
            .setPositiveButton("اتصال وايفاي") { _, _ -> startWifiConnection() }
            .setNegativeButton("إلغاء", null)
            .show()
        return
    }
    themedBuilder()
        .setTitle("مساعد Google الصوتي")
        .setMessage(
            "سيتم الإقران تلقائياً دون إدخال أي رمز أو منفذ، " +
                "وسيُحفظ الإقران بعدها."
        )
        .setPositiveButton("بدء الإقران") { _, _ -> startAtvPairing(host) }
        .setNegativeButton("إلغاء", null)
        .show()
}

internal fun MainActivity.startAtvPairing(host: String) {
    show("جارٍ الإقران التلقائي بالشاشة…")
    activityScope.launch {
        try {
            withContext(Dispatchers.IO) {
                atvRemote.pair(host) {
                    // Read automatically from the TV screen through
                    // the companion; never typed by the user.
                    fetchPairingCodeFromCompanion()
                }
            }
            show(
                "تم إقران مساعد Google الصوتي — اضغط مطوّلاً على 🎙 وتحدث"
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ErrorLog.record(
                "الإقران",
                "تعذر إقران مساعد Google: " +
                    (error.message ?: "خطأ غير معروف")
            )
            show(
                "تعذر الإقران: " + (error.message ?: "خطأ غير معروف")
            )
        }
    }
}

internal fun MainActivity.showWifiSetupNeededDialog(reason: String) {
    themedBuilder()
        .setTitle("يلزم إعداد Wi-Fi بالشاشة")
        .setMessage(
            reason + "\n\nاتصل بالوايفاي من أيقونة الاتصال، " +
                "على نفس شبكة Wi-Fi."
        )
        .setPositiveButton("اتصال وايفاي") { _, _ -> startWifiConnection() }
        .setNegativeButton("إلغاء", null)
        .show()
}

/**
 * Send Files To TV model inside Mi Remote: the companion receiver
 * on the TV advertises itself on the local network
 * (_mi-remote._tcp) and always receives; the phone discovers it
 * automatically (even if the TV IP changed) and sends directly.
 * ADB is only the one-time setup that installs/pairs it -- never
 * needed per transfer.
 */
/**
 * Single-flight discovery: the heartbeat, auto-connect and
 * feature entry points all ask at once; they share one discovery
 * and every caller still gets its callback exactly once, instead
 * of stacked mDNS/subnet scans delaying each other.
 */
internal fun MainActivity.discoverCompanionHost(onDone: (Boolean) -> Unit) {
    synchronized(discoveryLock) {
        if (discoveryInFlight) {
            pendingDiscoveryCallbacks += onDone
            return
        }
        discoveryInFlight = true
    }
    discoverCompanionHostOnce { ready ->
        val waiting: List<(Boolean) -> Unit>
        synchronized(discoveryLock) {
            discoveryInFlight = false
            waiting = pendingDiscoveryCallbacks.toList()
            pendingDiscoveryCallbacks.clear()
        }
        onDone(ready)
        waiting.forEach { it(ready) }
    }
}

private fun MainActivity.discoverCompanionHostOnce(
    onDone: (Boolean) -> Unit
) {
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    // After «إبطال الاقتران» discovery must not silently
    // re-pair or re-save the address; only an explicit connect
    // (allowPairingAgain) lifts this.
    if (prefs.getBoolean("pairing_revoked", false)) {
        onDone(false)
        return
    }
    val hasToken = (prefs.getString("companion_token", null)
        ?.length ?: 0) >= 32
    activityScope.launch {
        val found = runCatching {
            TvDiscovery.discover(this@discoverCompanionHostOnce)
        }.getOrNull()
        if (found != null) {
            prefs.edit()
                .putString("companion_host", found.host)
                .putString("wifi_host", found.host)
                .apply()
            if (!hasToken && found.viaCompanion) {
                // Companion installed manually and open on the TV:
                // it pairs itself automatically, no ADB. A short
                // confirmation code is asked for only if the
                // companion explicitly requires the one shown on
                // the TV screen (see CompanionClient.autoPair).
                when (val result = withContext(Dispatchers.IO) {
                    CompanionClient.autoPair(found.host)
                }) {
                    is CompanionClient.AutoPairResult.Paired ->
                        prefs.edit()
                            .putString(
                                "companion_token", result.token
                            )
                            .apply()
                    CompanionClient.AutoPairResult.NeedsCode -> {
                        promptCompanionPairingCode(found.host) {
                            onDone(companionTarget() != null)
                        }
                        return@launch
                    }
                    CompanionClient.AutoPairResult.Failed -> Unit
                }
            }
        }
        onDone(companionTarget() != null)
    }
}

/**
 * Ask for the short confirmation code shown on the TV screen.
 * Shown only after the companion answered that a code is
 * required; a wrong code re-prompts, up to 3 entries total.
 * [onDone] runs exactly once with whether pairing succeeded.
 */
internal fun MainActivity.promptCompanionPairingCode(
    host: String,
    attempt: Int = 1,
    onDone: (Boolean) -> Unit
) {
    if (isFinishing || isDestroyed) {
        onDone(false); return
    }
    val input = EditText(this).styleGold().apply {
        hint = "رمز التأكيد"
        inputType = android.text.InputType.TYPE_CLASS_NUMBER
        gravity = Gravity.CENTER
        setSingleLine(true)
        filters = arrayOf(
            android.text.InputFilter.LengthFilter(8)
        )
    }
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(10), dp(20), dp(4))
        addView(input, LinearLayout.LayoutParams(-1, -2))
    }
    themedBuilder()
        .setTitle("رمز تأكيد الاقتران")
        .setMessage(
            if (attempt == 1)
                "أدخل رمز التأكيد الظاهر على شاشة التلفزيون " +
                    "لإتمام اقتران المرافق."
            else
                "الرمز غير صحيح. أدخل رمز التأكيد الظاهر " +
                    "على شاشة التلفزيون."
        )
        .setView(form)
        .setPositiveButton("تأكيد") { _, _ ->
            val code = input.text.toString().trim()
            if (code.isEmpty()) {
                onDone(false); return@setPositiveButton
            }
            activityScope.launch {
                when (val result = withContext(Dispatchers.IO) {
                    CompanionClient.autoPair(host, code)
                }) {
                    is CompanionClient.AutoPairResult.Paired -> {
                        getSharedPreferences(
                            "xiaomi_air_remote",
                            Context.MODE_PRIVATE
                        ).edit()
                            .putString(
                                "companion_token", result.token
                            )
                            .apply()
                        onDone(true)
                    }
                    CompanionClient.AutoPairResult.NeedsCode ->
                        if (attempt < 3) {
                            promptCompanionPairingCode(
                                host, attempt + 1, onDone
                            )
                        } else {
                            show("تعذر اقتران المرافق بالرمز المدخل")
                            onDone(false)
                        }
                    CompanionClient.AutoPairResult.Failed -> {
                        show("تعذر اقتران المرافق")
                        onDone(false)
                    }
                }
            }
        }
        .setNegativeButton("إلغاء") { _, _ -> onDone(false) }
        .setOnCancelListener { onDone(false) }
        .show()
}

internal fun MainActivity.requestBluetoothPermissions() {
    if (Build.VERSION.SDK_INT < 31) return

    val permissions = mutableListOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_SCAN
    )

    if (Build.VERSION.SDK_INT >= 33) {
        permissions.add(Manifest.permission.POST_NOTIFICATIONS)
    }

    val missing = permissions.filter {
        checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    if (missing.isNotEmpty()) {
        requestPermissions(missing.toTypedArray(), 100)
    }
}

internal fun MainActivity.registerHid(explicit: Boolean = false) {
    if (Build.VERSION.SDK_INT < 28) {
        show("يتطلب Android 9 أو أحدث")
        return
    }

    if (!hasBluetoothPermissions()) {
        requestBluetoothPermissions()
        show("اسمح بصلاحيات Bluetooth أولاً")
        return
    }

    try {
        val adapter = BluetoothAdapter.getDefaultAdapter()

        if (adapter == null) {
            show("Bluetooth غير متاح")
            return
        }

        if (!adapter.isEnabled) {
            startActivity(
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            )
            return
        }

        if (explicit) hidExplicitRequest = true
        hidConnecting = true
        renderConnectionState()

        val serviceIntent =
            Intent(this, BluetoothHidService::class.java)

        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        if (!serviceBound) {
            serviceBound = bindService(
                serviceIntent,
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        } else if (registered) {
            showBondedDevices(autoOnly = !hidConnectRequested)
        } else {
            // Service already bound but registration is stuck or
            // was auto-unregistered in background: ask again
            // instead of doing nothing.
            hidService?.startRegistration(
                currentDescriptor(), currentSubclass(), !shahidMode,
                explicit = explicit
            )
        }

    } catch (e: SecurityException) {
        show("تحقق من صلاحيات Bluetooth")
    } catch (e: Exception) {
        show("تعذر بدء Bluetooth: ${e.message}")
    }
}
@SuppressLint("MissingPermission") // checked below
internal fun MainActivity.showBondedDevices(autoOnly: Boolean = false) {
    if (!registered || deviceChooserShown || hidConnected()) return
    if (!hasBluetoothPermissions()) {
        requestBluetoothPermissions()
        return
    }

    try {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val devices = adapter?.bondedDevices?.toList() ?: emptyList()

        if (devices.isEmpty()) {
            hidConnecting = false
            renderConnectionState()
            if (autoOnly) return
            show("اقرن الهاتف بالتلفزيون أولاً من إعدادات Bluetooth")
            startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            )
            return
        }

        val prefs = getSharedPreferences(
            "xiaomi_air_remote",
            Context.MODE_PRIVATE
        )

        val savedAddress = prefs.getString("saved_tv_address", null)

        val savedDevice = devices.firstOrNull {
            it.address == savedAddress
        }

        val autoDevice = savedDevice ?: devices.singleOrNull()
            ?: devices.firstOrNull { device ->
                val name = deviceName(device).lowercase()
                "xiaomi" in name || "mi tv" in name ||
                    "mi box" in name || "android tv" in name
            }
        if (autoDevice != null) {
            val savedDevice = autoDevice
            host = savedDevice
            hidConnecting = true
            renderConnectionState()
            // No dialog is shown for the saved TV, so do not latch
            // the chooser flag: a later one-connection press must
            // be able to retry Bluetooth.
            deviceChooserShown = false
            hidService?.connect(savedDevice)
            return
        }

        if (autoOnly) {
            // No saved TV yet: register quietly on entry and only
            // show the picker when the user presses the one button.
            hidConnecting = false
            renderConnectionState()
            return
        }

        val names = devices.map { deviceName(it) }.toTypedArray()

        themedBuilder()
            .setTitle("اختر التلفزيون")
            .setItems(names) { _, which ->
                val selected = devices[which]
                host = selected

                prefs.edit()
                    .putString("saved_tv_address", selected.address)
                    .apply()

                hidConnecting = true
                renderConnectionState()
                hidService?.connect(selected)
            }
            .setNegativeButton("إلغاء") { _, _ ->
                deviceChooserShown = false
                hidConnecting = false
                renderConnectionState()
            }
            .setOnCancelListener {
                deviceChooserShown = false
                hidConnecting = false
                renderConnectionState()
            }
            .show()

        deviceChooserShown = true

    } catch (e: SecurityException) {
        show("لا توجد صلاحية لقراءة أجهزة Bluetooth")
    } catch (e: Exception) {
        show("تعذر عرض الأجهزة: ${e.message}")
    }
}

/**
 * Bluetooth device list, shown immediately when the user chooses
 * «اتصال بلوتوث»: bonded devices first, nearby devices appear as
 * discovery finds them. Picking one connects directly -- HID
 * registration runs in parallel and the picked device connects
 * as soon as it completes, instead of the list waiting behind
 * registration (which hid it entirely when registration failed).
 */
@SuppressLint("MissingPermission") // permissions checked inside
internal fun MainActivity.showBluetoothDeviceList() {
    if (deviceChooserShown || hidConnected()) return
    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        requestBluetoothPermissions()
        show("اسمح بصلاحيات Bluetooth أولاً")
        return
    }
    val adapter = BluetoothAdapter.getDefaultAdapter()
    if (adapter == null || !adapter.isEnabled) {
        show("تحقق من تشغيل Bluetooth")
        if (adapter != null) {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
        return
    }

    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    val savedAddress = prefs.getString("saved_tv_address", null)
    val devices = linkedMapOf<String, BluetoothDevice>()
    runCatching { adapter.bondedDevices }.getOrNull()
        ?.forEach { devices[it.address] = it }

    val statusText = makeText(
        if (devices.isEmpty()) "جارٍ البحث عن أجهزة قريبة…"
        else "اختر الجهاز للاتصال مباشرة",
        13f, mutedColor
    )
    val listLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    val scroll = ScrollView(this).apply {
        addView(listLayout)
        layoutParams = LinearLayout.LayoutParams(-1, dp(420))
    }
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(12), dp(20), dp(4))
        addView(statusText, LinearLayout.LayoutParams(-1, dp(36)))
        addView(scroll)
    }

    lateinit var dialog: AlertDialog
    fun refreshList() {
        listLayout.removeAllViews()
        val sorted = devices.values.sortedWith(
            compareByDescending<BluetoothDevice> {
                it.address == savedAddress
            }.thenByDescending {
                it.bondState == BluetoothDevice.BOND_BONDED
            }.thenBy { deviceName(it).lowercase() }
        )
        for (device in sorted) {
            val kind = when {
                device.address == savedAddress -> "الشاشة المحفوظة"
                device.bondState == BluetoothDevice.BOND_BONDED ->
                    "مقترن"
                else -> "قريب"
            }
            val button = makeButton("${deviceName(device)} • $kind") {
                dialog.dismiss()
                selectBluetoothDevice(device)
            }
            listLayout.addView(
                button,
                LinearLayout.LayoutParams(-1, dp(56)).apply {
                    bottomMargin = dp(8)
                }
            )
        }
        if (sorted.isNotEmpty()) {
            statusText.text = "اختر الجهاز للاتصال مباشرة"
        }
    }

    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE,
                            BluetoothDevice::class.java
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE
                        )
                    } ?: return
                    if (devices.putIfAbsent(
                            device.address, device
                        ) == null
                    ) refreshList()
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    if (devices.isEmpty()) {
                        statusText.text =
                            "لم تظهر أجهزة؛ تأكد أن الشاشة قريبة " +
                                "ووضع الإقران مفتوح فيها"
                    }
                }
            }
        }
    }
    bluetoothListReceiver = receiver
    val filter = IntentFilter().apply {
        addAction(BluetoothDevice.ACTION_FOUND)
        addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
    }
    if (Build.VERSION.SDK_INT >= 33) {
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        registerReceiver(receiver, filter)
    }

    dialog = themedBuilder()
        .setTitle("أجهزة البلوتوث")
        .setView(form)
        .setNegativeButton("إلغاء") { _, _ ->
            hidConnecting = false
            renderConnectionState()
        }
        .setOnDismissListener {
            deviceChooserShown = false
            runCatching { adapter.cancelDiscovery() }
            if (bluetoothListReceiver === receiver) {
                bluetoothListReceiver = null
                runCatching { unregisterReceiver(receiver) }
            }
        }
        .show()
    deviceChooserShown = true
    refreshList()
    // Classic discovery competes with HID registration on the
    // stack; bonded devices are already listed, so nearby
    // search waits until registration has completed.
    val searching = registered
    ErrorLog.record(
        "بلوتوث",
        "عُرضت قائمة الأجهزة: ${devices.size} مقترن" +
            if (searching) {
                "، والبحث عن القريبة جارٍ"
            } else {
                "، والبحث عن القريبة مؤجل حتى اكتمال التسجيل"
            }
    )
    if (!searching) {
        runCatching { adapter.cancelDiscovery() }
    } else if (checkSelfPermission(
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED
    ) {
        runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        }
    } else {
        requestBluetoothPermissions()
    }
}

/** Picked from the list: bond if needed, then connect directly. */
@SuppressLint("MissingPermission") // checked in the list
internal fun MainActivity.selectBluetoothDevice(device: BluetoothDevice) {
    allowPairingAgain()
    setWanted(bluetooth = true)
    explicitBluetoothAttempt = true
    hidConnectRequested = true
    pendingBluetoothDevice = device
    host = device
    getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        .edit().putString("saved_tv_address", device.address).apply()
    hidConnecting = true
    renderConnectionState()
    ErrorLog.record(
        "بلوتوث", "اختار المستخدم الجهاز: ${deviceName(device)}"
    )
    show("جارٍ الاتصال بـ ${deviceName(device)}")
    if (device.bondState != BluetoothDevice.BOND_BONDED) {
        val bondReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val changed = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java
                    )
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE
                    )
                }
                if (changed?.address != device.address) return
                when (device.bondState) {
                    BluetoothDevice.BOND_BONDED -> {
                        runCatching { unregisterReceiver(this) }
                        ErrorLog.record(
                            "بلوتوث", "اكتمل إقران الجهاز المختار"
                        )
                        if (registered) hidService?.connect(device)
                    }
                    BluetoothDevice.BOND_NONE -> {
                        runCatching { unregisterReceiver(this) }
                        ErrorLog.record(
                            "بلوتوث", "فشل إقران الجهاز المختار"
                        )
                        show("تعذر إقران الجهاز؛ أعد المحاولة")
                        hidConnecting = false
                        renderConnectionState()
                    }
                }
            }
        }
        val bondFilter =
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(
                bondReceiver, bondFilter, Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(bondReceiver, bondFilter)
        }
        runCatching { device.createBond() }
            .onFailure {
                ErrorLog.record(
                    "بلوتوث",
                    "تعذر بدء الإقران: ${it.javaClass.simpleName}"
                )
            }
    }
    if (registered) {
        hidService?.connect(device)
    } else {
        registerHid(explicit = true)
    }
}

/**
 * Internal first-install route only, never a user-facing
 * connection: a previously saved setup pairing may install the
 * companion once from the settings button. Daily features and
 * the connection flow never use or request it.
 */
internal fun MainActivity.savedSetupHost(): String? {
    val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
    val host = prefs.getString("wifi_host", null)
    return if (prefs.getBoolean("wifi_adb_paired", false) &&
        !host.isNullOrBlank()
    ) host else null
}

internal fun MainActivity.companionTarget(): Pair<String, String>? {
    val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
    val host = prefs.getString("companion_host", null)
    val token = prefs.getString("companion_token", null)
    return if (!host.isNullOrBlank() && (token?.length ?: 0) >= 32)
        host to token!! else null
}

/**
 * Arabic/scroll/click inside apps need the companion on the TV.
 * Instead of a vague failure, detect its real state over ADB and
 * offer one-tap install from this phone (the companion APK is
 * embedded in Mi Remote) plus step-by-step activation guidance.
 */
internal fun MainActivity.showCompanionNeededOnce(feature: String) {
    if (companionTarget() != null) {
        ensureCompanionReady(silent = true)
        return
    }
    if (!companionNeededShown.add(feature)) return
    themedBuilder()
        .setTitle("إعداد لمرة واحدة")
        .setMessage(
            "$feature يحتاج المرافق على الشاشة. ثبّته مرة " +
                "واحدة من الإعدادات، وبعدها يتصل تلقائياً عبر " +
                "الوايفاي مع البلوتوث."
        )
        .setPositiveButton("اتصال وايفاي") { _, _ -> startWifiConnection() }
        .setNegativeButton("لاحقاً", null)
        .show()
}

internal fun MainActivity.showCompanionSetupDialog(feature: String? = null) {
    val title = if (feature != null) {
        "$feature يحتاج التطبيق المرافق على الشاشة"
    } else {
        "التطبيق المرافق على الشاشة"
    }
    val status = makeText(
        "جارٍ فحص حالة المرافق على الشاشة…", 14f, whiteColor, false
    ).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }
    var installing = false
    lateinit var installButton: TextView
    lateinit var secondaryButton: TextView
    lateinit var dialog: AlertDialog
    fun setInstalling(active: Boolean) {
        installing = active
        installButton.isEnabled = !active
        installButton.alpha = if (active) 0.55f else 1f
        installButton.text = if (active) {
            "⏳  جارٍ إرسال المرافق إلى الشاشة…"
        } else {
            "⬇  تثبيت/تحديث المساعد على الشاشة"
        }
    }
    installButton = makeButton("⬇  تثبيت/تحديث المساعد على الشاشة") {
        if (installing) return@makeButton
        setInstalling(true)
        status.text = "جارٍ إرسال المرافق من جوالك إلى الشاشة " +
            "عبر الوايفاي… لا تغلق التطبيق."
        installCompanionFromPhone(
            onSuccess = {
                setInstalling(false)
                status.text = "أُرسل المرافق إلى الشاشة ✅ أكّد " +
                    "التثبيت على الشاشة إن ظهر، ثم فعّل إمكانية " +
                    "الوصول مرة واحدة إن لم تكن مفعّلة."
                secondaryButton.text = "فتح المرافق على الشاشة"
                secondaryButton.visibility = View.VISIBLE
                secondaryButton.setOnClickListener { openCompanionOnTv() }
            },
            onError = { message ->
                setInstalling(false)
                status.text = "تعذر تثبيت/تحديث المرافق: $message\n\n" +
                    "تأكد أن الجوال والشاشة على نفس الوايفاي " +
                    "وأن الوايفاي متصل، ثم أعد المحاولة. " +
                    "للتثبيت الأول فقط يمكن مشاركة ملف المرافق " +
                    "بالزر بالأسفل."
                secondaryButton.text = "مشاركة ملف المرافق للتثبيت الأول"
                secondaryButton.visibility = View.VISIBLE
                secondaryButton.setOnClickListener { shareCompanionApk() }
            }
        )
    }.apply {
        background = shape(accentColor, 18, Color.rgb(240, 214, 130))
        setTextColor(Color.rgb(24, 20, 8))
        textSize = 16f
    }
    secondaryButton = makeButton("فتح المرافق على الشاشة") {
        openCompanionOnTv()
    }.apply {
        background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        setTextColor(accentColor)
        visibility = View.GONE
    }
    val closeButton = makeButton("إغلاق") { dialog.dismiss() }.apply {
        background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        setTextColor(whiteColor)
    }
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(12))
        addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(14)
        })
        addView(installButton, LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(10)
        })
        addView(secondaryButton, LinearLayout.LayoutParams(-1, dp(46)).apply {
            bottomMargin = dp(10)
        })
        addView(closeButton, LinearLayout.LayoutParams(-1, dp(46)))
    }
    dialog = themedBuilder()
        .setTitle(title)
        .setView(form)
        .setCancelable(true)
        .create()
    dialog.show()
    if (companionTarget() == null) {
        status.text = "المرافق غير متصل بعد. اتصل بالوايفاي، " +
            "وإن كان المرافق مثبّتاً افتحه على " +
            "الشاشة مرة واحدة ليقترن تلقائياً. اضغط الزر الذهبي " +
            "للتثبيت/التحديث من جوالك."
        secondaryButton.text = "مشاركة ملف المرافق للتثبيت الأول"
        secondaryButton.visibility = View.VISIBLE
        secondaryButton.setOnClickListener { shareCompanionApk() }
        return
    }
    companionCommand(CompanionClient.buildCommand("ping")) { ok, resp ->
        if (installing) return@companionCommand
        status.text = when {
            ok && CompanionClient.accessibilityOf(resp) ->
                "المرافق متصل عبر الوايفاي وإمكانية الوصول مفعّلة ✅ " +
                    "التحديث يتم من المرافق نفسه عبر الوايفاي."
            ok -> companionActivationSteps()
            else -> "المرافق غير متصل؛ اتصل بالوايفاي."
        }
        if (ok) {
            installButton.text = "⬇  تحديث المرافق عبر الوايفاي"
            secondaryButton.visibility = View.VISIBLE
        }
    }
}

/** First install only: share the embedded companion APK file. */
internal fun MainActivity.shareCompanionApk() {
    activityScope.launch {
        try {
            val apkFile = verifiedCompanionApkFile()
            val uri = withContext(Dispatchers.IO) {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val values = android.content.ContentValues().apply {
                        put(
                            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                            "Mi Remote Companion.apk"
                        )
                        put(
                            android.provider.MediaStore.MediaColumns.MIME_TYPE,
                            "application/vnd.android.package-archive"
                        )
                        put(
                            android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS
                        )
                    }
                    val inserted = contentResolver.insert(
                        android.provider.MediaStore.Downloads
                            .getContentUri(
                                android.provider.MediaStore
                                    .VOLUME_EXTERNAL_PRIMARY
                            ),
                        values
                    )
                    if (inserted != null) {
                        contentResolver.openOutputStream(inserted)
                            ?.use { out ->
                                java.io.FileInputStream(apkFile)
                                    .use { it.copyTo(out) }
                            }
                    }
                    inserted
                } else null
            }
            apkFile.delete()
            if (uri == null) {
                show("تعذر تجهيز ملف المرافق للمشاركة")
                return@launch
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(
                Intent.createChooser(intent, "إرسال المرافق إلى الشاشة")
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            show("تعذر مشاركة ملف المرافق: ${error.message}")
        }
    }
}

internal fun MainActivity.companionActivationSteps(): String =
    "المرافق مثبّت لكن خدمة إمكانية الوصول غير مفعّلة. فعّلها مرة واحدة:\n" +
        "1) على الشاشة افتح تطبيق Mi Remote Companion.\n" +
        "2) اضغط زر «تفعيل إمكانية الوصول».\n" +
        "3) في شاشة النظام فعّل «Mi Remote Companion» وأكّد.\n" +
        "4) إن ظهرت «إعدادات مقيدة»: الإعدادات ← التطبيقات ← " +
        "Mi Remote Companion ← السماح بالإعدادات المقيدة، ثم كرر.\n" +
        "5) ارجع للمرافق وتأكد أن الحالة «مفعّلة ✅». لا تُدخل " +
        "أي عنوان أو رمز يدوياً؛ يُضبطان تلقائياً."

internal fun MainActivity.openCompanionOnTv() {
    companionCommand(
        CompanionClient.buildCommand(
            "launch", pkg = TvAppsManager.COMPANION_PACKAGE
        )
    ) { ok, msg ->
        show(
            if (ok) "فُتح المرافق على الشاشة"
            else "تعذر فتح المرافق: $msg"
        )
    }
}

/** Saves companion host+token fetched over ADB; no manual copying. */
internal suspend fun MainActivity.autoConfigureCompanion(host: String): Boolean {
    repeat(3) {
        val token = runCatching {
            TvAppsManager(this).companionToken(host)
        }.getOrNull()
        if (!token.isNullOrBlank()) {
            getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
                .edit()
                .putString("companion_host", host)
                .putString("companion_token", token)
                .apply()
            return true
        }
        delay(800)
    }
    return false
}

/**
 * Copies the embedded companion APK to a temp file and verifies
 * it *before anything is sent to the TV*: SHA-256 of the file,
 * the expected package name, and the signing certificate(s) via
 * GET_SIGNING_CERTIFICATES. The signature must match this app's
 * own signing certificate or the fingerprint pinned on first
 * verified install; a different signature is rejected outright.
 * The APK hash itself legitimately changes on every update, so
 * it is recorded (not pinned) once the signature passes.
 * Throws IllegalStateException with a clear Arabic message.
 */
internal suspend fun MainActivity.verifiedCompanionApkFile(): File =
    withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "companion_verify")
            .apply { mkdirs() }
        val file = File(dir, "companion.apk")
        fun reject(message: String): Nothing {
            file.delete()
            throw IllegalStateException(message)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        assets.open("companion.apk").use { input ->
            FileOutputStream(file).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
                output.fd.sync()
            }
        }
        if (file.length() <= 0L) {
            reject(
                "رُفض تثبيت المرافق: ملف المرافق المضمّن فارغ أو " +
                    "تالف، ولم يُرسل أي شيء إلى الشاشة."
            )
        }
        val apkSha256 = digest.digest()
            .joinToString("") { "%02x".format(it) }
        val archive = packageManager.getPackageArchiveInfo(
            file.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: reject(
            "رُفض تثبيت المرافق: تعذر قراءة ملف المرافق أو " +
                "التحقق من توقيعه، ولم يُرسل أي شيء إلى الشاشة."
        )
        if (archive.packageName !=
            TvAppsManager.COMPANION_PACKAGE
        ) {
            reject(
                "رُفض تثبيت المرافق: الملف المضمّن ليس تطبيق " +
                    "المرافق المتوقع، ولم يُرسل أي شيء إلى الشاشة."
            )
        }
        val companionCerts =
            signingFingerprints(archive.signingInfo)
        if (companionCerts.isEmpty()) {
            reject(
                "رُفض تثبيت المرافق: ملف المرافق بلا توقيع " +
                    "قابل للتحقق، ولم يُرسل أي شيء إلى الشاشة."
            )
        }
        val currentCerts = runCatching {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            ).signingInfo
        }.getOrNull()?.let { signingFingerprints(it) }
            ?: emptySet()
        val prefs = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val pinned = prefs.getString(
            "companion_signing_sha256", null
        )?.split(",")?.map { it.trim() }
            ?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val trusted = when {
            // Same signer as this app: always trusted, and the
            // pin follows it (covers a deliberate key change
            // shipped together with a new app build).
            companionCerts.intersect(currentCerts)
                .isNotEmpty() -> true
            // A fingerprint was pinned before: exact match only.
            pinned.isNotEmpty() -> companionCerts == pinned
            // First verified install: pin this fingerprint.
            else -> true
        }
        if (!trusted) {
            reject(
                "رُفض تثبيت المرافق: توقيع ملف المرافق مختلف " +
                    "عن التوقيع الموثوق لهذا التطبيق، ولم يُرسل " +
                    "أي شيء إلى الشاشة. حدّث التطبيق من مصدره " +
                    "الأصلي ثم أعد المحاولة."
            )
        }
        prefs.edit()
            .putString(
                "companion_signing_sha256",
                companionCerts.sorted().joinToString(",")
            )
            .putString("companion_apk_sha256", apkSha256)
            .apply()
        file
    }

/** SHA-256 fingerprints of every signer in [info]. */
internal fun MainActivity.signingFingerprints(
    info: android.content.pm.SigningInfo?
): Set<String> {
    if (info == null) return emptySet()
    val signers = info.apkContentsSigners?.toList()
        .orEmpty()
        .ifEmpty { info.signingCertificateHistory?.toList().orEmpty() }
    return signers.map { cert ->
        MessageDigest.getInstance("SHA-256")
            .digest(cert.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.toSet()
}

/**
 * One-tap companion install/update from this phone. Update: the
 * installed companion receives the verified APK over Wi-Fi and
 * installs itself. First install: a previously saved setup
 * pairing is used internally once, never shown as a connection;
 * otherwise the caller offers sharing the APK file.
 */
internal fun MainActivity.installCompanionFromPhone(
    onSuccess: (() -> Unit)? = null,
    onError: ((String) -> Unit)? = null
) {
    allowPairingAgain()
    if (onSuccess == null) show("جارٍ البحث عن المرافق على الشبكة…")
    // Discovery FIRST. This used to check only the saved
    // host/token and the old ADB setup host, so with the
    // companion running on the TV but no saved token it
    // reported «لم يُعثر على المرافق» without ever looking.
    discoverCompanionHost { ready ->
        ErrorLog.record(
            "اكتشاف المرافق",
            "اكتمل الاكتشاف قبل التثبيت/التحديث: " +
                "جاهز=$ready، هدف محفوظ=${companionTarget() != null}، " +
                "مضيف إعداد محفوظ=${savedSetupHost() != null}"
        )
        installCompanionAfterDiscovery(onSuccess, onError)
    }
}

internal fun MainActivity.installCompanionAfterDiscovery(
    onSuccess: (() -> Unit)? = null,
    onError: ((String) -> Unit)? = null
) {
    if (onSuccess == null) show("جارٍ إرسال المرافق إلى الشاشة…")
    activityScope.launch {
        try {
            val apkFile = verifiedCompanionApkFile()
            try {
                val target = companionTarget()
                if (target != null) {
                    val response = withContext(Dispatchers.IO) {
                        CompanionClient.uploadCompanionUpdate(
                            target.first, target.second, apkFile
                        )
                    }
                    if (!CompanionClient.isOk(response)) {
                        throw IllegalStateException(
                            CompanionClient.errorOf(response)
                                ?: "رفض المرافق التحديث"
                        )
                    }
                } else {
                    val host = savedSetupHost()
                        ?: run {
                            val prefs = getSharedPreferences(
                                "xiaomi_air_remote",
                                Context.MODE_PRIVATE
                            )
                            ErrorLog.record(
                                "اكتشاف المرافق",
                                "لم يُعثر على المرافق بعد الاكتشاف: " +
                                    "عنوان مرافق محفوظ=" +
                                    "${!prefs.getString("companion_host", null).isNullOrBlank()}، " +
                                    "رمز محفوظ=" +
                                    "${(prefs.getString("companion_token", null)?.length ?: 0) >= 32}، " +
                                    "عنوان وايفاي محفوظ=" +
                                    "${!prefs.getString("wifi_host", null).isNullOrBlank()}، " +
                                    "إقران إعداد سابق=" +
                                    "${prefs.getBoolean("wifi_adb_paired", false)}"
                            )
                            throw IllegalStateException(
                                "لم يُعثر على المرافق على الشاشة بعد"
                            )
                        }
                    TvAppsManager(this@installCompanionAfterDiscovery).installCompanion(
                        host, FileInputStream(apkFile)
                    )
                    autoConfigureCompanion(host)
                }
            } finally {
                apkFile.delete()
            }
            if (onSuccess != null) {
                onSuccess()
            } else {
                themedBuilder()
                    .setTitle("أُرسل المرافق إلى الشاشة ✅")
                    .setMessage(
                        "أكّد التثبيت على الشاشة إن ظهر، ثم فعّل " +
                            "إمكانية الوصول مرة واحدة إن لم تكن مفعّلة."
                    )
                    .setPositiveButton("فتح المرافق على الشاشة") { _, _ ->
                        openCompanionOnTv()
                    }
                    .setNegativeButton("لاحقاً", null)
                    .show()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = error.message ?: "خطأ غير معروف"
            if (onError != null) {
                onError(message)
            } else {
                themedBuilder()
                    .setTitle("تعذر تثبيت/تحديث المرافق")
                    .setMessage(
                        message +
                            "\n\nتأكد أن الجوال والشاشة على نفس " +
                            "الوايفاي وأن الوايفاي متصل."
                    )
                    .setPositiveButton("إعادة المحاولة") { _, _ ->
                        installCompanionFromPhone()
                    }
                    .setNegativeButton("إغلاق", null)
                    .show()
            }
        }
    }
}

/** Sends a companion command; onResult(ok, responseOrError). */
internal fun MainActivity.companionCommand(
    body: String,
    onResult: (Boolean, String) -> Unit
) {
    activityScope.launch {
        val (ok, message) = companionCommandSuspend(body)
        onResult(ok, message)
    }
}

/**
 * Wi-Fi step of the two connections: companion discovery first;
 * if the basic Wi-Fi remote is not paired yet, pair it with the
 * code shown on the TV. Nothing else is requested.
 */
internal fun MainActivity.showWifiPairingDialog() {
    if (atvRemote.isPaired || companionConnected) {
        wifiStatus = "Wi-Fi متصل"
        renderConnectionState()
        discoverCompanionHost { }
        return
    }
    themedBuilder()
        .setTitle("اتصال وايفاي")
        .setMessage(
            "سيظهر رمز على الشاشة تدخله مرة واحدة، وبعدها " +
                "يتصل الوايفاي تلقائياً مع البلوتوث. اتصالان فقط."
        )
        .setPositiveButton("إقران ريموت Wi-Fi") { _, _ ->
            startBasicWifiPairing()
        }
        .setNegativeButton("إلغاء", null)
        .show()
}

/**
 * Basic Wi-Fi remote pairing with no companion and no Wireless
 * Debugging: discover the TV, the TV shows a code, the user types
 * that one code, and buttons/volume/assistant work over Wi-Fi.
 * The companion pairs itself automatically once installed.
 */
internal fun MainActivity.startBasicWifiPairing() {
    show("جارٍ اكتشاف الشاشة على الشبكة…")
    activityScope.launch {
        val found = runCatching {
            TvDiscovery.discover(this@startBasicWifiPairing)
        }.getOrNull()
        if (found == null) {
            themedBuilder()
                .setTitle("تعذر العثور على الشاشة")
                .setMessage(
                    "تأكد أن الجوال والتلفزيون على Wi-Fi نفسها " +
                        "وأن الشاشة تعمل، ثم أعد المحاولة."
                )
                .setPositiveButton("إعادة المحاولة") { _, _ ->
                    startBasicWifiPairing()
                }
                .setNegativeButton("إغلاق", null)
                .show()
            return@launch
        }
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().putString("wifi_host", found.host).apply()
        val input = android.widget.EditText(this@startBasicWifiPairing).apply {
            hint = "الرمز الظاهر على الشاشة"
            gravity = Gravity.CENTER
            textSize = 22f
            setTextColor(Color.WHITE)
            setHintTextColor(mutedColor)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        // Start pairing first so the TV shows its code, then ask.
        var enteredCode: String? = null
        val codeLatch = java.util.concurrent.CountDownLatch(1)
        val dialog = themedBuilder()
            .setTitle("إقران ريموت Wi-Fi")
            .setMessage(
                "سيظهر رمز على شاشة التلفزيون، أدخله هنا. " +
                    "مرة واحدة فقط، وبعدها يعمل الريموت تلقائياً."
            )
            .setView(input)
            .setPositiveButton("إقران") { _, _ ->
                enteredCode = input.text.toString().trim()
                codeLatch.countDown()
            }
            .setNegativeButton("إلغاء") { _, _ ->
                codeLatch.countDown()
            }
            .setOnCancelListener { codeLatch.countDown() }
            .create()
        dialog.show()
        withContext(Dispatchers.IO) {
            runCatching {
                atvRemote.pair(found.host) {
                    codeLatch.await(120, java.util.concurrent.TimeUnit.SECONDS)
                    enteredCode?.takeIf { it.isNotBlank() }
                }
            }.onSuccess {
                runOnUiThread {
                    wifiStatus = "Wi-Fi متصل"
                    renderConnectionState()
                    show("تم إقران ريموت Wi-Fi ✅ الأزرار والصوت تعمل الآن")
                    discoverCompanionHost { }
                }
            }.onFailure { error ->
                runOnUiThread {
                    themedBuilder()
                        .setTitle("تعذر إقران ريموت Wi-Fi")
                        .setMessage(
                            "تأكد من الرمز الظاهر على الشاشة وأن " +
                                "الجوال والتلفزيون على Wi-Fi نفسها، " +
                                "ثم أعد المحاولة."
                        )
                        .setPositiveButton("إعادة المحاولة") { _, _ ->
                            startBasicWifiPairing()
                        }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }
            }
        }
    }
}

/**
 * Bluetooth alone: connecting it never starts Wi-Fi, and
 * connecting Wi-Fi never starts Bluetooth. Each works on its
 * own; a feature that needs a missing connection shows one
 * notice naming only that connection.
 */
internal fun MainActivity.startBluetoothOnly(showDeviceList: Boolean = false) {
    allowPairingAgain()
    setWanted(bluetooth = true)
    explicitBluetoothAttempt = true
    hidConnectRequested = true
    if (hidConnected()) {
        renderConnectionState()
        return
    }
    hidConnecting = true
    if (showDeviceList) {
        // the user's original flow: the Bluetooth device list
        // appears immediately, he picks the device, and it
        // connects directly. Registration runs in parallel;
        // the picked device connects the moment it completes.
        showBluetoothDeviceList()
        if (!registered) registerHid(explicit = true)
    } else if (registered) {
        deviceChooserShown = false
        showBondedDevices()
    } else {
        registerHid(explicit = true)
    }
    renderConnectionState()
}

/** Wi-Fi alone; Bluetooth is never required or started. */
internal fun MainActivity.startWifiConnection() {
    allowPairingAgain()
    setWanted(wifi = true)
    discoverCompanionHost { ready ->
        if (ready) {
            companionConnected = true
            wifiStatus = "Wi-Fi متصل"
            renderConnectionState()
        } else if (atvRemote.isPaired) {
            wifiStatus = "Wi-Fi متصل"
            renderConnectionState()
        } else {
            showWifiPairingDialog()
        }
    }
}

/**
 * Connect icon: two independent options, each showing its own
 * state. Choosing one never starts or requires the other.
 */
internal fun MainActivity.showConnectionOptions() {
    val bluetoothState = when {
        hidConnected() -> "متصل"
        registered -> "جاهز للإقران"
        hidConnecting -> "جارٍ التسجيل…"
        else -> "غير متصل"
    }
    val wifiState =
        if (companionConnected || atvRemote.isPaired) "متصل"
        else "غير متصل"
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(12), dp(20), dp(4))
    }
    lateinit var dialog: AlertDialog
    form.addView(
        makeText(savedDeviceSummary(), 12.5f, mutedColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(10)
        }
    )
    val bluetoothButton = makeButton(
        "اتصال بلوتوث — $bluetoothState"
    ) {
        dialog.dismiss()
        startBluetoothOnly(showDeviceList = true)
    }
    form.addView(
        bluetoothButton,
        LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(10)
        }
    )
    val wifiButton = makeButton("اتصال وايفاي — $wifiState") {
        dialog.dismiss()
        // Independent: Wi-Fi connects even if Bluetooth failed.
        startWifiConnection()
    }
    form.addView(
        wifiButton,
        LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(10)
        }
    )
    val wakeButton = makeButton("إيقاظ الشاشة") {
        dialog.dismiss()
        wakeSavedTv(explicit = true)
    }
    form.addView(wakeButton, LinearLayout.LayoutParams(-1, dp(56)))
    dialog = themedBuilder()
        .setTitle("الاتصال")
        .setView(form)
        .setNegativeButton("إغلاق", null)
        .show()
}

/** Verify the companion hub over Wi-Fi/Bluetooth; ping only. */
internal fun MainActivity.ensureCompanionReady(silent: Boolean = false) {
    if (getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        ).getBoolean("pairing_revoked", false)
    ) return
    if (companionTarget() == null) {
        discoverCompanionHost { ready ->
            if (ready) ensureCompanionReady(silent)
        }
        return
    }
    companionCommand(CompanionClient.buildCommand("ping")) { ok, resp ->
        companionConnected = ok
        linkStateText = if (ok) "المرافق: متصل" else "المرافق: غير متصل"
        renderConnectionState()
        if (ok) {
            refreshTvVolume()
            if (!silent && !CompanionClient.accessibilityOf(resp)) {
                themedBuilder()
                    .setTitle("خطوة واحدة على الشاشة")
                    .setMessage(companionActivationSteps())
                    .setPositiveButton("فتح المرافق على الشاشة") { _, _ ->
                        openCompanionOnTv()
                    }
                    .setNegativeButton("لاحقاً", null)
                    .show()
            }
        } else if (!silent) {
            themedBuilder()
                .setTitle("تعذر ربط المرافق")
                .setMessage(
                    "تأكد أن الجوال والشاشة على نفس الوايفاي وأن " +
                        "الوايفاي متصل، ثم أعد المحاولة."
                )
                .setPositiveButton("إعادة المحاولة") { _, _ ->
                    ensureCompanionReady()
                }
                .setNegativeButton("إغلاق", null)
                .show()
        }
    }
}

internal fun MainActivity.handleConnectionButton() {
    showConnectionOptions()
}
