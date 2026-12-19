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

class MainActivity : Activity() {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var hidService: BluetoothHidService? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private var serviceBound = false
    private var deviceChooserShown = false
    // One-connection state: Bluetooth HID and the companion hub are
    // tracked separately but rendered as a single header status, so a
    // companion success can never mask a missing Bluetooth link (the
    // regression Ahmad reported as "Bluetooth was cancelled").
    private var companionConnected = false
    // Wi-Fi queued behind Bluetooth: connect the first, then the second.
    private var wifiQueuedAfterBluetooth = false
    private var hidConnecting = false
    private var hidConnectRequested = false
    private var userDisconnected = false
    // Device Ahmad picked from the Bluetooth list; connected as soon
    // as HID registration completes (list shows immediately, it does
    // not wait for registration like the old chooser did).
    private var pendingBluetoothDevice: BluetoothDevice? = null
    private var bluetoothListReceiver: BroadcastReceiver? = null

    private var airMouseEnabled = false

    private var controlMode = ControlMode.TOUCH
    private var wifiStatus: String? = null

    private val atvRemote by lazy { AtvRemoteClient(this) }
    @Volatile private var voiceTalking = false
    private var assistantButtonRef: TextView? = null
    private var shahidMode = false
    private var switchingHidMode = false

    private lateinit var sensorManager: SensorManager

    private lateinit var status: TextView
    private lateinit var connectButton: TextView
    private lateinit var modeTouchButton: TextView
    private lateinit var modeNavButton: TextView
    private lateinit var modeAirButton: TextView
    private lateinit var airControlsRow: LinearLayout
    private var mouseButtonsHeld = 0
    // Estimated cursor position (fraction of screen), tracked from
    // relative HID movement and reset by calibration, so the companion
    // can tap where the cursor is inside apps that ignore mouse clicks.
    private val cursorTracker = CursorTracker()
    private var clickGuidanceShown = false

    private lateinit var controlArea: FrameLayout
    private lateinit var touchPad: TextView
    private lateinit var touchControlLayout: LinearLayout
    private lateinit var verticalScrollStrip: View
    private lateinit var horizontalScrollStrip: View

    private var verticalScrollLastY = 0f
    private var horizontalScrollLastX = 0f
    private var verticalScrollRemainder = 0f
    private var horizontalScrollRemainder = 0f

    private lateinit var shortcutStrip: LinearLayout
    private val shortcutPackages = mutableListOf<String>()
    private val availableTvApps = mutableListOf<TvAppEntry>()
    private data class TvAppEntry(val packageName: String, val label: String, val iconFile: File)

    private lateinit var navPad: FrameLayout
    private lateinit var volumeLabel: TextView
    private var linkStateText: String = "المرافق: غير مضبوط بعد"
    @Volatile private var linkFailures = 0
    @Volatile private var lastSystemState: String = "لم تُقرأ حالة الشاشة بعد"
    @Volatile private var updateNoticeShownFor: String? = null
    private var volumeDialogBar: SeekBar? = null
    private var predictedVolumeIndex: Int? = null
    private val volumeBubbleHandler = Handler(Looper.getMainLooper())
    private var tvVolume: AdbCommands.VolumeLevel? = null

    // Fixed at Ahmad's request: sensitivity is always 1000.
    private val airSensitivity = 1000f

        private val airMouse by lazy {
        AirMouse(sensorManager) { dx, dy ->
            sendMouse(dx, dy, mouseButtonsHeld, 0)
        }.also {
            it.pixelsPerRadian = airSensitivity
        }
    }

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private var touchRemainderX = 0f
    private var touchRemainderY = 0f


    private val touchSlop by lazy {
        ViewConfiguration.get(this).scaledTouchSlop
    }

    private val backgroundColor = Color.rgb(12, 12, 14)
    private val cardColor = Color.rgb(30, 30, 34)
    private val buttonColor = Color.rgb(42, 42, 48)
    private val accentColor = Color.rgb(212, 175, 55)
    private val whiteColor = Color.rgb(245, 240, 230)
    private val mutedColor = Color.rgb(178, 166, 142)
    private val greenColor = Color.rgb(88, 201, 120)

    /** Mini-widget appearance only; the app itself stays charcoal. */
    private var widgetPitchBlack = false

    private fun currentDescriptor(): ByteArray =
        if (shahidMode) {
            HidDescriptors.keyboardConsumerDescriptor()
        } else {
            HidDescriptors.fullDescriptor()
        }

    private fun currentSubclass(): Byte =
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
    private fun connectionStatusText(): String {
        // Bluetooth is the primary remote path; Wi-Fi assists with
        // the advanced features and the companion. Both stay
        // connected together, each reconnecting on its own.
        val wifi = companionConnected || atvRemote.isPaired
        val bluetooth = hidConnected()
        return when {
            bluetooth && wifi -> "البلوتوث والوايفاي متصلان معاً"
            bluetooth -> "البلوتوث متصل • الوايفاي غير متصل"
            wifi -> "الوايفاي متصل • البلوتوث غير متصل"
            else -> "البلوتوث والوايفاي غير متصلين"
        }
    }

    private fun renderConnectionState() {
        if (!::status.isInitialized || !::connectButton.isInitialized) return
        if (voiceTalking) return
        status.text = "● " + connectionStatusText()
        status.setTextColor(
            when {
                (companionConnected || atvRemote.isPaired) &&
                    hidConnected() -> greenColor
                companionConnected || atvRemote.isPaired ||
                    hidConnected() -> accentColor
                else -> mutedColor
            }
        )
        connectButton.text = "اتصال"
        // Always visible: pressing it shows the two options
        // (Bluetooth first, then Wi-Fi), each with its state.
        connectButton.visibility = View.VISIBLE
    }

    private val serviceConnection = object : ServiceConnection {

        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {
            val local = binder as? BluetoothHidService.LocalBinder ?: return
            hidService = local.getService()

            hidService?.setListener(object : BluetoothHidService.Listener {

                override fun onRegistrationChanged(value: Boolean) {
                    runOnUiThread {
                        registered = value
                        ErrorLog.record(
                            "تسجيل HID",
                            if (value) "تم تسجيل الريموت كجهاز بلوتوث"
                            else "أُلغي تسجيل الريموت كجهاز بلوتوث"
                        )
                        if (value) {
                            renderConnectionState()
                            val picked = pendingBluetoothDevice
                            if (picked != null &&
                                hidService?.getConnectedDevice() == null
                            ) {
                                host = picked
                                hidConnecting = true
                                renderConnectionState()
                                hidService?.connect(picked)
                            } else if (!switchingHidMode &&
                                hidService?.getConnectedDevice() == null &&
                                !userDisconnected
                            ) showBondedDevices(
                                autoOnly = !hidConnectRequested
                            )
                        } else if (switchingHidMode) {
                            hidConnecting = true
                            renderConnectionState()
                        } else {
                            stopAirMouseSensor()
                            host = null
                            hidConnecting = false
                            deviceChooserShown = false
                            renderConnectionState()
                        }
                    }
                }

                override fun onConnectionChanged(
                    device: BluetoothDevice,
                    state: Int
                ) {
                    runOnUiThread {
                        when (state) {
                            BluetoothProfile.STATE_CONNECTED -> {
                                ErrorLog.record(
                                    "بلوتوث", "اتصل البلوتوث بالشاشة"
                                )
                                switchingHidMode = false
                                hidConnecting = false
                                hidConnectRequested = false
                                pendingBluetoothDevice = null
                                host = device
                                getSharedPreferences(
                                    "xiaomi_air_remote",
                                    Context.MODE_PRIVATE
                                ).edit()
                                    .putString("saved_tv_address", device.address)
                                    .apply()
                                renderConnectionState()
                                if (wifiQueuedAfterBluetooth) {
                                    wifiQueuedAfterBluetooth = false
                                    startWifiConnection()
                                }
                                // Sync the estimated cursor with the real
                                // one from the start, so a companion tap
                                // lands where the visible cursor is.
                                if (!shahidMode) {
                                    calibrateAndCenterCursor(silent = true)
                                    if (ControlModeStore.shouldStartAirOnResume(
                                            controlMode, shahidMode,
                                            hidConnected = true,
                                            airAlreadyRunning = airMouseEnabled
                                        )
                                    ) {
                                        startAirMouseSensor()
                                    }
                                }
                            }

                            BluetoothProfile.STATE_CONNECTING -> {
                                hidConnecting = true
                                renderConnectionState()
                            }

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                if (!switchingHidMode) {
                                    ErrorLog.record(
                                        "بلوتوث", "انقطع اتصال البلوتوث بالشاشة"
                                    )
                                }
                                if (switchingHidMode) {
                                    // Expected while re-registering HID
                                    // with the other descriptor.
                                    return@runOnUiThread
                                }
                                if (host?.address == device.address) {
                                    releaseAllControls()
                                    host = null
                                }
                                deviceChooserShown = false
                                hidConnecting = false
                                renderConnectionState()
                            }
                        }
                    }
                }

                override fun onError(message: String) {
                    ErrorLog.record("تسجيل HID", message)
                    runOnUiThread {
                        switchingHidMode = false
                        hidConnecting = false
                        deviceChooserShown = false
                        renderConnectionState()
                        when {
                            message == HidRegistrationPolicy.FINAL_ERROR ->
                                themedBuilder()
                                    .setTitle("اتصال بلوتوث")
                                    .setMessage(message)
                                    .setPositiveButton("إعادة محاولة التسجيل") { _, _ ->
                                        hidService?.retryRegistration()
                                    }
                                    .setNegativeButton("إغلاق", null)
                                    .show()
                            message.contains("صلاحيات الأجهزة القريبة") -> {
                                show(message)
                                requestBluetoothPermissions()
                            }
                            else -> show(message)
                        }
                    }
                }
            })

            registered = hidService?.isRegistered() == true
            val connected = hidService?.getConnectedDevice()
            if (connected != null) {
                host = connected
                hidConnecting = false
            }
            renderConnectionState()

            if (!registered) {
                hidService?.startRegistration(
                    currentDescriptor(), currentSubclass(), !shahidMode
                )
            } else if (hidService?.isMouseEnabled() == shahidMode) {
                // Service survived with the other mode's descriptor.
                switchingHidMode = connected != null
                hidService?.switchRegistration(
                    currentDescriptor(), currentSubclass(), !shahidMode, connected
                )
            } else {
                renderConnectionState()
                if (connected == null && !userDisconnected) {
                    showBondedDevices(autoOnly = !hidConnectRequested)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hidService?.setListener(null)
            hidService = null
            registered = false
            releaseAllControls()
            host = null
            hidConnecting = false
            renderConnectionState()
        }
    }

    /** Record any crash in the error report before the process dies. */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { ErrorLog.recordCrash(this, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Companion TLS/pinning state must exist before any companion
        // traffic (auto-connect below can fire immediately).
        CompanionClient.init(this)
        ErrorLog.init(this)
        installCrashRecorder()
        ErrorLog.record("التطبيق", "فتح التطبيق")
        sensorManager =
            getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        shahidMode = prefs.getBoolean("shahid_mode", false)
        widgetPitchBlack = prefs.getBoolean("widget_pitch_black", false)
        loadSavedShortcuts()
        buildInterface()
        // First run after install: ask directly for every permission
        // the app actually uses -- no explanation screens (Ahmad:
        // "بدون شرح"). He never digs into system permission settings
        // to enable the microphone himself.
        val wizardPrefs = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        if (!wizardPrefs.getBoolean("permissions_wizard_done", false)) {
            wizardPrefs.edit()
                .putBoolean("permissions_wizard_done", true).apply()
            Handler(Looper.getMainLooper()).postDelayed({
                requestMissingPermissions()
            }, 600)
        }
        // Bluetooth HID is part of the one connection, never cancelled:
        // start it on entry (when permitted) so the saved TV reconnects
        // automatically instead of waiting for a separate action.
        if (hasBluetoothPermissions()) registerHid()
        // Wireless Debugging is a one-time setup: when its pairing is
        // already saved, reconnect silently on entry -- no prompt.
        adbHost()?.let { reconnectWirelessAdb(it, silent = true) }
        // EShare model: opening the app finds the TV on the local
        // network by IP automatically and connects silently -- no
        // button press, no data entry. The connect button remains
        // only for first setup / manual retry.
        autoConnectOnOpen()
        handleShareIntent(intent)
    }

    @Volatile private var lastAutoConnectAt = 0L

    /**
     * Silent auto-connect on open: network discovery
     * (_mi-remote._tcp) finds the companion even if the TV IP
     * changed and remembers the new IP; the last successful IP is
     * the fallback. A ping confirms the link before the status
     * shows ready. Never shows a dialog or prompt.
     */

    /**
     * Wi-Fi and Bluetooth always connect together in parallel, each
     * reconnecting automatically on its own; neither substitutes for
     * the other in setup.
     */
    private var lastBothConnectAt = 0L
    private fun ensureBothConnected() {
        if (userDisconnected) return
        val now = System.currentTimeMillis()
        if (now - lastBothConnectAt < 10_000) return
        lastBothConnectAt = now
        // Sequential, no repeated manual steps after first pairing:
        // Bluetooth first (registration + saved TV auto-connect),
        // Wi-Fi only once Bluetooth is actually connected. The
        // queued flag fires startWifiConnection() from the HID
        // connected callback.
        if (!hidConnected()) {
            wifiQueuedAfterBluetooth = true
            if (registered) showBondedDevices(autoOnly = true)
            else if (hasBluetoothPermissions()) registerHid()
            return
        }
        if (hasBluetoothPermissions()) {
            BleCompanionClient.ensureConnected(this)
        }
        if (!companionConnected) {
            discoverCompanionHost { ready ->
                if (ready) {
                    companionConnected = true
                    renderConnectionState()
                }
            }
        }
        if (atvRemote.isPaired) {
            activityScope.launch(Dispatchers.IO) {
                runCatching { atvRemote.ensureConnected() }
                runOnUiThread { renderConnectionState() }
            }
        }
    }

    private fun autoConnectOnOpen(retry: Boolean = true) {
        ensureBothConnected()
        lastAutoConnectAt = System.currentTimeMillis()
        if (!hidConnected()) {
            // Wi-Fi waits for Bluetooth; the connected callback
            // starts it. One delayed re-check covers a Bluetooth
            // link that came up without the callback path.
            if (retry) {
                Handler(Looper.getMainLooper()).postDelayed({
                    autoConnectOnOpen(retry = false)
                }, 8_000)
            }
            return
        }
        discoverCompanionHost {
            val target = companionTarget()
            if (target == null) {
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
                    CompanionClient.isOk(response)
                }.getOrDefault(false)
                companionConnected = ok
                renderConnectionState()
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

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleShareIntent(intent)
        }
    }

    /** Files shared from other apps go straight to the TV. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND &&
            intent.action != Intent.ACTION_SEND_MULTIPLE
        ) return
        val uris = mutableListOf<android.net.Uri>()
        @Suppress("DEPRECATION")
        val single = intent.getParcelableExtra<android.net.Uri>(
            Intent.EXTRA_STREAM
        )
        single?.let { uris += it }
        @Suppress("DEPRECATION")
        val multiple = intent.getParcelableArrayListExtra<android.net.Uri>(
            Intent.EXTRA_STREAM
        )
        multiple?.let { uris += it }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { if (it !in uris) uris += it }
            }
        }
        if (uris.isEmpty()) return
        show("جارٍ اكتشاف الشاشة لإرسال الملفات المشاركة…")
        discoverCompanionHost { ready ->
            if (ready) {
                sendFilesToTv(uris)
            } else {
                showOneTimeSetupDialog()
            }
        }
    }

    private fun showOneTimeSetupDialog() {
        themedBuilder()
            .setTitle("إعداد لمرة واحدة")
            .setMessage(
                "لم يُعثر على مرافق Mi Remote على الشاشة بعد. " +
                    "اضغط «اتصال واحد» مرة واحدة لتثبيت المرافق " +
                    "وضبطه، وبعدها تعمل كل الخدمات مباشرة عبر " +
                    "الشبكة المحلية دون تصحيح أخطاء في كل مرة."
            )
            .setPositiveButton("اتصال واحد") { _, _ ->
                connectEverything()
            }
            .setNegativeButton("لاحقاً", null)
            .show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun shape(
        color: Int,
        radius: Int = 18,
        stroke: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }
    }

    /**
     * Button background with the icon drawable centered exactly in the
     * button. A compound drawable on an empty TextView sticks to the
     * start edge in RTL instead of centering, which is what Ahmad saw.
     */
    private fun centeredIconBackground(
        color: Int, stroke: Int, icon: BitmapDrawable,
        radius: Int = 16, iconSize: Int = 26
    ): android.graphics.drawable.LayerDrawable {
        icon.gravity = Gravity.CENTER
        return android.graphics.drawable.LayerDrawable(
            arrayOf(shape(color, radius, stroke), icon)
        ).apply {
            setLayerGravity(1, Gravity.CENTER)
            setLayerSize(1, dp(iconSize), dp(iconSize))
        }
    }

    private fun makeText(
        value: String,
        size: Float,
        color: Int = whiteColor,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            includeFontPadding = false
            setLineSpacing(0f, 1.05f)
            setPadding(0, 0, 0, 0)
            if (bold) setTypeface(null, Typeface.BOLD)
        }
    }

    private fun makeButton(
        value: String,
        onClick: () -> Unit
    ): TextView {
        return makeText(value, 14f, whiteColor, true).apply {
            background = shape(buttonColor, 18, goldStroke())
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun horizontalRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
    }

    private fun weightedButton(
        parent: LinearLayout,
        value: String,
        weight: Float = 1f,
        onClick: () -> Unit
    ): TextView {
        val button = makeButton(value, onClick)
        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        )
        return button
    }

    private fun goldStroke(): Int = Color.rgb(133, 106, 44)

    /** Every dialog uses the charcoal/gold identity, no exceptions. */
    private fun themedBuilder(): AlertDialog.Builder =
        AlertDialog.Builder(
            android.view.ContextThemeWrapper(this, R.style.MiRemoteDialog)
        )

    /** Gold slider, never the system cyan. */
    private fun SeekBar.tintGold(): SeekBar = apply {
        val gold = android.content.res.ColorStateList.valueOf(accentColor)
        progressTintList = gold
        thumbTintList = gold
        progressBackgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.rgb(70, 62, 44))
    }

    /** Charcoal/gold text field, never light gray or cyan. */
    private fun EditText.styleGold(): EditText = apply {
        setTextColor(whiteColor)
        setHintTextColor(mutedColor)
        backgroundTintList =
            android.content.res.ColorStateList.valueOf(accentColor)
        includeFontPadding = true
    }

