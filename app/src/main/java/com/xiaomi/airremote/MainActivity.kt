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

    internal val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal var hidService: BluetoothHidService? = null
    internal var host: BluetoothDevice? = null
    internal var registered = false
    internal var serviceBound = false
    internal var deviceChooserShown = false
    // One-connection state: Bluetooth HID and the companion hub are
    // tracked separately but rendered as a single header status, so a
    // companion success can never mask a missing Bluetooth link (the
    // regression the user reported as "Bluetooth was cancelled").
    internal var companionConnected = false
    // Wi-Fi queued behind Bluetooth: connect the first, then the second.
    // Each connection is independent and only maintained when the
    // user chose it (or chose it in a previous session): neither
    // is ever forced to accompany the other.
    internal var bluetoothWanted = false
    internal var wifiWanted = false
    internal var hidConnecting = false
    internal var hidConnectRequested = false
    internal var hidExplicitRequest = false
    // True only while a Bluetooth attempt the user explicitly
    // started is running. Automatic retries are silent: no dialog
    // or toast repeats in the background. One notice appears only
    // when the user uses a feature that needs Bluetooth.
    internal var explicitBluetoothAttempt = false
    internal var userDisconnected = false
    // Device the user picked from the Bluetooth list; connected as soon
    // as HID registration completes (list shows immediately, it does
    // not wait for registration like the old chooser did).
    internal var pendingBluetoothDevice: BluetoothDevice? = null
    internal var bluetoothListReceiver: BroadcastReceiver? = null

    internal var airMouseEnabled = false

    private var controlMode = ControlMode.TOUCH
    internal var wifiStatus: String? = null

    internal val atvRemote by lazy { AtvRemoteClient(this) }
    @Volatile internal var voiceTalking = false
    internal var assistantButtonRef: TextView? = null
    internal var shahidMode = false
    internal var switchingHidMode = false

    internal lateinit var sensorManager: SensorManager

    internal lateinit var status: TextView
    internal lateinit var connectButton: TextView
    internal lateinit var modeTouchButton: TextView
    internal lateinit var modeNavButton: TextView
    internal lateinit var modeAirButton: TextView
    internal lateinit var airControlsRow: LinearLayout
    internal var mouseButtonsHeld = 0
    // Estimated cursor position (fraction of screen), tracked from
    // relative HID movement and reset by calibration, so the companion
    // can tap where the cursor is inside apps that ignore mouse clicks.
    internal val cursorTracker = CursorTracker()
    internal var clickGuidanceShown = false

    internal lateinit var controlArea: FrameLayout
    internal lateinit var touchPad: TextView
    internal lateinit var touchControlLayout: LinearLayout
    internal lateinit var verticalScrollStrip: View
    internal lateinit var horizontalScrollStrip: View

    internal var verticalScrollLastY = 0f
    internal var horizontalScrollLastX = 0f
    internal var verticalScrollRemainder = 0f
    internal var horizontalScrollRemainder = 0f

    internal lateinit var shortcutStrip: LinearLayout
    internal val shortcutPackages = mutableListOf<String>()
    internal val availableTvApps = mutableListOf<TvAppEntry>()
    internal data class TvAppEntry(val packageName: String, val label: String, val iconFile: File)

    internal lateinit var navPad: FrameLayout
    internal lateinit var volumeLabel: TextView
    internal var volumeDegreeLabel: TextView? = null
    internal var linkStateText: String = "المرافق: غير مضبوط بعد"
    @Volatile internal var linkFailures = 0
    @Volatile internal var lastSystemState: String = "لم تُقرأ حالة الشاشة بعد"
    @Volatile internal var updateNoticeShownFor: String? = null
    internal var volumeDialogBar: SeekBar? = null
    internal var predictedVolumeIndex: Int? = null
    internal val volumeBubbleHandler = Handler(Looper.getMainLooper())
    internal var tvVolume: AdbCommands.VolumeLevel? = null

    // Fixed at the user's request: sensitivity is always 1000.
    internal val airSensitivity = 1000f

        internal val airMouse by lazy {
        AirMouse(sensorManager) { dx, dy ->
            sendMouse(dx, dy, mouseButtonsHeld, 0)
        }.also {
            it.pixelsPerRadian = airSensitivity
        }
    }

    internal var lastTouchX = 0f
    internal var lastTouchY = 0f
    internal var touchDownX = 0f
    internal var touchDownY = 0f
    internal var touchMoved = false
    internal var touchRemainderX = 0f
    internal var touchRemainderY = 0f
    internal var touchDownAtMs = 0L
    internal var touchGestureFired = false
    internal var twoFingerStartY = 0f
    internal var twoFingerVolumeSteps = 0
    internal val touchGestureHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    internal var longPressBackRunnable: Runnable? = null


    internal val touchSlop by lazy {
        ViewConfiguration.get(this).scaledTouchSlop
    }

    internal val backgroundColor = RemoteTheme.background
    internal val cardColor = RemoteTheme.card
    internal val buttonColor = RemoteTheme.button
    internal val accentColor = RemoteTheme.accent
    internal val whiteColor = RemoteTheme.white
    internal val mutedColor = RemoteTheme.muted
    internal val greenColor = RemoteTheme.green

    /** Mini-widget appearance only; the app itself stays charcoal. */
    internal var widgetPitchBlack = false

    /** Lateinit header views exist only after buildInterface(). */
    internal fun headerViewsInitialized(): Boolean =
        ::status.isInitialized && ::connectButton.isInitialized

    internal val serviceConnection = object : ServiceConnection {

        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {
            val local = binder as? BluetoothHidService.LocalBinder ?: return
            hidService = local.getService()

            hidService?.setListener(object : BluetoothHidService.Listener {

                override fun onRegistrationChanged(value: Boolean) {
                    runOnUiThread {
                        if (registered != value) {
                            ErrorLog.record(
                                "تسجيل HID",
                                if (value) {
                                    "تم تسجيل الريموت كجهاز بلوتوث"
                                } else {
                                    "أُلغي تسجيل الريموت كجهاز بلوتوث"
                                }
                            )
                        }
                        registered = value
                        if (value) {
                            // Bluetooth first: the BLE data channel
                            // starts only after HID registration, so
                            // its scan never competes with the
                            // registration request on the stack.
                            if (bluetoothWanted &&
                                hasBluetoothPermissions()
                            ) {
                                BleCompanionClient.ensureConnected(
                                    this@MainActivity
                                )
                            }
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
                                explicitBluetoothAttempt = false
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
                    // Always recorded, never announced repeatedly:
                    // automatic retries stay silent in the
                    // background. The user sees one notice only
                    // for an attempt he explicitly started, or
                    // when he uses a Bluetooth feature.
                    ErrorLog.record("تسجيل HID", message)
                    runOnUiThread {
                        switchingHidMode = false
                        hidConnecting = false
                        deviceChooserShown = false
                        renderConnectionState()
                        if (message ==
                            HidRegistrationPolicy.FINAL_ERROR &&
                            bluetoothWanted &&
                            hasBluetoothPermissions()
                        ) {
                            BleCompanionClient.ensureConnected(
                                this@MainActivity
                            )
                        }
                        if (!explicitBluetoothAttempt) {
                            return@runOnUiThread
                        }
                        explicitBluetoothAttempt = false
                        when {
                            message ==
                                HidRegistrationPolicy.FINAL_ERROR ->
                                themedBuilder()
                                    .setTitle("اتصال بلوتوث")
                                    .setMessage(message)
                                    .setPositiveButton(
                                        "إعادة محاولة التسجيل"
                                    ) { _, _ ->
                                        explicitBluetoothAttempt = true
                                        hidService?.retryRegistration()
                                    }
                                    .setNegativeButton("إغلاق", null)
                                    .show()
                            message.contains(
                                "صلاحيات الأجهزة القريبة"
                            ) -> {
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
                    currentDescriptor(), currentSubclass(), !shahidMode,
                    explicit = hidExplicitRequest
                )
                hidExplicitRequest = false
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
    internal fun installCrashRecorder() {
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
        // the app actually uses -- no explanation screens (the user:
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
        loadWantedConnections()
        if (bluetoothWanted && hasBluetoothPermissions()) registerHid()
        // Independent connections: only the ones the user chose are
        // maintained; neither accompanies the other by force.
        // EShare model: opening the app finds the TV on the local
        // network by IP automatically and connects silently -- no
        // button press, no data entry. The connect button remains
        // only for first setup / manual retry.
        autoConnectOnOpen()
        // One-time short guide (connection, touchpad, air mouse,
        // waking the TV); never repeats by itself.
        maybeShowFirstRunGuide()
        handleShareIntent(intent)
    }

    @Volatile internal var lastAutoConnectAt = 0L

    // Wake-on-LAN rate limit and single-flight TV discovery:
    // overlapping discoveries used to stack up from the heartbeat,
    // auto-connect and feature entry points, competing with each
    // other and delaying the one that would have found the TV.
    @Volatile internal var lastWakeSentAt = 0L
    internal val discoveryLock = Any()
    internal var discoveryInFlight = false
    internal val pendingDiscoveryCallbacks =
        mutableListOf<(Boolean) -> Unit>()

    /**
     * Silent auto-connect on open: network discovery
     * (_mi-remote._tcp) finds the companion even if the TV IP
     * changed and remembers the new IP; the last successful IP is
     * the fallback. A ping confirms the link before the status
     * shows ready. Never shows a dialog or prompt.
     */

    /**
     * Maintain only the connections the user chose, each on its
     * own: Bluetooth alone, Wi-Fi alone, or both if he chose both.
     * Neither is started merely because the other is connected.
     */
    internal var lastMaintainAt = 0L
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleShareIntent(intent)
        }
    }

    /** Files shared from other apps go straight to the TV. */
    internal fun handleShareIntent(intent: Intent?) {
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

    internal fun showOneTimeSetupDialog() {
        themedBuilder()
            .setTitle("إعداد لمرة واحدة")
            .setMessage(
                "لم يُعثر على مرافق Mi Remote على الشاشة بعد. " +
                    "ثبّته مرة واحدة من الإعدادات بزر " +
                    "«تثبيت/تحديث المساعد على الشاشة»، وبعدها تعمل " +
                    "كل الخدمات عبر البلوتوث والوايفاي فقط."
            )
            .setPositiveButton("الإعدادات") { _, _ ->
                showSettingsDialog()
            }
            .setNegativeButton("لاحقاً", null)
            .show()
    }


    internal fun buildInterface() {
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
        // Connection pill like the approved picture (top corner):
        // it shows the state and one tap opens the two independent
        // options (Bluetooth / Wi-Fi). No separate «اتصال» button
        // sits between power and assistant any more.
        status = makeButton("\u25CF اتصال \u25BE") { handleConnectionButton() }.apply {
            contentDescription = "الاتصال بالبلوتوث أو الوايفاي"
            textSize = 12f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = true
            setLineSpacing(0f, 1.0f)
            setPadding(dp(6), 0, dp(6), 0)
            background = shape(Color.rgb(24, 23, 20), 24, goldStroke())
            setTextColor(mutedColor)
        }
        connectButton = status
        headerTop.addView(status, LinearLayout.LayoutParams(dp(112), dp(48)).apply {
            gravity = Gravity.CENTER_VERTICAL
            setMargins(0, 0, dp(8), 0)
        })
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleColumn.addView(makeText("Mi Remote", 21f, whiteColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(28)))
        titleColumn.addView(makeText("ريموت التلفاز", 11.5f, mutedColor).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(18)))
        val titleRow = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(titleColumn, LinearLayout.LayoutParams(0, dp(48), 1f))
        titleRow.addView(
            android.widget.ImageView(this).apply {
                setImageDrawable(remoteIconDrawable(34))
                contentDescription = null
            },
            LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        )
        headerTop.addView(titleRow, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(0, 0, dp(8), 0)
        })

        val powerButton = makeButton("التشغيل") {
            // Awake and reachable: normal power toggle. Asleep or
            // unreachable: wake the saved TV instead of sending a
            // key nothing receives, then rediscover it quietly.
            if (hidConnected() || companionConnected) {
                sendConsumer(0x0030)
            } else if (!wakeSavedTv(explicit = true)) {
                sendConsumer(0x0030)
            }
        }.apply {
            setPadding(0, 0, 0, dp(14))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 12f
            includeFontPadding = true
            contentDescription = "طاقة"
            background = centeredIconBackground(
                Color.rgb(24, 18, 18), Color.rgb(232, 64, 64),
                powerIconDrawable(52, Color.rgb(240, 80, 80)),
                radius = 56, iconSize = 52,
                iconTopInsetDp = 18, doubleRing = true
            )
            setTextColor(mutedColor)
            setOnLongClickListener { view ->
                view.performHapticFeedback(
                    HapticFeedbackConstants.LONG_PRESS
                )
                if (!wifiKeyEvent(26, longPress = true)) wifiUnavailable()
                true
            }
        }
        val powerColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        powerColumn.addView(powerButton, LinearLayout.LayoutParams(dp(112), dp(112)))
        val assistantButton = makeButton("مساعد Google") {}.apply {
            setPadding(0, 0, 0, dp(14))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 12f
            includeFontPadding = true
            contentDescription = "مساعد Google"
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), accentColor,
                assistantIconDrawable(52), radius = 56, iconSize = 52,
                iconTopInsetDp = 16, doubleRing = true
            )
            setTextColor(whiteColor)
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
            assistantButton, LinearLayout.LayoutParams(dp(112), dp(112))
        )
        // Picture sides: assistant on the right, power on the
        // left (RTL: the first child sits at the right).
        headerActions.addView(
            assistantColumn, LinearLayout.LayoutParams(0, dp(112), 1f)
        )
        headerActions.addView(
            powerColumn, LinearLayout.LayoutParams(0, dp(112), 1f)
        )
        val shareHeaderButton = makeButton("") { showShareScreenDialog() }.apply {
            setPadding(0, 0, 0, 0)
            contentDescription = "Share Screen / TV Mirror"
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), goldStroke(),
                castIconDrawable(26), radius = 24, iconSize = 26
            )
        }
        headerTop.addView(shareHeaderButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            gravity = Gravity.CENTER_VERTICAL
            setMargins(0, 0, dp(6), 0)
        })
        val settingsButton = makeButton("") { showSettingsDialog() }.apply {
            setPadding(0, 0, 0, 0)
            contentDescription = "الإعدادات"
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), goldStroke(),
                gearIconDrawable(26), radius = 24, iconSize = 26
            )
        }
        headerTop.addView(settingsButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        header.addView(headerTop, LinearLayout.LayoutParams(-1, dp(48)))
        header.addView(headerActions, LinearLayout.LayoutParams(-1, dp(112)).apply {
            topMargin = dp(4)
        })
        root.addView(header)

        // TV apps row: always visible, above the mode switch.
        root.addView(buildShortcutsSection(), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })

        // Segmented mode switch: touch / navigation / air.
        // One capsule border only: the switch container carries the
        // stroke, the three cells inside are borderless, so there is
        // no double/clipped border around the active cell.
        val modeSwitch = horizontalRow().apply {
            background = shape(Color.rgb(24, 24, 28), 26, goldStroke())
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        modeTouchButton = makeButton("لمس") { setControlMode(ControlMode.TOUCH) }
            .apply { contentDescription = "وضع اللمس" }
        modeNavButton = makeButton("تنقل") { setControlMode(ControlMode.NAV) }
            .apply { contentDescription = "وضع التنقّل" }
        modeAirButton = makeButton("هوائي") { setControlMode(ControlMode.AIR) }
            .apply { contentDescription = "وضع الهوائي" }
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
        root.addView(modeSwitch, LinearLayout.LayoutParams(-1, dp(50)).apply {
            topMargin = dp(2)
            bottomMargin = dp(4)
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
        touchPad = makeText("", 14f, mutedColor, true).apply {
            contentDescription = "لوحة اللمس للتحكم بالمؤشر"
            background = TouchPadBackground(this@MainActivity)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            includeFontPadding = true
            maxLines = 3
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setLineSpacing(0f, 1.3f)
            setOnTouchListener { view, event -> handleTouchPad(view, event) }
        }
        touchTopRow.addView(touchPad, LinearLayout.LayoutParams(0, -1, 1f).apply {
            setMargins(0, 0, dp(8), dp(8))
        })
        verticalScrollStrip = makeScrollLinesView(vertical = true).apply {
            setOnTouchListener { view, event -> handleVerticalScroll(view, event) }
        }
        // Slimmer strip; the touch area is expanded invisibly
        // below so it stays easy to hit with a finger.
        touchTopRow.addView(verticalScrollStrip, LinearLayout.LayoutParams(dp(38), -1).apply {
            setMargins(0, 0, 0, dp(8))
        })
        expandTouchArea(verticalScrollStrip, dp(10))
        touchControlLayout.addView(touchTopRow, LinearLayout.LayoutParams(-1, 0, 1f))
        horizontalScrollStrip = makeScrollLinesView(vertical = false).apply {
            setOnTouchListener { view, event -> handleHorizontalScroll(view, event) }
        }
        touchControlLayout.addView(
            horizontalScrollStrip, LinearLayout.LayoutParams(-1, dp(34))
        )
        expandTouchArea(horizontalScrollStrip, dp(10))


        // Air mode: no click/OK button (the user asked to remove it);
        // tapping the air surface itself clicks at the cursor.
        airControlsRow = horizontalRow().apply {
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        val calibrateButton = makeButton("◎ معايرة") {
            calibrateAndCenterCursor()
        }.apply {
            contentDescription = "معايرة المؤشر"
            background = shape(Color.rgb(42, 42, 48), 20, goldStroke())
            setTextColor(accentColor)
        }
        airControlsRow.addView(
            calibrateButton, LinearLayout.LayoutParams(-1, dp(44))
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
        fun dialButton(direction: String, action: () -> Unit): TextView {
            return makeText("", 25f, whiteColor, true).apply {
                contentDescription = when (direction) {
                    "up" -> "أعلى"
                    "down" -> "أسفل"
                    "left" -> "يسار"
                    else -> "يمين"
                }
                // Bare gold chevron on the dial, as in the picture;
                // the 62dp touch target is unchanged.
                background = centeredIconBackground(
                    Color.TRANSPARENT, 0,
                    chevronIconDrawable(direction, 30),
                    radius = 31, iconSize = 30
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
        }
        val dialUp = dialButton("up") { sendKey(0x52) }
        val dialLeft = dialButton("left") { sendKey(0x50) }
        val dialRight = dialButton("right") { sendKey(0x4F) }
        val dialDown = dialButton("down") { sendKey(0x51) }
        dial.addView(dialUp, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(10)
        })
        dial.addView(dialLeft, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(10)
        })
        dial.addView(dialRight, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(10)
        })
        dial.addView(dialDown, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(10)
        })
        val dialOk = makeText("OK", 16f, Color.rgb(24, 20, 10), true).apply {
            contentDescription = "موافق"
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
        }
        dial.addView(dialOk, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        navPad.addView(dial, FrameLayout.LayoutParams(dp(240), dp(240), Gravity.CENTER))
        // The disc always fits the space it is given: on a real
        // phone screen the fixed 250dp disc was clipped top and
        // bottom. Resize disc and its buttons together.
        navPad.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val available = minOf(right - left, bottom - top)
            if (available > 0) {
                val size = minOf(available, dp(252)).coerceAtLeast(dp(168))
                val params = dial.layoutParams as FrameLayout.LayoutParams
                if (params.width != size || params.height != size) {
                    params.width = size
                    params.height = size
                    dial.layoutParams = params
                    val btn = (size * 0.255f).toInt()
                    val ok = (size * 0.30f).toInt()
                    val margin = (size * 0.045f).toInt()
                    for (b in listOf(dialUp, dialLeft, dialRight, dialDown)) {
                        val bp = b.layoutParams as FrameLayout.LayoutParams
                        bp.width = btn; bp.height = btn
                        bp.topMargin = margin; bp.bottomMargin = margin
                        bp.marginStart = margin; bp.marginEnd = margin
                        b.layoutParams = bp
                    }
                    val op = dialOk.layoutParams as FrameLayout.LayoutParams
                    op.width = ok; op.height = ok
                    dialOk.layoutParams = op
                }
            }
        }
        controlArea.addView(navPad, FrameLayout.LayoutParams(-1, -1))

        // Media transport (prev/play/next) is not on the main
        // surface in the approved picture; the row lives inside
        // the open «المزيد» drawer instead, still one tap away.
        val mediaRow = horizontalRow().apply {
            background = shape(Color.rgb(20, 20, 22), 20, goldStroke())
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        fun mediaButton(symbol: String, usage: Int): TextView {
            return makeButton(symbol) { sendConsumer(usage) }.apply {
                contentDescription = when (usage) {
                    0x00B6 -> "السابق"
                    0x00CD -> "تشغيل أو إيقاف مؤقت"
                    0x00B5 -> "التالي"
                    else -> symbol
                }
                textSize = 16f
                background = null
                setTextColor(accentColor)
            }
        }
        mediaRow.addView(mediaButton("⏮", 0x00B6), LinearLayout.LayoutParams(0, dp(42), 1f).apply {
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
            LinearLayout.LayoutParams(0, dp(42), 1.15f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        mediaRow.addView(mediaButton("⏭", 0x00B5), LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        // Volume per the user's spec: buttons only, no permanent bar.
        // Tapping +/- shows the percent instantly (predicted, then
        // corrected by the real reading) in a bubble that fades;
        // long-pressing a volume button opens a temporary slider.
        fun volumeStepButton(symbol: String, usage: Int, delta: Int): TextView {
            return makeText(symbol, 26f, accentColor, true).apply {
                contentDescription = if (delta < 0) "خفض الصوت" else "رفع الصوت"
                includeFontPadding = true
                background = null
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
        volumeLabel = makeText("", 15f, accentColor, true).apply {
            visibility = View.GONE
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        }
        // volumeLabel floats as an overlay (added at
        // setContentView) so it never shifts buttons.
        refreshTvVolume()

        // Vertical volume rocker beside the control surface, as in
        // the approved picture: + on top, speaker + the TV's real
        // degree in the middle, - below, circular mute underneath.
        // +/-/mute behaviour is unchanged (one degree per tap,
        // instant degree, long-press opens the slider).
        val volumeColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
        }
        val rocker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = shape(Color.rgb(20, 20, 22), 29, goldStroke())
            setPadding(dp(2), dp(4), dp(2), dp(4))
            elevation = dp(3).toFloat()
        }
        rocker.addView(volumeStepButton("+", 0x00E9, 1),
            LinearLayout.LayoutParams(-1, dp(40)))
        rocker.addView(makeText("رفع الصوت", 9f, mutedColor).apply {
            includeFontPadding = true; maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(14)))
        rocker.addView(makeText("", 12f, accentColor, true).apply {
            background = centeredIconBackground(
                Color.TRANSPARENT, 0, speakerIconDrawable(24, 1),
                radius = 12, iconSize = 24
            )
        }, LinearLayout.LayoutParams(dp(28), dp(24)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        volumeDegreeLabel = makeText("—", 15f, accentColor, true).apply {
            includeFontPadding = true; maxLines = 1
            contentDescription = "درجة الصوت"
        }
        rocker.addView(volumeDegreeLabel, LinearLayout.LayoutParams(-1, dp(20)))
        rocker.addView(makeText("خفض الصوت", 9f, mutedColor).apply {
            includeFontPadding = true; maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(14)))
        rocker.addView(volumeStepButton("−", 0x00EA, -1),
            LinearLayout.LayoutParams(-1, dp(40)))
        volumeColumn.addView(rocker, LinearLayout.LayoutParams(dp(58), -2))
        val mute = makeButton("") {
            sendConsumer(0x00E2)
            showVolumeBubble("كتم")
            refreshTvVolume(delayMs = 500)
        }.apply {
            contentDescription = "كتم الصوت"
            setPadding(0, 0, 0, 0)
            background = centeredIconBackground(
                Color.rgb(24, 23, 20), goldStroke(),
                speakerIconDrawable(26, 0), radius = 27, iconSize = 26
            )
        }
        volumeColumn.addView(mute, LinearLayout.LayoutParams(dp(50), dp(50)).apply {
            topMargin = dp(6)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        volumeColumn.addView(makeText("كتم الصوت", 9.5f, mutedColor).apply {
            includeFontPadding = true; maxLines = 1
        }, LinearLayout.LayoutParams(-1, dp(16)))

        val controlRow = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        // RTL: first child sits at the right, so the rocker is on
        // the right of the dial/surface as in the approved picture.
        controlRow.addView(volumeColumn, LinearLayout.LayoutParams(dp(62), -1).apply {
            setMargins(dp(8), 0, 0, 0)
        })
        controlRow.addView(controlArea, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(controlRow, LinearLayout.LayoutParams(-1, 0, 1f).apply {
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
        // Four equal actions (Menu removed by the user's choice), reorderable
        // by long-press + clear drag; order persists across restarts.
        val bottomItems = linkedMapOf<String, TextView>()
        val homeHolder = LinearLayout(this)
        val homeItem = holdConsumerButton(homeHolder, "الرئيسية", 0x0223)
            .apply { contentDescription = "الرئيسية" }
        bottomItems["home"] = homeItem
        bottomItems["back"] = makeButton("رجوع") {
            sendConsumer(0x0224)
        }.apply {
            textSize = 11f
            contentDescription = "رجوع"
        }
        bottomItems["apps"] = makeButton("APPS\nالتطبيقات") {
            openTvAppsDrawer()
        }.apply {
            textSize = 11f
            contentDescription = "تطبيقات الشاشة"
        }
        bottomItems["keyboard"] = makeButton("إدخال نص") {
            showKeyboardDialog()
        }.apply {
            textSize = 11f
            contentDescription = "لوحة الكتابة"
        }
        val bottomPrefs = getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val savedOrder = bottomPrefs.getString("bottom_bar_order", null)
            ?.split(",")?.filter { it in bottomItems }
            ?.takeIf { it.size == bottomItems.size }
            ?: listOf("back", "home", "apps", "keyboard")
        val bottomOrder = savedOrder.toMutableList()
        fun renderBottomBar() {
            bottomBar.removeAllViews()
            for (id in bottomOrder) {
                val item = bottomItems.getValue(id)
                (item.parent as? android.view.ViewGroup)?.removeView(item)
                item.includeFontPadding = true
                item.gravity = Gravity.CENTER
                item.maxLines = 2
                item.setLineSpacing(0f, 1.0f)
                item.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(24, 23, 20))
                    setStroke(dp(1), goldStroke())
                }
                item.textSize = if (id == "apps") 9f else 10.5f
                item.setPadding(dp(2), dp(7), dp(2), dp(3))
                item.compoundDrawablePadding = dp(2)
                item.setCompoundDrawablesWithIntrinsicBounds(
                    null,
                    bottomIconDrawable(id, accentColor),
                    null, null
                )
                item.setTextColor(whiteColor)
                bottomBar.addView(
                    item,
                    LinearLayout.LayoutParams(dp(70), dp(70)).apply {
                        setMargins(dp(6), 0, dp(6), 0)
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
        // «المزيد» drawer: open by default at the very bottom, as
        // in the approved picture, so every feature is visible;
        // the handle can still fold it away.
        val morePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(Color.rgb(18, 17, 16), 24, goldStroke())
            setPadding(dp(8), dp(2), dp(8), dp(8))
        }
        val moreItems = horizontalRow()
        fun moreItem(icon: String, label: String, action: () -> Unit) {
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            column.addView(
                makeButton(icon) { action() }.apply {
                    textSize = 20f
                    contentDescription = label
                    background = shape(
                        Color.rgb(24, 23, 20), 30, goldStroke()
                    )
                    setTextColor(accentColor)
                },
                LinearLayout.LayoutParams(dp(48), dp(48))
            )
            column.addView(
                makeText(label, 9.5f, mutedColor).apply {
                    includeFontPadding = true
                    maxLines = 1
                    setPadding(0, 0, 0, 0)
                },
                LinearLayout.LayoutParams(-1, dp(17))
            )
            moreItems.addView(
                column, LinearLayout.LayoutParams(0, -2, 1f)
            )
        }
        moreItem("📁", "نقل الملفات") {
            showFileTransferDirectionDialog()
        }
        moreItem("📺", "عكس الشاشة") { showShareScreenDialog() }
        moreItem("📷", "الكاميرا") { requestCameraCast() }
        moreItem("🎙", "الميكروفون") { requestMicCast() }
        moreItem("🛠", "الصيانة") { showMaintenanceDialog() }
        val moreContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        moreContent.addView(moreItems, LinearLayout.LayoutParams(-1, -2))
        moreContent.addView(mediaRow, LinearLayout.LayoutParams(-1, dp(44)).apply {
            topMargin = dp(4)
        })
        lateinit var moreHandle: TextView
        moreHandle = makeButton("المزيد  ⌃") {
            val open = moreContent.visibility != View.VISIBLE
            moreContent.visibility =
                if (open) View.VISIBLE else View.GONE
            moreHandle.text =
                if (open) "المزيد  ⌃" else "المزيد  ⌄"
        }.apply {
            textSize = 13f
            background = null
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(8), 0, 0, 0)
            setTextColor(accentColor)
            contentDescription = "المزيد"
        }
        // Handle row as in the picture: «المزيد ⌃» at the right,
        // a small gold pill in the centre.
        val moreHandleRow = android.widget.FrameLayout(this)
        moreHandleRow.addView(
            moreHandle,
            android.widget.FrameLayout.LayoutParams(-2, dp(32)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
        )
        moreHandleRow.addView(
            View(this).apply {
                background = shape(accentColor, 3)
            },
            android.widget.FrameLayout.LayoutParams(dp(44), dp(5)).apply {
                gravity = Gravity.CENTER
            }
        )
        morePanel.addView(
            moreHandleRow, LinearLayout.LayoutParams(-1, dp(32))
        )
        morePanel.addView(moreContent, LinearLayout.LayoutParams(-1, -2))
        root.addView(bottomBar, LinearLayout.LayoutParams(-1, dp(74)))
        root.addView(morePanel, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
        })

        val frame = android.widget.FrameLayout(this).apply {
            addView(root)
            if (::volumeLabel.isInitialized) {
                addView(
                    volumeLabel,
                    android.widget.FrameLayout.LayoutParams(dp(72), dp(44)).apply {
                        // Above the media panel so the bubble never
                        // covers the +/- volume buttons.
                        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        bottomMargin = dp(238)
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

    internal fun applyShahidModeUi() {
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

    internal fun refreshModeSwitch() {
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
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(
                modeIconDrawable(mode, iconColor), null, null, null
            )
        }
    }

    internal fun toggleShahidMode() {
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


    internal fun buildShortcutsSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val header = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(makeText("المفضلة", 13.5f, whiteColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 1
        }, LinearLayout.LayoutParams(0, dp(24), 1f))
        header.addView(makeButton("تعديل ✎", { showManageShortcutsDialog() }).apply {
            textSize = 12f
            background = null
            setTextColor(accentColor)
        }, LinearLayout.LayoutParams(dp(56), dp(24)))
        section.addView(header)

        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        shortcutStrip = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        scroll.addView(shortcutStrip, FrameLayout.LayoutParams(-2, -1))
        section.addView(scroll, LinearLayout.LayoutParams(-1, dp(74)).apply { topMargin = dp(2) })
        renderShortcutStrip()
        return section
    }


    internal fun loadSavedShortcuts() {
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


    internal fun saveShortcutOrder() {
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().putString("tv_shortcut_packages", shortcutPackages.joinToString("\n")).apply()
        renderShortcutStrip()
    }

    internal fun renderShortcutStrip() {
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
                                val itemWidth = dp(76).toFloat()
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
            item.addView(appIconView(packageName, 52))
            item.addView(makeText(label, 9.5f, whiteColor, true).apply {
                includeFontPadding = true
                maxLines = 1
                setPadding(0, 0, 0, 0)
            }, LinearLayout.LayoutParams(dp(74), dp(19)).apply { topMargin = dp(2) })
            shortcutStrip.addView(item, LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                setMargins(dp(1), 0, dp(1), 0)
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
                // Dashed circle, as in the approved picture.
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(24, 23, 20))
                    setStroke(
                        dp(1), goldStroke(),
                        dp(5).toFloat(), dp(4).toFloat()
                    )
                }
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(makeText("إضافة", 9.5f, mutedColor, true),
                LinearLayout.LayoutParams(dp(74), dp(19)).apply {
                    topMargin = dp(2)
                })
        }
        shortcutStrip.addView(addItem, LinearLayout.LayoutParams(dp(74), dp(74)).apply {
            setMargins(dp(1), 0, dp(1), 0)
        })
    }

    internal var isLoadingTvApps = false

    internal fun loadAvailableTvApps(onComplete: () -> Unit) {
        if (companionTarget() == null) {
            showCompanionNeededOnce("اكتشاف تطبيقات الشاشة")
            return
        }
        if (isLoadingTvApps) return
        isLoadingTvApps = true
        availableTvApps.clear()
        show("جارٍ جلب تطبيقات الشاشة عبر المرافق…")
        companionCommand(
            CompanionClient.buildCommand("apps_list")
        ) { ok, resp ->
            isLoadingTvApps = false
            if (!ok) {
                show("تعذر جلب تطبيقات الشاشة عبر المرافق: $resp")
                return@companionCommand
            }
            val prefs = getSharedPreferences(
                "xiaomi_air_remote", Context.MODE_PRIVATE
            )
            val apps = CompanionClient.stringField(resp, "apps").orEmpty()
                .split(";").mapNotNull { entry ->
                    val parts = entry.split("|", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) {
                        parts[0] to parts[1]
                    } else null
                }
            for ((pkg, label) in apps) {
                prefs.edit().putString("tv_label_$pkg", label).apply()
                availableTvApps.add(
                    TvAppEntry(pkg, label, shortcutIconFile(pkg))
                )
            }
            availableTvApps.sortBy { it.label.lowercase() }
            renderShortcutStrip()
            onComplete()
            show("تم العثور على ${apps.size} تطبيق")
        }
    }

    internal fun showAddTvAppsDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        // Deleted defaults can always be re-added, even before an ADB
        // sync discovers the TV's apps.
        val missingDefaults = KnownTvApps.defaults
            .filter { FavoritesLogic.add(shortcutPackages, it.packageName) != null }
            .map { TvAppEntry(it.packageName, it.label, shortcutIconFile(it.packageName)) }
        if (missingDefaults.isEmpty() && availableTvApps.isEmpty() &&
            companionTarget() == null
        ) {
            showCompanionNeededOnce("إضافة تطبيقات الشاشة للمفضلة")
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
                }, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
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

    internal fun showManageShortcutsDialog() {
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

    /** Keys HID may not deliver go over the Wi-Fi remote channel. */
    internal fun sendWifiKeyEvent(keyCode: Int, label: String) {
        if (!wifiKeyEvent(keyCode)) wifiUnavailable()
    }

    /**
     * Push-to-talk: streams the phone microphone (PCM 16-bit mono 8 kHz)
     * to the TV assistant over the Android TV Remote protocol. Audio is
     * streamed live, never recorded or stored, and the microphone stops
     * the moment the finger lifts or the app leaves the foreground.
     */
    internal fun startVoiceTalk() {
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
        status.text = "🎙 أستمع…"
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

    internal fun stopVoiceTalk() {
        voiceTalking = false
    }


    /**
     * Opens Google Assistant on the TV. Preferred path is the paired
     * Wi-Fi remote keyevent KEYCODE_VOICE_ASSIST (231), falling back to
     * KEYCODE_ASSIST (219) over the same Wi-Fi channel.
     * Command usage. Only one path fires, so the assistant never opens
     * twice. Voice input itself uses the TV/its remote microphone: HID
     * does not carry phone audio.
     */
    internal fun openGoogleAssistant() {
        if (!wifiKeyEvent(231) && !wifiKeyEvent(219)) wifiUnavailable()
    }

    internal fun openTvAppsDrawer() {
        // Works with whichever connection is up, one path only:
        // companion over Wi-Fi (apps global action), else the
        // Wi-Fi remote KEYCODE_ALL_APPS (284), else Bluetooth HID
        // consumer usage. This used to try the Wi-Fi remote alone,
        // so APPS did nothing whenever that pairing was absent.
        if (companionKey("apps")) return
        if (wifiKeyEvent(284)) return
        if (hidConsumer(0x019C)) return
        needEither()
    }

    internal fun showShortcutOptions(packageName: String, label: String) {
        val options = mutableListOf("فتح على الشاشة", "حذف من المفضلة", "ترتيب المفضلة")
        themedBuilder()
            .setTitle(label)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "فتح على الشاشة" -> launchTvApp(packageName)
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

    /**
     * Single tap opens the app directly on the TV via the
     * companion. Only when the companion is absent does the
     * direct launch link over the Wi-Fi remote take over, so
     * favorites still open with no companion installed.
     */
    internal fun launchTvApp(packageName: String) {
        val label = shortcutLabel(packageName)
        if (companionTarget() == null) {
            if (launchTvAppByLink(packageName, label)) return
            showCompanionNeededOnce("فتح $label من المفضلة")
            return
        }
        show("جارٍ فتح $label على الشاشة...")
        companionCommand(
            CompanionClient.buildCommand("launch", pkg = packageName)
        ) { ok, msg ->
            if (ok) show("تم فتح $label على الشاشة")
            else show("تعذر فتح $label عبر المرافق: $msg")
        }
    }

    /**
     * Restore the last chosen mode (touch/nav/air) on entry and on
     * every return to the app. Air used to fall back to touch
     * because stopping its sensor on pause also switched the mode.
     */
    internal fun restoreSavedControlMode() {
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

    internal fun setControlMode(requested: ControlMode) {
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
        // In air mode the guidance stands alone: no OK rings
        // behind the words to overlap or clip them.
        touchPad.background = TouchPadBackground(
            this, showRings = mode != ControlMode.AIR
        )
        refreshModeSwitch()
    }

    internal fun handleTouchPad(view: View, event: MotionEvent): Boolean {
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
                touchDownAtMs = event.eventTime
                touchGestureFired = false
                twoFingerVolumeSteps = 0
                // Stationary long press on the pad = Back, only in
                // touch mode and only while the finger stays put.
                longPressBackRunnable?.let {
                    touchGestureHandler.removeCallbacks(it)
                }
                if (controlMode == ControlMode.TOUCH &&
                    TouchGestures.enabled(
                        this, TouchGestures.KEY_LONG_PRESS_BACK
                    )
                ) {
                    val runnable = Runnable {
                        if (!touchMoved && !touchGestureFired) {
                            touchGestureFired = true
                            view.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS
                            )
                            sendConsumer(0x0224)
                        }
                    }
                    longPressBackRunnable = runnable
                    touchGestureHandler.postDelayed(runnable, 650)
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Second finger: cancel the long-press and arm the
                // two-finger gestures; cursor movement pauses.
                longPressBackRunnable?.let {
                    touchGestureHandler.removeCallbacks(it)
                }
                if (event.pointerCount == 2) {
                    twoFingerStartY =
                        (event.getY(0) + event.getY(1)) / 2f
                    twoFingerVolumeSteps = 0
                    touchMoved = true
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2 &&
                    controlMode == ControlMode.TOUCH &&
                    !touchGestureFired
                ) {
                    val dy = (event.getY(0) + event.getY(1)) / 2f -
                        twoFingerStartY
                    val quick = event.eventTime - touchDownAtMs < 350
                    if (quick && abs(dy) < touchSlop * 2 &&
                        TouchGestures.enabled(
                            this,
                            TouchGestures.KEY_TWO_FINGER_TAP_HOME
                        )
                    ) {
                        touchGestureFired = true
                        view.performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS
                        )
                        sendConsumer(0x0223)
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    if (controlMode == ControlMode.TOUCH &&
                        TouchGestures.enabled(
                            this,
                            TouchGestures.KEY_TWO_FINGER_VOLUME
                        )
                    ) {
                        val centerY =
                            (event.getY(0) + event.getY(1)) / 2f
                        val steps = TouchGestures.volumeSteps(
                            centerY - twoFingerStartY
                        )
                        while (twoFingerVolumeSteps < steps) {
                            sendConsumer(0x00E9)
                            twoFingerVolumeSteps++
                            touchGestureFired = true
                        }
                        while (twoFingerVolumeSteps > steps) {
                            sendConsumer(0x00EA)
                            twoFingerVolumeSteps--
                            touchGestureFired = true
                        }
                    }
                    return true
                }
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
                    longPressBackRunnable?.let {
                        touchGestureHandler.removeCallbacks(it)
                    }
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
                longPressBackRunnable?.let {
                    touchGestureHandler.removeCallbacks(it)
                }

                if (!touchMoved && !touchGestureFired) {
                    clickInApp()
                }

                view.performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                longPressBackRunnable?.let {
                    touchGestureHandler.removeCallbacks(it)
                }
                sendMouse(0, 0, 0, 0)
                touchMoved = true
                return true
            }
        }
        return true
    }

    internal fun handleVerticalScroll(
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

    internal fun handleHorizontalScroll(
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

    internal var pendingScrollX = 0f
    internal var pendingScrollY = 0f
    internal var scrollFlushScheduled = false
    internal var scrollGuidanceShown = false
    internal val scrollHandler = Handler(Looper.getMainLooper())

    /**
     * Scrolling that works inside TV apps (Shahid/YouTube ignore the
     * HID wheel): companion dispatchGesture when available, coalesced
     * so fast drags send one gesture; otherwise direction keys, which
     * move focus through app lists. Natural direction throughout:
     * content follows the finger.
     */
    internal var hidWheelRemainderY = 0f
    internal var hidWheelRemainderX = 0f

    /**
     * Bluetooth HID wheel/pan scrolling -- the path the user confirmed
     * works over Bluetooth. Kept intact: used whenever the companion
     * gesture is unavailable or unconfirmed, before direction keys.
     * Natural direction: content follows the finger.
     */
    internal fun hidWheelScroll(vertical: Boolean, fraction: Float): Boolean {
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

    internal fun sendVerticalScroll(fraction: Float) {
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

    internal fun scheduleScrollFlush() {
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
    internal fun scrollByKeys(vertical: Boolean, steps: Int) {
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
                else -> if (!wifiKeyEvent(adbCode)) sendKey(hidCode)
            }
        }
    }

    internal fun sendHorizontalScroll(fraction: Float) {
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

    internal fun holdKeyButton(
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

    internal fun holdConsumerButton(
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
    internal fun attachBottomDrag(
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
                        item.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(accentColor)
                            setStroke(dp(1), accentColor)
                        }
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
                        if (id == "home") view.post { onReordered() }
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

    internal var consumerDownUsage: Int? = null
    internal var consumerDownAt: Long = 0L

    /**
     * Bluetooth is the primary remote path: buttons, volume, mouse,
     * air mouse and touchpad go over Bluetooth HID first. Wi-Fi
     * assists with the advanced features (companion, Arabic typing,
     * favorites, assistant voice, files, sharing) and carries keys
     * only when Bluetooth is down. Both stay connected together.
     */
    internal fun hidKey(code: Int, modifier: Int = 0): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        val down = hidService?.sendReport(
            device, 2,
            byteArrayOf(modifier.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0)
        ) == true
        val up = hidService?.sendReport(device, 2, ByteArray(8)) == true
        return down && up
    }

    internal fun hidConsumer(usage: Int): Boolean {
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

    internal fun hidConsumerDown(usage: Int): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        return hidService?.sendReport(
            device, 3,
            byteArrayOf((usage and 0xFF).toByte(), (usage shr 8).toByte())
        ) == true
    }

    internal fun hidConsumerUp(): Boolean {
        val device = host ?: return false
        if (hidService?.isConnected(device) != true) return false
        return hidService?.sendReport(device, 3, byteArrayOf(0, 0)) == true
    }
    internal fun wifiKeyEvent(code: Int, longPress: Boolean = false): Boolean {
        if (atvRemote.isPaired) {
            activityScope.launch(Dispatchers.IO) {
                runCatching { atvRemote.sendKey(code, longPress) }
            }
            return true
        }
        val name = when (code) {
            3 -> "home"; 4 -> "back"; 187 -> "recents"
            23, 66 -> "ok"; 85 -> "play_pause"; 87 -> "next"
            88 -> "prev"; 86 -> "stop"; 231, 219 -> "assistant"
            284 -> "apps"
            else -> null
        }
        return name != null && companionKey(name)
    }

    internal fun wifiUnavailable() {
        needWifi()
    }

    internal fun sendKeyDown(code: Int) {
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

    internal fun sendKeyUp() {
        val code = consumerDownUsage ?: return
        consumerDownUsage = null
        val device = host
        if (device != null && hidService?.isConnected(device) == true) {
            hidService?.sendReport(device, 2, ByteArray(8))
        } else if (code == 0x28) {
            sendKey(0x28)
        }
    }

    internal fun sendConsumerDown(usage: Int) {
        consumerDownUsage = usage
        consumerDownAt = System.currentTimeMillis()
        // Bluetooth primary: Home stays held over HID for the whole
        // touch (real long-press); volume steps fire instantly.
        if (usage == 0x0223) hidConsumerDown(usage)
        if (usage == 0x00E9 || usage == 0x00EA) sendConsumer(usage)
    }

    internal fun sendConsumerUp() {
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

    internal fun toggleAirMouse() {
        if (airMouseEnabled) stopAirMouseSensor() else startAirMouseSensor()
    }

    internal fun startAirMouseSensor() {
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
    internal fun stopAirMouseSensor() {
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




    /**
     * Live typing, chat-style: every character typed on the phone is
     * mirrored to the TV field immediately, backspace deletes one
     * character at once (long-press repeats with acceleration, like a
     * chat keyboard), and space/enter are instant. Diffs are queued and
     * applied strictly in order; consecutive backspaces are coalesced
     * so fast deletion never lags or desyncs.
     */
    internal fun showKeyboardDialog() {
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
        if (companionTarget() != null) {
            companionCommand(CompanionClient.buildCommand("ping")) { ok, resp ->
                companionStatus.text = when {
                    ok && CompanionClient.accessibilityOf(resp) ->
                        "المرافق مفعّل ✅ العربية تعمل من هنا"
                    ok -> "المرافق متصل لكن إمكانية الوصول غير مفعّلة"
                    else -> "المرافق غير متصل؛ اتصل بالوايفاي بعد البلوتوث"
                }
            }
        } else {
            companionStatus.text =
                "ثبّت المرافق مرة واحدة من الإعدادات لكتابة العربية"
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
    internal suspend fun sendLiveOps(ops: LiveTextDiff.Ops): String? {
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
    internal suspend fun sendUnicodeText(value: String): String? {
        if (companionTarget() != null) {
            val (ok, msg) = companionCommandSuspend(
                CompanionClient.buildCommand("type", text = value)
            )
            if (ok) return null
            return "تعذر كتابة العربية عبر المرافق: $msg. فعّل خدمة " +
                "إمكانية الوصول «Mi Remote Companion» من إعدادات " +
                "الشاشة، وتأكد أن حقل الكتابة مركّز على الشاشة."
        }
        return "كتابة العربية تحتاج التطبيق المرافق مفعّلاً على الشاشة؛ " +
            "لوحة مفاتيح البلوتوث لا تدعم الحروف العربية."
    }

    /** Internal only: one connection status lives in the header. */
    internal fun setLinkState(text: String, ok: Boolean) {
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
    internal fun startCompanionHeartbeat() {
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
                            rememberTvFromStatus(response)
                            lastSystemState = CompanionStatusText.describe(response)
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


    /**
     * If the companion on the TV is older than the one embedded in this
     * app, say so clearly and offer the one-tap update -- never a
     * silent dangerous update.
     */
    internal fun maybeOfferCompanionUpdate(response: String) {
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

    internal fun knownAppLabel(pkg: String): String = when {
        pkg.contains("netflix", true) -> "Netflix"
        pkg.contains("shahid", true) -> "MBC Shahid"
        pkg.contains("youtube", true) -> "YouTube"
        pkg.contains("stc", true) -> "STC TV"
        else -> pkg
    }


    // ---- Share Screen / TV Mirror (two directions only) ----

    @Volatile internal var mirrorActive = false
    @Volatile internal var shareActive = false
    internal var mediaProjection: android.media.projection.MediaProjection? = null
    internal var virtualDisplay: android.hardware.display.VirtualDisplay? = null

    internal fun showShareScreenDialog() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
            background = null
        }
        lateinit var dialog: AlertDialog
        // Two visual groups, icons + direction arrows only, no text:
        // 1) screen sharing: TV -> phone, phone -> TV.
        // 2) files, media included: ONE file-transfer option for
        //    every file type (no separate video/photo/audio entry),
        //    then camera and microphone to the TV.
        fun group(): LinearLayout {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(2))
                background = shape(Color.rgb(23, 23, 27), 20, goldStroke())
            }
            form.addView(container, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(14)
            })
            return container
        }
        fun option(
            parent: LinearLayout,
            icons: String,
            description: String,
            action: () -> Unit
        ) {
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
            parent.addView(button, LinearLayout.LayoutParams(-1, dp(72)).apply {
                bottomMargin = dp(10)
            })
        }
        val screenGroup = group()
        option(screenGroup, "📺  ➜  📱", "من الشاشة للجوال") {
            startTvMirror(null)
        }
        option(screenGroup, "📱  ➜  📺", "من الجوال للشاشة") {
            requestShareScreen()
        }
        val filesGroup = group()
        option(filesGroup, "📁  ⇄  📺", "نقل الملفات") {
            showFileTransferDirectionDialog()
        }
        option(filesGroup, "🎬  ➜  📺", "بث وسائط Cast") {
            requestNativeCast()
        }
        option(filesGroup, "📷  ➜  📺", "كاميرا الجوال على الشاشة") {
            requestCameraCast()
        }
        option(filesGroup, "🎙  ➜  📺", "ميكروفون الجوال على الشاشة") {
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


    /** One file-transfer entry, both directions, icons only. */
    internal fun showFileTransferDirectionDialog() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
            background = null
        }
        lateinit var dialog: AlertDialog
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
        option("📁  ➜  📺", "نقل ملفات إلى الشاشة") { requestSendFiles() }
        option("📺  ➜  📁", "استقبال ملفات من الشاشة") {
            requestReceiveFiles()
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

    /** Pick files on the phone to copy to the TV internal storage. */
    internal fun requestSendFiles() {
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                themedBuilder()
                    .setTitle("إعداد لمرة واحدة")
                    .setMessage(
                        "لم يُعثر على مستقبِل Mi Remote على الشاشة بعد. " +
                            "اتصل بالوايفاي مرة واحدة لتثبيت المرافق " +
                            "وضبطه، وبعدها تُرسل الملفات مباشرة عبر " +
                            "الشبكة المحلية."
                    )
                    .setPositiveButton("اتصال وايفاي") { _, _ ->
                        startWifiConnection()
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

    internal fun fileNameAndSize(uri: android.net.Uri): Pair<String, Long> {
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

    internal fun sendFilesToTv(uris: List<android.net.Uri>) {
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
                        // Large file: Wi-Fi assists, lock held for
                        // exactly the transfer and always released.
                        WifiLockGuard.withLock(this@MainActivity) {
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

    internal data class TvFile(
        val name: String, val size: Long, val mime: String
    )

    /**
     * Reverse direction, same Send Files To TV ease: list the files
     * stored on the TV (Download + Download/Mi Remote) through the
     * always-on companion and pull the chosen ones to the phone.
     * No wireless debugging per transfer.
     */
    internal fun requestReceiveFiles() {
        show("جارٍ اكتشاف الشاشة على الشبكة المحلية…")
        discoverCompanionHost { ready ->
            if (!ready) {
                themedBuilder()
                    .setTitle("إعداد لمرة واحدة")
                    .setMessage(
                        "لم يُعثر على مرافق Mi Remote على الشاشة بعد. " +
                            "اتصل بالوايفاي مرة واحدة لتثبيت المرافق " +
                            "وضبطه، وبعدها تُنقل الملفات بالاتجاهين " +
                            "مباشرة عبر الشبكة المحلية."
                    )
                    .setPositiveButton("اتصال وايفاي") { _, _ ->
                        startWifiConnection()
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
                val files = CompanionClient.parseFileList(response)
                    .map { TvFile(it.name, it.size, it.mime) }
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
    internal fun phoneExistingDownload(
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

    internal fun phoneDownloadDir(): java.io.File =
        java.io.File(
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            ), "Mi Remote"
        ).apply { mkdirs() }

    /**
     * Private partial for one TV file, kept between attempts and
     * app restarts. Keyed by name+size; the companion's SHA-256
     * check catches a same-size content change and restarts clean.
     */
    internal fun downloadPartialFile(file: TvFile): java.io.File {
        val dir = java.io.File(filesDir, "partial-downloads")
            .apply { mkdirs() }
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { stale ->
                if (TransferLogic.isStalePartial(
                        stale.lastModified(), now
                    )
                ) runCatching { stale.delete() }
            }
        }
        val key = TransferLogic.sha256Hex(
            "${file.name}\n${file.size}".toByteArray(Charsets.UTF_8)
        )
        return java.io.File(dir, "$key.part")
    }

    /**
     * Publish a verified download partial into Download/Mi Remote.
     * New content lands under a temporary name first; the existing
     * file is removed only after the copy completes.
     */
    internal fun publishDownloadedPartial(
        partial: java.io.File, name: String, mime: String,
        existing: android.net.Uri?
    ): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val tmpName = name + ".mi-remote-" +
                (System.currentTimeMillis() % 1_000_000) + ".tmp"
            val values = android.content.ContentValues().apply {
                put(
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    tmpName
                )
                put(
                    android.provider.MediaStore.MediaColumns.MIME_TYPE,
                    mime
                )
                put(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS +
                        "/Mi Remote"
                )
                put(
                    android.provider.MediaStore.MediaColumns.IS_PENDING, 1
                )
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Downloads.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                ), values
            ) ?: return@runCatching false
            try {
                val output = contentResolver.openOutputStream(uri)
                    ?: return@runCatching false.also {
                        runCatching {
                            contentResolver.delete(uri, null, null)
                        }
                    }
                output.use { out ->
                    java.io.FileInputStream(partial).use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    out.flush()
                }
                if (existing != null) {
                    runCatching {
                        contentResolver.delete(existing, null, null)
                    }
                }
                val done = android.content.ContentValues().apply {
                    put(
                        android.provider.MediaStore.MediaColumns
                            .DISPLAY_NAME, name
                    )
                    put(
                        android.provider.MediaStore.MediaColumns
                            .IS_PENDING, 0
                    )
                }
                contentResolver.update(uri, done, null, null) > 0
            } catch (e: Exception) {
                runCatching { contentResolver.delete(uri, null, null) }
                false
            }
        } else {
            val dir = phoneDownloadDir()
            val tmp = java.io.File(
                dir, name + ".mi-remote-" +
                    (System.currentTimeMillis() % 1_000_000) + ".tmp"
            )
            java.io.FileOutputStream(tmp).use { out ->
                java.io.FileInputStream(partial).use { it.copyTo(out) }
                out.flush()
                runCatching { out.channel.force(false) }
            }
            val target = java.io.File(dir, name)
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                true
            } else {
                runCatching { tmp.delete() }
                false
            }
        }
    }.getOrDefault(false)

    internal fun receiveFilesFromTv(files: List<TvFile>) {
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
                    // The existing file stays untouched until the
                    // new one is complete and verified below.
                }
                status.text = "جارٍ استقبال ${file.name} " +
                    "(${CompanionClient.formatBytes(file.size)}) " +
                    "من الشاشة…"
                bar.progress = 0
                // Private partial kept across attempts/restarts:
                // an interrupted download resumes from its length.
                val partial = downloadPartialFile(file)
                try {
                    val error = withContext(Dispatchers.IO) {
                        WifiLockGuard.withLock(this@MainActivity) {
                            CompanionClient.downloadFileResumable(
                                target.first, target.second, file.name,
                                file.size, partial,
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
                                                        .formatBytes(
                                                            received
                                                        ) +
                                                    " من " +
                                                    CompanionClient
                                                        .formatBytes(
                                                            file.size
                                                        ) +
                                                    " ($percent٪)"
                                        }
                                    }
                                }
                            )
                        }
                    }
                    if (error == null) {
                        val published = withContext(Dispatchers.IO) {
                            publishDownloadedPartial(
                                partial, file.name, file.mime, existing
                            )
                        }
                        if (published) {
                            runCatching { partial.delete() }
                            done++
                            bar.progress = 100
                        } else {
                            failures += "${file.name}: تعذر حفظ " +
                                "الملف على الجوال؛ أعد المحاولة " +
                                "وسيُستأنف من حيث توقف"
                        }
                    } else {
                        // Partial is kept for resume, not deleted.
                        failures += "${file.name}: $error"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures += "${file.name}: تعذر الاستقبال، تأكد " +
                        "أن الشاشة متصلة وعلى نفس Wi-Fi ثم أعد " +
                        "المحاولة وسيُستأنف النقل من حيث توقف"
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

    @Volatile internal var castServer: java.net.ServerSocket? = null
    @Volatile internal var cameraStreaming = false
    @Volatile internal var micStreaming = false

    /**
     * After a BLE mic write failure the channel counts as unstable
     * for a minute, so the next voice session starts on Wi-Fi
     * instead of failing again mid-sentence.
     */
    @Volatile internal var bleMicUnstableUntilMs = 0L

    internal fun localIpAddress(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull {
                it is java.net.Inet4Address && it.isSiteLocalAddress &&
                    !it.isLoopbackAddress
            }?.hostAddress
    }.getOrNull()

    /** Pick a video/image/audio file to play on the TV, no copy. */
    internal fun requestCastMedia() {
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
    internal fun startCastMedia(uri: android.net.Uri) {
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
        // Wi-Fi lock while the cast server serves; released when
        // the accept loop ends (stop button / replaced / failure).
        val wifiLock = WifiLockGuard.acquire(this)
        kotlin.concurrent.thread(isDaemon = true) {
          try {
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
          } finally {
            wifiLock.release()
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
    internal fun requestCameraCast() {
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
    internal fun startCameraCast() {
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
        // One persistent frame connection (raw JPEG), Wi-Fi lock
        // held for the session; both released in stopCamera().
        val wifiLock = WifiLockGuard.acquire(this)
        val frameLock = Any()
        var frameSocket: java.net.Socket? = null
        var frameOut: java.io.OutputStream? = null
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }
                .getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (!cameraStreaming || now - lastSent < 150) {
                    return@setOnImageAvailableListener
                }
                lastSent = now
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                kotlin.concurrent.thread(isDaemon = true) {
                    synchronized(frameLock) {
                        if (!cameraStreaming) return@synchronized
                        val sent = runCatching {
                            if (frameSocket == null) {
                                frameSocket = CompanionClient
                                    .openFrameStream(
                                        target.first, target.second
                                    )
                                frameOut = java.io.BufferedOutputStream(
                                    frameSocket!!.getOutputStream()
                                )
                            }
                            CompanionClient.writeMirrorFrame(
                                frameOut!!, bytes
                            )
                        }.isSuccess
                        if (!sent) {
                            runCatching { frameSocket?.close() }
                            frameSocket = null
                            frameOut = null
                            // Fallback: original per-frame post.
                            runCatching {
                                CompanionClient.postFrame(
                                    target.first, target.second,
                                    android.util.Base64.encodeToString(
                                        bytes,
                                        android.util.Base64.NO_WRAP
                                    )
                                )
                            }
                        }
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
            synchronized(frameLock) {
                runCatching { frameSocket?.close() }
                frameSocket = null
                frameOut = null
            }
            wifiLock.release()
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
            wifiLock.release()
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
    internal fun requestMicCast() {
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
    internal fun startMicCast() {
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
                WifiLockGuard.withLock(this@MainActivity) {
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
    internal fun startTvMirror(pkg: String?) {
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
            // Wi-Fi lock for exactly the mirror session.
            val wifiLock = WifiLockGuard.acquire(this@MainActivity)
            try {
                if (pkg != null) {
                    companionCommandSuspend(
                        CompanionClient.buildCommand("launch", pkg = pkg)
                    )
                    delay(1_500)
                }
                // Fast path: one persistent connection pushing raw
                // JPEG frames. If it never delivers (older
                // companion) or keeps dropping, fall back to the
                // original per-frame screenshot polling below.
                var streamedFrames = 0
                var streamAttempts = 0
                while (mirrorActive && streamAttempts < 3) {
                    streamAttempts++
                    try {
                        withContext(Dispatchers.IO) {
                            CompanionClient.openMirrorStream(
                                target.first, target.second
                            ).use { socket ->
                                val input = java.io.BufferedInputStream(
                                    socket.getInputStream()
                                )
                                while (mirrorActive) {
                                    val frame = CompanionClient
                                        .readMirrorFrame(input)
                                        ?: break
                                    val bitmap = BitmapFactory
                                        .decodeByteArray(
                                            frame, 0, frame.size
                                        )
                                    if (bitmap != null) {
                                        streamedFrames++
                                        withContext(Dispatchers.Main) {
                                            image.setImageBitmap(bitmap)
                                            status.text =
                                                "متصل ✅ المس المرآة " +
                                                    "للتحكم: نقرة " +
                                                    "للاختيار وسحب " +
                                                    "للتمرير (صور " +
                                                    "متتابعة، ليست " +
                                                    "فيديو سلساً)"
                                        }
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // Fall through to retry / polling fallback.
                    }
                    if (!mirrorActive) break
                    if (streamedFrames == 0) break
                    delay(500)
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
                        val frame = CompanionClient.stringField(
                            response, "image"
                        )
                        if (CompanionClient.isOk(response) &&
                            frame != null
                        ) {
                            val bytes = android.util.Base64.decode(
                                frame, android.util.Base64.DEFAULT
                            )
                            val bitmap = BitmapFactory.decodeByteArray(
                                bytes, 0, bytes.size
                            )
                            if (bitmap != null) {
                                image.setImageBitmap(bitmap)
                                status.text = "متصل ✅ المس المرآة " +
                                    "للتحكم: نقرة للاختيار وسحب " +
                                    "للتمرير (صور متتابعة، ليست " +
                                    "فيديو سلساً)"
                            }
                        } else {
                            status.text =
                                CompanionClient.errorOf(response)
                                    ?: "تعذر التقاط شاشة التلفزيون"
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        withContext(Dispatchers.Main) {
                            status.text =
                                "انقطع العرض مؤقتاً — جارٍ إعادة المحاولة…"
                        }
                    }
                    delay(700)
                }
            } finally {
                wifiLock.release()
            }
        }
    }

    /** Phone -> TV: system consent, then frames to the companion. */
    @android.annotation.SuppressLint("NewApi")
    internal fun requestShareScreen() {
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
        if (requestCode == 7009) {
            if (resultCode != RESULT_OK || data == null) return
            data.data?.let { startNativeCast(it) }
            return
        }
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
    internal fun startShareScreen(resultCode: Int, data: Intent) {
        val target = companionTarget() ?: return
        startForegroundService(Intent(this, CaptureService::class.java))
        activityScope.launch {
            val foregroundReady = withContext(Dispatchers.IO) {
                CaptureService.awaitStarted(3_000)
            }
            if (!foregroundReady) {
                show("تعذر بدء مشاركة الشاشة")
                stopService(
                    Intent(this@MainActivity, CaptureService::class.java)
                )
                return@launch
            }
            beginShareScreen(target, resultCode, data)
        }
    }

    @android.annotation.SuppressLint("NewApi")
    internal fun beginShareScreen(
        target: Pair<String, String>, resultCode: Int, data: Intent
    ) {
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
        // Android 14+ throws if a virtual display is created before a
        // callback is registered; onStop covers system revocation.
        projection.registerCallback(
            object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    if (shareActive) stopShareScreen()
                }
            },
            android.os.Handler(android.os.Looper.getMainLooper())
        )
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
        // Frame capture/compression off the main thread. Frames go
        // over one persistent connection as raw JPEG; a failed
        // stream falls back to the original per-frame post and
        // reopens on the next frame. Wi-Fi lock held throughout.
        activityScope.launch(Dispatchers.Default) {
            val wifiLock = WifiLockGuard.acquire(this@MainActivity)
            var frameSocket: java.net.Socket? = null
            var frameOut: java.io.OutputStream? = null
            try {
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
                        val jpeg = out.toByteArray()
                        withContext(Dispatchers.IO) {
                            val sent = runCatching {
                                if (frameSocket == null) {
                                    frameSocket = CompanionClient
                                        .openFrameStream(
                                            target.first, target.second
                                        )
                                    frameOut = java.io
                                        .BufferedOutputStream(
                                            frameSocket!!
                                                .getOutputStream()
                                        )
                                }
                                CompanionClient.writeMirrorFrame(
                                    frameOut!!, jpeg
                                )
                            }.isSuccess
                            if (!sent) {
                                runCatching { frameSocket?.close() }
                                frameSocket = null
                                frameOut = null
                                // Fallback: original per-frame post.
                                CompanionClient.postFrame(
                                    target.first, target.second,
                                    android.util.Base64.encodeToString(
                                        jpeg,
                                        android.util.Base64.NO_WRAP
                                    )
                                )
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    withContext(Dispatchers.Main) {
                        status.text =
                            "انقطع العرض مؤقتاً — جارٍ إعادة المحاولة…"
                    }
                }
                delay(150)
            }
            } finally {
                runCatching { frameSocket?.close() }
                wifiLock.release()
                runCatching { reader.close() }
            }
        }
    }

    internal fun stopShareScreen() {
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
    internal suspend fun companionCommandSuspend(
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
                        if (bluetoothWanted &&
                            hasBluetoothPermissions()
                        ) {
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


        internal fun hasBluetoothPermissions(): Boolean {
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
    /**
     * Calibration that actually centers the cursor: HID is relative, so
     * zeroing the direction reference alone leaves the cursor wherever
     * it was. Drive it into the top-left corner, then right/down by
     * half the screen (real size from the companion when available,
     * Full HD estimate otherwise), then zero the reference with the
     * phone pointing at screen center. Air motion is paused during
     * the move so there is no jump afterwards.
     */
    internal fun calibrateAndCenterCursor(silent: Boolean = false) {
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
                    CompanionClient.longField(response, "width")
                        ?.toInt()?.let { if (it > 0) width = it }
                    CompanionClient.longField(response, "height")
                        ?.toInt()?.let { if (it > 0) height = it }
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
    internal fun clickInApp() {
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

    internal fun clickFocusedItem() {
        if (!wifiKeyEvent(23)) sendKey(0x28)
    }

    // Batched Wi-Fi mouse: movements coalesce for 16ms and a single
    // in-flight request carries the accumulated delta, so fast
    // touchpad/air motion stays responsive over the local network.
    internal var pendingCursorDx = 0
    internal var pendingCursorDy = 0
    internal var pendingCursorWheel = 0
    internal var pendingCursorPan = 0
    internal var cursorFlushScheduled = false
    internal var cursorInFlight = false
    internal val cursorHandler = Handler(Looper.getMainLooper())

    internal fun scheduleCursorFlush() {
        if (cursorFlushScheduled || cursorInFlight) return
        cursorFlushScheduled = true
        cursorHandler.postDelayed({
            cursorFlushScheduled = false
            flushCursor()
        }, 16)
    }

    internal fun flushCursor() {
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

    internal fun sendMouse(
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

    internal fun hidConnected(): Boolean =
        host?.let { hidService?.isConnected(it) } == true

    /** Full network alternative when phone lacks HID device role. */
    internal fun companionKey(name: String): Boolean {
        if (companionTarget() == null) return false
        companionCommand(
            CompanionClient.buildCommand("key", text = name)
        ) { ok, msg -> if (!ok) show("المرافق: $msg") }
        return true
    }

    internal fun checkHidSupport() {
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
                        "اتصل بالوايفاي وسيُثبّت المرافق ويُضبط تلقائياً."
                )
                .setPositiveButton("اتصال وايفاي") { _, _ ->
                    startWifiConnection()
                }
                .setNegativeButton("لاحقاً", null)
                .show()
        }
    }

    internal fun sendKey(code: Int, modifier: Int = 0) {
        // Bluetooth primary; Wi-Fi assists only when HID is down.
        if (hidKey(code, modifier)) return
        val androidCode = when (code) {
            0x52 -> 19; 0x51 -> 20; 0x50 -> 21; 0x4F -> 22
            0x28 -> 23; 0x29 -> 4; 0x2A -> 67
            else -> null
        }
        if (androidCode == null || !wifiKeyEvent(androidCode)) {
            needEither()
        }
    }

    internal fun sendConsumer(usage: Int) {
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

    internal val companionNeededShown = mutableSetOf<String>()

    /** Shows the volume degree bubble briefly, then hides it. */
    internal fun showVolumeBubble(text: String) {
        if (!::volumeLabel.isInitialized) return
        volumeDegreeLabel?.text = text.removePrefix("الصوت ")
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
    internal fun showPredictedVolume(deltaSteps: Int) {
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
    internal fun showVolumeSliderDialog() {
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

    internal fun setVolumeAbsolute(degree: Int) {
        val level = tvVolume
        if (companionTarget() != null && level != null && level.max > 0) {
            companionCommand(
                CompanionClient.buildCommand(
                    "volume_set", percent = degree * 100 / level.max
                )
            ) { _, _ -> refreshTvVolume(delayMs = 300) }
        } else {
            show("ضبط الصوت المطلق يحتاج المرافق أو إقران Wi-Fi")
        }
    }

    /** Reads the TV's real volume level and corrects the prediction. */
    internal fun refreshTvVolume(delayMs: Long = 0) {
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
                            volumeDegreeLabel?.text = "${level.index}"
                        }
                    }
                }
            }
            return
        }
    }

    /**
     * Arabic/Unicode text goes through the companion over
     * Wi-Fi/Bluetooth; plain ASCII keeps the instant HID path.
     */
    internal fun sendTextSmart(value: String) {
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

    internal fun sendText(value: String) {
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
    internal fun deviceName(device: BluetoothDevice): String {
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
    internal fun showErrorDetails(title: String, error: Throwable) {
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
                    android.content.ClipData.newPlainText("error details", details)
                )
                show("تم نسخ تفاصيل الخطأ")
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    internal fun show(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    internal fun releaseAllControls() {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        if (!shahidMode) {
            hidService?.sendReport(device, 1, byteArrayOf(0, 0, 0, 0, 0))
        }
        hidService?.sendReport(device, 2, ByteArray(8))
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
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