    /**
     * Scroll strip drawn as gold lines only -- no text, no arrows --
     * exactly as the approved example: stacked horizontal lines in
     * the vertical strip, side-by-side vertical lines in the
     * horizontal strip. Drawn on Canvas (thick, centered) instead of
     * text glyphs, which rendered tiny and faint at 11sp.
     */
    private fun makeScrollLinesView(vertical: Boolean): View {
        return object : View(this) {
            private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                strokeWidth = dp(3).toFloat()
                strokeCap = Paint.Cap.ROUND
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (vertical) {
                    val count = 6
                    val spacing = dp(26).toFloat()
                    val halfLength = dp(11).toFloat()
                    val centerX = width / 2f
                    val firstY = height / 2f - spacing * (count - 1) / 2f
                    for (i in 0 until count) {
                        val y = firstY + i * spacing
                        canvas.drawLine(
                            centerX - halfLength, y,
                            centerX + halfLength, y, linePaint
                        )
                    }
                } else {
                    val count = 11
                    val spacing = dp(24).toFloat()
                    val halfLength = dp(9).toFloat()
                    val centerY = height / 2f
                    val firstX = width / 2f - spacing * (count - 1) / 2f
                    for (i in 0 until count) {
                        val x = firstX + i * spacing
                        canvas.drawLine(
                            x, centerY - halfLength,
                            x, centerY + halfLength, linePaint
                        )
                    }
                }
            }
        }.apply {
            background = shape(Color.rgb(28, 27, 24), 24, goldStroke())
            contentDescription = if (vertical) "تمرير عمودي" else "تمرير أفقي"
        }
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(10, 10, 12), Color.rgb(20, 19, 18), Color.rgb(12, 12, 14))
            )
        }

        // Header in two rows so the name and the single connection
        // status are never squeezed by the icon buttons.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val headerTop = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerActions = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandMark = makeText("", 20f, accentColor, true).apply {
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), goldStroke(),
                remoteIconDrawable(30), radius = 26, iconSize = 30
            )
            contentDescription = "Mi Remote"
        }
        headerTop.addView(brandMark, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            setMargins(0, 0, dp(8), 0)
        })
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleColumn.addView(makeText("Mi Remote", 23f, whiteColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(30)))
        status = makeText("● غير متصل", 11f, mutedColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titleColumn.addView(status, LinearLayout.LayoutParams(-1, dp(22)))
        headerTop.addView(titleColumn, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
            setMargins(0, 0, dp(8), 0)
        })

        val powerButton = makeButton("") { sendConsumer(0x0030) }.apply {
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            contentDescription = "طاقة"
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), accentColor,
                powerIconDrawable(46), radius = 44, iconSize = 46
            )
            setTextColor(accentColor)
            setOnLongClickListener {
                sendAdbKeyEvent(26, "الطاقة")
                true
            }
        }
        val powerColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        powerColumn.addView(powerButton, LinearLayout.LayoutParams(dp(88), dp(88)))
        powerColumn.addView(
            makeText("تشغيل / إيقاف", 11f, mutedColor).apply {
                includeFontPadding = true
                maxLines = 1
            },
            LinearLayout.LayoutParams(-1, dp(22))
        )
        headerActions.addView(
            powerColumn, LinearLayout.LayoutParams(0, dp(112), 1f)
        )
        val assistantButton = makeButton("") {}.apply {
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            contentDescription = "مساعد Google"
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), accentColor,
                assistantIconDrawable(46), radius = 44, iconSize = 46
            )
            setTextColor(accentColor)
            // Tap opens the assistant UI; press-and-hold is push-to-talk:
            // the phone microphone streams to the TV assistant.
            setOnClickListener(null)
            isLongClickable = false
            val talkHandler = Handler(Looper.getMainLooper())
            var talkStarter: Runnable? = null
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val starter = Runnable {
                            view.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS
                            )
                            startVoiceTalk()
                        }
                        talkStarter = starter
                        talkHandler.postDelayed(starter, 400)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        talkStarter?.let { talkHandler.removeCallbacks(it) }
                        talkStarter = null
                        if (voiceTalking) {
                            stopVoiceTalk()
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            openGoogleAssistant()
                        }
                    }
                }
                true
            }
        }
        assistantButtonRef = assistantButton
        val assistantColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        assistantColumn.addView(
            assistantButton, LinearLayout.LayoutParams(dp(88), dp(88))
        )
        assistantColumn.addView(
            makeText("المساعد الصوتي", 11f, mutedColor).apply {
                includeFontPadding = true
                maxLines = 1
            },
            LinearLayout.LayoutParams(-1, dp(22))
        )
        connectButton = makeButton("اتصال") { handleConnectionButton() }.apply {
            textSize = 13.5f
            maxLines = 1
            setPadding(dp(2), 0, dp(2), 0)
            background = shape(Color.rgb(58, 48, 24), 16, accentColor)
            setTextColor(accentColor)
        }
        headerActions.addView(connectButton, LinearLayout.LayoutParams(dp(76), dp(38)).apply {
            gravity = Gravity.CENTER_VERTICAL
            setMargins(dp(2), 0, dp(2), dp(24))
        })
        headerActions.addView(
            assistantColumn, LinearLayout.LayoutParams(0, dp(112), 1f)
        )
        val shareHeaderButton = makeButton("") { showShareScreenDialog() }.apply {
            setPadding(0, 0, 0, 0)
            contentDescription = "Share Screen / TV Mirror"
            background = centeredIconBackground(
                Color.TRANSPARENT, 0, shareIconDrawable(26),
                radius = 22, iconSize = 26
            )
        }
        headerTop.addView(shareHeaderButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        val settingsButton = makeButton("") { showSettingsDialog() }.apply {
            setPadding(0, 0, 0, 0)
            contentDescription = "الإعدادات"
            background = centeredIconBackground(
                Color.TRANSPARENT, 0, gearIconDrawable(26),
                radius = 22, iconSize = 26
            )
        }
        headerTop.addView(settingsButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        header.addView(headerTop, LinearLayout.LayoutParams(-1, dp(52)))
        header.addView(headerActions, LinearLayout.LayoutParams(-1, dp(112)).apply {
            topMargin = dp(8)
        })
        root.addView(header)

        // TV apps row: always visible, above the mode switch.
        root.addView(buildShortcutsSection(), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })

        // Segmented mode switch: touch / navigation / air.
        // One capsule border only: the switch container carries the
        // stroke, the three cells inside are borderless, so there is
        // no double/clipped border around the active cell.
        val modeSwitch = horizontalRow().apply {
            background = shape(Color.rgb(24, 24, 28), 26, goldStroke())
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        modeTouchButton = makeButton("اللمس") { setControlMode(ControlMode.TOUCH) }
        modeNavButton = makeButton("التنقّل") { setControlMode(ControlMode.NAV) }
        modeAirButton = makeButton("الهوائي") { setControlMode(ControlMode.AIR) }
        for (button in listOf(modeTouchButton, modeNavButton, modeAirButton)) {
            button.textSize = 13f
            button.gravity = Gravity.CENTER
            button.setPadding(0, 0, 0, 0)
            button.includeFontPadding = true
            button.maxLines = 1
            button.compoundDrawablePadding = dp(7)
            modeSwitch.addView(button, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        root.addView(modeSwitch, LinearLayout.LayoutParams(-1, dp(52)).apply {
            topMargin = dp(2)
            bottomMargin = dp(8)
        })

        // Main interactive surface, as large as possible.
        // No outer card: each inner surface carries its own single
        // border, so the touchpad/scroll strips never show a double
        // or clipped frame inside another frame.
        controlArea = FrameLayout(this)
        touchControlLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
        }
        val touchTopRow = horizontalRow()
        touchPad = makeText("", 15f, mutedColor, true).apply {
            background = TouchPadBackground()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setLineSpacing(0f, 1.25f)
            setOnTouchListener { view, event -> handleTouchPad(view, event) }
        }
        touchTopRow.addView(touchPad, LinearLayout.LayoutParams(0, -1, 1f).apply {
            setMargins(0, 0, dp(8), dp(8))
        })
        verticalScrollStrip = makeScrollLinesView(vertical = true).apply {
            setOnTouchListener { view, event -> handleVerticalScroll(view, event) }
        }
        touchTopRow.addView(verticalScrollStrip, LinearLayout.LayoutParams(dp(54), -1).apply {
            setMargins(0, 0, 0, dp(8))
        })
        touchControlLayout.addView(touchTopRow, LinearLayout.LayoutParams(-1, 0, 1f))
        horizontalScrollStrip = makeScrollLinesView(vertical = false).apply {
            setOnTouchListener { view, event -> handleHorizontalScroll(view, event) }
        }
        touchControlLayout.addView(
            horizontalScrollStrip, LinearLayout.LayoutParams(-1, dp(44))
        )


        // Air mode: no click/OK button (Ahmad asked to remove it);
        // tapping the air surface itself clicks at the cursor.
        airControlsRow = horizontalRow().apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val calibrateButton = makeButton("◎ معايرة") {
            calibrateAndCenterCursor()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 20, goldStroke())
            setTextColor(accentColor)
        }
        airControlsRow.addView(
            calibrateButton, LinearLayout.LayoutParams(-1, dp(48))
        )
        touchControlLayout.addView(airControlsRow, LinearLayout.LayoutParams(-1, -2))
        controlArea.addView(touchControlLayout, FrameLayout.LayoutParams(-1, -1))

        // Circular four-way directional controller. HID key usages unchanged.
        navPad = FrameLayout(this).apply { visibility = View.GONE }
        val dial = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(30, 30, 34))
                setStroke(dp(2), goldStroke())
            }
            elevation = dp(8).toFloat()
        }
        fun dialButton(symbol: String, action: () -> Unit): TextView {
            return makeText(symbol, 25f, whiteColor, true).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(44, 43, 40))
                    setStroke(dp(1), goldStroke())
                }
                elevation = dp(5).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
        }
        dial.addView(dialButton("▲") { sendKey(0x52) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(12)
        })
        dial.addView(dialButton("◀") { sendKey(0x50) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(12)
        })
        dial.addView(dialButton("▶") { sendKey(0x4F) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(12)
        })
        dial.addView(dialButton("▼") { sendKey(0x51) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(12)
        })
        dial.addView(makeText("OK", 16f, Color.rgb(24, 20, 10), true).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentColor)
                setStroke(dp(2), Color.rgb(240, 214, 130))
            }
            elevation = dp(7).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener(null)
            isLongClickable = false
            val okHandler = Handler(Looper.getMainLooper())
            var okFeedback: Runnable? = null
            var okLongPressed = false
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        okLongPressed = false
                        sendKeyDown(0x28)
                        val feedback = Runnable {
                            okLongPressed = true
                            consumerDownUsage = null
                            view.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS
                            )
                            if (!wifiKeyEvent(23, longPress = true)) {
                                wifiUnavailable()
                            }
                            show("ضغط مطوّل على OK مسجّل")
                        }
                        okFeedback = feedback
                        okHandler.postDelayed(
                            feedback,
                            ViewConfiguration.getLongPressTimeout().toLong()
                        )
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        okFeedback?.let { okHandler.removeCallbacks(it) }
                        okFeedback = null
                        if (!okLongPressed) sendKeyUp()
                        else consumerDownUsage = null
                    }
                }
                true
            }
        }, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
        navPad.addView(dial, FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))
        controlArea.addView(navPad, FrameLayout.LayoutParams(-1, -1))
        root.addView(controlArea, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            bottomMargin = dp(6)
        })

        // Media + volume in a single panel, with a vertical volume
        // rocker like the physical Xiaomi remote.
        val mediaPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(Color.rgb(20, 20, 22), 24, goldStroke())
            setPadding(dp(8), dp(8), dp(8), dp(8))
            elevation = dp(3).toFloat()
        }
        val mediaColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val mediaRow = horizontalRow()
        fun mediaButton(symbol: String, usage: Int): TextView {
            return makeButton(symbol) { sendConsumer(usage) }.apply {
                textSize = 16f
                background = null
                setTextColor(accentColor)
            }
        }
        mediaRow.addView(mediaButton("⏮", 0x00B6), LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        mediaRow.addView(mediaButton("❚❚", 0x00CD).apply {
                textSize = 13f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(24, 23, 20))
                    setStroke(dp(1), accentColor)
                }
            },
            LinearLayout.LayoutParams(0, dp(48), 1.15f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        mediaRow.addView(mediaButton("⏭", 0x00B5), LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        // Volume per Ahmad's spec: buttons only, no permanent bar.
        // Tapping +/- shows the percent instantly (predicted, then
        // corrected by the real reading) in a bubble that fades;
        // long-pressing a volume button opens a temporary slider.
        fun volumeStepButton(symbol: String, usage: Int, delta: Int): TextView {
            return makeText("", 20f, accentColor, true).apply {
                contentDescription = if (delta < 0) "خفض الصوت" else "رفع الصوت"
                background = centeredIconBackground(
                    Color.TRANSPARENT, 0,
                    speakerIconDrawable(26, if (delta < 0) -1 else 1),
                    radius = 20, iconSize = 26
                )
                isClickable = true
                isFocusable = true
                val handler = Handler(Looper.getMainLooper())
                var longPress: Runnable? = null
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            sendConsumerDown(usage)
                            showPredictedVolume(delta)
                            val runnable = Runnable {
                                sendConsumerUp()
                                showVolumeSliderDialog()
                            }
                            longPress = runnable
                            handler.postDelayed(runnable, 550)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            longPress?.let { handler.removeCallbacks(it) }
                            longPress = null
                            sendConsumerUp()
                            refreshTvVolume(delayMs = 500)
                        }
                    }
                    true
                }
            }
        }
        mediaRow.addView(View(this).apply {
            setBackgroundColor(goldStroke())
        }, LinearLayout.LayoutParams(dp(1), dp(30)).apply {
            setMargins(dp(6), 0, dp(6), 0)
            gravity = Gravity.CENTER_VERTICAL
        })
        mediaRow.addView(volumeStepButton("−", 0x00EA, -1),
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(1), 0, dp(1), 0)
            })
        volumeLabel = makeText("", 15f, accentColor, true).apply {
            visibility = View.GONE
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        }
        // volumeLabel is NOT added to this row: appearing/disappearing
        // in the row shifted the +/- buttons. It floats as an overlay
        // above the media panel instead (added at setContentView).
        val mute = makeButton("") {
            sendConsumer(0x00E2)
            showVolumeBubble("كتم")
            refreshTvVolume(delayMs = 500)
        }.apply {
            contentDescription = "كتم"
            background = centeredIconBackground(
                Color.TRANSPARENT, 0, speakerIconDrawable(26, 0),
                radius = 20, iconSize = 26
            )
        }
        mediaRow.addView(mute, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(1), 0, dp(1), 0)
        })
        mediaRow.addView(volumeStepButton("+", 0x00E9, 1),
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(1), 0, dp(1), 0)
            })
        mediaColumn.addView(mediaRow, LinearLayout.LayoutParams(-1, dp(52)))
        refreshTvVolume()
        mediaPanel.addView(mediaColumn, LinearLayout.LayoutParams(0, -2, 1f))

        root.addView(mediaPanel, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(6)
        })

        // Bottom capsule bar: actions only.
        root.addView(View(this).apply {
            setBackgroundColor(Color.rgb(70, 58, 32))
        }, LinearLayout.LayoutParams(-1, dp(1)))
        val bottomBar = horizontalRow().apply {
            background = null
            setPadding(dp(6), dp(4), dp(6), dp(2))
        }
        // Four equal actions (Menu removed by Ahmad's choice), reorderable
        // by long-press + clear drag; order persists across restarts.
        val bottomItems = linkedMapOf<String, TextView>()
        val homeHolder = LinearLayout(this)
        val homeItem = holdConsumerButton(homeHolder, "الرئيسية", 0x0223)
        bottomItems["home"] = homeItem
        bottomItems["back"] = makeButton("رجوع") {
            sendConsumer(0x0224)
        }.apply { textSize = 11f }
        bottomItems["apps"] = makeButton("APPS") {
            openTvAppsDrawer()
        }.apply { textSize = 11f }
        bottomItems["keyboard"] = makeButton("كتابة") {
            showKeyboardDialog()
        }.apply { textSize = 11f }
        val bottomPrefs = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val savedOrder = bottomPrefs.getString("bottom_bar_order", null)
            ?.split(",")?.filter { it in bottomItems }
            ?.takeIf { it.size == bottomItems.size }
            ?: bottomItems.keys.toList()
        val bottomOrder = savedOrder.toMutableList()
        fun renderBottomBar() {
            bottomBar.removeAllViews()
            for (id in bottomOrder) {
                val item = bottomItems.getValue(id)
                (item.parent as? android.view.ViewGroup)?.removeView(item)
                item.includeFontPadding = true
                item.gravity = Gravity.CENTER
                item.maxLines = 1
                item.background = null
                item.compoundDrawablePadding = dp(3)
                item.setCompoundDrawables(
                    null,
                    bottomIconDrawable(
                        id,
                        if (id == "home") accentColor else whiteColor
                    ),
                    null, null
                )
                item.setTextColor(
                    if (id == "home") accentColor else whiteColor
                )
                bottomBar.addView(
                    item,
                    LinearLayout.LayoutParams(0, -1, 1f).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    }
                )
            }
        }
        renderBottomBar()
        for ((id, item) in bottomItems) {
            attachBottomDrag(bottomBar, item, id, bottomOrder) {
                bottomPrefs.edit()
                    .putString("bottom_bar_order", bottomOrder.joinToString(","))
                    .apply()
                renderBottomBar()
            }
        }
        root.addView(bottomBar, LinearLayout.LayoutParams(-1, dp(62)))

        val frame = android.widget.FrameLayout(this).apply {
            addView(root)
            if (::volumeLabel.isInitialized) {
                addView(
                    volumeLabel,
                    android.widget.FrameLayout.LayoutParams(dp(72), dp(44)).apply {
                        // Above the media panel so the bubble never
                        // covers the +/- volume buttons.
                        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        bottomMargin = dp(218)
                    }
                )
            }
        }
        setContentView(frame)
        startCompanionHeartbeat()
        root.setOnApplyWindowInsetsListener { view, insets ->
            val topBottom = if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                Pair(bars.top, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                Pair(insets.systemWindowInsetTop, insets.systemWindowInsetBottom)
            }
            view.setPadding(
                dp(12),
                dp(8) + topBottom.first,
                dp(12),
                dp(8) + topBottom.second
            )
            insets
        }
        root.requestApplyInsets()
        applyShahidModeUi()
        restoreSavedControlMode()
        checkHidSupport()
    }

    /** Permissions the app actually uses -- nothing unused is asked. */
    private fun requiredPermissions():
        List<Triple<String, String, String>> {
        val list = mutableListOf<Triple<String, String, String>>()
        if (Build.VERSION.SDK_INT >= 31) {
            list += Triple(
                Manifest.permission.BLUETOOTH_CONNECT,
                "Bluetooth — الاتصال",
                "للاتصال بالتلفزيون كريموت (مؤشر وأزرار وتمرير)"
            )
            list += Triple(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                "Bluetooth — الإعلان",
                "ليظهر جوالك للتلفزيون كجهاز ريموت يقترن به"
            )
            list += Triple(
                Manifest.permission.BLUETOOTH_SCAN,
                "Bluetooth — البحث",
                "لاكتشاف قناة بيانات المرافق على الشاشة"
            )
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list += Triple(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                "أجهزة Wi-Fi القريبة",
                "لاكتشاف الشاشة على الشبكة المحلية تلقائياً"
            )
        } else {
            list += Triple(
                Manifest.permission.ACCESS_FINE_LOCATION,
                "الموقع",
                "لاكتشاف الشاشة على الشبكة المحلية تلقائياً"
            )
        }
        list += Triple(
            Manifest.permission.RECORD_AUDIO,
            "الميكروفون",
            "للمساعد الصوتي Google Assistant وبث صوتك إلى الشاشة"
        )
        list += Triple(
            Manifest.permission.CAMERA,
            "الكاميرا",
            "لبث كاميرا جوالك على الشاشة عند طلبك فقط"
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list += Triple(
                Manifest.permission.POST_NOTIFICATIONS,
                "الإشعارات",
                "لتنبيهات حالة الاتصال ونقل الملفات"
            )
        }
        return list
    }

    private fun missingPermissions(): List<String> =
        requiredPermissions().map { it.first }.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

    private fun openAppPermissionSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            show("افتح: الإعدادات ← التطبيقات ← Mi Remote ← الأذونات")
        }
    }

    /** Ask directly for the missing permissions, no explanations. */
    private fun requestMissingPermissions() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            show("كل الصلاحيات جاهزة ✅")
            if (hasBluetoothPermissions()) registerHid()
            return
        }
        requestPermissions(missing.toTypedArray(), 7200)
    }

    private fun showSettingsDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val connectionText = makeText(
            "الحالة: ${connectionStatusText()}\n" +
                "البلوتوث هو الاتصال الأساسي للريموت والفأرة " +
                    "والهوائي ولوحة اللمس، والوايفاي مساعد " +
                    "للمميزات المتقدمة والمرافق، ويعملان معاً دائماً. " +
                "الاكتشاف تلقائي والعنوان محفوظ ولا يُطلب في كل مرة. " +
                "اللاسلكي إعداد لمرة واحدة خلف زر الاتصال الواحد نفسه " +
                "للمفضلة والمرافق، يُحفظ إقرانه ويعيد الاتصال تلقائياً " +
                "بصمت دون مطالبات عند كل ضغطة.",
            13f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        }
        form.addView(connectionText, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        })
        lateinit var dialog: AlertDialog
        val connectAllButton = makeButton("اتصال واحد لجميع الخدمات") {
            dialog.dismiss()
            connectEverything()
        }.apply {
            background = shape(accentColor, 16, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            textSize = 15f
            includeFontPadding = true
        }
        form.addView(connectAllButton, LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(12)
        })
        // Clear one-tap companion install/update from this phone --
        // no manual install on the TV.
        val installCompanionButton = makeButton(
            "⬇  تثبيت/تحديث المساعد على الشاشة"
        ) {
            dialog.dismiss()
            showCompanionSetupDialog()
        }.apply {
            background = shape(accentColor, 16, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            textSize = 15f
            includeFontPadding = true
        }
        form.addView(
            installCompanionButton,
            LinearLayout.LayoutParams(-1, dp(56)).apply {
                bottomMargin = dp(12)
            }
        )
        val shahidToggle = makeButton(
            if (shahidMode) {
                "وضع شاهد (بدون فأرة): مفعّل — اضغط للإيقاف"
            } else {
                "وضع شاهد (بدون فأرة): متوقف — اضغط للتفعيل"
            }
        ) {
            dialog.dismiss()
            toggleShahidMode()
        }.apply {
            background = shape(
                if (shahidMode) Color.rgb(58, 48, 24) else Color.rgb(42, 42, 48),
                16,
                if (shahidMode) accentColor else goldStroke()
            )
            setTextColor(if (shahidMode) accentColor else whiteColor)
        }
        form.addView(shahidToggle, LinearLayout.LayoutParams(-1, dp(60)).apply {
            bottomMargin = dp(12)
        })

        val appearanceToggle = makeButton(
            if (widgetPitchBlack) {
                "مظهر الويدجت المصغر: أسود قاتم AMOLED — اضغط للفحمي"
            } else {
                "مظهر الويدجت المصغر: فحمي — اضغط للأسود القاتم AMOLED"
            }
        ) {
            val next = !widgetPitchBlack
            widgetPitchBlack = next
            prefs.edit().putBoolean("widget_pitch_black", next).apply()
            RemoteWidgetProvider.refreshAll(this)
            // The remote app itself stays charcoal; only the mini
            // widget reads this preference.
            show(
                if (next) "الويدجت المصغر: أسود قاتم AMOLED"
                else "الويدجت المصغر: فحمي"
            )
            dialog.dismiss()
        }.apply {
            background = shape(
                if (widgetPitchBlack) Color.BLACK else Color.rgb(42, 42, 48),
                16,
                if (widgetPitchBlack) accentColor else goldStroke()
            )
            setTextColor(if (widgetPitchBlack) accentColor else whiteColor)
            includeFontPadding = true
        }
        form.addView(
            appearanceToggle,
            LinearLayout.LayoutParams(-1, dp(56)).apply {
                bottomMargin = dp(12)
            }
        )

        val systemStateText = makeText(
            "حالة نظام الشاشة:\n$lastSystemState", 12.5f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        }
        form.addView(systemStateText, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        })
        // Error report: last connection/HID/pairing/companion events
        // with times and clear Arabic reasons. One tap copies the
        // whole report so Ahmad can paste it to us when a fault
        // happens; share and clear sit beside it. Sanitized at
        // record time -- no tokens, codes or addresses.
        val errorReportTitle = makeText(
            "تقرير الأخطاء", 15f, accentColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = true
        }
        form.addView(errorReportTitle, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(4)
        })
        val errorReportText = makeText(
            ErrorLog.previewText(this), 12.5f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        }
        form.addView(errorReportText, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        })
        fun fullErrorReport(): String = ErrorLog.reportText(
            this,
            "الحالة الآن: ${connectionStatusText()}\n" +
                "حالة الربط: $linkStateText\n" +
                "حالة نظام الشاشة:\n$lastSystemState"
        )
        val copyErrorReport = makeButton("نسخ تقرير الأخطاء") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "Mi Remote error report",
                    fullErrorReport()
                )
            )
            show("نُسخ تقرير الأخطاء، الصقه لنا عند أي عطل")
        }.apply {
            background = shape(accentColor, 16, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            textSize = 15f
            includeFontPadding = true
        }
        form.addView(copyErrorReport, LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(8)
        })
        val errorReportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val shareErrorReport = makeButton("مشاركة التقرير") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "تقرير أخطاء Mi Remote")
                putExtra(Intent.EXTRA_TEXT, fullErrorReport())
            }
            startActivity(Intent.createChooser(send, "مشاركة تقرير الأخطاء"))
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }
        errorReportRow.addView(
            shareErrorReport,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
        )
        val clearErrorReport = makeButton("مسح السجل") {
            ErrorLog.clear(this)
            errorReportText.text = ErrorLog.previewText(this)
            show("مُسح سجل الأخطاء")
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(Color.rgb(232, 120, 110))
            includeFontPadding = true
        }
        errorReportRow.addView(
            clearErrorReport,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )
        form.addView(errorReportRow, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(12)
        })

        val maintenanceButton = makeButton("صيانة الشاشة: تطبيقات الخلفية وتنظيف الكاش") {
            dialog.dismiss()
            showMaintenanceDialog()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }
        form.addView(maintenanceButton, LinearLayout.LayoutParams(-1, dp(52)).apply {
            bottomMargin = dp(12)
        })

        val permissionsText = makeText(
            "الصلاحيات:\n" + requiredPermissions().joinToString("\n") {
                val granted = checkSelfPermission(it.first) ==
                    PackageManager.PERMISSION_GRANTED
                "${if (granted) "✅" else "⏳"} ${it.second}"
            },
            12.5f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        }
        form.addView(
            permissionsText,
            LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(8)
            }
        )
        val permissionsButton = makeButton("طلب الصلاحيات الناقصة") {
            dialog.dismiss()
            requestMissingPermissions()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }
        form.addView(
            permissionsButton,
            LinearLayout.LayoutParams(-1, dp(48)).apply {
                bottomMargin = dp(10)
            }
        )
        val permissionSettingsButton = makeButton(
            "فتح إعدادات أذونات التطبيق"
        ) {
            dialog.dismiss()
            openAppPermissionSettings()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }
        form.addView(
            permissionSettingsButton,
            LinearLayout.LayoutParams(-1, dp(48)).apply {
                bottomMargin = dp(12)
            }
        )

        val shareButton = makeButton("Share Screen / TV Mirror — مشاركة الشاشة") {
            dialog.dismiss()
            showShareScreenDialog()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }
        form.addView(shareButton, LinearLayout.LayoutParams(-1, dp(52)).apply {
            bottomMargin = dp(12)
        })

        val unpairButton = makeButton("إبطال الاقتران") {
            dialog.dismiss()
            confirmUnpair()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(Color.rgb(232, 120, 110))
            includeFontPadding = true
        }
        form.addView(unpairButton, LinearLayout.LayoutParams(-1, dp(52)).apply {
            bottomMargin = dp(12)
        })

        for (button in listOf(connectAllButton, shahidToggle)) {
            button.includeFontPadding = true
            button.setLineSpacing(0f, 1.15f)
            button.setPadding(dp(12), dp(6), dp(12), dp(6))
            if (button.textSize > 13.5f) button.textSize = 13.5f
        }
        val scroll = ScrollView(this).apply { addView(form) }
        dialog = themedBuilder()
            .setTitle("الإعدادات")
            .setView(scroll)
            .setPositiveButton("إغلاق", null)
            .create()
        dialog.show()
    }

    /**
     * Revoke pairing: tell the companion (best effort, same routed
     * command path), then erase every local pairing secret -- token,
     * addresses and pinned fingerprints -- and stay unpaired until
     * the user explicitly connects again. Without the revoked flag
     * the silent auto-discovery would re-pair within seconds.
     */
    private fun confirmUnpair() {
        themedBuilder()
            .setTitle("إبطال الاقتران")
            .setMessage(
                "سيُلغى اقتران هذا الجوال بالشاشة: يُرسل أمر الإبطال " +
                    "إلى المرافق إن أمكن، وتُمسح بيانات الاقتران " +
                    "المحلية (الرمز والعنوان والبصمات المثبتة). " +
                    "لن يعيد التطبيق الاقتران تلقائياً؛ ستحتاج إلى " +
                    "«اتصال واحد» من جديد عند رغبتك. متابعة؟"
            )
            .setPositiveButton("إبطال الاقتران") { _, _ -> unpairNow() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun unpairNow() {
        activityScope.launch {
            var companionAcked = false
            if (companionTarget() != null) {
                show("جارٍ إبطال الاقتران…")
                val result = withTimeoutOrNull(6_000) {
                    companionCommandSuspend(
                        CompanionClient.buildCommand("unpair")
                    )
                }
                companionAcked = result?.first == true
            }
            clearPairingData()
            show(
                if (companionAcked) {
                    "أُبطل الاقتران على الشاشة والجوال ✅"
                } else {
                    "أُبطل الاقتران على الجوال ومُسحت بياناته ✅ " +
                        "لم يؤكد المرافق الاستلام؛ إن بقي مقترناً " +
                        "على الشاشة فسيُرفض رمزه القديم من هذا الجوال"
                }
            )
        }
    }

    /** Erases local pairing secrets and blocks silent re-pairing. */
    private fun clearPairingData() {
        val prefs = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        for (key in listOf(
            "companion_token", "companion_host",
            "wifi_host", "wifi_adb_paired",
            "atv_voice_paired", "atv_voice_host",
            "atv_voice_cert_sha256",
            "companion_signing_sha256", "companion_apk_sha256"
        )) {
            editor.remove(key)
        }
        // Any pinned fingerprint a channel stored under its own key.
        for (key in prefs.all.keys) {
            if (key.contains("fingerprint") ||
                key.contains("cert_sha256") ||
                key.startsWith("companion_tls")
            ) {
                editor.remove(key)
            }
        }
        editor.putBoolean("pairing_revoked", true).apply()
        runCatching { CompanionClient.clearPairing() }
        companionConnected = false
        userDisconnected = true
        linkStateText = "المرافق: أُبطل الاقتران"
        renderConnectionState()
    }

    /** Explicit user connect/install re-allows pairing after revoke. */
    private fun allowPairingAgain() {
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().remove("pairing_revoked").apply()
        userDisconnected = false
    }

    private fun applyShahidModeUi() {
        modeTouchButton.isEnabled = !shahidMode
        modeTouchButton.alpha = if (shahidMode) 0.4f else 1f
        modeAirButton.isEnabled = !shahidMode
        modeAirButton.alpha = if (shahidMode) 0.4f else 1f
        if (shahidMode && controlMode != ControlMode.NAV) {
            setControlMode(ControlMode.NAV)
        } else {
            refreshModeSwitch()
        }
    }

    private fun refreshModeSwitch() {
        val buttons = listOf(
            ControlMode.TOUCH to modeTouchButton,
            ControlMode.NAV to modeNavButton,
            ControlMode.AIR to modeAirButton
        )
        for ((mode, button) in buttons) {
            val active = mode == controlMode
            button.background = if (active) {
                GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        Color.rgb(240, 214, 130), accentColor
                    )
                ).apply { cornerRadius = dp(21).toFloat() }
            } else {
                shape(Color.TRANSPARENT, 21)
            }
            button.setTextColor(
                if (active) Color.rgb(24, 20, 10) else whiteColor
            )
            val iconColor =
                if (active) Color.rgb(24, 20, 10) else accentColor
            button.setCompoundDrawablesRelative(
                modeIconDrawable(mode, iconColor), null, null, null
            )
        }
    }

    private fun toggleShahidMode() {
        shahidMode = !shahidMode
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().putBoolean("shahid_mode", shahidMode).apply()
        if (shahidMode) stopAirMouseSensor()
        applyShahidModeUi()
        restoreSavedControlMode()
        val device = host
        switchingHidMode = device != null &&
            hidService?.isConnected(device) == true
        if (hidService != null) {
            hidConnecting = true
            renderConnectionState()
        }
        hidService?.switchRegistration(
            currentDescriptor(), currentSubclass(), !shahidMode, device
        )
        show(
            if (shahidMode) {
                "وضع شاهد مفعّل: أعد فتح شاهد بعد إعادة الاتصال"
            } else {
                "الوضع العادي: عادت الفأرة ولوحة اللمس"
            }
        )
    }


    private fun buildShortcutsSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val header = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(makeText("المفضلة", 14f, whiteColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 1
        }, LinearLayout.LayoutParams(0, dp(30), 1f))
        header.addView(makeButton("تعديل", { showManageShortcutsDialog() }).apply {
            textSize = 12f
            background = null
            setTextColor(accentColor)
        }, LinearLayout.LayoutParams(dp(56), dp(30)))
        section.addView(header)

        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        shortcutStrip = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        scroll.addView(shortcutStrip, FrameLayout.LayoutParams(-2, -1))
        section.addView(scroll, LinearLayout.LayoutParams(-1, dp(84)).apply { topMargin = dp(6) })
        renderShortcutStrip()
        return section
    }

    private fun shortcutIconFile(packageName: String): File {
        val directory = File(filesDir, "tv_app_icons").apply { mkdirs() }
        val safeName = packageName.replace(Regex("[^A-Za-z0-9_.]"), "_")
        return File(directory, "$safeName.png")
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
        val width = drawable.intrinsicWidth.coerceAtLeast(dp(48))
        val height = drawable.intrinsicHeight.coerceAtLeast(dp(48))
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun appIconView(packageName: String, size: Int): ImageView {
        return ImageView(this).apply {
            val iconFile = shortcutIconFile(packageName)
            // A corrupt or oversized cached icon must never crash
            // the favorites row: fall back to the branded tile.
            val bitmap = runCatching {
                if (iconFile.exists() && iconFile.length() in 1..2_000_000) {
                    BitmapFactory.decodeFile(iconFile.absolutePath)
                } else {
                    null
                }
            }.getOrNull()
            if (bitmap != null) setImageBitmap(bitmap)
            else setImageBitmap(fallbackIconBitmap(packageName))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }
    }

    // Distinctive branded tile used until the real TV icon is fetched
    // over ADB/companion and cached: each known app keeps its own
    // colour and initial instead of the generic Android icon.
    private fun fallbackIconBitmap(packageName: String): Bitmap {
        val label = shortcutLabel(packageName)
        val side = dp(116)
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun tile(colors: IntArray) {
            GradientDrawable(
                GradientDrawable.Orientation.TL_BR, colors
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), goldStroke())
                setBounds(0, 0, side, side)
            }.draw(canvas)
        }
        fun textPaint(color: Int, size: Float) =
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                textSize = size
                typeface = Typeface.DEFAULT_BOLD
                textAlign = android.graphics.Paint.Align.CENTER
            }
        fun centeredText(text: String, y: Float, paint: android.graphics.Paint) {
            canvas.drawText(
                text, side / 2f,
                y - (paint.descent() + paint.ascent()) / 2f, paint
            )
        }
        when {
            packageName.contains("netflix", true) -> {
                tile(intArrayOf(Color.rgb(28, 28, 28), Color.BLACK))
                centeredText(
                    "N", side * 0.52f,
                    textPaint(Color.rgb(229, 9, 20), side * 0.72f)
                )
            }
            packageName.contains("youtube", true) -> {
                tile(intArrayOf(Color.WHITE, Color.rgb(235, 235, 235)))
                val paint = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                ).apply { color = Color.rgb(255, 0, 0) }
                canvas.drawRoundRect(
                    android.graphics.RectF(
                        side * 0.16f, side * 0.27f,
                        side * 0.84f, side * 0.73f
                    ), dp(14).toFloat(), dp(14).toFloat(), paint
                )
                paint.color = Color.WHITE
                val triangle = android.graphics.Path().apply {
                    moveTo(side * 0.43f, side * 0.39f)
                    lineTo(side * 0.43f, side * 0.61f)
                    lineTo(side * 0.63f, side * 0.50f)
                    close()
                }
                canvas.drawPath(triangle, paint)
            }
            packageName.contains("shahid", true) -> {
                tile(
                    intArrayOf(
                        Color.rgb(0, 160, 90), Color.rgb(0, 105, 70)
                    )
                )
                centeredText(
                    "شاهد", side * 0.46f,
                    textPaint(Color.WHITE, side * 0.34f)
                )
                centeredText(
                    "shahid", side * 0.72f,
                    textPaint(Color.WHITE, side * 0.17f)
                )
            }
            packageName.contains("stc", true) ||
                packageName.contains("jawwy", true) ||
                packageName.contains("intigral", true) ||
                packageName.contains("gadm", true) -> {
                tile(
                    intArrayOf(
                        Color.rgb(110, 40, 220), Color.rgb(40, 60, 200)
                    )
                )
                centeredText(
                    "stc", side * 0.46f,
                    textPaint(Color.WHITE, side * 0.40f)
                )
                centeredText(
                    "TV", side * 0.73f,
                    textPaint(Color.WHITE, side * 0.20f)
                )
            }
            else -> {
                tile(intArrayOf(Color.rgb(42, 42, 48), Color.rgb(30, 30, 34)))
                centeredText(
                    label.trim().take(1).uppercase().ifEmpty { "▦" },
                    side * 0.52f,
                    textPaint(accentColor, side * 0.52f)
                )
            }
        }
        return bitmap
    }

    private fun loadSavedShortcuts() {
        // Never let saved favorites crash startup: corrupt data is
        // dropped element by element, and a wholly unusable value
        // restores the defaults instead of closing on every open.
        try {
            val prefs = getSharedPreferences(
                "xiaomi_air_remote", Context.MODE_PRIVATE
            )
            val raw = prefs.getString("tv_shortcut_packages", "")
            val parsed = FavoritesLogic.parseSaved(raw)
            val alreadySeeded =
                prefs.getBoolean("favorites_seeded_v2", false)
            val seeded = if (parsed == null) {
                ErrorLog.record(
                    "المفضلة",
                    "بيانات مفضلة تالفة، استُعيدت الافتراضية"
                )
                KnownTvApps.defaults.map { it.packageName }
            } else {
                FavoritesLogic.seedDefaults(parsed, alreadySeeded)
            }
            shortcutPackages.clear()
            shortcutPackages.addAll(seeded)
            if (seeded != parsed || !alreadySeeded) {
                val editor = prefs.edit()
                    .putBoolean("favorites_seeded_v2", true)
                    .putString(
                        "tv_shortcut_packages",
                        seeded.joinToString("\n")
                    )
                for (app in KnownTvApps.defaults) {
                    if (!prefs.contains("tv_label_${app.packageName}")) {
                        editor.putString(
                            "tv_label_${app.packageName}", app.label
                        )
                    }
                }
                editor.apply()
            }
        } catch (error: Exception) {
            ErrorLog.recordCrash(this, error)
            shortcutPackages.clear()
            shortcutPackages.addAll(
                KnownTvApps.defaults.map { it.packageName }
            )
        }
    }

    private fun shortcutLabel(packageName: String): String {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        return prefs.getString("tv_label_$packageName", null)
            ?: KnownTvApps.labelFor(packageName)
            ?: packageName.substringAfterLast('.')
    }

    private fun saveShortcutOrder() {
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().putString("tv_shortcut_packages", shortcutPackages.joinToString("\n")).apply()
        renderShortcutStrip()
    }

    private fun renderShortcutStrip() {
        if (!::shortcutStrip.isInitialized) return
        shortcutStrip.removeAllViews()
        if (shortcutPackages.isEmpty()) {
            shortcutStrip.addView(
                makeText("أضف تطبيقاتك المفضلة من زر +", 10f, mutedColor),
                LinearLayout.LayoutParams(dp(220), dp(72))
            )
            return
        }
        shortcutPackages.forEach { packageName ->
            val label = shortcutLabel(packageName)
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = null
                isClickable = true
                isFocusable = true
                // Tap opens instantly. Long-press then drag reorders
                // (haptic + lifted look, saved immediately on drop);
                // long-press without dragging shows options/delete.
                val handler = Handler(Looper.getMainLooper())
                var dragging = false
                var moved = false
                var downX = 0f
                var dragDx = 0f
                var dragFromIndex = -1
                var dragTargetIndex = -1
                var longPress: Runnable? = null
                setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            dragDx = 0f
                            dragging = false
                            moved = false
                            dragFromIndex =
                                shortcutPackages.indexOf(packageName)
                            dragTargetIndex = dragFromIndex
                            val runnable = Runnable {
                                dragging = true
                                view.parent
                                    .requestDisallowInterceptTouchEvent(true)
                                view.performHapticFeedback(
                                    HapticFeedbackConstants.LONG_PRESS
                                )
                                view.scaleX = 1.08f
                                view.scaleY = 1.08f
                                view.elevation = dp(10).toFloat()
                                show("اسحب لترتيب المفضلة")
                            }
                            longPress = runnable
                            handler.postDelayed(runnable, 400)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (dragging) {
                                // Visual shift only during the drag;
                                // removing/re-adding the touched view
                                // mid-drag cancels the touch stream.
                                dragDx = event.rawX - downX
                                view.translationX = dragDx
                                val itemWidth = dp(70).toFloat()
                                val target = (dragFromIndex +
                                    kotlin.math.round(dragDx / itemWidth)
                                        .toInt())
                                    .coerceIn(
                                        0, shortcutPackages.lastIndex
                                    )
                                if (target != dragTargetIndex) {
                                    dragTargetIndex = target
                                    moved = target != dragFromIndex
                                    view.performHapticFeedback(
                                        HapticFeedbackConstants.KEYBOARD_TAP
                                    )
                                }
                                for (i in 0 until shortcutStrip.childCount) {
                                    if (i == dragFromIndex) continue
                                    val sibling =
                                        shortcutStrip.getChildAt(i)
                                    sibling.translationX = when {
                                        dragFromIndex < dragTargetIndex &&
                                            i in (dragFromIndex + 1)..dragTargetIndex ->
                                            -itemWidth
                                        dragTargetIndex < dragFromIndex &&
                                            i in dragTargetIndex until dragFromIndex ->
                                            itemWidth
                                        else -> 0f
                                    }
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            longPress?.let { handler.removeCallbacks(it) }
                            longPress = null
                            view.parent
                                .requestDisallowInterceptTouchEvent(false)
                            view.scaleX = 1f
                            view.scaleY = 1f
                            view.translationX = 0f
                            for (i in 0 until shortcutStrip.childCount) {
                                shortcutStrip.getChildAt(i).translationX = 0f
                            }
                            when {
                                dragging && moved &&
                                    event.actionMasked ==
                                    MotionEvent.ACTION_UP -> {
                                    val reordered = FavoritesLogic.moveTo(
                                        shortcutPackages.toList(),
                                        packageName,
                                        dragTargetIndex
                                    )
                                    shortcutPackages.clear()
                                    shortcutPackages.addAll(reordered)
                                    saveShortcutOrder()
                                    show("حُفظ ترتيب المفضلة")
                                }
                                dragging && !moved ->
                                    showShortcutOptions(packageName, label)
                                event.actionMasked == MotionEvent.ACTION_UP ->
                                    launchTvApp(packageName)
                            }
                            dragging = false
                            true
                        }
                        else -> false
                    }
                }
            }
            item.addView(appIconView(packageName, 58))
            item.addView(makeText(label, 10f, whiteColor, true).apply {
                includeFontPadding = true
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(dp(66), dp(20)).apply { topMargin = dp(3) })
            shortcutStrip.addView(item, LinearLayout.LayoutParams(dp(66), dp(82)).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        val addItem = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "إضافة تطبيق للمفضلة"
            setOnClickListener { showAddTvAppsDialog() }
            addView(makeText("+", 26f, accentColor, true).apply {
                background = shape(Color.rgb(24, 23, 20), 16, goldStroke())
            }, LinearLayout.LayoutParams(dp(58), dp(58)))
            addView(makeText("إضافة", 10f, mutedColor, true),
                LinearLayout.LayoutParams(dp(66), dp(20)).apply {
                    topMargin = dp(3)
                })
        }
        shortcutStrip.addView(addItem, LinearLayout.LayoutParams(dp(66), dp(82)).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
    }

    private var isLoadingTvApps = false

    private fun loadAvailableTvApps(onComplete: () -> Unit) {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("wifi_adb_paired", false)) {
            showWifiSetupNeededDialog("الشاشة غير مقترنة عبر Wi-Fi بعد.")
            return
        }
        val hostAddress = prefs.getString("wifi_host", null)
        if (hostAddress.isNullOrBlank()) {
            show("بيانات اتصال التلفزيون غير مكتملة")
            return
        }
        if (isLoadingTvApps) return
        isLoadingTvApps = true
        availableTvApps.clear()
        show("جارٍ اكتشاف التطبيقات وجلبها واحداً تلو الآخر...")
        activityScope.launch {
            try {
                val count = TvAppsManager(this@MainActivity).downloadLaunchableApps(
                    hostAddress,
                    File(cacheDir, "tv_app_apks")
                ) { remote ->
                    withContext(Dispatchers.Main) {
                        try {
                            val archive = packageManager.getPackageArchiveInfo(
                                remote.apkFile.absolutePath,
                                0
                            )
                            val appInfo = archive?.applicationInfo
                            val label = if (appInfo != null) {
                                appInfo.sourceDir = remote.apkFile.absolutePath
                                appInfo.publicSourceDir = remote.apkFile.absolutePath
                                appInfo.loadLabel(packageManager).toString()
                            } else {
                                remote.packageName.substringAfterLast('.')
                            }
                            val iconFile = shortcutIconFile(remote.packageName)
                            if (!iconFile.exists() && appInfo != null) {
                                val drawable = runCatching {
                                    appInfo.loadIcon(packageManager)
                                }.getOrNull()
                                if (drawable != null) {
                                    FileOutputStream(iconFile).use { output ->
                                        drawableToBitmap(drawable).compress(
                                            Bitmap.CompressFormat.PNG, 100, output
                                        )
                                    }
                                }
                            }
                            prefs.edit()
                                .putString("tv_label_${remote.packageName}", label)
                                .putString("tv_component_${remote.packageName}", remote.component)
                                .apply()
                            availableTvApps.add(TvAppEntry(remote.packageName, label, iconFile))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Keep the app entry even when Android cannot decode its icon.
                            val label = remote.packageName.substringAfterLast('.')
                            prefs.edit()
                                .putString("tv_label_${remote.packageName}", label)
                                .putString("tv_component_${remote.packageName}", remote.component)
                                .apply()
                            availableTvApps.add(
                                TvAppEntry(remote.packageName, label, shortcutIconFile(remote.packageName))
                            )
                        }
                    }
                }
                availableTvApps.sortBy { it.label.lowercase() }
                renderShortcutStrip()
                onComplete()
                show("تم العثور على $count تطبيق")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showWifiSetupNeededDialog(
                    "تعذر جلب تطبيقات الشاشة: ${error.message ?: "خطأ غير معروف"}"
                )
            } finally {
                isLoadingTvApps = false
            }
        }
    }

    private fun showAddTvAppsDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        // Deleted defaults can always be re-added, even before an ADB
        // sync discovers the TV's apps.
        val missingDefaults = KnownTvApps.defaults
            .filter { FavoritesLogic.add(shortcutPackages, it.packageName) != null }
            .map { TvAppEntry(it.packageName, it.label, shortcutIconFile(it.packageName)) }
        if (missingDefaults.isEmpty() && availableTvApps.isEmpty() &&
            (!prefs.getBoolean("wifi_adb_paired", false) ||
                prefs.getString("wifi_host", null).isNullOrBlank())
        ) {
            showWifiSetupNeededDialog(
                "إضافة تطبيقات الشاشة للمفضلة تحتاج اكتشافها عبر Wireless ADB أولاً."
            )
            return
        }
        if (availableTvApps.isEmpty() && missingDefaults.isEmpty()) {
            loadAvailableTvApps { showAddTvAppsDialog() }
            return
        }
        val remaining = (missingDefaults + availableTvApps).distinctBy {
            KnownTvApps.byPackage(it.packageName)?.packageName ?: it.packageName
        }.filterNot {
            FavoritesLogic.add(shortcutPackages, it.packageName) == null
        }
        if (remaining.isEmpty()) {
            show("أضفت جميع تطبيقات الشاشة المتاحة بالفعل")
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderList(query: String) {
            listContainer.removeAllViews()
            val filtered = remaining.filter {
                query.isBlank() ||
                    it.label.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
            if (filtered.isEmpty()) {
                listContainer.addView(
                    makeText("لا نتائج مطابقة", 12f, mutedColor),
                    LinearLayout.LayoutParams(-1, dp(44))
                )
                return
            }
            filtered.forEach { app ->
                val row = horizontalRow().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(5), dp(4), dp(5), dp(4))
                    isClickable = true
                }
                row.setOnClickListener {
                    val updated = FavoritesLogic.add(
                        shortcutPackages.toList(), app.packageName
                    )
                    if (updated == null) {
                        show("${app.label} موجود في المفضلة بالفعل")
                    } else {
                        shortcutPackages.clear()
                        shortcutPackages.addAll(updated)
                        saveShortcutOrder()
                        show("تمت إضافة ${app.label} للمفضلة")
                    }
                    row.isEnabled = false
                    row.alpha = 0.4f
                }
                row.addView(
                    appIconView(app.packageName, 38),
                    LinearLayout.LayoutParams(dp(42), dp(42))
                )
                row.addView(makeText(app.label, 13f, whiteColor, true).apply {
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    maxLines = 1
                }, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                    setMargins(dp(10), 0, dp(6), 0)
                })
                row.addView(
                    makeText("+", 23f, accentColor, true),
                    LinearLayout.LayoutParams(dp(34), dp(42))
                )
                listContainer.addView(row, LinearLayout.LayoutParams(-1, dp(50)))
            }
        }
        val search = EditText(this).styleGold().apply {
            hint = "ابحث عن تطبيق"
            setSingleLine(true)
            textSize = 15f
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) {}
                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) {
                    renderList(s?.toString()?.trim().orEmpty())
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        content.addView(search, LinearLayout.LayoutParams(-1, dp(50)))
        content.addView(ScrollView(this).apply { addView(listContainer) },
            LinearLayout.LayoutParams(-1, dp(380)))
        renderList("")
        themedBuilder()
            .setTitle("اختر تطبيقاً من الشاشة")
            .setView(content)
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showManageShortcutsDialog() {
        if (shortcutPackages.isEmpty()) {
            show("لا توجد اختصارات لترتيبها")
            return
        }
        // Charcoal/gold like every dialog: explicit charcoal content
        // background, not the system gray panel.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.TRANSPARENT)
        }
        content.addView(
            makeText(
                "اسحب مقبض ☰ لترتيب الاختصارات، ويُحفظ الترتيب فوراً",
                12f, mutedColor, true
            ).apply { setPadding(0, dp(4), 0, dp(8)) },
            LinearLayout.LayoutParams(-1, -2)
        )
        val rowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(rowsContainer, LinearLayout.LayoutParams(-1, -2))
        lateinit var manageDialog: AlertDialog

        fun renderRows() {
            rowsContainer.removeAllViews()
            val rowHeight = dp(56)
            shortcutPackages.toList().forEachIndexed { index, packageName ->
                val row = horizontalRow().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = shape(Color.rgb(34, 33, 30), 16, goldStroke())
                    setPadding(dp(8), 0, dp(8), 0)
                }
                // Drag handle: press and drag vertically to reorder.
                // Rows are only shifted visually during the drag and
                // the order is committed on release: re-rendering the
                // rows mid-drag destroyed the touched handle and
                // cancelled the touch stream, so dragging never worked.
                val handle = makeText("☰", 24f, accentColor, true)
                var dragStartY = 0f
                var dragFromIndex = index
                var dragTargetIndex = index
                handle.setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dragStartY = event.rawY
                            dragFromIndex =
                                shortcutPackages.indexOf(packageName)
                            dragTargetIndex = dragFromIndex
                            row.elevation = dp(8).toFloat()
                            row.alpha = 0.92f
                            view.parent
                                .requestDisallowInterceptTouchEvent(true)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dy = event.rawY - dragStartY
                            row.translationY = dy
                            val target = (dragFromIndex +
                                kotlin.math.round(dy / rowHeight).toInt())
                                .coerceIn(0, shortcutPackages.lastIndex)
                            if (target != dragTargetIndex) {
                                dragTargetIndex = target
                                view.performHapticFeedback(
                                    HapticFeedbackConstants.KEYBOARD_TAP
                                )
                            }
                            // Shift siblings out of the way visually.
                            for (i in 0 until rowsContainer.childCount) {
                                if (i == dragFromIndex) continue
                                val sibling = rowsContainer.getChildAt(i)
                                sibling.translationY = when {
                                    dragFromIndex < dragTargetIndex &&
                                        i in (dragFromIndex + 1)..dragTargetIndex ->
                                        -rowHeight.toFloat()
                                    dragTargetIndex < dragFromIndex &&
                                        i in dragTargetIndex until dragFromIndex ->
                                        rowHeight.toFloat()
                                    else -> 0f
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            view.parent
                                .requestDisallowInterceptTouchEvent(false)
                            row.translationY = 0f
                            row.elevation = 0f
                            row.alpha = 1f
                            if (event.actionMasked ==
                                MotionEvent.ACTION_UP &&
                                dragTargetIndex != dragFromIndex
                            ) {
                                val moved = FavoritesLogic.moveTo(
                                    shortcutPackages.toList(),
                                    packageName,
                                    dragTargetIndex
                                )
                                shortcutPackages.clear()
                                shortcutPackages.addAll(moved)
                                saveShortcutOrder()
                            }
                            // Rebuild after this touch finishes:
                            // removing the touched handle mid-dispatch
                            // crashed the app while dragging.
                            rowsContainer.post { renderRows() }
                            true
                        }
                        else -> false
                    }
                }
                row.addView(handle, LinearLayout.LayoutParams(dp(52), dp(52)))
                row.addView(
                    appIconView(packageName, 34),
                    LinearLayout.LayoutParams(dp(42), dp(52))
                )
                row.addView(
                    makeText(shortcutLabel(packageName), 13f, whiteColor, true)
                        .apply {
                            gravity = Gravity.CENTER_VERTICAL or Gravity.START
                            maxLines = 1
                        },
                    LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                        setMargins(dp(8), 0, dp(6), 0)
                    }
                )
                val deleteButton = makeButton("×") {
                    shortcutPackages.remove(packageName)
                    saveShortcutOrder()
                    if (shortcutPackages.isEmpty()) {
                        manageDialog.dismiss()
                        show("تم حذف جميع الاختصارات")
                    } else {
                        renderRows()
                    }
                }.apply {
                    textSize = 18f
                    background = shape(Color.rgb(42, 42, 48), 14, goldStroke())
                    setTextColor(accentColor)
                }
                row.addView(
                    deleteButton,
                    LinearLayout.LayoutParams(dp(44), dp(44))
                )
                rowsContainer.addView(
                    row,
                    LinearLayout.LayoutParams(-1, rowHeight).apply {
                        setMargins(0, dp(3), 0, dp(3))
                    }
                )
            }
        }
        renderRows()
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(content)
        }
        manageDialog = themedBuilder()
            .setTitle("ترتيب وحذف الاختصارات")
            .setView(scroll)
            .setNegativeButton("تم", null)
            .create()
        manageDialog.show()
        manageDialog.window?.setBackgroundDrawable(
            shape(Color.rgb(23, 23, 27), 20, goldStroke())
        )
    }

    /**
     * ADB fallback for keys HID may not deliver on every TV (power via
     * long-press, apps drawer). Needs Wireless debugging paired.
     */
    private fun sendAdbKeyEvent(keyCode: Int, label: String) {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val hostAddress = prefs.getString("wifi_host", null)
        if (!prefs.getBoolean("wifi_adb_paired", false) ||
            hostAddress.isNullOrBlank()
        ) {
            showWifiSetupNeededDialog(
                "بديل $label عبر ADB يحتاج إقران الشاشة عبر Wi-Fi أولاً."
            )
            return
        }
        show("جارٍ إرسال $label عبر ADB...")
        activityScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    TvAppsManager(this@MainActivity).shellCommand(
                        hostAddress, "input keyevent $keyCode"
                    )
                }
                show("تم إرسال $label عبر ADB")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                show(
                    "تعذر إرسال $label عبر ADB: " +
                        (error.message ?: "خطأ غير معروف")
                )
            }
        }
    }

    /**
     * Push-to-talk: streams the phone microphone (PCM 16-bit mono 8 kHz)
     * to the TV assistant over the Android TV Remote protocol. Audio is
     * streamed live, never recorded or stored, and the microphone stops
     * the moment the finger lifts or the app leaves the foreground.
     */
    private fun startVoiceTalk() {
        if (voiceTalking) return
        if (!atvRemote.isPaired) {
            showAtvPairingDialog()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO), 101
            )
            show("اسمح بالميكروفون ثم اضغط مطوّلاً على 🎙 وتحدث")
            return
        }
        voiceTalking = true
        assistantButtonRef?.background = centeredIconBackground(
            accentColor, accentColor, assistantIconDrawable(46),
            radius = 44, iconSize = 46
        )
        status.text = "جارٍ الاستماع… تحدث الآن"
        status.setTextColor(accentColor)
        activityScope.launch {
            var recorder: android.media.AudioRecord? = null
            try {
                withContext(Dispatchers.IO) {
                    atvRemote.startVoice()
                    val minBuffer = android.media.AudioRecord.getMinBufferSize(
                        8000,
                        android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT
                    )
                    @SuppressLint("MissingPermission")
                    val audioRecord = android.media.AudioRecord(
                        android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        8000,
                        android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuffer, 16 * 1024)
                    )
                    recorder = audioRecord
                    check(
                        audioRecord.state ==
                            android.media.AudioRecord.STATE_INITIALIZED
                    ) { "تعذر فتح ميكروفون الهاتف" }
                    audioRecord.startRecording()
                    val chunker = VoiceChunker()
                    val buffer = ByteArray(2048)
                    while (voiceTalking) {
                        val read = audioRecord.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            chunker.offer(buffer, read).forEach {
                                atvRemote.sendVoiceChunk(it)
                            }
                        } else if (read < 0) {
                            break
                        }
                    }
                    chunker.flush()?.let { atvRemote.sendVoiceChunk(it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                show(
                    "تعذر التحدث لمساعد Google: " +
                        (error.message ?: "خطأ غير معروف")
                )
            } finally {
                voiceTalking = false
                try {
                    recorder?.stop()
                } catch (_: Exception) {
                }
                recorder?.release()
                withContext(Dispatchers.IO) { atvRemote.endVoice() }
                assistantButtonRef?.background = centeredIconBackground(
                    Color.rgb(24, 23, 20), accentColor,
                    assistantIconDrawable(46), radius = 44, iconSize = 46
                )
                renderConnectionState()
            }
        }
    }

    private fun stopVoiceTalk() {
        voiceTalking = false
    }


    /**
     * Pairing code read automatically from the TV screen through the
     * companion: the user never types a code or a port, like Google
     * Home. Blocking; call from IO. Null when no code appears in time.
     */
    private fun fetchPairingCodeFromCompanion(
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
    private fun showAtvPairingDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val host = atvRemote.pairedHost ?: prefs.getString("wifi_host", null)
        if (host.isNullOrBlank()) {
            themedBuilder()
                .setTitle("اتصال واحد أولاً")
                .setMessage(
                    "اضغط زر الاتصال الواحد وسيتم ربط كل الخدمات، " +
                        "ومنها مساعد Google، دون إدخال أي بيانات يدوياً."
                )
                .setPositiveButton("اتصال واحد") { _, _ -> connectEverything() }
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

    private fun startAtvPairing(host: String) {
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

    /**
     * Opens Google Assistant on the TV. Preferred path is the paired
     * Wireless ADB keyevent KEYCODE_VOICE_ASSIST (231), falling back to
     * KEYCODE_ASSIST (219); without ADB it sends the HID Consumer Voice
     * Command usage. Only one path fires, so the assistant never opens
     * twice. Voice input itself uses the TV/its remote microphone: HID
     * does not carry phone audio.
     */
    private fun openGoogleAssistant() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val hostAddress = prefs.getString("wifi_host", null)
        if (!prefs.getBoolean("wifi_adb_paired", false) ||
            hostAddress.isNullOrBlank()
        ) {
            if (!wifiKeyEvent(231)) wifiUnavailable()
            return
        }
        show("جارٍ فتح مساعد Google على الشاشة...")
        activityScope.launch {
            var lastError: Exception? = null
            for (keyCode in listOf(231, 219)) {
                try {
                    withContext(Dispatchers.IO) {
                        TvAppsManager(this@MainActivity).shellCommand(
                            hostAddress, "input keyevent $keyCode"
                        )
                    }
                    show("تم فتح مساعد Google على الشاشة")
                    return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastError = error
                }
            }
            if (!wifiKeyEvent(231)) {
                showWifiSetupNeededDialog(
                    "تعذر فتح مساعد Google عبر Wi-Fi (" +
                        (lastError?.message ?: "خطأ غير معروف") +
                        "). تحقق أن الشاشة على نفس شبكة Wi-Fi."
                )
            }
        }
    }

    private fun openTvAppsDrawer() {
        // KEYCODE_ALL_APPS (284) opens the TV apps drawer where supported.
        sendAdbKeyEvent(284, "درج التطبيقات APPS")
    }

    private fun showWifiSetupNeededDialog(reason: String) {
        themedBuilder()
            .setTitle("يلزم إعداد Wi-Fi بالشاشة")
            .setMessage(
                reason + "\n\nفتح التطبيقات من المفضلة يعمل عبر Wireless ADB، " +
                    "فيحتاج تفعيل «تصحيح الأخطاء اللاسلكي» على الشاشة مرة " +
                    "واحدة ثم الضغط على زر الاتصال الواحد على نفس شبكة Wi-Fi. " +
                    "تصحيح USB غير لازم لهذا المسار."
            )
            .setPositiveButton("اتصال واحد") { _, _ -> connectEverything() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showShortcutOptions(packageName: String, label: String) {
        val options = mutableListOf("فتح على الشاشة", "حذف من المفضلة", "ترتيب المفضلة")
        if (isShahidPackage(packageName)) {
            options.add(1, "فتح ثم إيقاف تصحيح Wi-Fi (خيار إضافي)")
        }
        themedBuilder()
            .setTitle(label)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "فتح على الشاشة" -> launchTvApp(packageName)
                    "فتح ثم إيقاف تصحيح Wi-Fi (خيار إضافي)" ->
                        launchTvApp(packageName, disableWirelessDebuggingAfter = true)
                    "حذف من المفضلة" -> {
                        shortcutPackages.clear()
                        shortcutPackages.addAll(
                            FavoritesLogic.remove(shortcutPackages.toList(), packageName)
                        )
                        saveShortcutOrder()
                        show("تم حذف $label من المفضلة")
                    }
                    "ترتيب المفضلة" -> showManageShortcutsDialog()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    /** Single tap opens the app directly on the TV, Shahid included. */
    private fun launchTvApp(
        packageName: String,
        disableWirelessDebuggingAfter: Boolean = false
    ) {
        val label = shortcutLabel(packageName)
        if (companionTarget() != null && !disableWirelessDebuggingAfter) {
            show("جارٍ فتح $label على الشاشة...")
            companionCommand(
                CompanionClient.buildCommand("launch", pkg = packageName)
            ) { ok, msg ->
                if (ok) show("تم فتح $label على الشاشة")
                else show("تعذر فتح $label عبر المرافق: $msg")
            }
            return
        }
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val hostAddress = prefs.getString("wifi_host", null)
        if (!prefs.getBoolean("wifi_adb_paired", false) ||
            hostAddress.isNullOrBlank()
        ) {
            showWifiSetupNeededDialog(
                "الشاشة غير مقترنة عبر Wi-Fi بعد، فلا يمكن فتح $label من المفضلة."
            )
            return
        }
        val component = prefs.getString("tv_component_$packageName", null)
        show("جارٍ فتح $label على الشاشة...")
        activityScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    TvAppsManager(this@MainActivity).launchApp(
                        hostAddress, packageName, component,
                        disableWirelessDebuggingAfter
                    )
                }
                show(
                    if (disableWirelessDebuggingAfter) {
                        "تم فتح $label وإيقاف تصحيح Wi-Fi. أعد تفعيله يدوياً " +
                            "من الشاشة لاستخدام المفضلة لاحقاً"
                    } else {
                        "تم فتح $label على الشاشة"
                    }
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                themedBuilder()
                    .setTitle("تعذر فتح $label")
                    .setMessage(
                        (error.message ?: "خطأ غير معروف") +
                            "\n\nتأكد أن «تصحيح الأخطاء اللاسلكي» مفعّل على " +
                            "الشاشة وأن الهاتف والشاشة على نفس شبكة Wi-Fi."
                    )
                    .setPositiveButton("إعداد Wi-Fi") { _, _ ->
                        showWirelessAdbDialog()
                    }
                    .setNegativeButton("إغلاق", null)
                    .show()
            }
        }
    }

    /**
     * Restore the last chosen mode (touch/nav/air) on entry and on
     * every return to the app. Air used to fall back to touch
     * because stopping its sensor on pause also switched the mode.
     */
    private fun restoreSavedControlMode() {
        val saved = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        ).getString("control_mode", null)
        setControlMode(ControlModeStore.restore(saved, shahidMode))
    }

    override fun onResume() {
        super.onResume()
        if (::modeAirButton.isInitialized) {
            restoreSavedControlMode()
        }
        if (!companionConnected &&
            System.currentTimeMillis() - lastAutoConnectAt > 30_000
        ) {
            autoConnectOnOpen()
        }
    }

    private fun setControlMode(requested: ControlMode) {
        val mode = if (shahidMode) ControlMode.NAV else requested
        if (mode == ControlMode.AIR && !airMouseEnabled) {
            // Try to start now; if not connected yet the air UI still
            // shows and the sensor starts on connection, so restoring
            // the saved air mode never falls back to touch.
            startAirMouseSensor()
        }
        if (mode != ControlMode.AIR && airMouseEnabled) {
            stopAirMouseSensor()
        }
        controlMode = mode
        if (!shahidMode) {
            getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
                .edit().putString("control_mode", mode.name).apply()
        }
        touchControlLayout.visibility =
            if (mode == ControlMode.NAV) View.GONE else View.VISIBLE
        navPad.visibility =
            if (mode == ControlMode.NAV) View.VISIBLE else View.GONE
        if (::airControlsRow.isInitialized) {
            airControlsRow.visibility =
                if (mode == ControlMode.AIR) View.VISIBLE else View.GONE
        }
        if (mode != ControlMode.AIR && mouseButtonsHeld != 0) {
            mouseButtonsHeld = 0
            sendMouse(0, 0, 0, 0)
        }
        touchPad.text = if (mode == ControlMode.AIR) {
            "وجّه الهاتف وحرّكه لتحريك المؤشر\nوالمس السطح للنقر عند موضع المؤشر"
        } else {
            ""
        }
        refreshModeSwitch()
    }

    private fun handleTouchPad(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.parent.requestDisallowInterceptTouchEvent(true)
                lastTouchX = event.x
                lastTouchY = event.y
                touchDownX = event.x
                touchDownY = event.y
                touchMoved = false
                touchRemainderX = 0f
                touchRemainderY = 0f
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (controlMode == ControlMode.AIR) {
                    // Air surface: movement comes from pointing the
                    // phone; touching only marks a tap, never drags.
                    if (abs(event.x - touchDownX) > touchSlop ||
                        abs(event.y - touchDownY) > touchSlop
                    ) {
                        touchMoved = true
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                    return true
                }
                val rawX =
                    (event.x - lastTouchX) * 1.8f + touchRemainderX
                val rawY =
                    (event.y - lastTouchY) * 1.8f + touchRemainderY

                val dx = rawX.toInt()
                val dy = rawY.toInt()

                touchRemainderX = rawX - dx
                touchRemainderY = rawY - dy

                if (abs(event.x - touchDownX) > touchSlop ||
                    abs(event.y - touchDownY) > touchSlop
                ) {
                    touchMoved = true
                }

                if (dx != 0 || dy != 0) {
                    sendMouse(dx, dy, 0, 0)
                }

                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }

            MotionEvent.ACTION_UP -> {
                view.parent.requestDisallowInterceptTouchEvent(false)

                if (!touchMoved) {
                    clickInApp()
                }

                view.performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                sendMouse(0, 0, 0, 0)
                touchMoved = true
                return true
            }
        }
        return true
    }

    private fun handleVerticalScroll(
        view: View,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                verticalScrollLastY = event.y
                verticalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                // Natural scrolling: content follows the finger, like a
                // phone. Dragging down scrolls content down.
                val delta = event.y - verticalScrollLastY
                if (delta != 0f && view.height > 0) {
                    // Real page scroll: the page follows the finger by
                    // the same fraction of the screen, continuously.
                    sendVerticalScroll(delta / view.height * 0.9f)
                }

                verticalScrollLastY = event.y
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun handleHorizontalScroll(
        view: View,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                horizontalScrollLastX = event.x
                horizontalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val delta = event.x - horizontalScrollLastX
                if (delta != 0f && view.width > 0) {
                    sendHorizontalScroll(delta / view.width * 0.9f)
                }

                horizontalScrollLastX = event.x
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private var pendingScrollX = 0f
    private var pendingScrollY = 0f
    private var scrollFlushScheduled = false
    private var scrollGuidanceShown = false
    private val scrollHandler = Handler(Looper.getMainLooper())

    /**
     * Scrolling that works inside TV apps (Shahid/YouTube ignore the
     * HID wheel): companion dispatchGesture when available, coalesced
     * so fast drags send one gesture; otherwise direction keys, which
     * move focus through app lists. Natural direction throughout:
     * content follows the finger.
     */
    private var hidWheelRemainderY = 0f
    private var hidWheelRemainderX = 0f

    /**
     * Bluetooth HID wheel/pan scrolling -- the path Ahmad confirmed
     * works over Bluetooth. Kept intact: used whenever the companion
     * gesture is unavailable or unconfirmed, before direction keys.
     * Natural direction: content follows the finger.
     */
    private fun hidWheelScroll(vertical: Boolean, fraction: Float): Boolean {
        if (!hidConnected() || shahidMode) return false
        if (vertical) {
            hidWheelRemainderY += fraction * 12f
            val steps = hidWheelRemainderY.toInt()
            if (steps == 0) return true
            hidWheelRemainderY -= steps
            sendMouse(0, 0, 0, steps.coerceIn(-10, 10))
        } else {
            hidWheelRemainderX += fraction * 12f
            val steps = hidWheelRemainderX.toInt()
            if (steps == 0) return true
            hidWheelRemainderX -= steps
            sendMouse(0, 0, 0, 0, pan = (-steps).coerceIn(-10, 10))
        }
        return true
    }

    private fun sendVerticalScroll(fraction: Float) {
        if (fraction == 0f) return
        if (hidWheelScroll(vertical = true, fraction)) return
        if (companionTarget() != null) {
            pendingScrollY += fraction
            scheduleScrollFlush()
            return
        }
        if (hidWheelScroll(vertical = true, fraction)) return
        // Last-resort fallback only, with guidance: direction keys move
        // focus, they are not real page scrolling.
        scrollByKeys(vertical = true, steps = if (fraction > 0) 1 else -1)
        showCompanionNeededOnce("التمرير الحقيقي للصفحة")
    }

    private fun scheduleScrollFlush() {
        if (scrollFlushScheduled) return
        scrollFlushScheduled = true
        scrollHandler.postDelayed({
            scrollFlushScheduled = false
            val dx = pendingScrollX
            val dy = pendingScrollY
            pendingScrollX = 0f
            pendingScrollY = 0f
            if (dx != 0f) {
                companionCommand(
                    CompanionClient.buildCommand(
                        "swipe",
                        percent = (dx * 100).toInt().coerceIn(-60, 60)
                    )
                ) { ok, _ ->
                    if (!ok && !hidWheelScroll(vertical = false, dx)) {
                        scrollByKeys(
                            vertical = false,
                            steps = if (dx > 0) 1 else -1
                        )
                        showCompanionNeededOnce("التمرير الحقيقي للصفحة")
                    }
                }
            }
            if (dy != 0f) {
                companionCommand(
                    CompanionClient.buildCommand(
                        "swipe", text = "v",
                        percent = (dy * 100).toInt().coerceIn(-60, 60)
                    )
                ) { ok, _ ->
                    if (!ok && !hidWheelScroll(vertical = true, dy)) {
                        scrollByKeys(
                            vertical = true,
                            steps = if (dy > 0) 1 else -1
                        )
                        showCompanionNeededOnce("التمرير الحقيقي للصفحة")
                    }
                }
            }
        }, 50)
    }

    /**
     * Direction-key scrolling, which moves focus through app lists
     * (Shahid/YouTube ignore HID wheel and AC Pan). Natural direction:
     * content follows the finger, so dragging right moves focus left.
     * HID key usages: right 0x4F, left 0x50, down 0x51, up 0x52.
     * ADB keyevents: left 21, right 22, up 19, down 20.
     */
    private fun scrollByKeys(vertical: Boolean, steps: Int) {
        if (steps == 0) return
        val hidCode: Int
        val adbCode: Int
        if (vertical) {
            hidCode = if (steps > 0) 0x52 else 0x51
            adbCode = if (steps > 0) 19 else 20
        } else {
            hidCode = if (steps > 0) 0x50 else 0x4F
            adbCode = if (steps > 0) 21 else 22
        }
        repeat(kotlin.math.abs(steps).coerceIn(1, 2)) {
            when {
                hidConnected() -> sendKey(hidCode)
                adbHost() != null -> adbShell("input keyevent $adbCode")
                else -> sendKey(hidCode)
            }
        }
    }

    private fun sendHorizontalScroll(fraction: Float) {
        if (fraction == 0f) return
        if (hidWheelScroll(vertical = false, fraction)) return
        if (companionTarget() != null) {
            pendingScrollX += fraction
            scheduleScrollFlush()
            return
        }
        if (hidWheelScroll(vertical = false, fraction)) return
        scrollByKeys(
            vertical = false, steps = if (fraction > 0) 1 else -1
        )
        showCompanionNeededOnce("التمرير الحقيقي للصفحة")
    }

    private fun holdKeyButton(
        parent: LinearLayout,
        value: String,
        weight: Float = 1f,
        code: Int
    ): TextView {
        val button = makeButton(value) {}.apply { textSize = 11f }

        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        )

        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> sendKeyDown(code)
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> sendKeyUp()
            }
            true
        }

        return button
    }

    private fun holdConsumerButton(
        parent: LinearLayout,
        value: String,
        usage: Int,
        weight: Float = 1f
    ): TextView {
        val button = makeButton(value) {}.apply { textSize = 11f }

        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        )

        // True hold: the consumer usage stays pressed for the whole touch
        // (so a long-press on Home reaches the TV as a long-press), with no
        // click/long-click listener competing with the touch handler.
        button.setOnClickListener(null)
        button.isLongClickable = false
        val handler = Handler(Looper.getMainLooper())
        var longPressFeedback: Runnable? = null
        val holdTouch = View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sendConsumerDown(usage)
                    val feedback = Runnable {
                        view.performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS
                        )
                        button.background = shape(accentColor, 18, accentColor)
                        button.setTextColor(Color.rgb(24, 20, 10))
                        show("ضغط مطوّل مسجّل — الزر ما زال مضغوطاً على الشاشة")
                    }
                    longPressFeedback = feedback
                    handler.postDelayed(
                        feedback,
                        ViewConfiguration.getLongPressTimeout().toLong()
                    )
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    longPressFeedback?.let { handler.removeCallbacks(it) }
                    longPressFeedback = null
                    button.background = null
                    button.setTextColor(accentColor)
                    sendConsumerUp()
                }
            }
            true
        }
        button.tag = holdTouch
        button.setOnTouchListener(holdTouch)

        return button
    }

    /**
     * Long-press + clear horizontal drag reorders a bottom-bar item.
     * Home is protected: a stationary long-press stays sent to the TV
     * as a long-press; dragging only starts after the long-press
     * timeout AND a clear movement, with haptic + visual signal, and
     * the consumer press is released before reordering begins.
     */
    private fun attachBottomDrag(
        bar: LinearLayout,
        item: TextView,
        id: String,
        order: MutableList<String>,
        onReordered: () -> Unit
    ) {
        val previousTouch = item.tag as? View.OnTouchListener
        var downX = 0f
        var downTime = 0L
        var dragging = false
        item.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downTime = event.eventTime
                    dragging = false
                    previousTouch?.onTouch(view, event)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val heldLongEnough =
                        event.eventTime - downTime >=
                            ViewConfiguration.getLongPressTimeout()
                    val movedClearly =
                        kotlin.math.abs(event.rawX - downX) > dp(28)
                    if (!dragging && heldLongEnough && movedClearly) {
                        dragging = true
                        if (id == "home") sendConsumerUp()
                        view.performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS
                        )
                        item.background =
                            shape(accentColor, 18, accentColor)
                        item.setTextColor(Color.rgb(24, 20, 10))
                        show("اسحب لترتيب الزر ثم اتركه")
                    }
                    if (dragging) {
                        val slotWidth = bar.width / order.size.coerceAtLeast(1)
                        if (slotWidth > 0) {
                            val target = ((event.rawX - bar.left) / slotWidth)
                                .toInt().coerceIn(0, order.lastIndex)
                            val current = order.indexOf(id)
                            if (target != current) {
                                order.removeAt(current)
                                order.add(target, id)
                                onReordered()
                            }
                        }
                        true
                    } else {
                        previousTouch?.onTouch(view, event)
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        item.background = null
                        onReordered()
                        true
                    } else {
                        previousTouch?.onTouch(view, event)
                        false
                    }
                }
                else -> {
                    previousTouch?.onTouch(view, event)
                    false
                }
            }
        }
    }

    private var consumerDownUsage: Int? = null
    private var consumerDownAt: Long = 0L

    /**
     * Bluetooth is the primary remote path: buttons, volume, mouse,
     * air mouse and touchpad go over Bluetooth HID first. Wi-Fi
     * assists with the advanced features (companion, Arabic typing,
     * favorites, assistant voice, files, sharing) and carries keys
     * only when Bluetooth is down. Both stay connected together.
     */
    private fun hidKey(code: Int, modifier: Int = 0): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        val down = hidService?.sendReport(
            device, 2,
            byteArrayOf(modifier.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0)
        ) == true
        val up = hidService?.sendReport(device, 2, ByteArray(8)) == true
        return down && up
    }

    private fun hidConsumer(usage: Int): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        val down = hidService?.sendReport(
            device, 3,
            byteArrayOf((usage and 0xFF).toByte(), (usage shr 8).toByte())
        ) == true
        val up = hidService?.sendReport(
            device, 3, byteArrayOf(0, 0)
        ) == true
        return down && up
    }

    private fun hidConsumerDown(usage: Int): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        return hidService?.sendReport(
            device, 3,
            byteArrayOf((usage and 0xFF).toByte(), (usage shr 8).toByte())
        ) == true
    }

    private fun hidConsumerUp(): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        return hidService?.sendReport(device, 3, byteArrayOf(0, 0)) == true
    }
    private fun wifiKeyEvent(code: Int, longPress: Boolean = false): Boolean {
        if (atvRemote.isPaired) {
            activityScope.launch(Dispatchers.IO) {
                runCatching { atvRemote.sendKey(code, longPress) }
            }
            return true
        }
        if (adbHost() != null) {
            adbShell(
                if (longPress) "input keyevent --longpress $code"
                else "input keyevent $code"
            )
            return true
        }
        val name = when (code) {
            3 -> "home"; 4 -> "back"; 187 -> "recents"
            23, 66 -> "ok"; 85 -> "play_pause"; 87 -> "next"
            88 -> "prev"; 86 -> "stop"; 231, 219 -> "assistant"
            else -> null
        }
        return name != null && companionKey(name)
    }

    private fun wifiUnavailable() {
        show("اتصل بالشاشة عبر Wi-Fi أولاً بزر الاتصال")
        autoConnectOnOpen()
    }

    private fun sendKeyDown(code: Int) {
        // Bluetooth primary: OK is held over HID for the whole touch,
        // so a long press reaches the TV as a real long press.
        consumerDownUsage = code
        consumerDownAt = System.currentTimeMillis()
        val device = host
        if (device != null && hidService?.isConnected(device) == true) {
            hidService?.sendReport(
                device, 2,
                byteArrayOf(0, 0, code.toByte(), 0, 0, 0, 0, 0)
            )
        }
    }

    private fun sendKeyUp() {
        val code = consumerDownUsage ?: return
        consumerDownUsage = null
        val device = host
        if (device != null && hidService?.isConnected(device) == true) {
            hidService?.sendReport(device, 2, ByteArray(8))
        } else if (code == 0x28) {
            sendKey(0x28)
        }
    }

    private fun sendConsumerDown(usage: Int) {
        consumerDownUsage = usage
        consumerDownAt = System.currentTimeMillis()
        // Bluetooth primary: Home stays held over HID for the whole
        // touch (real long-press); volume steps fire instantly.
        if (usage == 0x0223) hidConsumerDown(usage)
        if (usage == 0x00E9 || usage == 0x00EA) sendConsumer(usage)
    }

    private fun sendConsumerUp() {
        val usage = consumerDownUsage ?: return
        consumerDownUsage = null
        if (usage == 0x00E9 || usage == 0x00EA) return
        if (usage == 0x0223 && hidConnected()) {
            hidConsumerUp()
            return
        }
        val held = System.currentTimeMillis() - consumerDownAt
        if (usage == 0x0223 &&
            held >= ViewConfiguration.getLongPressTimeout()
        ) {
            if (!wifiKeyEvent(3, longPress = true)) wifiUnavailable()
        } else {
            sendConsumer(usage)
        }
    }

    private fun toggleAirMouse() {
        if (airMouseEnabled) stopAirMouseSensor() else startAirMouseSensor()
    }

    private fun startAirMouseSensor() {
        if (shahidMode) {
            show("Air Mouse معطّل في وضع شاهد")
            return
        }
        if (airMouseEnabled) return
        val device = host
        if ((device == null ||
                hidService?.isConnected(device) != true) &&
            companionTarget() == null
        ) {
            // Keep the air UI; the sensor starts on connection, so
            // restoring saved air mode never falls back to touch.
            // Wi-Fi mouse alone is enough: no Bluetooth required.
            return
        }
        if (!airMouse.start()) {
            show("مستشعر اتجاه الهاتف غير متاح")
            return
        }
        airMouseEnabled = true
        airMouse.active = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /**
     * Stop only the sensor (pause/disconnect). The chosen mode is
     * preserved, so returning to the app reopens on air when air
     * was the last mode, exactly like touch and nav.
     */
    private fun stopAirMouseSensor() {
        if (!airMouseEnabled) return
        airMouseEnabled = false
        airMouse.stop()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (mouseButtonsHeld != 0) {
            mouseButtonsHeld = 0
            sendMouse(0, 0, 0, 0)
        }
        controlMode = ControlModeStore.modeAfterSensorStop(controlMode)
    }



    private fun strokePaint(color: Int, widthDp: Int = 2) =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(widthDp).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }

    private fun iconBitmap(iconDp: Int, draw: (Canvas, Int) -> Unit): BitmapDrawable {
        val size = dp(iconDp)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap), size)
        return BitmapDrawable(resources, bitmap)
    }

    /** Circular remote mark beside the app name, as in the design. */
    private fun remoteIconDrawable(iconDp: Int = 30): BitmapDrawable =
        iconBitmap(iconDp) { canvas, size ->
            val paint = strokePaint(accentColor, 2)
            canvas.save()
            canvas.rotate(-24f, size / 2f, size / 2f)
            canvas.drawRoundRect(
                android.graphics.RectF(
                    size * 0.36f, size * 0.14f,
                    size * 0.64f, size * 0.88f
                ), dp(5).toFloat(), dp(5).toFloat(), paint
            )
            val fill = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG
            ).apply { color = accentColor }
            for (row in 0..2) for (col in 0..1) {
                canvas.drawCircle(
                    size * (0.45f + col * 0.10f),
                    size * (0.34f + row * 0.16f),
                    dp(1).toFloat() + 0.6f, fill
                )
            }
            canvas.restore()
            canvas.drawArc(
                android.graphics.RectF(
                    size * 0.58f, size * 0.04f,
                    size * 0.94f, size * 0.40f
                ), -70f, 80f, false, paint
            )
            canvas.drawArc(
                android.graphics.RectF(
                    size * 0.66f, size * 0.12f,
                    size * 0.88f, size * 0.34f
                ), -70f, 80f, false, paint
            )
        }

    private fun shareIconDrawable(iconDp: Int = 26): BitmapDrawable =
        iconBitmap(iconDp) { canvas, size ->
            val paint = strokePaint(accentColor, 2)
            val left = size * 0.24f to size * 0.50f
            val top = size * 0.74f to size * 0.22f
            val bottom = size * 0.74f to size * 0.78f
            canvas.drawLine(left.first, left.second, top.first, top.second, paint)
            canvas.drawLine(left.first, left.second, bottom.first, bottom.second, paint)
            for ((x, y) in listOf(left, top, bottom)) {
                canvas.drawCircle(x, y, size * 0.11f, paint)
            }
        }

    private fun gearIconDrawable(iconDp: Int = 26): BitmapDrawable =
        iconBitmap(iconDp) { canvas, size ->
            val paint = strokePaint(accentColor, 2)
            val c = size / 2f
            for (i in 0 until 8) {
                val angle = Math.toRadians(i * 45.0)
                canvas.drawLine(
                    c + (size * 0.30f * kotlin.math.cos(angle)).toFloat(),
                    c + (size * 0.30f * kotlin.math.sin(angle)).toFloat(),
                    c + (size * 0.42f * kotlin.math.cos(angle)).toFloat(),
                    c + (size * 0.42f * kotlin.math.sin(angle)).toFloat(),
                    paint
                )
            }
            canvas.drawCircle(c, c, size * 0.27f, paint)
            canvas.drawCircle(c, c, size * 0.10f, paint)
        }

    private fun modeIconDrawable(mode: ControlMode, color: Int): BitmapDrawable =
        iconBitmap(22) { canvas, size ->
            val paint = strokePaint(color, 2)
            val c = size / 2f
            when (mode) {
                ControlMode.TOUCH -> {
                    // Finger tapping with radiating arcs.
                    canvas.drawLine(c, size * 0.38f, c, size * 0.86f, paint)
                    canvas.drawArc(
                        android.graphics.RectF(
                            c - size * 0.16f, size * 0.30f,
                            c + size * 0.16f, size * 0.62f
                        ), 180f, 180f, false, paint
                    )
                    canvas.drawArc(
                        android.graphics.RectF(
                            size * 0.18f, size * 0.04f,
                            size * 0.82f, size * 0.52f
                        ), 200f, 140f, false, paint
                    )
                }
                ControlMode.NAV -> {
                    // D-pad cross.
                    canvas.drawRoundRect(
                        android.graphics.RectF(
                            c - size * 0.16f, size * 0.08f,
                            c + size * 0.16f, size * 0.92f
                        ), dp(4).toFloat(), dp(4).toFloat(), paint
                    )
                    canvas.drawRoundRect(
                        android.graphics.RectF(
                            size * 0.08f, c - size * 0.16f,
                            size * 0.92f, c + size * 0.16f
                        ), dp(4).toFloat(), dp(4).toFloat(), paint
                    )
                }
                ControlMode.AIR -> {
                    // Swirl arcs.
                    for (i in 0..2) {
                        val inset = size * (0.10f + i * 0.14f)
                        canvas.drawArc(
                            android.graphics.RectF(
                                inset, inset, size - inset, size - inset
                            ), i * 70f, 230f, false, paint
                        )
                    }
                }
            }
        }

    /** Speaker icon: kind -1 = down, 0 = mute, 1 = up. */
    private fun speakerIconDrawable(iconDp: Int = 26, kind: Int): BitmapDrawable =
        iconBitmap(iconDp) { canvas, size ->
            val paint = strokePaint(accentColor, 2)
            val body = android.graphics.Path().apply {
                moveTo(size * 0.12f, size * 0.40f)
                lineTo(size * 0.30f, size * 0.40f)
                lineTo(size * 0.52f, size * 0.22f)
                lineTo(size * 0.52f, size * 0.78f)
                lineTo(size * 0.30f, size * 0.60f)
                lineTo(size * 0.12f, size * 0.60f)
                close()
            }
            canvas.drawPath(body, paint)
            when (kind) {
                1 -> {
                    canvas.drawLine(
                        size * 0.66f, size * 0.50f,
                        size * 0.88f, size * 0.50f, paint
                    )
                    canvas.drawLine(
                        size * 0.77f, size * 0.39f,
                        size * 0.77f, size * 0.61f, paint
                    )
                }
                -1 -> canvas.drawLine(
                    size * 0.66f, size * 0.50f,
                    size * 0.88f, size * 0.50f, paint
                )
                else -> {
                    canvas.drawLine(
                        size * 0.64f, size * 0.38f,
                        size * 0.88f, size * 0.62f, paint
                    )
                    canvas.drawLine(
                        size * 0.88f, size * 0.38f,
                        size * 0.64f, size * 0.62f, paint
                    )
                }
            }
        }

    private fun bottomIconDrawable(id: String, color: Int): BitmapDrawable =
        iconBitmap(24) { canvas, size ->
            val paint = strokePaint(color, 2)
            val c = size / 2f
            when (id) {
                "home" -> {
                    val roof = android.graphics.Path().apply {
                        moveTo(size * 0.14f, size * 0.48f)
                        lineTo(c, size * 0.16f)
                        lineTo(size * 0.86f, size * 0.48f)
                    }
                    canvas.drawPath(roof, paint)
                    canvas.drawRect(
                        size * 0.26f, size * 0.44f,
                        size * 0.74f, size * 0.86f, paint
                    )
                }
                "back" -> {
                    val chevron = android.graphics.Path().apply {
                        moveTo(size * 0.62f, size * 0.20f)
                        lineTo(size * 0.34f, c)
                        lineTo(size * 0.62f, size * 0.80f)
                    }
                    canvas.drawPath(chevron, paint)
                }
                "apps" -> {
                    for (row in 0..1) for (col in 0..1) {
                        canvas.drawRoundRect(
                            android.graphics.RectF(
                                size * (0.16f + col * 0.38f),
                                size * (0.16f + row * 0.38f),
                                size * (0.46f + col * 0.38f),
                                size * (0.46f + row * 0.38f)
                            ), dp(3).toFloat(), dp(3).toFloat(), paint
                        )
                    }
                }
                else -> {
                    canvas.drawRoundRect(
                        android.graphics.RectF(
                            size * 0.08f, size * 0.24f,
                            size * 0.92f, size * 0.76f
                        ), dp(4).toFloat(), dp(4).toFloat(), paint
                    )
                    val fill = android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG
                    ).apply { this.color = color }
                    for (row in 0..1) for (col in 0..3) {
                        canvas.drawCircle(
                            size * (0.24f + col * 0.17f),
                            size * (0.40f + row * 0.20f),
                            dp(1).toFloat() + 0.5f, fill
                        )
                    }
                }
            }
        }

    /**
     * Touchpad surface as in the approved design: faint concentric
     * rings, light direction chevrons and a central OK ring. Purely
     * decorative; touch handling is unchanged.
     */
    private inner class TouchPadBackground : android.graphics.drawable.Drawable() {
        override fun draw(canvas: Canvas) {
            val rect = android.graphics.RectF(bounds)
            val fill = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG
            ).apply {
                shader = android.graphics.LinearGradient(
                    rect.left, rect.top, rect.right, rect.bottom,
                    Color.rgb(34, 33, 30), Color.rgb(22, 22, 26),
                    android.graphics.Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(rect, dp(24).toFloat(), dp(24).toFloat(), fill)
            val cx = rect.centerX()
            val cy = rect.centerY()
            val maxR = minOf(rect.width(), rect.height()) * 0.48f
            val ring = strokePaint(Color.argb(70, 212, 175, 55), 1)
            for (fraction in listOf(0.98f, 0.80f, 0.62f, 0.44f)) {
                canvas.drawCircle(cx, cy, maxR * fraction, ring)
            }
            val chevron = strokePaint(Color.argb(200, 212, 175, 55), 2)
            val d = maxR * 0.86f
            val w = dp(9).toFloat()
            fun chev(x: Float, y: Float, dx: Float, dy: Float) {
                canvas.drawLine(x - w * dy, y - w * dx, x + w * dx, y + w * dy, chevron)
                canvas.drawLine(x + w * dy, y + w * dx, x + w * dx, y + w * dy, chevron)
            }
            chev(cx, cy - d, 0f, -1f)
            chev(cx, cy + d, 0f, 1f)
            chev(cx - d, cy, -1f, 0f)
            chev(cx + d, cy, 1f, 0f)
            canvas.drawCircle(cx, cy, dp(34).toFloat(), chevron)
            val okPaint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG
            ).apply {
                color = accentColor
                textSize = dp(17).toFloat()
                typeface = Typeface.DEFAULT_BOLD
                textAlign = android.graphics.Paint.Align.CENTER
            }
            canvas.drawText(
                "OK", cx,
                cy - (okPaint.descent() + okPaint.ascent()) / 2f, okPaint
            )
            val border = strokePaint(goldStroke(), 1)
            val inset = border.strokeWidth / 2f
            canvas.drawRoundRect(
                android.graphics.RectF(
                    rect.left + inset, rect.top + inset,
                    rect.right - inset, rect.bottom - inset
                ), dp(24).toFloat(), dp(24).toFloat(), border
            )
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(
            colorFilter: android.graphics.ColorFilter?
        ) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int =
            android.graphics.PixelFormat.TRANSLUCENT
    }

    /** Power symbol drawn like the original remote: broken circle + stem. */
    private fun powerIconDrawable(iconDp: Int = 26): BitmapDrawable {
        val size = dp(iconDp)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        val inset = dp(4).toFloat()
        canvas.drawArc(
            android.graphics.RectF(inset, inset, size - inset, size - inset),
            -55f, 290f, false, paint
        )
        canvas.drawLine(
            size / 2f, dp(2).toFloat(), size / 2f, size * 0.45f, paint
        )
        return BitmapDrawable(resources, bitmap)
    }

    /**
     * Google Assistant microphone in Google's four colors, close to the
     * original Xiaomi remote button: colored mic capsule, arc and stand.
     */
    private fun assistantIconDrawable(iconDp: Int = 26): BitmapDrawable {
        val size = dp(iconDp)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        fun paint(color: Int, style: android.graphics.Paint.Style) =
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                this.style = style
                strokeWidth = dp(2).toFloat()
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
        // Mic capsule split into Google-colored segments.
        val micW = dp(8).toFloat()
        val micTop = dp(2).toFloat()
        val micBottom = size * 0.58f
        val segment = (micBottom - micTop) / 4f
        val colors = listOf(
            Color.rgb(66, 133, 244),   // blue
            Color.rgb(234, 67, 53),    // red
            Color.rgb(251, 188, 5),    // yellow
            Color.rgb(52, 168, 83)     // green
        )
        colors.forEachIndexed { i, color ->
            canvas.drawRoundRect(
                android.graphics.RectF(
                    cx - micW / 2, micTop + i * segment,
                    cx + micW / 2, micTop + (i + 1) * segment
                ),
                micW / 2, micW / 2,
                paint(color, android.graphics.Paint.Style.FILL)
            )
        }
        // Cradle arc + stand in white/gold like the physical button.
        canvas.drawArc(
            android.graphics.RectF(
                cx - dp(8), size * 0.28f, cx + dp(8), size * 0.78f
            ),
            15f, 150f, false,
            paint(whiteColor, android.graphics.Paint.Style.STROKE)
        )
        canvas.drawLine(
            cx, size * 0.78f, cx, size * 0.92f,
            paint(whiteColor, android.graphics.Paint.Style.STROKE)
        )
        canvas.drawLine(
            cx - dp(5), size * 0.92f, cx + dp(5), size * 0.92f,
            paint(whiteColor, android.graphics.Paint.Style.STROKE)
        )
        return BitmapDrawable(resources, bitmap)
    }

    /**
     * Live typing, chat-style: every character typed on the phone is
     * mirrored to the TV field immediately, backspace deletes one
     * character at once (long-press repeats with acceleration, like a
     * chat keyboard), and space/enter are instant. Diffs are queued and
     * applied strictly in order; consecutive backspaces are coalesced
     * so fast deletion never lags or desyncs.
     */
    private fun showKeyboardDialog() {
        val input = EditText(this).styleGold().apply {
            hint = "اكتب هنا وسيظهر فوراً على الشاشة"
            textSize = 17f
            maxLines = 3
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val queue = Channel<LiveTextDiff.Ops>(Channel.UNLIMITED)
        var lastErrorAt = 0L
        val worker = activityScope.launch {
            for (first in queue) {
                val batch = mutableListOf(first)
                while (true) {
                    val next = queue.tryReceive().getOrNull() ?: break
                    batch += next
                }
                // Coalesce consecutive backspace-only ops (fast repeat).
                val merged = mutableListOf<LiveTextDiff.Ops>()
                for (ops in batch) {
                    val last = merged.lastOrNull()
                    if (last != null && last.insert.isEmpty() &&
                        ops.insert.isEmpty()
                    ) {
                        merged[merged.lastIndex] = LiveTextDiff.Ops(
                            last.backspaces + ops.backspaces, ""
                        )
                    } else {
                        merged += ops
                    }
                }
                for (ops in merged) {
                    val error = sendLiveOps(ops)
                    if (error != null &&
                        System.currentTimeMillis() - lastErrorAt > 5_000
                    ) {
                        lastErrorAt = System.currentTimeMillis()
                        show(error)
                        if (error.contains("المرافق")) {
                            runOnUiThread {
                                showCompanionNeededOnce("كتابة العربية")
                            }
                        }
                    }
                }
            }
        }
        var lastText = ""
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                val current = s?.toString().orEmpty()
                val ops = LiveTextDiff.diff(lastText, current)
                lastText = current
                if (!ops.isEmpty) queue.trySend(ops)
            }
        })

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val companionStatus = makeText(
            "العربية تحتاج المرافق على الشاشة؛ جارٍ فحص حالته…",
            12.5f, mutedColor, true
        ).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }
        form.addView(companionStatus, LinearLayout.LayoutParams(-1, dp(34)))
        form.addView(makeButton("ثبّت/فعّل المرافق على الشاشة") {
            showCompanionSetupDialog("كتابة العربية")
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
        }, LinearLayout.LayoutParams(-1, dp(42)).apply {
            bottomMargin = dp(8)
        })
        form.addView(input)
        val adbHostForStatus = adbHost()
        if (adbHostForStatus != null) {
            activityScope.launch {
                val state = runCatching {
                    TvAppsManager(this@MainActivity)
                        .companionState(adbHostForStatus)
                }.getOrElse { TvAppsManager.CompanionState.UNKNOWN }
                companionStatus.text = when (state) {
                    TvAppsManager.CompanionState.ENABLED ->
                        "المرافق مفعّل ✅ العربية تعمل من هنا"
                    TvAppsManager.CompanionState.INSTALLED_DISABLED ->
                        "المرافق مثبّت لكن إمكانية الوصول غير مفعّلة"
                    TvAppsManager.CompanionState.NOT_INSTALLED ->
                        "المرافق غير مثبّت على الشاشة بعد"
                    TvAppsManager.CompanionState.UNKNOWN ->
                        "تعذر فحص حالة المرافق على الشاشة"
                }
            }
        } else {
            companionStatus.text =
                "اقترن Wi-Fi بالشاشة أولاً لتثبيت المرافق وكتابة العربية"
        }
        val dialog = themedBuilder()
            .setTitle("كتابة حية على التلفزيون")
            .setMessage(
                "كل حرف تكتبه يظهر فوراً على الشاشة، والحذف يمسح " +
                    "حرفاً فوراً (اضغط مطوّلاً للتكرار السريع)."
            )
            .setView(form)
            .setPositiveButton("تم", null)
            .setNeutralButton("⌫ حذف", null)
            .setNegativeButton("إغلاق", null)
            .create()
        dialog.setOnDismissListener {
            queue.close()
            worker.cancel()
        }
        dialog.setOnShowListener {
            input.requestFocus()
            val deleteButton =
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            val handler = Handler(Looper.getMainLooper())
            var repeatDelay = 400L
            lateinit var repeater: Runnable
            fun deleteOnce() {
                val text = input.text.toString()
                if (text.isNotEmpty()) {
                    // Editing the phone field triggers the watcher, so
                    // phone and TV stay in sync character by character.
                    input.setText(text.dropLast(1))
                    input.setSelection(input.text.length)
                } else {
                    queue.trySend(LiveTextDiff.Ops(1, ""))
                }
            }
            repeater = Runnable {
                deleteOnce()
                repeatDelay = (repeatDelay * 0.75).toLong().coerceAtLeast(50)
                handler.postDelayed(repeater, repeatDelay)
            }
            deleteButton.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        repeatDelay = 400L
                        deleteOnce()
                        handler.postDelayed(repeater, 450)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(repeater)
                        true
                    }
                    else -> false
                }
            }
        }
        dialog.show()
    }

    /** Applies one live-typing op; returns an Arabic error or null. */
    private suspend fun sendLiveOps(ops: LiveTextDiff.Ops): String? {
        if (ops.backspaces > 0) {
            when {
                hidConnected() -> repeat(ops.backspaces) {
                    sendKey(0x2A)
                    delay(25)
                }
                companionTarget() != null -> {
                    val (ok, msg) = companionCommandSuspend(
                        CompanionClient.buildCommand(
                            "key", text = "backspace",
                            percent = ops.backspaces
                        )
                    )
                    if (!ok) return "تعذر الحذف عبر المرافق: $msg"
                }
                adbHost() != null -> {
                    val command = (1..ops.backspaces)
                        .joinToString(";") { "input keyevent 67" }
                    runCatching { adbShellSuspend(command) }
                        .onFailure {
                            return "تعذر الحذف عبر Wi-Fi: ${it.message}"
                        }
                }
                else -> return "الحذف يحتاج اتصال بلوتوث أو مرافق أو Wi-Fi"
            }
        }
        if (ops.insert.isEmpty()) return null
        // Send runs of ASCII and Unicode separately, in order.
        var index = 0
        while (index < ops.insert.length) {
            val unicode =
                AdbCommands.needsUnicodePath(ops.insert[index].toString())
            var end = index + 1
            while (end < ops.insert.length &&
                AdbCommands.needsUnicodePath(
                    ops.insert[end].toString()
                ) == unicode
            ) end++
            val chunk = ops.insert.substring(index, end)
            val error = if (unicode) {
                sendUnicodeText(chunk)
            } else if (hidConnected()) {
                sendText(chunk)
                null
            } else if (companionTarget() != null) {
                val (ok, msg) = companionCommandSuspend(
                    CompanionClient.buildCommand("type", text = chunk)
                )
                if (ok) null else "تعذر الإرسال عبر المرافق: $msg"
            } else if (adbHost() != null) {
                runCatching {
                    adbShellSuspend(AdbCommands.asciiTextCommand(chunk))
                }.exceptionOrNull()?.let { "تعذر الإرسال: ${it.message}" }
            } else {
                "الكتابة تحتاج اتصال بلوتوث أو مرافق أو Wi-Fi"
            }
            if (error != null) return error
            index = end
        }
        return null
    }

    /**
     * Arabic/Unicode insert with verification: companion accessibility
     * first, then the ADB clipboard bridge through the companion app.
     * Never claims success without confirmation; explains activation
     * when the companion is missing or its accessibility is off.
     */
    private suspend fun sendUnicodeText(value: String): String? {
        if (companionTarget() != null) {
            val (ok, msg) = companionCommandSuspend(
                CompanionClient.buildCommand("type", text = value)
            )
            if (ok) return null
            // Fall through to the ADB bridge; keep the reason.
            if (adbHost() == null) {
                return "تعذر كتابة العربية عبر المرافق: $msg. فعّل خدمة " +
                    "إمكانية الوصول «Mi Remote Companion» من إعدادات " +
                    "الشاشة، وتأكد أن حقل الكتابة مركّز على الشاشة."
            }
        }
        if (adbHost() != null) {
            val output = runCatching {
                adbShellSuspend(AdbCommands.unicodeTextCommand(value))
            }.getOrElse {
                return "تعذر كتابة العربية عبر Wi-Fi: ${it.message}"
            }
            if (AdbCommands.unicodePasteConfirmed(output)) return null
            return "لم يؤكد التلفزيون لصق النص العربي. كتابة العربية " +
                "تحتاج تطبيق Mi Remote Companion مثبّتاً على الشاشة " +
                "وخدمة إمكانية الوصول مفعّلة فيه؛ افتح المرافق على " +
                "الشاشة وفعّلها ثم أعد المحاولة، وتأكد أن حقل البحث " +
                "مركّز قبل الكتابة."
        }
        return "كتابة العربية تحتاج التطبيق المرافق مفعّلاً على الشاشة " +
            "أو إقران Wi-Fi؛ لوحة مفاتيح البلوتوث لا تدعم الحروف العربية."
    }

    /** Internal only: one connection status lives in the header. */
    private fun setLinkState(text: String, ok: Boolean) {
        if (text != linkStateText) {
            ErrorLog.record("المرافق/وايفاي", text)
        }
        linkStateText = text
        companionConnected = text.startsWith("المرافق: متصل")
        renderConnectionState()
    }

    /**
     * Persistent client-server link to the companion: a heartbeat ping
     * every 5s exchanges state (accessibility, foreground app, volume,
     * screen size) and drives automatic reconnection -- after a Wi-Fi
     * drop the link heals itself and the bar says so, instead of the
     * next command failing silently.
     */
    private fun startCompanionHeartbeat() {
        activityScope.launch {
            while (true) {
                ensureBothConnected()
                val target = companionTarget()
                if (target == null) {
                    setLinkState("المرافق: غير مضبوط بعد", false)
                } else {
                    try {
                        val response = withContext(Dispatchers.IO) {
                            CompanionClient.commandWithRetry(
                                target.first, target.second,
                                CompanionClient.buildCommand("ping"),
                                attempts = 1
                            )
                        }
                        if (CompanionClient.isOk(response)) {
                            linkFailures = 0
                            lastSystemState = describeSystemState(response)
                            maybeOfferCompanionUpdate(response)
                            val access =
                                CompanionClient.accessibilityOf(response)
                            setLinkState(
                                if (access) {
                                    "المرافق: متصل"
                                } else {
                                    "المرافق: متصل، إمكانية الوصول غير مفعّلة"
                                },
                                access
                            )
                        } else {
                            throw IllegalStateException(
                                CompanionClient.errorOf(response)
                                    ?: "رد غير متوقع من المرافق"
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        linkFailures++
                        setLinkState(
                            if (linkFailures < 3) {
                                "المرافق: جارٍ إعادة الاتصال"
                            } else {
                                "المرافق: غير متصل"
                            },
                            false
                        )
                    }
                }
                delay(5_000)
            }
        }
    }

    /** Arabic system-state summary from the companion heartbeat. */
    private fun describeSystemState(response: String): String {
        fun str(key: String) =
            CompanionClient.stringField(response, key)?.ifBlank { null } ?: "—"
        val storage = CompanionClient.longField(response, "storageFreeMb")
        val memory = CompanionClient.longField(response, "memoryFreeMb")
        val volume = CompanionClient.parseVolume(response)
        return buildString {
            append("الجهاز: ${str("model")} • Android ${str("android")}\n")
            append("التطبيق الحالي: ${str("foreground")}\n")
            append(
                "الصوت: " + (volume?.let { "${it.index} من ${it.max}" } ?: "—") +
                    " • الشاشة: ${CompanionClient.longField(response, "width") ?: "—"}" +
                    "×${CompanionClient.longField(response, "height") ?: "—"}\n"
            )
            append(
                "إمكانية الوصول: " +
                    if (CompanionClient.accessibilityOf(response)) "مفعّلة ✅" else "غير مفعّلة"
            )
            append(
                " • تصحيح الأخطاء اللاسلكي: " +
                    if (CompanionClient.boolField(response, "wirelessDebugging")) "مفعّل" else "متوقف"
            )
            append("\nالشبكة: ${str("ip")}")
            if (storage != null && storage >= 0) {
                append(" • تخزين متاح: ${storage / 1024}GB")
            }
            if (memory != null && memory >= 0) {
                append(" • ذاكرة متاحة: ${memory}MB")
            }
            append("\nإصدار المرافق: ${str("version")}")
            val error = CompanionClient.stringField(response, "lastError")
            if (!error.isNullOrBlank()) append("\nآخر خطأ: $error")
        }
    }

    /**
     * If the companion on the TV is older than the one embedded in this
     * app, say so clearly and offer the one-tap update -- never a
     * silent dangerous update.
     */
    private fun maybeOfferCompanionUpdate(response: String) {
        val version = CompanionClient.stringField(response, "version")
            ?: return
        if (version == CompanionClient.EXPECTED_COMPANION_VERSION) return
        if (updateNoticeShownFor == version) return
        updateNoticeShownFor = version
        runOnUiThread {
            themedBuilder()
                .setTitle("تحديث المرافق متاح")
                .setMessage(
                    "إصدار المرافق على الشاشة $version، والمضمّن في " +
                        "التطبيق ${CompanionClient.EXPECTED_COMPANION_VERSION}. " +
                        "حدّثه الآن من جوالك عبر Wi-Fi لتفادي المشاكل؟"
                )
                .setPositiveButton("حدّث المرافق الآن") { _, _ ->
                    show("جارٍ تحديث المرافق على الشاشة…")
                    installCompanionFromPhone(
                        onSuccess = {
                            show("حُدّث المرافق ✅ فعّل إمكانية الوصول إن طُلب")
                        },
                        onError = { show("تعذر تحديث المرافق: $it") }
                    )
                }
                .setNegativeButton("لاحقاً", null)
                .show()
        }
    }

    /**
     * TV maintenance over ADB: background apps with per-app force-stop
     * (Arabic confirmation first; system apps, the companion itself and
     * the foreground app are excluded) and cache trim only -- never app
     * data deletion -- with free space before/after.
     */
    private fun showMaintenanceDialog() {
        val host = adbHost()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        val status = makeText(
            if (host == null) {
                "اقترن Wi-Fi بالشاشة أولاً من الإعدادات لصيانة الشاشة."
            } else {
                "جارٍ قراءة التطبيقات العاملة في الخلفية…"
            },
            13f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
        }
        form.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(10)
        })
        val appsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        form.addView(appsColumn)
        lateinit var dialog: AlertDialog
        lateinit var trimButton: TextView
        trimButton = makeButton("🧹  تنظيف الذاكرة المؤقتة (كاش فقط)") {
            if (host == null) return@makeButton
            trimButton.isEnabled = false
            status.text = "جارٍ تنظيف الكاش…"
            activityScope.launch {
                try {
                    val before = freeSpaceMb()
                    adbShellSuspend("pm trim-caches 999999999999")
                    val after = freeSpaceMb()
                    status.text = if (before != null && after != null) {
                        "نُظّف الكاش ✅ المساحة المتاحة: " +
                            "${before / 1024}GB ← ${after / 1024}GB " +
                            "(دون حذف أي بيانات تطبيقات)"
                    } else {
                        "نُظّف الكاش ✅ دون حذف أي بيانات تطبيقات"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    status.text = "تعذر تنظيف الكاش: ${error.message}"
                } finally {
                    trimButton.isEnabled = true
                }
            }
        }.apply {
            background = shape(accentColor, 16, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            includeFontPadding = true
        }
        form.addView(trimButton, LinearLayout.LayoutParams(-1, dp(52)).apply {
            topMargin = dp(10)
        })
        val closeButton = makeButton("إغلاق") { dialog.dismiss() }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            includeFontPadding = true
        }
        form.addView(closeButton, LinearLayout.LayoutParams(-1, dp(46)).apply {
            topMargin = dp(10)
        })
        val scroll = ScrollView(this).apply { addView(form) }
        dialog = themedBuilder()
            .setTitle("صيانة الشاشة")
            .setView(scroll)
            .create()
        dialog.show()
        if (host == null) return
        activityScope.launch {
            try {
                val foreground = CompanionClient.stringField(
                    lastSystemState, "foreground"
                )
                val thirdParty = adbShellSuspend(
                    "cmd package list packages -3"
                ).lines().mapNotNull {
                    it.trim().removePrefix("package:").ifBlank { null }
                }.toSet()
                val running = adbShellSuspend("ps -A -o NAME")
                    .lines().map { it.trim().substringBefore(':') }
                    .filter { it in thirdParty }
                    .distinct()
                    .filter {
                        it != TvAppsManager.COMPANION_PACKAGE &&
                            it != foreground
                    }
                    .sorted()
                if (running.isEmpty()) {
                    status.text = "لا تطبيقات تعمل في الخلفية الآن ✅"
                } else {
                    status.text = "تطبيقات تعمل في الخلفية (${running.size}) — " +
                        "اضغط أي تطبيق لإيقافه بعد التأكيد:"
                    for (pkg in running) {
                        val label = knownAppLabel(pkg)
                        lateinit var row: TextView
                        row = makeButton("⏹  $label") {
                            themedBuilder()
                                .setTitle("إيقاف $label؟")
                                .setMessage(
                                    "سيُوقف التطبيق العامل في الخلفية " +
                                        "($pkg) دون حذف بياناته."
                                )
                                .setPositiveButton("إيقاف") { _, _ ->
                                    activityScope.launch {
                                        runCatching {
                                            adbShellSuspend(
                                                "am force-stop $pkg"
                                            )
                                        }.onSuccess {
                                            row.visibility = View.GONE
                                            show("أُوقف $label ✅")
                                        }.onFailure {
                                            show("تعذر إيقاف $label: ${it.message}")
                                        }
                                    }
                                }
                                .setNegativeButton("إلغاء", null)
                                .show()
                        }.apply {
                            background = shape(
                                Color.rgb(42, 42, 48), 16, goldStroke()
                            )
                            setTextColor(whiteColor)
                            includeFontPadding = true
                            gravity = Gravity.CENTER_VERTICAL or Gravity.START
                            setPadding(dp(14), dp(6), dp(14), dp(6))
                        }
                        appsColumn.addView(
                            row,
                            LinearLayout.LayoutParams(-1, dp(50)).apply {
                                bottomMargin = dp(8)
                            }
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                status.text = "تعذر قراءة تطبيقات الخلفية: ${error.message}"
            }
        }
    }

    private fun knownAppLabel(pkg: String): String = when {
        pkg.contains("netflix", true) -> "Netflix"
        pkg.contains("shahid", true) -> "MBC Shahid"
        pkg.contains("youtube", true) -> "YouTube"
        pkg.contains("stc", true) -> "STC TV"
        else -> pkg
    }

    private suspend fun freeSpaceMb(): Long? = runCatching {
        val out = adbShellSuspend("df -k /data | tail -1")
        val cols = out.trim().split(Regex("\\s+"))
        cols.getOrNull(3)?.toLongOrNull()?.div(1024)
    }.getOrNull()

    // ---- Share Screen / TV Mirror (two directions only) ----

    @Volatile private var mirrorActive = false
    @Volatile private var shareActive = false
    private var mediaProjection: android.media.projection.MediaProjection? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null

    private fun showShareScreenDialog() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
            background = null
        }
        lateinit var dialog: AlertDialog
        // Icons + direction arrow only, no text (Ahmad's request):
        // screen -> phone, phone -> screen, file with arrows, etc.
        fun option(icons: String, description: String, action: () -> Unit) {
            val button = makeButton(icons) {
                dialog.dismiss(); action()
            }.apply {
                background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
                setTextColor(accentColor)
                textSize = 30f
                gravity = Gravity.CENTER
                contentDescription = description
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            form.addView(button, LinearLayout.LayoutParams(-1, dp(72)).apply {
                bottomMargin = dp(10)
            })
        }
        option("📺  ➜  📱", "من الشاشة للجوال") { startTvMirror(null) }
        option("📱  ➜  📺", "من الجوال للشاشة") { requestShareScreen() }
        option("📁  ⇄  📺", "نقل ملفات إلى الشاشة") { requestSendFiles() }
        option("📺  ⇄  📁", "استقبال ملفات من الشاشة") {
            requestReceiveFiles()
        }
        option("🎬  ➜  📺", "عرض وسائط على الشاشة") { requestCastMedia() }
        option("📷  ➜  📺", "كاميرا الجوال على الشاشة") {
            requestCameraCast()
        }
        option("🎙  ➜  📺", "ميكروفون الجوال على الشاشة") {
            requestMicCast()
        }
        val close = makeButton("✕") { dialog.dismiss() }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            includeFontPadding = true
        }
        form.addView(close, LinearLayout.LayoutParams(-1, dp(46)))
        dialog = themedBuilder()
            .setView(ScrollView(this).apply { addView(form) })
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            shape(Color.rgb(23, 23, 27), 20, goldStroke())
        )
    }


    /**
     * Send Files To TV model inside Mi Remote: the companion receiver
     * on the TV advertises itself on the local network
     * (_mi-remote._tcp) and always receives; the phone discovers it
     * automatically (even if the TV IP changed) and sends directly.
     * ADB is only the one-time setup that installs/pairs it -- never
     * needed per transfer.
     */
    private fun discoverCompanionHost(onDone: (Boolean) -> Unit) {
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
                TvDiscovery.discover(this@MainActivity)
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
    private fun promptCompanionPairingCode(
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

    /** Pick files on the phone to copy to the TV internal storage. */
    private fun requestSendFiles() {
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                themedBuilder()
                    .setTitle("إعداد لمرة واحدة")
                    .setMessage(
                        "لم يُعثر على مستقبِل Mi Remote على الشاشة بعد. " +
                            "اضغط «اتصال واحد» مرة واحدة لتثبيت المرافق " +
                            "وضبطه، وبعدها تُرسل الملفات مباشرة عبر " +
                            "الشبكة المحلية دون تصحيح أخطاء في كل مرة."
                    )
                    .setPositiveButton("اتصال واحد") { _, _ ->
                        connectEverything()
                    }
                    .setNegativeButton("لاحقاً", null)
                    .show()
                return@discoverCompanionHost
            }
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            runCatching { startActivityForResult(intent, 7002) }
                .onFailure { show("تعذر فتح متصفح الملفات على الجوال") }
        }
    }

    private fun fileNameAndSize(uri: android.net.Uri): Pair<String, Long> {
        var name = "file"
        var size = -1L
        contentResolver.query(
            uri,
            arrayOf(
                android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE
            ),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0) ?: name
                if (!cursor.isNull(1)) size = cursor.getLong(1)
            }
        }
        return name to size
    }

    private fun sendFilesToTv(uris: List<android.net.Uri>) {
        val target = companionTarget() ?: run {
            show("اتصل بالتلفزيون أولاً بزر الاتصال الواحد"); return
        }
        val status = makeText("جارٍ تجهيز النقل…", 14f, whiteColor, true)
            .apply { includeFontPadding = true }
        val bar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList
                .valueOf(accentColor)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(status, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(10)
            })
            addView(bar, LinearLayout.LayoutParams(-1, dp(10)))
        }
        val dialog = themedBuilder()
            .setTitle("نقل ملفات إلى الشاشة")
            .setView(form)
            .setCancelable(false)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            shape(Color.rgb(23, 23, 27), 20, goldStroke())
        )
        activityScope.launch {
            var done = 0
            val failures = mutableListOf<String>()
            for (uri in uris) {
                val (name, size) = fileNameAndSize(uri)
                if (size <= 0) {
                    failures += "$name: تعذر معرفة حجم الملف"
                    continue
                }
                // Never overwrite a TV file without explicit confirmation.
                var overwrite = false
                val exists = runCatching {
                    val response = withContext(Dispatchers.IO) {
                        CompanionClient.commandWithRetry(
                            target.first, target.second,
                            CompanionClient.buildCommand(
                                "file_exists", text = name
                            ),
                            attempts = 1
                        )
                    }
                    CompanionClient.boolField(response, "exists")
                }.getOrDefault(false)
                if (exists) {
                    overwrite = kotlinx.coroutines.suspendCancellableCoroutine {
                        cont ->
                        themedBuilder()
                            .setTitle("ملف موجود على الشاشة")
                            .setMessage(
                                "يوجد ملف بنفس الاسم على الشاشة:\n$name\n" +
                                    "هل تستبدله بالملف الجديد؟"
                            )
                            .setPositiveButton("استبدال") { _, _ ->
                                cont.resume(true)
                            }
                            .setNegativeButton("تخطي") { _, _ ->
                                cont.resume(false)
                            }
                            .setOnCancelListener { cont.resume(false) }
                            .show()
                    }
                    if (!overwrite) continue
                }
                status.text = "جارٍ نقل $name " +
                    "(${CompanionClient.formatBytes(size)}) إلى " +
                    "Download/Mi Remote على الشاشة…"
                bar.progress = 0
                try {
                    val mime = contentResolver.getType(uri)
                        ?: "application/octet-stream"
                    val response = if (
                        CommandRouter.fileRoute(size).primary ==
                        CommandRouter.Channel.BLE &&
                        BleCompanionClient.isConnected
                    ) {
                        // Small file: Bluetooth data channel.
                        val bytes = withContext(Dispatchers.IO) {
                            contentResolver.openInputStream(uri)
                                ?.use { it.readBytes() }
                                ?: throw IllegalStateException(
                                    "تعذر قراءة الملف من الجوال"
                                )
                        }
                        bar.progress = 50
                        val (ok, message) = companionCommandSuspend(
                            CompanionClient.buildCommand(
                                "upload_small",
                                text = android.util.Base64.encodeToString(
                                    bytes, android.util.Base64.NO_WRAP
                                ),
                                pkg = name,
                                percent = if (overwrite) 1 else 0
                            )
                        )
                        if (ok) "{\"ok\":true}" else message
                    } else withContext(Dispatchers.IO) {
                        // Large file: Wi-Fi assists.
                        CompanionClient.uploadFile(
                            target.first, target.second, name, mime, size,
                            overwrite,
                            openStream = {
                                contentResolver.openInputStream(uri)
                                    ?: throw IllegalStateException(
                                        "تعذر قراءة الملف من الجوال"
                                    )
                            },
                            onProgress = { sent ->
                                val percent =
                                    (sent * 100 / size).toInt()
                                runOnUiThread {
                                    bar.progress = percent
                                    status.text = "جارٍ نقل $name: " +
                                        "${CompanionClient.formatBytes(sent)}" +
                                        " من " +
                                        CompanionClient.formatBytes(size) +
                                        " ($percent٪)"
                                }
                            }
                        )
                    }
                    if (CompanionClient.isOk(response)) {
                        done++
                        bar.progress = 100
                    } else {
                        failures += "$name: " +
                            (CompanionClient.errorOf(response)
                                ?: "رفضت الشاشة الملف")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures += "$name: تعذر النقل، تأكد أن الشاشة " +
                        "متصلة وعلى نفس Wi-Fi ثم أعد المحاولة"
                }
            }
            dialog.dismiss()
            val summary = buildString {
                if (done > 0) {
                    append(
                        "تم نقل $done ملف إلى الشاشة في " +
                            "Download/Mi Remote ✅"
                    )
                }
                if (failures.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("لم يُنقل:\n" + failures.joinToString("\n"))
                }
                if (isEmpty()) append("لم يُنقل أي ملف")
            }
            themedBuilder()
                .setTitle("نقل ملفات إلى الشاشة")
                .setMessage(summary)
                .setPositiveButton("حسناً", null)
                .show()
        }
    }

    private data class TvFile(
        val name: String, val size: Long, val mime: String
    )

    /**
     * Reverse direction, same Send Files To TV ease: list the files
     * stored on the TV (Download + Download/Mi Remote) through the
     * always-on companion and pull the chosen ones to the phone.
     * No wireless debugging per transfer.
     */
    private fun requestReceiveFiles() {
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                themedBuilder()
                    .setTitle("إعداد لمرة واحدة")
                    .setMessage(
                        "لم يُعثر على مرافق Mi Remote على الشاشة بعد. " +
                            "اضغط «اتصال واحد» مرة واحدة لتثبيت المرافق " +
                            "وضبطه، وبعدها تُنقل الملفات بالاتجاهين " +
                            "مباشرة عبر الشبكة المحلية دون تصحيح " +
                            "أخطاء في كل مرة."
                    )
                    .setPositiveButton("اتصال واحد") { _, _ ->
                        connectEverything()
                    }
                    .setNegativeButton("لاحقاً", null)
                    .show()
                return@discoverCompanionHost
            }
            val target = companionTarget() ?: return@discoverCompanionHost
            activityScope.launch {
                val response = runCatching {
                    withContext(Dispatchers.IO) {
                        CompanionClient.commandWithRetry(
                            target.first, target.second,
                            CompanionClient.buildCommand("file_list"),
                            attempts = 1
                        )
                    }
                }.getOrNull()
                if (response == null || !CompanionClient.isOk(response)) {
                    show(
                        "تعذر جلب قائمة ملفات الشاشة؛ حدّث المرافق " +
                            "من زر الاتصال الواحد ثم أعد المحاولة"
                    )
                    return@launch
                }
                val files = Regex(
                    "\"name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"" +
                        "\\s*,\\s*\"size\"\\s*:\\s*(\\d+)" +
                        "\\s*,\\s*\"mime\"\\s*:\\s*" +
                        "\"((?:\\\\.|[^\"\\\\])*)\""
                ).findAll(response).map { match ->
                    TvFile(
                        match.groupValues[1]
                            .replace("\\\"", "\"")
                            .replace("\\\\", "\\"),
                        match.groupValues[2].toLongOrNull() ?: 0L,
                        match.groupValues[3]
                    )
                }.toList()
                if (files.isEmpty()) {
                    themedBuilder()
                        .setTitle("استقبال ملفات من الشاشة")
                        .setMessage(
                            "لا توجد ملفات في Download أو " +
                                "Download/Mi Remote على الشاشة بعد."
                        )
                        .setPositiveButton("حسناً", null)
                        .show()
                    return@launch
                }
                val checked = BooleanArray(files.size)
                val list = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                files.forEachIndexed { index, file ->
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        background = shape(
                            Color.rgb(42, 42, 48), 12, goldStroke()
                        )
                    }
                    val box = android.widget.CheckBox(this@MainActivity)
                        .apply {
                            buttonTintList =
                                android.content.res.ColorStateList
                                    .valueOf(accentColor)
                            setOnCheckedChangeListener { _, isChecked ->
                                checked[index] = isChecked
                            }
                        }
                    val label = makeText(
                        "${file.name}\n" +
                            CompanionClient.formatBytes(file.size),
                        13f, whiteColor, false
                    ).apply {
                        includeFontPadding = true
                        gravity = Gravity.START
                    }
                    row.addView(box)
                    row.addView(
                        label, LinearLayout.LayoutParams(0, -2, 1f)
                    )
                    row.setOnClickListener { box.isChecked = !box.isChecked }
                    list.addView(
                        row, LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = dp(8)
                        }
                    )
                }
                val scroll = android.widget.ScrollView(this@MainActivity)
                    .apply {
                        addView(list)
                        layoutParams = LinearLayout.LayoutParams(
                            -1, dp(380)
                        )
                    }
                val dialog = themedBuilder()
                    .setTitle("ملفات الشاشة — اختر ما تستقبله")
                    .setView(scroll)
                    .setPositiveButton("استقبال المحدد") { _, _ ->
                        val chosen = files.filterIndexed { i, _ ->
                            checked[i]
                        }
                        if (chosen.isEmpty()) {
                            show("اختر ملفاً واحداً على الأقل")
                        } else {
                            receiveFilesFromTv(chosen)
                        }
                    }
                    .setNegativeButton("إلغاء", null)
                    .create()
                dialog.show()
                dialog.window?.setBackgroundDrawable(
                    shape(Color.rgb(23, 23, 27), 20, goldStroke())
                )
            }
        }
    }

    /** Existing phone file in Download/Mi Remote with this name. */
    private fun phoneExistingDownload(
        name: String
    ): android.net.Uri? {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            val file = java.io.File(phoneDownloadDir(), name)
            return if (file.exists()) {
                android.net.Uri.fromFile(file)
            } else null
        }
        val collection = android.provider.MediaStore.Downloads
            .getContentUri(
                android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
            )
        contentResolver.query(
            collection,
            arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=? " +
                "AND " +
                "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}" +
                " LIKE ?",
            arrayOf(name, "%Mi Remote%"), null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return android.content.ContentUris.withAppendedId(
                    collection, cursor.getLong(0)
                )
            }
        }
        return null
    }

    private fun phoneDownloadDir(): java.io.File =
        java.io.File(
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            ), "Mi Remote"
        ).apply { mkdirs() }

    private fun receiveFilesFromTv(files: List<TvFile>) {
        val target = companionTarget() ?: run {
            show("اتصل بالتلفزيون أولاً بزر الاتصال الواحد"); return
        }
        val status = makeText("جارٍ تجهيز الاستقبال…", 14f, whiteColor, true)
            .apply { includeFontPadding = true }
        val bar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList
                .valueOf(accentColor)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(status, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(10)
            })
            addView(bar, LinearLayout.LayoutParams(-1, dp(10)))
        }
        val dialog = themedBuilder()
            .setTitle("استقبال ملفات من الشاشة")
            .setView(form)
            .setCancelable(false)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            shape(Color.rgb(23, 23, 27), 20, goldStroke())
        )
        activityScope.launch {
            var done = 0
            val failures = mutableListOf<String>()
            for (file in files) {
                val existing = phoneExistingDownload(file.name)
                if (existing != null) {
                    val overwrite =
                        kotlinx.coroutines.suspendCancellableCoroutine {
                            cont ->
                            themedBuilder()
                                .setTitle("ملف موجود على الجوال")
                                .setMessage(
                                    "يوجد ملف بنفس الاسم في " +
                                        "Download/Mi Remote على " +
                                        "جوالك:\n${file.name}\n" +
                                        "هل تستبدله بملف الشاشة؟"
                                )
                                .setPositiveButton("استبدال") { _, _ ->
                                    cont.resume(true)
                                }
                                .setNegativeButton("تخطي") { _, _ ->
                                    cont.resume(false)
                                }
                                .setOnCancelListener {
                                    cont.resume(false)
                                }
                                .show()
                        }
                    if (!overwrite) continue
                    runCatching {
                        contentResolver.delete(existing, null, null)
                    }
                }
                status.text = "جارٍ استقبال ${file.name} " +
                    "(${CompanionClient.formatBytes(file.size)}) " +
                    "من الشاشة…"
                bar.progress = 0
                var pendingUri: android.net.Uri? = null
                try {
                    val error = withContext(Dispatchers.IO) {
                        CompanionClient.downloadFile(
                            target.first, target.second, file.name,
                            openOutput = {
                                if (
                                    android.os.Build.VERSION.SDK_INT >= 29
                                ) {
                                    val values =
                                        android.content.ContentValues()
                                            .apply {
                                                put(
                                                    android.provider
                                                        .MediaStore
                                                        .MediaColumns
                                                        .DISPLAY_NAME,
                                                    file.name
                                                )
                                                put(
                                                    android.provider
                                                        .MediaStore
                                                        .MediaColumns
                                                        .MIME_TYPE,
                                                    file.mime
                                                )
                                                put(
                                                    android.provider
                                                        .MediaStore
                                                        .MediaColumns
                                                        .RELATIVE_PATH,
                                                    android.os.Environment
                                                        .DIRECTORY_DOWNLOADS +
                                                        "/Mi Remote"
                                                )
                                                put(
                                                    android.provider
                                                        .MediaStore
                                                        .MediaColumns
                                                        .IS_PENDING,
                                                    1
                                                )
                                            }
                                    val uri = contentResolver.insert(
                                        android.provider.MediaStore
                                            .Downloads.getContentUri(
                                                android.provider.MediaStore
                                                    .VOLUME_EXTERNAL_PRIMARY
                                            ), values
                                    ) ?: throw IllegalStateException(
                                        "تعذر إنشاء الملف على الجوال"
                                    )
                                    pendingUri = uri
                                    contentResolver.openOutputStream(uri)
                                        ?: throw IllegalStateException(
                                            "تعذر فتح الملف على الجوال"
                                        )
                                } else {
                                    java.io.FileOutputStream(
                                        java.io.File(
                                            phoneDownloadDir(), file.name
                                        )
                                    )
                                }
                            },
                            onProgress = { received ->
                                if (file.size > 0) {
                                    val percent = (
                                        received * 100 / file.size
                                        ).toInt()
                                    runOnUiThread {
                                        bar.progress = percent
                                        status.text =
                                            "جارٍ استقبال " +
                                                "${file.name}: " +
                                                CompanionClient
                                                    .formatBytes(received) +
                                                " من " +
                                                CompanionClient
                                                    .formatBytes(file.size) +
                                                " ($percent٪)"
                                    }
                                }
                            }
                        )
                    }
                    if (error == null) {
                        if (Build.VERSION.SDK_INT >= 29) pendingUri?.let { uri ->
                            val values = android.content.ContentValues()
                                .apply {
                                    put(
                                        android.provider.MediaStore
                                            .MediaColumns.IS_PENDING, 0
                                    )
                                }
                            runCatching {
                                contentResolver.update(
                                    uri, values, null, null
                                )
                            }
                        }
                        done++
                        bar.progress = 100
                    } else {
                        pendingUri?.let { uri ->
                            runCatching {
                                contentResolver.delete(uri, null, null)
                            }
                        }
                        failures += "${file.name}: $error"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    pendingUri?.let { uri ->
                        runCatching {
                            contentResolver.delete(uri, null, null)
                        }
                    }
                    failures += "${file.name}: تعذر الاستقبال، تأكد " +
                        "أن الشاشة متصلة وعلى نفس Wi-Fi ثم أعد المحاولة"
                }
            }
            dialog.dismiss()
            val summary = buildString {
                if (done > 0) {
                    append(
                        "تم استقبال $done ملف من الشاشة في جوالك " +
                            "Download/Mi Remote ✅"
                    )
                }
                if (failures.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("لم يُستقبل:\n" + failures.joinToString("\n"))
                }
                if (isEmpty()) append("لم يُستقبل أي ملف")
            }
            themedBuilder()
                .setTitle("استقبال ملفات من الشاشة")
                .setMessage(summary)
                .setPositiveButton("حسناً", null)
                .show()
        }
    }

    // ---------- EShare-style extras behind the one connection ----------

    @Volatile private var castServer: java.net.ServerSocket? = null
    @Volatile private var cameraStreaming = false
    @Volatile private var micStreaming = false

    /**
     * After a BLE mic write failure the channel counts as unstable
     * for a minute, so the next voice session starts on Wi-Fi
     * instead of failing again mid-sentence.
     */
    @Volatile private var bleMicUnstableUntilMs = 0L

    private fun localIpAddress(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull {
                it is java.net.Inet4Address && it.isSiteLocalAddress &&
                    !it.isLoopbackAddress
            }?.hostAddress
    }.getOrNull()

    /** Pick a video/image/audio file to play on the TV, no copy. */
    private fun requestCastMedia() {
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                showOneTimeSetupDialog()
                return@discoverCompanionHost
            }
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("video/*", "image/*", "audio/*")
                )
            }
            runCatching { startActivityForResult(intent, 7003) }
                .onFailure { show("تعذر فتح متصفح الملفات على الجوال") }
        }
    }

    /**
     * Stream the chosen media from the phone over the local network
     * (HTTP with Range, so video seeking works); the companion plays
     * it directly. The file is never copied to the TV.
     */
    private fun startCastMedia(uri: android.net.Uri) {
        val target = companionTarget() ?: run {
            showOneTimeSetupDialog(); return
        }
        val ip = localIpAddress() ?: run {
            show("تعذر معرفة عنوان جوالك على الشبكة؛ تأكد من Wi-Fi")
            return
        }
        val mime = contentResolver.getType(uri)
            ?: "application/octet-stream"
        val (name, size) = fileNameAndSize(uri)
        runCatching { castServer?.close() }
        val server = runCatching { java.net.ServerSocket(0) }
            .getOrElse {
                show("تعذر فتح منفذ البث على الجوال"); return
            }
        castServer = server
        val token = java.util.UUID.randomUUID().toString()
        kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }
                    .getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        client.use { socket ->
                            socket.soTimeout = 30_000
                            val reader = socket.getInputStream()
                                .bufferedReader(Charsets.UTF_8)
                            val requestLine = reader.readLine()
                                .orEmpty()
                            var rangeStart = 0L
                            var rangeEnd = -1L
                            while (true) {
                                val line = reader.readLine()
                                if (line.isNullOrEmpty()) break
                                if (line.lowercase()
                                        .startsWith("range:")
                                ) {
                                    val spec = line.substringAfter("=")
                                    rangeStart = spec
                                        .substringBefore("-")
                                        .trim().toLongOrNull() ?: 0L
                                    rangeEnd = spec
                                        .substringAfter("-", "")
                                        .trim().toLongOrNull() ?: -1L
                                }
                            }
                            val out = socket.getOutputStream()
                            if (!requestLine.contains(token)) {
                                out.write(
                                    ("HTTP/1.1 404 Not Found\r\n" +
                                        "Content-Length: 0\r\n" +
                                        "Connection: close\r\n\r\n")
                                        .toByteArray(Charsets.UTF_8)
                                )
                                out.flush()
                                return@use
                            }
                            val total = if (size > 0) size else -1L
                            val end = when {
                                rangeEnd >= 0 -> rangeEnd
                                total > 0 -> total - 1
                                else -> -1L
                            }
                            val length = if (total > 0 && end >= 0) {
                                end - rangeStart + 1
                            } else -1L
                            val head = buildString {
                                append(
                                    if (rangeStart > 0) {
                                        "HTTP/1.1 206 Partial Content\r\n"
                                    } else {
                                        "HTTP/1.1 200 OK\r\n"
                                    }
                                )
                                append("Content-Type: $mime\r\n")
                                append("Accept-Ranges: bytes\r\n")
                                if (length >= 0) {
                                    append("Content-Length: $length\r\n")
                                }
                                if (total > 0 && end >= 0) {
                                    append(
                                        "Content-Range: bytes " +
                                            "$rangeStart-$end/$total\r\n"
                                    )
                                }
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(head.toByteArray(Charsets.UTF_8))
                            contentResolver.openInputStream(uri)
                                ?.use { input ->
                                    var toSkip = rangeStart
                                    while (toSkip > 0) {
                                        val skipped = input.skip(toSkip)
                                        if (skipped <= 0) break
                                        toSkip -= skipped
                                    }
                                    val buffer = ByteArray(64 * 1024)
                                    var remaining = length
                                    while (remaining != 0L) {
                                        val want = if (remaining < 0) {
                                            buffer.size
                                        } else {
                                            minOf(
                                                buffer.size.toLong(),
                                                remaining
                                            ).toInt()
                                        }
                                        val n = input.read(buffer, 0, want)
                                        if (n < 0) break
                                        out.write(buffer, 0, n)
                                        if (remaining > 0) remaining -= n
                                    }
                                }
                            out.flush()
                        }
                    }
                }
            }
        }
        val url = "http://$ip:${server.localPort}/cast/$token"
        activityScope.launch {
            val (ok, message) = companionCommandSuspend(
                CompanionClient.buildCommand(
                    "cast_media", text = url, pkg = mime
                )
            )
            if (!ok) {
                runCatching { server.close() }
                show("تعذر العرض على الشاشة: $message")
                return@launch
            }
            themedBuilder()
                .setTitle("عرض وسائط على الشاشة")
                .setMessage(
                    "يعرض الآن على الشاشة مباشرة دون نسخ:\n$name"
                )
                .setPositiveButton("⏹ إيقاف العرض") { _, _ ->
                    runCatching { server.close() }
                    activityScope.launch {
                        companionCommandSuspend(
                            CompanionClient.buildCommand("cast_stop")
                        )
                    }
                }
                .setNegativeButton("إبقاء العرض", null)
                .show()
        }
    }

    /** Live phone camera on the TV (sequential JPEG frames). */
    private fun requestCameraCast() {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA), 7101
            )
            return
        }
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                showOneTimeSetupDialog()
                return@discoverCompanionHost
            }
            startCameraCast()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCameraCast() {
        val target = companionTarget() ?: run {
            showOneTimeSetupDialog(); return
        }
        if (cameraStreaming) {
            show("كاميرا الجوال تعمل على الشاشة بالفعل")
            return
        }
        val manager = getSystemService(
            android.hardware.camera2.CameraManager::class.java
        ) ?: run {
            show("الكاميرا غير متاحة على هذا الجوال"); return
        }
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(
                    android.hardware.camera2.CameraCharacteristics
                        .LENS_FACING
                ) == android.hardware.camera2.CameraCharacteristics
                    .LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull() ?: run {
            show("الكاميرا غير متاحة على هذا الجوال"); return
        }
        val thread = android.os.HandlerThread("mi-remote-camera")
            .apply { start() }
        val handler = Handler(thread.looper)
        val reader = android.media.ImageReader.newInstance(
            640, 480, android.graphics.ImageFormat.JPEG, 2
        )
        var lastSent = 0L
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }
                .getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (!cameraStreaming || now - lastSent < 250) {
                    return@setOnImageAvailableListener
                }
                lastSent = now
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                val base64 = android.util.Base64.encodeToString(
                    bytes, android.util.Base64.NO_WRAP
                )
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        CompanionClient.postFrame(
                            target.first, target.second, base64
                        )
                    }
                }
            } finally {
                image.close()
            }
        }, handler)
        cameraStreaming = true
        var cameraDevice: android.hardware.camera2.CameraDevice? = null
        var session: android.hardware.camera2.CameraCaptureSession? =
            null
        fun stopCamera() {
            cameraStreaming = false
            runCatching { session?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
            activityScope.launch {
                companionCommandSuspend(
                    CompanionClient.buildCommand("frame_stop")
                )
            }
        }
        runCatching {
            manager.openCamera(
                cameraId,
                object : android.hardware.camera2.CameraDevice
                    .StateCallback() {
                    override fun onOpened(
                        camera: android.hardware.camera2.CameraDevice
                    ) {
                        cameraDevice = camera
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(reader.surface),
                            object : android.hardware.camera2
                                .CameraCaptureSession.StateCallback() {
                                override fun onConfigured(
                                    s: android.hardware.camera2
                                        .CameraCaptureSession
                                ) {
                                    session = s
                                    val request = camera
                                        .createCaptureRequest(
                                            android.hardware.camera2
                                                .CameraDevice
                                                .TEMPLATE_PREVIEW
                                        ).apply {
                                            addTarget(reader.surface)
                                            set(
                                                android.hardware.camera2
                                                    .CaptureRequest
                                                    .JPEG_QUALITY,
                                                70.toByte()
                                            )
                                        }.build()
                                    runCatching {
                                        s.setRepeatingRequest(
                                            request, null, handler
                                        )
                                    }
                                }

                                override fun onConfigureFailed(
                                    s: android.hardware.camera2
                                        .CameraCaptureSession
                                ) {
                                    runOnUiThread {
                                        show("تعذر بدء كاميرا الجوال")
                                    }
                                    stopCamera()
                                }
                            },
                            handler
                        )
                    }

                    override fun onDisconnected(
                        camera: android.hardware.camera2.CameraDevice
                    ) {
                        stopCamera()
                    }

                    override fun onError(
                        camera: android.hardware.camera2.CameraDevice,
                        error: Int
                    ) {
                        runOnUiThread {
                            show("تعذر بدء كاميرا الجوال")
                        }
                        stopCamera()
                    }
                },
                handler
            )
        }.onFailure {
            cameraStreaming = false
            show("تعذر بدء كاميرا الجوال")
            return
        }
        themedBuilder()
            .setTitle("كاميرا الجوال على الشاشة")
            .setMessage(
                "كاميرا جوالك تُبث الآن إلى الشاشة مباشرة " +
                    "(صور متتابعة، ليست فيديو سلساً)."
            )
            .setPositiveButton("⏹ إيقاف الكاميرا") { _, _ ->
                stopCamera()
            }
            .setNegativeButton("إبقاء البث", null)
            .show()
    }

    /** Live phone microphone on the TV speakers. */
    private fun requestMicCast() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO), 7102
            )
            return
        }
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                showOneTimeSetupDialog()
                return@discoverCompanionHost
            }
            startMicCast()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCast() {
        val target = companionTarget() ?: run {
            showOneTimeSetupDialog(); return
        }
        if (micStreaming) {
            show("ميكروفون الجوال يعمل على الشاشة بالفعل")
            return
        }
        micStreaming = true
        kotlin.concurrent.thread(isDaemon = true) {
            var recorder: android.media.AudioRecord? = null
            try {
                val rate = 16_000
                val minBuffer = android.media.AudioRecord
                    .getMinBufferSize(
                        rate,
                        android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT
                    )
                recorder = android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC,
                    rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, 16_384)
                )
                // Voice channel is chosen once, before any audio is
                // sent: BLE only when connected and stable, else
                // Wi-Fi automatically. Never switch mid-stream --
                // replaying over Wi-Fi what BLE already played would
                // execute the same audio twice. A BLE write failure
                // ends this session and marks BLE unstable, so the
                // next session starts on Wi-Fi.
                val voiceChannel = CommandRouter.voiceChannel(
                    bleReady = BleCompanionClient.isConnected,
                    bleStable = BleCompanionClient.bleAudioStable &&
                        System.currentTimeMillis() >=
                        bleMicUnstableUntilMs
                )
                if (voiceChannel == CommandRouter.Channel.BLE) {
                    recorder.startRecording()
                    val buffer = ByteArray(2048)
                    while (micStreaming) {
                        val n = recorder.read(buffer, 0, buffer.size)
                        if (n > 0) {
                            if (!BleCompanionClient.sendMicChunk(
                                    buffer.copyOf(n)
                                )
                            ) {
                                bleMicUnstableUntilMs =
                                    System.currentTimeMillis() + 60_000
                                if (micStreaming) {
                                    runOnUiThread {
                                        show(
                                            "انقطع صوت البلوتوث؛ " +
                                                "المحاولة التالية " +
                                                "ستكون عبر الوايفاي " +
                                                "تلقائياً"
                                        )
                                    }
                                }
                                break
                            }
                        } else if (n < 0) {
                            break
                        }
                    }
                    return@thread
                }
                CompanionClient.openMicStream(
                    target.first, target.second
                ).use { socket ->
                    val out = socket.getOutputStream()
                    recorder.startRecording()
                    val buffer = ByteArray(4096)
                    while (micStreaming) {
                        val n = recorder.read(buffer, 0, buffer.size)
                        if (n > 0) {
                            out.write(buffer, 0, n)
                            out.flush()
                        } else if (n < 0) {
                            break
                        }
                    }
                }
            } catch (error: Exception) {
                if (micStreaming) {
                    runOnUiThread {
                        show(
                            "انقطع بث الميكروفون؛ تأكد أن الشاشة " +
                                "متصلة وعلى نفس Wi-Fi"
                        )
                    }
                }
            } finally {
                micStreaming = false
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
            }
        }
        themedBuilder()
            .setTitle("ميكروفون الجوال على الشاشة")
            .setMessage(
                "صوتك من الجوال يخرج الآن من سماعات الشاشة مباشرة."
            )
            .setPositiveButton("⏹ إيقاف الميكروفون") { _, _ ->
                micStreaming = false
            }
            .setNegativeButton("إبقاء البث", null)
            .show()
    }

    /** TV -> phone: sequential frames from the companion screenshot. */
    private fun startTvMirror(pkg: String?) {
        val target = companionTarget() ?: run {
            show("ثبّت المرافق على الشاشة وفعّله أولاً من الإعدادات")
            return
        }
        mirrorActive = true
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(-1, dp(420))
        }
        // Direct touch on the mirror controls the TV: tap = click at
        // that exact spot, drag = swipe between the two points.
        var downX = 0f
        var downY = 0f
        fun mirrorFraction(
            view: View, x: Float, y: Float
        ): Pair<Float, Float>? {
            val drawable = image.drawable
            val intrinsicW = drawable?.intrinsicWidth ?: 1920
            val intrinsicH = drawable?.intrinsicHeight ?: 1080
            if (intrinsicW <= 0 || intrinsicH <= 0) return null
            val scale = minOf(
                view.width.toFloat() / intrinsicW,
                view.height.toFloat() / intrinsicH
            )
            val shownW = intrinsicW * scale
            val shownH = intrinsicH * scale
            val left = (view.width - shownW) / 2f
            val top = (view.height - shownH) / 2f
            val fx = (x - left) / shownW
            val fy = (y - top) / shownH
            if (fx < 0f || fx > 1f || fy < 0f || fy > 1f) return null
            return fx to fy
        }
        image.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val start = mirrorFraction(view, downX, downY)
                    val end = mirrorFraction(view, event.x, event.y)
                    if (start != null && end != null) {
                        val moved = kotlin.math.hypot(
                            event.x - downX, event.y - downY
                        )
                        activityScope.launch {
                            if (moved < dp(24)) {
                                companionCommandSuspend(
                                    CompanionClient.buildCommand(
                                        "tap",
                                        text = "${(end.first * 1000).toInt()}," +
                                            "${(end.second * 1000).toInt()}"
                                    )
                                )
                            } else {
                                companionCommandSuspend(
                                    CompanionClient.buildCommand(
                                        "swipe_at",
                                        text = "${(start.first * 1000).toInt()}," +
                                            "${(start.second * 1000).toInt()}," +
                                            "${(end.first * 1000).toInt()}," +
                                            "${(end.second * 1000).toInt()}"
                                    )
                                )
                            }
                        }
                    }
                    view.performClick()
                    true
                }
                else -> true
            }
        }
        val status = makeText("جارٍ الاتصال بالشاشة…", 13f, mutedColor, true)
            .apply { includeFontPadding = true }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            addView(status, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(8)
            })
            addView(image)
        }
        val dialog = themedBuilder()
            .setTitle("TV Mirror")
            .setView(form)
            .setNegativeButton("⏹ إيقاف العرض") { _, _ ->
                mirrorActive = false
            }
            .setOnDismissListener { mirrorActive = false }
            .create()
        dialog.show()
        activityScope.launch {
            if (pkg != null) {
                companionCommandSuspend(
                    CompanionClient.buildCommand("launch", pkg = pkg)
                )
                delay(1_500)
            }
            while (mirrorActive) {
                try {
                    val response = withContext(Dispatchers.IO) {
                        CompanionClient.commandWithRetry(
                            target.first, target.second,
                            CompanionClient.buildCommand("screenshot"),
                            attempts = 1
                        )
                    }
                    val frame = CompanionClient.stringField(response, "image")
                    if (CompanionClient.isOk(response) && frame != null) {
                        val bytes = android.util.Base64.decode(
                            frame, android.util.Base64.DEFAULT
                        )
                        val bitmap = BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size
                        )
                        if (bitmap != null) {
                            image.setImageBitmap(bitmap)
                            status.text = "متصل ✅ المس المرآة للتحكم: " +
                                "نقرة للاختيار وسحب للتمرير " +
                                "(صور متتابعة، ليست فيديو سلساً)"
                        }
                    } else {
                        status.text = CompanionClient.errorOf(response)
                            ?: "تعذر التقاط شاشة التلفزيون"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    status.text = "انقطع العرض مؤقتاً — جارٍ إعادة المحاولة…"
                }
                delay(700)
            }
        }
    }

    /** Phone -> TV: system consent, then frames to the companion. */
    @android.annotation.SuppressLint("NewApi")
    private fun requestShareScreen() {
        if (companionTarget() == null) {
            show("ثبّت المرافق على الشاشة وفعّله أولاً من الإعدادات")
            return
        }
        val manager = getSystemService(
            android.media.projection.MediaProjectionManager::class.java
        ) ?: run {
            show("مشاركة الشاشة غير مدعومة على هذا الجوال"); return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), 7001)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7003) {
            if (resultCode != RESULT_OK || data == null) return
            data.data?.let { startCastMedia(it) }
            return
        }
        if (requestCode == 7002) {
            if (resultCode != RESULT_OK || data == null) return
            val uris = mutableListOf<android.net.Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris += it }
                }
            }
            if (uris.isEmpty()) data.data?.let { uris += it }
            if (uris.isNotEmpty()) sendFilesToTv(uris)
            return
        }
        if (requestCode != 7001) return
        if (resultCode != RESULT_OK || data == null) {
            show("أُلغيت مشاركة الشاشة؛ لم يُشارك شيء")
            return
        }
        startShareScreen(resultCode, data)
    }

    @android.annotation.SuppressLint("NewApi")
    private fun startShareScreen(resultCode: Int, data: Intent) {
        val target = companionTarget() ?: return
        startForegroundService(Intent(this, CaptureService::class.java))
        val manager = getSystemService(
            android.media.projection.MediaProjectionManager::class.java
        ) ?: return
        val projection = manager.getMediaProjection(resultCode, data)
            ?: run {
                show("تعذر بدء مشاركة الشاشة")
                stopService(Intent(this, CaptureService::class.java))
                return
            }
        mediaProjection = projection
        shareActive = true
        val metrics = resources.displayMetrics
        val width = 720
        val height = (metrics.heightPixels * width / metrics.widthPixels)
            .coerceAtLeast(1)
        val reader = android.media.ImageReader.newInstance(
            width, height, android.graphics.PixelFormat.RGBA_8888, 2
        )
        virtualDisplay = projection.createVirtualDisplay(
            "ShareScreen", width, height, metrics.densityDpi,
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )
        val status = makeText(
            "متصل ✅ جارٍ عرض شاشة الجوال على التلفزيون " +
                "(صور متتابعة، ليست فيديو سلساً)",
            13f, mutedColor, true
        ).apply { includeFontPadding = true }
        val dialog = themedBuilder()
            .setTitle("Share Screen")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(status)
            })
            .setNegativeButton("⏹ إيقاف المشاركة فوراً") { _, _ ->
                stopShareScreen()
            }
            .setOnDismissListener { stopShareScreen() }
            .create()
        dialog.show()
        activityScope.launch {
            while (shareActive) {
                try {
                    val image = reader.acquireLatestImage()
                    if (image != null) {
                        val plane = image.planes[0]
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val bitmap = Bitmap.createBitmap(
                            width + rowPadding / pixelStride, height,
                            Bitmap.Config.ARGB_8888
                        )
                        bitmap.copyPixelsFromBuffer(buffer)
                        image.close()
                        val cropped = Bitmap.createBitmap(
                            bitmap, 0, 0, width, height
                        )
                        val out = java.io.ByteArrayOutputStream()
                        cropped.compress(Bitmap.CompressFormat.JPEG, 55, out)
                        val frame = android.util.Base64.encodeToString(
                            out.toByteArray(), android.util.Base64.NO_WRAP
                        )
                        withContext(Dispatchers.IO) {
                            CompanionClient.postFrame(
                                target.first, target.second, frame
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    status.text = "انقطع العرض مؤقتاً — جارٍ إعادة المحاولة…"
                }
                delay(500)
            }
            runCatching { reader.close() }
        }
    }

    private fun stopShareScreen() {
        if (!shareActive && mediaProjection == null) return
        shareActive = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        stopService(Intent(this, CaptureService::class.java))
        companionCommand(
            CompanionClient.buildCommand("frame_stop")
        ) { _, _ -> }
        show("أُوقفت مشاركة الشاشة")
    }

    /**
     * One owner per command (see [CommandRouter]): BLE carries
     * typing, favorites, real volume, tap/scroll, small files, media
     * casting, TV state and maintenance; Wi-Fi alone carries
     * sharing/mirror/camera, large files and screenshots. The
     * fallback channel takes over only when the primary was not
     * ready, failed before execution, or produced no ACK -- and then
     * only with the identical body, so the same seq/command id is
     * reused and the companion deduplicates instead of executing
     * twice. A definitive companion answer (ok or error) is final.
     */
    private suspend fun companionCommandSuspend(
        body: String
    ): Pair<Boolean, String> {
        val target = companionTarget()
            ?: return false to "المرافق غير مضبوط"
        val route = CommandRouter.route(
            CommandRouter.commandName(body)
        )
        // The retry below reuses this exact body, hence the same seq.
        val sameCommandId = CompanionClient.seqOf(body) != null
        var channel: CommandRouter.Channel? = route.primary
        var lastError = "تعذر الاتصال بالمرافق"
        while (channel != null) {
            val attempted = channel
            var outcome = CommandRouter.Outcome.NOT_READY
            when (attempted) {
                CommandRouter.Channel.BLE -> {
                    if (!BleCompanionClient.isConnected) {
                        if (hasBluetoothPermissions()) {
                            BleCompanionClient.ensureConnected(this)
                        }
                        outcome = CommandRouter.Outcome.NOT_READY
                        lastError = "قناة البلوتوث غير جاهزة"
                    } else {
                        val bleResponse = withContext(Dispatchers.IO) {
                            BleCompanionClient.command(body, target.second)
                        }
                        if (bleResponse == null) {
                            // Write failure or missing ACK: the command
                            // may already have run, so fallback needs
                            // the same command id (checked below).
                            outcome = CommandRouter.Outcome.NO_ACK
                            lastError = "لم يصل تأكيد المرافق عبر البلوتوث"
                        } else if (
                            sameCommandId &&
                            CompanionClient.ackOf(bleResponse) !=
                            CompanionClient.seqOf(body)
                        ) {
                            outcome = CommandRouter.Outcome.NO_ACK
                            lastError = "لم يصل تأكيد المرافق عبر البلوتوث"
                        } else {
                            return CompanionClient.isOk(bleResponse) to
                                (CompanionClient.errorOf(bleResponse)
                                    ?: bleResponse)
                        }
                    }
                }
                CommandRouter.Channel.WIFI -> {
                    try {
                        val response = withContext(Dispatchers.IO) {
                            CompanionClient.commandWithRetry(
                                target.first, target.second, body
                            )
                        }
                        if (
                            sameCommandId &&
                            CompanionClient.isOk(response) &&
                            CompanionClient.ackOf(response) !=
                            CompanionClient.seqOf(body)
                        ) {
                            outcome = CommandRouter.Outcome.NO_ACK
                            lastError = "لم يصل تأكيد المرافق عبر الوايفاي"
                        } else {
                            return CompanionClient.isOk(response) to
                                (CompanionClient.errorOf(response)
                                    ?: response)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // Connect failure and missing ACK look alike
                        // here; treat as NO_ACK so a fallback retry
                        // requires the same command id.
                        outcome = CommandRouter.Outcome.NO_ACK
                        lastError = error.message
                            ?: "تعذر الاتصال بالمرافق"
                    }
                }
                CommandRouter.Channel.HID -> {
                    // HID-owned functions are sent as HID reports by
                    // their callers, never as companion commands; if
                    // one arrives here, only its companion fallback
                    // may carry it.
                    outcome = CommandRouter.Outcome.NOT_READY
                    lastError = "قناة البلوتوث الأساسية غير متاحة"
                }
            }
            channel = CommandRouter.nextChannel(
                route, attempted, outcome, sameCommandId
            )
        }
        return false to lastError
    }

    private suspend fun adbShellSuspend(command: String): String {
        val host = adbHost()
            ?: throw IllegalStateException("ADB غير مقترن")
        return withContext(Dispatchers.IO) {
            TvAppsManager(this@MainActivity).shellCommand(host, command)
        }
    }

        private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true

        val connectGranted =
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

        val advertiseGranted =
            checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED

        val scanGranted =
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED

        return connectGranted && advertiseGranted && scanGranted
    }

    private fun requestBluetoothPermissions() {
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

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 7200) {
            if (missingPermissions().isEmpty()) {
                show("كل الصلاحيات جاهزة ✅")
                if (hasBluetoothPermissions()) registerHid()
            } else {
                themedBuilder()
                    .setTitle("الصلاحيات")
                    .setPositiveButton("فتح إعدادات الأذونات") { _, _ ->
                        openAppPermissionSettings()
                    }
                    .setNegativeButton("لاحقاً", null)
                    .show()
            }
            return
        }
        if (requestCode == 7101) {
            if (grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED
            ) requestCameraCast()
            else show("يلزم السماح بالكاميرا لبثها على الشاشة")
            return
        }
        if (requestCode == 7102) {
            if (grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED
            ) requestMicCast()
            else show("يلزم السماح بالميكروفون لبثه على الشاشة")
            return
        }
        if (requestCode != 100) return

        if (hasBluetoothPermissions()) {
            status.text = "تم منح صلاحيات Bluetooth"
            status.setTextColor(greenColor)
            registerHid()
        } else {
            show("يلزم السماح بصلاحيتي Bluetooth للاتصال")
            status.text = "صلاحيات Bluetooth غير مكتملة"
            status.setTextColor(mutedColor)
        }
    }

    @SuppressLint("MissingPermission") // checked via hasBluetoothPermissions()
    private fun registerHid() {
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
                    currentDescriptor(), currentSubclass(), !shahidMode
                )
            }

        } catch (e: SecurityException) {
            show("تحقق من صلاحيات Bluetooth")
        } catch (e: Exception) {
            show("تعذر بدء Bluetooth: ${e.message}")
        }
    }
        @SuppressLint("MissingPermission") // checked below
        private fun showBondedDevices(autoOnly: Boolean = false) {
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
                // show the picker when Ahmad presses the one button.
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
     * Bluetooth device list, shown immediately when Ahmad chooses
     * «اتصال بلوتوث»: bonded devices first, nearby devices appear as
     * discovery finds them. Picking one connects directly -- HID
     * registration runs in parallel and the picked device connects
     * as soon as it completes, instead of the list waiting behind
     * registration (which hid it entirely when registration failed).
     */
    @SuppressLint("MissingPermission") // permissions checked inside
    private fun showBluetoothDeviceList() {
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
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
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
        ErrorLog.record(
            "بلوتوث",
            "عُرضت قائمة الأجهزة: ${devices.size} مقترن، " +
                "والبحث عن القريبة جارٍ"
        )
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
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
    private fun selectBluetoothDevice(device: BluetoothDevice) {
        allowPairingAgain()
        hidConnectRequested = true
        wifiQueuedAfterBluetooth = true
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
                    bondReceiver, bondFilter, RECEIVER_NOT_EXPORTED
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
            registerHid()
        }
    }

    /**
     * Calibration that actually centers the cursor: HID is relative, so
     * zeroing the direction reference alone leaves the cursor wherever
     * it was. Drive it into the top-left corner, then right/down by
     * half the screen (real size from the companion when available,
     * Full HD estimate otherwise), then zero the reference with the
     * phone pointing at screen center. Air motion is paused during
     * the move so there is no jump afterwards.
     */
    private fun calibrateAndCenterCursor(silent: Boolean = false) {
        if (shahidMode) {
            show("المعايرة غير متاحة في وضع شاهد")
            return
        }
        if (!silent) show("جارٍ نقل المؤشر إلى منتصف الشاشة…")
        activityScope.launch {
            var width = 1920
            var height = 1080
            if (companionTarget() != null) {
                val (ok, response) = companionCommandSuspend(
                    CompanionClient.buildCommand("ping")
                )
                if (ok) {
                    Regex("\"width\"\\s*:\\s*(\\d+)").find(response)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { if (it > 0) width = it }
                    Regex("\"height\"\\s*:\\s*(\\d+)").find(response)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { if (it > 0) height = it }
                }
            }
            cursorTracker.onScreenSize(width, height)
            if (!hidConnected() && companionTarget() != null) {
                companionCommandSuspend(
                    CompanionClient.buildCommand("cursor_center")
                )
                cursorTracker.onCalibratedCenter()
                airMouse.calibrate()
                if (!silent) show("المؤشر في منتصف الشاشة")
                return@launch
            }
            val wasActive = airMouse.active
            airMouse.active = false
            airMouse.calibrate()
            for ((dx, dy) in CenterCalibration.steps(width, height)) {
                var remainingX = dx
                var remainingY = dy
                while (remainingX != 0 || remainingY != 0) {
                    val stepX = remainingX.coerceIn(-127, 127)
                    val stepY = remainingY.coerceIn(-127, 127)
                    sendMouse(stepX, stepY, 0, 0)
                    remainingX -= stepX
                    remainingY -= stepY
                    delay(24)
                }
                delay(250)
            }
            // Zero the reference at the centered position; the cursor
            // then stays put while the hand is still.
            airMouse.calibrate()
            cursorTracker.onCalibratedCenter()
            airMouse.active = wasActive
            if (!silent) show("تمت المعايرة: المؤشر في المنتصف")
        }
    }


    /**
     * Click that actually selects inside TV apps, where the HID mouse
     * cursor may be ignored entirely ("as if the mouse does not exist"):
     * one confirmed path only -- companion gesture tap at the synced
     * cursor position, else companion click of the focused item, else
     * OK key. Success requires the companion ACK; failure is shown in
     * Arabic with the setup route, never silence.
     */
    private fun clickInApp() {
        if (companionTarget() == null) {
            clickFocusedItem()
            showCompanionNeededOnce("النقر على المحتوى")
            return
        }
        activityScope.launch {
            val (pingOk, ping) = companionCommandSuspend(
                CompanionClient.buildCommand("ping")
            )
            if (!pingOk) {
                clickFocusedItem()
                show(
                    "تعذر الوصول للمرافق على الشاشة؛ أرسلت OK للعنصر " +
                        "المركّز. تأكد من الاتصال الواحد ثم أعد المحاولة"
                )
                return@launch
            }
            val w = CompanionClient.longField(ping, "width")
            val h = CompanionClient.longField(ping, "height")
            if (w != null && h != null) {
                cursorTracker.onScreenSize(w.toInt(), h.toInt())
            }
            if (!CompanionClient.accessibilityOf(ping)) {
                clickFocusedItem()
                showCompanionNeededOnce("النقر على المحتوى")
                return@launch
            }
            // Bluetooth moved the real cursor; sync the companion
            // cursor to the tracked position so its tap lands under it.
            companionCommandSuspend(
                CompanionClient.buildCommand(
                    "cursor_set", text = cursorTracker.tapText()
                )
            )
            val (tapOk, tapResult) = companionCommandSuspend(
                CompanionClient.buildCommand("cursor_tap")
            )
            if (tapOk) return@launch
            // Gesture not confirmed: select the focused item via the
            // companion, and only then fall back to the OK key.
            val (focusedOk, _) = companionCommandSuspend(
                CompanionClient.buildCommand("click_focused")
            )
            if (focusedOk) return@launch
            clickFocusedItem()
            show(
                "لم يؤكد المرافق تنفيذ النقر؛ أرسلت OK " +
                    "للعنصر المركّز"
            )
        }
    }

    private fun clickFocusedItem() {
        if (adbHost() != null) {
            adbShell("input keyevent 23")
        } else {
            sendKey(0x28)
        }
    }

    // Batched Wi-Fi mouse: movements coalesce for 16ms and a single
    // in-flight request carries the accumulated delta, so fast
    // touchpad/air motion stays responsive over the local network.
    private var pendingCursorDx = 0
    private var pendingCursorDy = 0
    private var pendingCursorWheel = 0
    private var pendingCursorPan = 0
    private var cursorFlushScheduled = false
    private var cursorInFlight = false
    private val cursorHandler = Handler(Looper.getMainLooper())

    private fun scheduleCursorFlush() {
        if (cursorFlushScheduled || cursorInFlight) return
        cursorFlushScheduled = true
        cursorHandler.postDelayed({
            cursorFlushScheduled = false
            flushCursor()
        }, 16)
    }

    private fun flushCursor() {
        val target = companionTarget() ?: return
        val dx = pendingCursorDx
        val dy = pendingCursorDy
        val wheel = pendingCursorWheel
        val pan = pendingCursorPan
        if (dx == 0 && dy == 0 && wheel == 0 && pan == 0) return
        pendingCursorDx = 0
        pendingCursorDy = 0
        pendingCursorWheel = 0
        pendingCursorPan = 0
        cursorInFlight = true
        activityScope.launch {
            try {
                if (dx != 0 || dy != 0) {
                    companionCommandSuspend(
                        CompanionClient.buildCommand(
                            "cursor_move",
                            text = "${dx * 1000 / 1920}," +
                                "${dy * 1000 / 1080}"
                        )
                    )
                }
                if (wheel != 0 || pan != 0) {
                    companionCommandSuspend(
                        CompanionClient.buildCommand(
                            "cursor_scroll",
                            text = "${-pan * 30},${-wheel * 30}"
                        )
                    )
                }
            } finally {
                cursorInFlight = false
                if (pendingCursorDx != 0 || pendingCursorDy != 0 ||
                    pendingCursorWheel != 0 || pendingCursorPan != 0
                ) {
                    flushCursor()
                }
            }
        }
    }

    private fun sendMouse(
        dx: Int,
        dy: Int,
        buttons: Int,
        wheel: Int,
        pan: Int = 0
    ) {
        if (shahidMode) return
        // Bluetooth mouse is primary (touchpad + air); the Wi-Fi
        // companion cursor assists only when Bluetooth is down.
        if (!hidConnected() && companionTarget() != null) {
            cursorTracker.onMovementSent(dx, dy)
            pendingCursorDx += dx
            pendingCursorDy += dy
            pendingCursorWheel += wheel
            pendingCursorPan += pan
            if (buttons != 0) {
                flushCursor()
                companionCommand(
                    CompanionClient.buildCommand("cursor_tap")
                ) { _, _ -> }
            } else {
                scheduleCursorFlush()
            }
            return
        }
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        // Track only movement actually sent, or the estimate drifts
        // away from the visible cursor and taps land elsewhere.
        cursorTracker.onMovementSent(dx, dy)

        var remainingX = dx
        var remainingY = dy
        var remainingWheel = wheel
        var remainingPan = pan
        var first = true

        do {
            val stepX = remainingX.coerceIn(-127, 127)
            val stepY = remainingY.coerceIn(-127, 127)
            val stepWheel = remainingWheel.coerceIn(-127, 127)
            val stepPan = remainingPan.coerceIn(-127, 127)
            hidService?.sendReport(
                device,
                1,
                byteArrayOf(
                    (if (first) buttons else 0).toByte(),
                    stepX.toByte(),
                    stepY.toByte(),
                    stepWheel.toByte(),
                    stepPan.toByte()
                )
            )
            remainingX -= stepX
            remainingY -= stepY
            remainingWheel -= stepWheel
            remainingPan -= stepPan
            first = false
        } while (remainingX != 0 || remainingY != 0 || remainingWheel != 0 || remainingPan != 0 || first)
    }

    private fun hidConnected(): Boolean =
        host?.let { hidService?.isConnected(it) } == true

    /** Full network alternative when phone lacks HID device role. */
    private fun companionKey(name: String): Boolean {
        if (companionTarget() == null) return false
        companionCommand(
            CompanionClient.buildCommand("key", text = name)
        ) { ok, msg -> if (!ok) show("المرافق: $msg") }
        return true
    }

    private fun checkHidSupport() {
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        val supported = adapter != null &&
            packageManager.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_BLUETOOTH
            )
        if (!supported && companionTarget() == null) {
            themedBuilder()
                .setTitle("وضع المرافق عبر الشبكة")
                .setMessage(
                    "جوالك لا يدعم دور جهاز Bluetooth HID، لكن الريموت " +
                        "يعمل كاملاً عبر التطبيق المرافق على الشاشة " +
                        "(تنقّل، OK، رجوع، رئيسية، صوت، كتابة عربية). " +
                        "اضغط زر الاتصال الواحد وسيُثبّت المرافق ويُضبط تلقائياً."
                )
                .setPositiveButton("اتصال واحد") { _, _ ->
                    connectEverything()
                }
                .setNegativeButton("لاحقاً", null)
                .show()
        }
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        // Bluetooth primary; Wi-Fi assists only when HID is down.
        if (hidKey(code, modifier)) return
        val androidCode = when (code) {
            0x52 -> 19; 0x51 -> 20; 0x50 -> 21; 0x4F -> 22
            0x28 -> 23; 0x29 -> 4; 0x2A -> 67
            else -> null
        }
        if (androidCode == null || !wifiKeyEvent(androidCode)) {
            wifiUnavailable()
        }
    }

    private fun sendConsumer(usage: Int) {
        // Bluetooth primary for every consumer key, volume included;
        // the real TV degree is then read back over Wi-Fi.
        if (hidConsumer(usage)) {
            if (usage == 0x00E9 || usage == 0x00EA || usage == 0x00E2) {
                refreshTvVolume(delayMs = 300)
            }
            return
        }
        when (usage) {
            0x00E9, 0x00EA, 0x00E2 -> {
                val cmd = when (usage) {
                    0x00E9 -> "volume_up"
                    0x00EA -> "volume_down"
                    else -> "mute"
                }
                if (companionTarget() != null) {
                    companionCommand(
                        CompanionClient.buildCommand(cmd)
                    ) { ok, _ ->
                        if (ok) refreshTvVolume(delayMs = 300)
                    }
                    return
                }
                val code = when (usage) {
                    0x00E9 -> 24; 0x00EA -> 25; else -> 164
                }
                if (!wifiKeyEvent(code)) wifiUnavailable()
            }
            else -> {
                val code = when (usage) {
                    0x0030 -> 26; 0x0223 -> 3; 0x0224 -> 4
                    0x0040 -> 187; 0x00CD -> 85; 0x00B5 -> 87
                    0x00B6 -> 88; 0x00CF -> 231
                    else -> null
                }
                if (code == null || !wifiKeyEvent(code)) {
                    wifiUnavailable()
                }
            }
        }
    }

    private fun adbHost(): String? {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val host = prefs.getString("wifi_host", null)
        return if (prefs.getBoolean("wifi_adb_paired", false) &&
            !host.isNullOrBlank()
        ) host else null
    }

    private fun companionTarget(): Pair<String, String>? {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val host = prefs.getString("companion_host", null)
        val token = prefs.getString("companion_token", null)
        return if (!host.isNullOrBlank() && (token?.length ?: 0) >= 32)
            host to token!! else null
    }

    private val companionNeededShown = mutableSetOf<String>()

    /**
     * Arabic/scroll/click inside apps need the companion on the TV.
     * Instead of a vague failure, detect its real state over ADB and
     * offer one-tap install from this phone (the companion APK is
     * embedded in Mi Remote) plus step-by-step activation guidance.
     */
    private fun showCompanionNeededOnce(feature: String) {
        // No connection prompt per press: if the one-time Wireless
        // Debugging pairing is saved, set the companion up silently.
        if (adbHost() != null) {
            ensureCompanionReady(silent = true)
            if (companionNeededShown.add(feature)) {
                show("جارٍ ربط المرافق تلقائياً لـ$feature…")
            }
            return
        }
        if (!companionNeededShown.add(feature)) return
        themedBuilder()
            .setTitle("إعداد لمرة واحدة")
            .setMessage(
                "$feature يحتاج المرافق على الشاشة. اضغط الزر وسيتم " +
                    "إعداد تصحيح الأخطاء اللاسلكي مرة واحدة خلف زر " +
                    "الاتصال الواحد، ثم يُحفظ ولا يُطلب في كل مرة. " +
                    "الاتصال تلقائي ويُحفظ."
            )
            .setPositiveButton("اتصال واحد") { _, _ -> connectEverything() }
            .setNegativeButton("لاحقاً", null)
            .show()
    }

    private fun showCompanionSetupDialog(feature: String? = null) {
        val host = adbHost()
        val title = if (feature != null) {
            "$feature يحتاج التطبيق المرافق على الشاشة"
        } else {
            "التطبيق المرافق على الشاشة"
        }
        // Custom view: the big gold install button is part of the dialog
        // from the first frame. (AlertDialog.setButton() after show()
        // never renders, which hid the install button entirely.)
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
                "⏳  جارٍ تثبيت المرافق على الشاشة…"
            } else {
                "⬇  تثبيت/تحديث المساعد على الشاشة"
            }
        }
        installButton = makeButton("⬇  تثبيت/تحديث المساعد على الشاشة") {
            if (installing) return@makeButton
            if (host == null) {
                status.text = "اقترن Wi-Fi بالشاشة أولاً: فعّل «تصحيح " +
                    "الأخطاء اللاسلكي» على الشاشة ثم اضغط «إعداد Wi-Fi» " +
                    "بالأسفل مرة واحدة، وبعدها عد واضغط زر التثبيت."
                return@makeButton
            }
            setInstalling(true)
            status.text = "جارٍ دفع المرافق من جوالك إلى الشاشة " +
                "وتثبيته عبر Wi-Fi… لا تغلق التطبيق."
            installCompanionFromPhone(
                onSuccess = {
                    setInstalling(false)
                    status.text = "ثُبّت المرافق على الشاشة ✅\n" +
                        companionActivationSteps()
                    secondaryButton.text = "فتح المرافق على الشاشة"
                    secondaryButton.visibility = View.VISIBLE
                    secondaryButton.setOnClickListener { openCompanionOnTv() }
                },
                onError = { message ->
                    setInstalling(false)
                    status.text = "تعذر تثبيت المرافق: $message\n\n" +
                        "تأكد أن «تصحيح الأخطاء اللاسلكي» مفعّل على " +
                        "الشاشة وأن الجوال والشاشة على نفس Wi-Fi، " +
                        "ثم اضغط زر التثبيت مجدداً."
                }
            )
        }.apply {
            background = shape(accentColor, 18, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            textSize = 16f
        }
        secondaryButton = makeButton("اتصال واحد") {
            dialog.dismiss()
            connectEverything()
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            visibility = if (host == null) View.VISIBLE else View.GONE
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
        if (host == null) {
            status.text = "المرافق غير مثبّت على الشاشة. اضغط " +
                "«اتصال واحد» بالأسفل لإعداد تصحيح الأخطاء اللاسلكي " +
                "مرة واحدة، ثم الزر الذهبي «ثبّت المرافق على الشاشة»."
            return
        }
        activityScope.launch {
            val state = runCatching {
                TvAppsManager(this@MainActivity).companionState(host)
            }.getOrElse { TvAppsManager.CompanionState.UNKNOWN }
            if (installing) return@launch
            when (state) {
                TvAppsManager.CompanionState.NOT_INSTALLED,
                TvAppsManager.CompanionState.UNKNOWN -> {
                    status.text = "المرافق غير مثبّت على الشاشة. اضغط " +
                        "الزر الذهبي بالأسفل وسيُثبّت من جوالك مباشرة " +
                        "عبر Wi-Fi، دون نقل ملفات ودون حظر Play Protect."
                }
                TvAppsManager.CompanionState.INSTALLED_DISABLED -> {
                    status.text = companionActivationSteps()
                    installButton.text = "⬇  إعادة تثبيت/تحديث المرافق"
                    secondaryButton.text = "فتح المرافق على الشاشة"
                    secondaryButton.visibility = View.VISIBLE
                    secondaryButton.setOnClickListener { openCompanionOnTv() }
                }
                TvAppsManager.CompanionState.ENABLED -> {
                    status.text = "المرافق مثبّت وخدمة إمكانية الوصول " +
                        "مفعّلة ✅ ويُضبط عنوانه ورمزه تلقائياً عبر " +
                        "تصحيح الأخطاء اللاسلكي، دون إدخال أي بيانات."
                    installButton.text = "⬇  إعادة تثبيت/تحديث المرافق"
                    secondaryButton.text = "فتح المرافق على الشاشة"
                    secondaryButton.visibility = View.VISIBLE
                    secondaryButton.setOnClickListener { openCompanionOnTv() }
                }
            }
        }
    }

    private fun companionActivationSteps(): String =
        "المرافق مثبّت لكن خدمة إمكانية الوصول غير مفعّلة. فعّلها مرة واحدة:\n" +
            "1) على الشاشة افتح تطبيق Mi Remote Companion.\n" +
            "2) اضغط زر «تفعيل إمكانية الوصول».\n" +
            "3) في شاشة النظام فعّل «Mi Remote Companion» وأكّد.\n" +
            "4) إن ظهرت «إعدادات مقيدة»: الإعدادات ← التطبيقات ← " +
            "Mi Remote Companion ← السماح بالإعدادات المقيدة، ثم كرر.\n" +
            "5) ارجع للمرافق وتأكد أن الحالة «مفعّلة ✅». لا تُدخل " +
            "أي عنوان أو رمز يدوياً؛ يُضبطان تلقائياً."

    private fun openCompanionOnTv() {
        adbShell(
            "am start -n ${TvAppsManager.COMPANION_PACKAGE}/.MainActivity",
            onDone = { show("فُتح المرافق على الشاشة") },
            onError = { show("تعذر فتح المرافق: ${it.message}") }
        )
    }

    /** Saves companion host+token fetched over ADB; no manual copying. */
    private suspend fun autoConfigureCompanion(host: String): Boolean {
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
    private suspend fun verifiedCompanionApkFile(): File =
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
    private fun signingFingerprints(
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

    /** One-tap companion install: embedded APK -> ADB push -> pm install. */
    private fun installCompanionFromPhone(
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        val host = adbHost() ?: run {
            val message = "اقترن Wi-Fi بالشاشة أولاً من الإعدادات"
            if (onError != null) onError(message) else show(message)
            return
        }
        // Explicit install/update is a deliberate pairing action.
        allowPairingAgain()
        if (onSuccess == null) show("جارٍ تثبيت المرافق على الشاشة…")
        activityScope.launch {
            try {
                // Verified (hash + signature) before any byte is
                // sent to the TV; a bad signature aborts here.
                val apkFile = verifiedCompanionApkFile()
                try {
                    TvAppsManager(this@MainActivity).installCompanion(
                        host, FileInputStream(apkFile)
                    )
                } finally {
                    apkFile.delete()
                }
                autoConfigureCompanion(host)
                if (onSuccess != null) {
                    onSuccess()
                } else {
                    themedBuilder()
                        .setTitle("ثُبّت المرافق على الشاشة ✅")
                        .setMessage(companionActivationSteps())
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
                        .setTitle("تعذر تثبيت المرافق")
                        .setMessage(
                            message +
                                "\n\nتأكد أن «تصحيح الأخطاء اللاسلكي» مفعّل " +
                                "على الشاشة وأن الجوال والشاشة على نفس Wi-Fi."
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
    private fun companionCommand(
        body: String,
        onResult: (Boolean, String) -> Unit
    ) {
        activityScope.launch {
            val (ok, message) = companionCommandSuspend(body)
            onResult(ok, message)
        }
    }

    private fun adbShell(
        command: String,
        onDone: ((String) -> Unit)? = null,
        onError: ((Exception) -> Unit)? = null
    ) {
        val host = adbHost() ?: run {
            onError?.invoke(IllegalStateException("ADB غير مقترن"))
            return
        }
        activityScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    TvAppsManager(this@MainActivity).shellCommand(host, command)
                }
                onDone?.invoke(out)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onError?.invoke(error)
            }
        }
    }

    /** Shows the volume degree bubble briefly, then hides it. */
    private fun showVolumeBubble(text: String) {
        if (!::volumeLabel.isInitialized) return
        volumeLabel.text = text
        volumeLabel.visibility = View.VISIBLE
        volumeBubbleHandler.removeCallbacksAndMessages(null)
        volumeBubbleHandler.postDelayed({
            volumeLabel.visibility = View.GONE
        }, 2_500)
    }

    /**
     * Instant degree on every +/- tap, like live typing: predict from
     * the last known real level and show it immediately; the real
     * reading arriving later corrects it in place.
     */
    private fun showPredictedVolume(deltaSteps: Int) {
        val level = tvVolume
        val current = predictedVolumeIndex ?: level?.index
        if (current == null) {
            showVolumeBubble(if (deltaSteps > 0) "الصوت +" else "الصوت −")
            refreshTvVolume()
            return
        }
        // One press = exactly one degree, as shown on the TV itself
        // (e.g. 15), never a converted percent.
        val max = level?.max?.takeIf { it > 0 } ?: Int.MAX_VALUE
        val predicted = (current + deltaSteps).coerceIn(0, max)
        predictedVolumeIndex = predicted
        showVolumeBubble("الصوت $predicted")
    }

    /**
     * Temporary slider opened by long-pressing a volume button: drag to
     * an absolute level, degree updates instantly while dragging, and
     * the dialog disappears on close. No permanent bar in the UI.
     */
    private fun showVolumeSliderDialog() {
        val degreeText = makeText(
            "الصوت " + (predictedVolumeIndex ?: tvVolume?.index ?: 0),
            20f, accentColor, true
        )
        val bar = SeekBar(this).apply {
            max = tvVolume?.max?.takeIf { it > 0 } ?: 25
            progress = (predictedVolumeIndex ?: tvVolume?.index ?: 0)
                .coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onProgressChanged(
                    seekBar: SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    if (fromUser) {
                        predictedVolumeIndex = progress
                        degreeText.text = "الصوت $progress"
                        showVolumeBubble("الصوت $progress")
                    }
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    setVolumeAbsolute(progress)
                }
            })
        }
        volumeDialogBar = bar
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(degreeText)
            addView(bar, LinearLayout.LayoutParams(-1, dp(48)))
        }
        refreshTvVolume()
        themedBuilder()
            .setTitle("مستوى الصوت")
            .setView(form)
            .setPositiveButton("تم", null)
            .setOnDismissListener { volumeDialogBar = null }
            .show()
    }

    private fun setVolumeAbsolute(degree: Int) {
        val level = tvVolume
        if (companionTarget() != null && level != null && level.max > 0) {
            companionCommand(
                CompanionClient.buildCommand(
                    "volume_set", percent = degree * 100 / level.max
                )
            ) { _, _ -> refreshTvVolume(delayMs = 300) }
        } else if (adbHost() != null) {
            adbShell(
                AdbCommands.volumeSetCommand(degree),
                onDone = { refreshTvVolume(delayMs = 400) }
            )
        } else {
            show("ضبط الصوت المطلق يحتاج المرافق أو إقران Wi-Fi")
        }
    }

    /** Reads the TV's real volume level and corrects the prediction. */
    private fun refreshTvVolume(delayMs: Long = 0) {
        if (companionTarget() != null) {
            activityScope.launch {
                if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
                companionCommand(
                    CompanionClient.buildCommand("volume_get")
                ) { ok, response ->
                    val level = if (ok) CompanionClient.parseVolume(response)
                        else null
                    if (level != null) {
                        tvVolume = level
                        predictedVolumeIndex = level.index
                        volumeDialogBar?.apply { max = level.max; progress = level.index }
                        if (::volumeLabel.isInitialized &&
                            volumeLabel.visibility == View.VISIBLE
                        ) {
                            volumeLabel.text = "الصوت ${level.index}"
                        }
                    }
                }
            }
            return
        }
        if (adbHost() == null) return
        activityScope.launch {
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            adbShell(
                AdbCommands.volumeGetCommand(),
                onDone = { out ->
                    val level = AdbCommands.parseVolume(out)
                    if (level != null) {
                        tvVolume = level
                        predictedVolumeIndex = level.index
                        volumeDialogBar?.apply { max = level.max; progress = level.index }
                        if (::volumeLabel.isInitialized &&
                            volumeLabel.visibility == View.VISIBLE
                        ) {
                            volumeLabel.text = "الصوت ${level.index}"
                        }
                    }
                }
            )
        }
    }

    /**
     * Arabic/Unicode text goes over Wireless ADB (clipboard + paste);
     * plain ASCII keeps the instant HID path. Without ADB pairing,
     * Arabic cannot be typed, so explain instead of dropping letters.
     */
    private fun sendTextSmart(value: String) {
        if (!AdbCommands.needsUnicodePath(value)) {
            sendText(value)
            return
        }
        show("جارٍ إرسال النص العربي إلى التلفزيون...")
        activityScope.launch {
            val error = sendUnicodeText(value)
            show(error ?: "تم إرسال النص إلى التلفزيون")
        }
    }

    private fun sendText(value: String) {
        var unsupported = false

        for (character in value) {
            val code = character.lowercaseChar()
            val shift = character.isUpperCase()

            val key = when (code) {
                in 'a'..'z' -> code.code - 'a'.code + 0x04
                in '1'..'9' -> code.code - '1'.code + 0x1E
                '0' -> 0x27
                ' ' -> 0x2C
                '\n' -> 0x28
                '.' -> 0x37
                '-' -> 0x2D
                else -> 0
            }
            val modifier = if (character == '@' || shift) 0x02 else 0
            val finalKey = if (character == '@') 0x1F else key

            if (finalKey != 0) {
                sendKey(finalKey, modifier)
            } else {
                unsupported = true
            }
        }

        if (unsupported) {
            show("الإرسال يدعم الأحرف الإنجليزية والأرقام الأساسية فقط")
        }
    }

    @SuppressLint("MissingPermission") // name read is best-effort, guarded by try/catch
    private fun deviceName(device: BluetoothDevice): String {
        return try {
            device.name ?: "Bluetooth device"
        } catch (_: Exception) {
            "Bluetooth device"
        }
    }


    /**
     * One-connection setup with no data entry at all, like Google Home:
     * the TV is discovered on the network, its address is remembered,
     * and the pairing code is read automatically from the TV screen
     * through the companion. Port and code are internal and are never
     * shown to or typed by the user.
     */
    private fun showWirelessAdbDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val alreadyPaired = prefs.getBoolean("wifi_adb_paired", false)
        val rememberedHost = prefs.getString("wifi_host", null)
            ?: prefs.getString("companion_host", null)
        val dialog = themedBuilder()
            .setTitle("اتصال واحد بالتلفزيون")
            .setMessage(
                if (alreadyPaired && !rememberedHost.isNullOrBlank())
                    "تم حفظ الاتصال سابقاً، وسيعيد التطبيق الاتصال " +
                        "تلقائياً دون إدخال أي بيانات."
                else
                    "ريموت Wi-Fi الأساسي يعمل دون المرافق ودون " +
                        "تصحيح أخطاء: سيظهر رمز على الشاشة تدخله " +
                        "مرة واحدة. والمرافق يقترن تلقائياً متى " +
                        "ثُبّت وفُتح على الشاشة."
            )
            .setPositiveButton(
                if (alreadyPaired) "اتصال" else "إقران ريموت Wi-Fi", null
            )
            .setNegativeButton("إلغاء", null)
            .create()
        dialog.setButton(
            AlertDialog.BUTTON_NEUTRAL,
            if (alreadyPaired) "إعادة الإقران" else "إقران تلقائي",
            android.content.DialogInterface.OnClickListener { _, _ -> }
        )
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                if (alreadyPaired && !rememberedHost.isNullOrBlank()) {
                    reconnectWirelessAdb(rememberedHost)
                } else {
                    startBasicWifiPairing()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener {
                    dialog.dismiss()
                    if (alreadyPaired) {
                        prefs.edit()
                            .putBoolean("wifi_adb_paired", false).apply()
                        showWirelessAdbDialog()
                    } else {
                        startAutomaticAdbPairing()
                    }
                }
        }
        dialog.show()
    }


    /**
     * Basic Wi-Fi remote pairing with no companion and no Wireless
     * Debugging: discover the TV, the TV shows a code, the user types
     * that one code, and buttons/volume/assistant work over Wi-Fi.
     * The companion pairs itself automatically once installed.
     */
    private fun startBasicWifiPairing() {
        show("جارٍ اكتشاف الشاشة على الشبكة…")
        activityScope.launch {
            val found = runCatching {
                TvDiscovery.discover(this@MainActivity)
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
            val input = android.widget.EditText(this@MainActivity).apply {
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

    private fun startAutomaticAdbPairing() {
        show("جارٍ اكتشاف الشاشة على الشبكة والإقران التلقائي…")
        discoverCompanionHost { _ ->
            val prefs = getSharedPreferences(
                "xiaomi_air_remote", Context.MODE_PRIVATE
            )
            val discoveredHost = prefs.getString("wifi_host", null)
                ?: prefs.getString("companion_host", null)
            val target = companionTarget()
                ?: discoveredHost?.takeIf { it.isNotBlank() }
                    ?.let { it to "" }
            if (target == null) {
                ErrorLog.record(
                    "الإقران",
                    "تعذر الإقران التلقائي: لم يُعثر على الشاشة على الشبكة"
                )
                themedBuilder()
                    .setTitle("تعذر الإقران التلقائي")
                    .setMessage(
                        "لم يُعثر على الشاشة على الشبكة بعد. تأكد أن " +
                            "الجوال والتلفزيون على Wi-Fi نفسها وأن شاشة " +
                            "الإقران مفتوحة على التلفزيون، ثم أعد المحاولة."
                    )
                    .setPositiveButton("إعادة المحاولة") { _, _ ->
                        showWirelessAdbDialog()
                    }
                    .setNegativeButton("إغلاق", null)
                    .show()
                return@discoverCompanionHost
            }
            Thread({
                val code = fetchPairingCodeFromCompanion()
                runOnUiThread {
                    if (code == null) {
                        ErrorLog.record(
                            "الإقران",
                            "تعذر الإقران التلقائي: رمز الإقران لم يظهر على الشاشة"
                        )
                        themedBuilder()
                            .setTitle("تعذر الإقران التلقائي")
                            .setMessage(
                                "وُجدت الشاشة على الشبكة، لكن رمز الإقران " +
                                    "لم يظهر بعد. افتح شاشة الإقران برمز " +
                                    "على التلفزيون وأبقِها مفتوحة، ثم أعد " +
                                    "المحاولة."
                            )
                            .setPositiveButton("إعادة المحاولة") { _, _ ->
                                showWirelessAdbDialog()
                            }
                            .setNegativeButton("إغلاق", null)
                            .show()
                    } else {
                        pairWirelessAdb(target.first, code, null)
                    }
                }
            }, "XiaomiAirRemote-AutoPairing").start()
        }
    }

    private fun reconnectWirelessAdb(hostAddress: String, silent: Boolean = false) {
        wifiStatus = "جارٍ الاتصال بالتلفزيون عبر Wi-Fi..."
        Thread({
            try {
                val model = kotlinx.coroutines.runBlocking {
                    WirelessAdbManager(this@MainActivity)
                        .connectAndVerify(hostAddress)
                }
                getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
                    .edit()
                    .putString("wifi_host", hostAddress)
                    .putBoolean("wifi_adb_paired", true)
                    .apply()
                runOnUiThread {
                    wifiStatus = "Wi-Fi متصل • $hostAddress"
                    renderConnectionState()
                    ensureCompanionReady(silent = silent)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    wifiStatus = "Wi-Fi غير متصل"
                    renderConnectionState()
                    if (!silent) showAdbPairingError(error)
                }
            }
        }, "XiaomiAirRemote-ADB-Reconnect").start()
    }

    private fun pairWirelessAdb(
        hostAddress: String,
        pairingCode: String,
        manualPairingPort: Int? = null
    ) {
        wifiStatus = "جارٍ إقران التلفزيون عبر Wi-Fi..."
        show("جارٍ الإقران والاتصال. أبقِ الهاتف والتلفزيون على الشبكة نفسها.")

        Thread({
            try {
                val model = kotlinx.coroutines.runBlocking {
                    WirelessAdbManager(this@MainActivity)
                        .pairAndVerify(hostAddress, pairingCode, manualPairingPort)
                }

                getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
                    .edit()
                    .putString("wifi_host", hostAddress)
                    .putBoolean("wifi_adb_paired", true)
                    .apply()

                runOnUiThread {
                    wifiStatus = "Wi-Fi متصل • $hostAddress"
                    renderConnectionState()
                    ensureCompanionReady()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    wifiStatus = "Wi-Fi غير متصل"
                    showAdbPairingError(error)
                }
            }
        }, "XiaomiAirRemote-ADB-Pairing").start()
    }

    /** Arabic guidance with retry/manual-entry actions; no stack trace. */
    private fun showAdbPairingError(error: Throwable) {
        ErrorLog.record(
            "الإقران",
            "تعذر الإقران عبر Wi-Fi: " +
                (error.message ?: "خطأ غير معروف")
        )
        themedBuilder()
            .setTitle("تعذر الإقران عبر Wi-Fi")
            .setMessage(AdbPairingInput.failureGuidance(error.message))
            .setPositiveButton("إعادة المحاولة") { _, _ ->
                showWirelessAdbDialog()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showErrorDetails(title: String, error: Throwable) {
        val details = java.io.StringWriter().also { writer ->
            error.printStackTrace(java.io.PrintWriter(writer))
        }.toString()

        val messageView = TextView(this).apply {
            text = details
            textSize = 13f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val scrollView = ScrollView(this).apply {
            addView(messageView)
        }

        themedBuilder()
            .setTitle(title)
            .setView(scrollView)
            .setPositiveButton("نسخ التفاصيل") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("ADB error details", details)
                )
                show("تم نسخ تفاصيل الخطأ")
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun show(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun releaseAllControls() {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        if (!shahidMode) {
            hidService?.sendReport(device, 1, byteArrayOf(0, 0, 0, 0, 0))
        }
        hidService?.sendReport(device, 2, ByteArray(8))
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
    }

    /**
     * One connection for every service. The companion on the TV is the
     * single hub between the Xiaomi Box and this remote: after the one
     * Wireless Debugging connection it is installed and configured
     * automatically over ADB (host + token, never typed by hand), and
     * commands, state and sharing all pass through it. Bluetooth HID
     * connects alongside for the physical-remote feel.
     */
    private fun connectEverything() {
        // Order Ahmad set: connect Bluetooth first, then Wi-Fi;
        // after both complete they work together.
        allowPairingAgain()
        startBluetoothThenWifi()
    }

    /** Step 1: Bluetooth. Wi-Fi starts only after it connects. */
    private fun startBluetoothThenWifi(showDeviceList: Boolean = false) {
        allowPairingAgain()
        hidConnectRequested = true
        if (hidConnected()) {
            startWifiConnection()
            return
        }
        wifiQueuedAfterBluetooth = true
        hidConnecting = true
        if (showDeviceList) {
            // Ahmad's original flow: the Bluetooth device list
            // appears immediately, he picks the device, and it
            // connects directly. Registration runs in parallel;
            // the picked device connects the moment it completes.
            showBluetoothDeviceList()
            if (!registered) registerHid()
        } else if (registered) {
            deviceChooserShown = false
            showBondedDevices()
        } else {
            registerHid()
        }
        renderConnectionState()
    }

    /** Step 2: Wi-Fi (companion discovery + saved ADB reconnect). */
    private fun startWifiConnection() {
        if (!ConnectionSequence.wifiMayStart(hidConnected())) {
            wifiQueuedAfterBluetooth = true
            startBluetoothThenWifi()
            return
        }
        allowPairingAgain()
        discoverCompanionHost { ready ->
            if (ready) {
                companionConnected = true
                renderConnectionState()
            }
        }
        val host = adbHost()
        if (host == null) {
            if (atvRemote.isPaired) {
                wifiStatus = "Wi-Fi متصل"
                renderConnectionState()
                return
            }
            showWirelessAdbDialog()
            return
        }
        reconnectWirelessAdb(host, silent = true)
    }

    /**
     * Connect icon: two clear options, Bluetooth first then Wi-Fi,
     * each showing its own state. They work together once both up.
     */
    private fun showConnectionOptions() {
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
        val bluetoothButton = makeButton(
            "١ • اتصال بلوتوث — $bluetoothState"
        ) {
            dialog.dismiss()
            startBluetoothThenWifi(showDeviceList = true)
        }
        form.addView(
            bluetoothButton,
            LinearLayout.LayoutParams(-1, dp(56)).apply {
                bottomMargin = dp(10)
            }
        )
        val wifiButton = makeButton("٢ • اتصال وايفاي — $wifiState") {
            dialog.dismiss()
            if (hidConnected()) {
                startWifiConnection()
            } else {
                show("يتصل الوايفاي بعد البلوتوث")
                startBluetoothThenWifi()
            }
        }
        form.addView(wifiButton, LinearLayout.LayoutParams(-1, dp(56)))
        dialog = themedBuilder()
            .setTitle("الاتصال")
            .setView(form)
            .setNegativeButton("إغلاق", null)
            .show()
    }

    /** Install/configure/verify the companion hub automatically via ADB. */
    private fun ensureCompanionReady(silent: Boolean = false) {
        // Automatic setup must never undo «إبطال الاقتران».
        if (getSharedPreferences(
                "xiaomi_air_remote", Context.MODE_PRIVATE
            ).getBoolean("pairing_revoked", false)
        ) return
        val host = adbHost() ?: return
        activityScope.launch {
            try {
                val state = runCatching {
                    TvAppsManager(this@MainActivity).companionState(host)
                }.getOrElse { TvAppsManager.CompanionState.UNKNOWN }
                if (state == TvAppsManager.CompanionState.NOT_INSTALLED ||
                    state == TvAppsManager.CompanionState.UNKNOWN
                ) {
                    // Same pre-send hash/signature verification as
                    // the manual install button.
                    val apkFile = verifiedCompanionApkFile()
                    try {
                        TvAppsManager(this@MainActivity)
                            .installCompanion(
                                host, FileInputStream(apkFile)
                            )
                    } finally {
                        apkFile.delete()
                    }
                }
                if (!autoConfigureCompanion(host)) {
                    throw IllegalStateException("لم يرد المرافق بعد التثبيت")
                }
                val target = companionTarget()
                    ?: throw IllegalStateException("لم يُضبط المرافق")
                val response = withContext(Dispatchers.IO) {
                    CompanionClient.commandWithRetry(
                        target.first, target.second,
                        CompanionClient.buildCommand("ping"),
                        attempts = 2
                    )
                }
                if (!CompanionClient.isOk(response)) {
                    throw IllegalStateException("المرافق لا يرد")
                }
                linkStateText = "المرافق: متصل"
                companionConnected = true
                renderConnectionState()
                if (!silent && !CompanionClient.accessibilityOf(response)) {
                    themedBuilder()
                        .setTitle("خطوة واحدة على الشاشة")
                        .setMessage(companionActivationSteps())
                        .setPositiveButton("فتح المرافق على الشاشة") { _, _ ->
                            openCompanionOnTv()
                        }
                        .setNegativeButton("لاحقاً", null)
                        .show()
                }
                refreshTvVolume()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ErrorLog.record(
                    "المرافق",
                    "تعذر ربط المرافق: " +
                        (error.message ?: "خطأ غير معروف")
                )
                linkStateText = "المرافق: غير متصل"
                companionConnected = false
                renderConnectionState()
                if (silent) return@launch
                themedBuilder()
                    .setTitle("تعذر ربط المرافق")
                    .setMessage(
                        "تأكد أن «تصحيح الأخطاء اللاسلكي» مفعّل على " +
                            "الشاشة وأن الجوال والشاشة على نفس Wi-Fi، " +
                            "ثم أعد المحاولة. لا تُدخل أي بيانات يدوياً."
                    )
                    .setPositiveButton("إعادة المحاولة") { _, _ ->
                        ensureCompanionReady()
                    }
                    .setNegativeButton("إغلاق", null)
                    .show()
            }
        }
    }

    private fun handleConnectionButton() {
        showConnectionOptions()
    }

    override fun onPause() {
        super.onPause()
        releaseAllControls()
        stopVoiceTalk()
        stopAirMouseSensor()
    }

        override fun onDestroy() {
        activityScope.cancel()
        airMouse.stop()

        try {
            hidService?.setListener(null)
        } catch (_: Exception) {
        }

        if (serviceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }

            serviceBound = false
        }

        if (isFinishing) {
            stopService(
                Intent(this, BluetoothHidService::class.java)
            )
        }

        super.onDestroy()
        }
}
