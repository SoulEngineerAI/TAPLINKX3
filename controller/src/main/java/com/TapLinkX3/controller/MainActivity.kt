package com.TapLinkX3.controller

import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

class MainActivity : Activity(), SensorEventListener {
    private val controllerServer by lazy { TapLinkBluetoothControllerServer(this) }
    private val phoneGroqClient by lazy { PhoneGroqClient() }
    private val helperLink by lazy { TapLinkHelperLink(this) }
    private lateinit var toggleMaskButton: Button
    // Last status from the controller server; the helper adds to it while TapLink is closed.
    private var serverStatus = INITIAL_STATUS
    private var tapLinkConnected = false
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private lateinit var statusText: TextView
    private lateinit var startButton: Button

    private lateinit var recenterButton: Button
    private lateinit var trackpad: View
    private lateinit var metaControls: View
    private lateinit var scrollBar: View
    private lateinit var horizontalScrollRow: LinearLayout
    private lateinit var keyboardPanel: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var aiSection: View
    private lateinit var phoneKeyboardInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var aiInput: EditText
    private lateinit var aiResponseText: TextView
    private lateinit var aiAskButton: Button
    private lateinit var modeRadioGroup: RadioGroup

    private var trackpadSensitivity = DEFAULT_TRACKPAD_SENSITIVITY
    private var airMouseSensitivity = DEFAULT_AIR_MOUSE_SENSITIVITY

    private var mode = TapLinkBluetoothControllerServer.ControllerMode.TRACKPAD
    private var hasBaseline = false
    private var baselineYaw = 0f
    private var baselinePitch = 0f
    private var lastPadX = 0f
    private var lastPadY = 0f
    // Never stricter than the old fixed limit, and scaled up on high-density screens.
    private val tapTracker by lazy {
        TapGestureTracker(
                maxOf(
                        MIN_TAP_SLOP_PX,
                        android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
                )
        )
    }
    private var metaGestureStartX = 0f
    private var metaGestureStartY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedTrackpadSensitivity =
                prefs.getFloat(KEY_TRACKPAD_SENSITIVITY, DEFAULT_TRACKPAD_SENSITIVITY)
        trackpadSensitivity =
                if (abs(savedTrackpadSensitivity - LEGACY_TRACKPAD_SENSITIVITY) < 0.001f ||
                                abs(savedTrackpadSensitivity - PREVIOUS_DEFAULT_TRACKPAD_SENSITIVITY) < 0.001f
                ) {
                    DEFAULT_TRACKPAD_SENSITIVITY
                } else {
                    savedTrackpadSensitivity
                }
        if (trackpadSensitivity != savedTrackpadSensitivity) {
            prefs.edit().putFloat(KEY_TRACKPAD_SENSITIVITY, trackpadSensitivity).apply()
        }
        airMouseSensitivity = prefs.getFloat(KEY_AIR_MOUSE_SENSITIVITY, DEFAULT_AIR_MOUSE_SENSITIVITY)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor =
                sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        setContentView(buildContentView())
        controllerServer.onConnectionChanged = { connected ->
            runOnUiThread {
                trackpad.alpha = if (connected) 1f else 0.5f
                val colorStr = if (connected) "#10b981" else "#3b82f6"
                val shape =
                        android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(Color.parseColor(colorStr))
                        }
                startButton.background =
                        android.graphics.drawable.RippleDrawable(
                                android.content.res.ColorStateList.valueOf(
                                        Color.argb(76, 255, 255, 255)
                                ),
                                shape,
                                null
                        )
                startButton.text = if (connected) "✓" else "ᛒ"
                tapLinkConnected = connected
                refreshTapLinkChrome()
                if (connected) {
                    // setMode() at start time is dropped when the glasses are not connected yet,
                    // so send the selected mode on every connect to keep both sides in sync.
                    controllerServer.setMode(mode)
                    sendSavedGroqApiKeyIfPresent()
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    // The glasses forget their keyboard state on disconnect; close ours to match.
                    if (keyboardPanel.visibility == View.VISIBLE) setPhoneKeyboardVisible(false)
                }
            }
        }
        controllerServer.onStatusChanged = { status ->
            runOnUiThread {
                serverStatus = status
                refreshTapLinkChrome()
            }
        }
        helperLink.onConnectionChanged = { refreshTapLinkChrome() }
        helperLink.onDisplayStateChanged = { refreshTapLinkChrome() }
        controllerServer.onKeyboardVisibilityRequested = { visible ->
            runOnUiThread { setPhoneKeyboardVisible(visible) }
        }
        controllerServer.onGroqApiKeyReceived = { key ->
            runOnUiThread {
                if (key.isNotBlank()) {
                    val currentKey = prefs.getString(KEY_GROQ_API_KEY, "")
                    if (currentKey.isNullOrBlank()) {
                        prefs.edit().putString(KEY_GROQ_API_KEY, key).apply()
                        apiKeyInput.setText(key)
                        Toast.makeText(
                                        this@MainActivity,
                                        "Groq API key synced from glasses",
                                        Toast.LENGTH_SHORT
                                )
                                .show()
                    }
                }
            }
        }
        controllerServer.onModeRequested = { requestedMode ->
            runOnUiThread {
                if (mode != requestedMode) {
                    mode = requestedMode
                    val radioButton = when (requestedMode) {
                        TapLinkBluetoothControllerServer.ControllerMode.TRACKPAD -> modeRadioGroup.getChildAt(0)
                        TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE -> modeRadioGroup.getChildAt(1)
                        TapLinkBluetoothControllerServer.ControllerMode.META -> modeRadioGroup.getChildAt(2)
                    } as? RadioButton
                    radioButton?.isChecked = true
                    updateModeChrome()
                    updateSensorAndTimerState()
                }
            }
        }
        if (hasBluetoothPermission()) {
            startBluetoothController()
        } else {
            ensureBluetoothPermission()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        controllerServer.stop()
        helperLink.stop()
    }

    override fun onRequestPermissionsResult(
            requestCode: Int,
            permissions: Array<out String>,
            grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH_PERMISSION) {
            if (grantResults.isNotEmpty() &&
                            grantResults.all {
                                it == android.content.pm.PackageManager.PERMISSION_GRANTED
                            }
            ) {
                startBluetoothController()
            }
        }
    }

    // Trackpad movement keeps fractional carry between packets, but is emitted immediately so
    // cursor motion follows the finger instead of waiting for the next phone display frame.
    private var pendingTrackpadDx = 0f
    private var pendingTrackpadDy = 0f
    private var hasPendingTrackpadDelta = false
    private var maxPointerCountInGesture = 1

    // Air mouse duplicate suppression and frame-paced output.
    private var lastSentAirMouseX = Float.NaN
    private var lastSentAirMouseY = Float.NaN
    private var lastSentAirMouseSelect = false
    private var pendingAirMouseX = 0.5f
    private var pendingAirMouseY = 0.5f
    private var pendingAirMouseSelect = false
    private var hasPendingAirMouse = false

    private val AIR_MOUSE_MIN_DELTA = 0.00075f

    // VSYNC-aligned input dispatcher with Bluetooth throttling.
    private val frameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (mode == TapLinkBluetoothControllerServer.ControllerMode.TRACKPAD &&
                                    hasPendingTrackpadDelta
                    ) {
                        flushPendingTrackpadDelta()
                    }

                    if (mode == TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE &&
                                    hasPendingAirMouse
                    ) {
                        hasPendingAirMouse = false

                        val shouldSend =
                                lastSentAirMouseX.isNaN() ||
                                        abs(pendingAirMouseX - lastSentAirMouseX) >=
                                                AIR_MOUSE_MIN_DELTA ||
                                        abs(pendingAirMouseY - lastSentAirMouseY) >=
                                                AIR_MOUSE_MIN_DELTA ||
                                        pendingAirMouseSelect != lastSentAirMouseSelect

                        if (shouldSend) {
                            lastSentAirMouseX = pendingAirMouseX
                            lastSentAirMouseY = pendingAirMouseY
                            lastSentAirMouseSelect = pendingAirMouseSelect
                            controllerServer.sendAirMouseRay(
                                    pendingAirMouseX,
                                    pendingAirMouseY,
                                    pendingAirMouseSelect
                            )
                        }
                    }

                    // Only keep running if there's a reason: pending data or active air mouse sensor
                    val keepRunning = hasPendingTrackpadDelta || hasPendingAirMouse ||
                            mode == TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE
                    if (keepRunning) {
                        Choreographer.getInstance().postFrameCallback(this)
                    } else {
                        isFrameCallbackRunning = false
                    }
                }
            }

    private var isFrameCallbackRunning = false

    private fun startFrameCallbackIfNeeded() {
        if (!isFrameCallbackRunning) {
            isFrameCallbackRunning = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun updateSensorAndTimerState() {
        val isAirMouse = mode == TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE

        sensorManager.unregisterListener(this@MainActivity)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        isFrameCallbackRunning = false

        if (isAirMouse) {
            rotationSensor?.let {
                sensorManager.registerListener(
                        this@MainActivity,
                        it,
                        SensorManager.SENSOR_DELAY_FASTEST
                )
            }
            // Air mouse always needs the frame callback running for smoothing
            startFrameCallbackIfNeeded()
        }
    }

    override fun onResume() {
        super.onResume()
        updateSensorAndTimerState()
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this@MainActivity)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        isFrameCallbackRunning = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if ((event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
                        event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) ||
                        mode != TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE
        ) {
            return
        }

        val orientation = FloatArray(3)
        val matrix = FloatArray(9)

        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        SensorManager.getOrientation(matrix, orientation)

        val yaw = orientation[0]
        val pitch = orientation[1]

        if (!hasBaseline) {
            baselineYaw = yaw
            baselinePitch = pitch
            hasBaseline = true

            lastSentAirMouseX = Float.NaN
            lastSentAirMouseY = Float.NaN
            lastSentAirMouseSelect = false
        }

        val yawRange = AIR_MOUSE_YAW_RANGE / airMouseSensitivity
        val pitchRange = AIR_MOUSE_PITCH_RANGE / airMouseSensitivity

        val rawX = (0.5f + angleDelta(yaw, baselineYaw) / yawRange).coerceIn(0f, 1f)
        val rawY = (0.5f + (pitch - baselinePitch) / pitchRange).coerceIn(0f, 1f)
        val select = false

        pendingAirMouseX = rawX
        pendingAirMouseY = rawY
        pendingAirMouseSelect = select
        hasPendingAirMouse = true
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun createModernButton(label: String, colorStr: String = "#3b82f6"): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            isAllCaps = false
            val shape =
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor(colorStr))
                        cornerRadius = dp(12).toFloat()
                    }
            background =
                    android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(
                                    Color.argb(76, 255, 255, 255)
                            ),
                            shape,
                            null
                    )
            setPadding(dp(16), dp(12), dp(16), dp(12))
            elevation = dp(4).toFloat()
            stateListAnimator = null
        }
    }

    private fun createCircleButton(label: String, colorStr: String): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            isAllCaps = false
            val shape =
                    android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor(colorStr))
                    }
            background =
                    android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(
                                    Color.argb(76, 255, 255, 255)
                            ),
                            shape,
                            null
                    )
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
        }
    }

    private fun createModernEditText(hintText: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94a3b8"))
            val shape =
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#1e293b"))
                        setStroke(dp(1), Color.parseColor("#334155"))
                        cornerRadius = dp(12).toFloat()
                    }
            background = shape
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
    }

    private fun buildContentView(): View {
        val root =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(12))
                    setBackgroundColor(Color.parseColor("#0f172a"))
                    layoutParams =
                            ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                            )
                }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val insets =
                    windowInsets.getInsets(
                            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                    )
            root.setPadding(
                    insets.left + dp(16),
                    insets.top + dp(8),
                    insets.right + dp(16),
                    insets.bottom + dp(12)
            )
            windowInsets
        }

        val headerRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

        // The status line is the header: the app name never changes, the link state does.
        statusText =
                TextView(this).apply {
                    text = INITIAL_STATUS
                    setTextColor(Color.parseColor("#cbd5e1"))
                    textSize = 14f
                    maxLines = 2
                }
        headerRow.addView(
                statusText,
                LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) }
        )

        val settingsButton =
                createCircleButton("⚙", "#475569").apply {
                    setOnClickListener { showSettingsDialog() }
                }
        headerRow.addView(
                settingsButton,
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(8) }
        )

        startButton = createCircleButton("ᛒ", "#3b82f6")
        startButton.setOnClickListener { startBluetoothController() }
        headerRow.addView(startButton, LinearLayout.LayoutParams(dp(40), dp(40)))

        root.addView(headerRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val groqExpanderHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            val shape = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#1e293b"))
                setStroke(dp(1), Color.parseColor("#334155"))
                cornerRadius = dp(12).toFloat()
            }
            background = shape
        }

        val expanderIcon = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#94a3b8"))
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        }
        val expanderTitle = TextView(this).apply {
            text = "TapLink AI & Groq Settings"
            setTextColor(Color.parseColor("#f8fafc"))
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        groqExpanderHeader.addView(expanderIcon)
        groqExpanderHeader.addView(expanderTitle)

        val groqContentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }

        groqExpanderHeader.setOnClickListener {
            val isExpanded = groqContentContainer.visibility == View.VISIBLE
            if (isExpanded) {
                groqContentContainer.visibility = View.GONE
                expanderIcon.text = "▶"
            } else {
                groqContentContainer.visibility = View.VISIBLE
                expanderIcon.text = "▼"
            }
        }

        val expanderWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        expanderWrapper.addView(groqExpanderHeader, LinearLayout.LayoutParams(-1, -2))
        expanderWrapper.addView(groqContentContainer, LinearLayout.LayoutParams(-1, -2))
        aiSection = expanderWrapper

        val apiKeyRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
        apiKeyInput =
                createModernEditText("Groq API key").apply {
                    setSingleLine(true)
                    setText(
                            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                    .getString(KEY_GROQ_API_KEY, "")
                    )
                }
        apiKeyRow.addView(
                apiKeyInput,
                LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) }
        )

        apiKeyRow.addView(
                createModernButton("Save", "#3b82f6").apply {
                    setOnClickListener { saveAndSendGroqApiKey() }
                },
                LinearLayout.LayoutParams(dp(80), dp(52))
        )
        groqContentContainer.addView(apiKeyRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        groqContentContainer.addView(
                buildAiPanel(),
                LinearLayout.LayoutParams(-1, -2)
        )

        modeRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
        modeRadioGroup =
                RadioGroup(this).apply {
                    orientation = RadioGroup.HORIZONTAL
                    addView(
                            RadioButton(this@MainActivity).apply {
                                text = "Trackpad"
                                setTextColor(Color.parseColor("#e2e8f0"))
                                id = View.generateViewId()
                                isChecked = true
                                setPadding(dp(4), dp(8), dp(4), dp(8))
                                maxLines = 1
                            },
                            RadioGroup.LayoutParams(0, -2, 1f)
                    )
                    addView(
                            RadioButton(this@MainActivity).apply {
                                text = "Air mouse"
                                setTextColor(Color.parseColor("#e2e8f0"))
                                id = View.generateViewId()
                                setPadding(dp(4), dp(8), dp(4), dp(8))
                                maxLines = 1
                            },
                            RadioGroup.LayoutParams(0, -2, 1f)
                    )
                    addView(
                            RadioButton(this@MainActivity).apply {
                                text = "Meta"
                                setTextColor(Color.parseColor("#e2e8f0"))
                                id = View.generateViewId()
                                setPadding(dp(4), dp(8), dp(4), dp(8))
                                maxLines = 1
                            },
                            RadioGroup.LayoutParams(0, -2, 1f)
                    )
                    setOnCheckedChangeListener { group, checkedId ->
                        flushPendingTrackpadDelta()
                        val checked = group.findViewById<RadioButton>(checkedId)
                        mode =
                                when {
                                    checked.text.toString().contains("Air") -> {
                                        hasBaseline = false
                                        TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE
                                    }
                                    checked.text.toString().contains("Meta") ->
                                            TapLinkBluetoothControllerServer.ControllerMode.META
                                    else -> TapLinkBluetoothControllerServer.ControllerMode.TRACKPAD
                                }
                        controllerServer.setMode(mode)
                        updateModeChrome()
                        updateSensorAndTimerState()
                    }
                }
        modeRow.addView(modeRadioGroup, LinearLayout.LayoutParams(0, -2, 1f))
        recenterButton =
                createModernButton("Recenter", "#64748b").apply {
                    visibility = View.GONE
                    setOnClickListener {
                        hasBaseline = false
                        Toast.makeText(
                                        this@MainActivity,
                                        "Air mouse recentered",
                                        Toast.LENGTH_SHORT
                                )
                                .show()
                    }
                }
        modeRow.addView(recenterButton, LinearLayout.LayoutParams(-2, dp(44)))
        root.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val trackpadContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val upperRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        trackpad =
                FrameLayout(this).apply {
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(2), Color.parseColor("#334155"))
                                cornerRadius = dp(24).toFloat()
                            }
                    background = shape
                    isClickable = true
                    setOnTouchListener(::handleTrackpadTouch)
                    addView(
                            TextView(this@MainActivity).apply {
                                id = android.R.id.text1
                                text = if (mode == TapLinkBluetoothControllerServer.ControllerMode.META) "Meta Mode\nSwipe arrows • tap Enter" else "Trackpad Area"
                                setTextColor(Color.parseColor("#64748b"))
                                textSize = 20f
                                gravity = Gravity.CENTER
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            },
                            FrameLayout.LayoutParams(-1, -1)
                    )
                }
        leftColumn.addView(
                trackpad,
                LinearLayout.LayoutParams(-1, 0, 1f)
        )

        metaControls = buildMetaControls().apply { visibility = View.GONE }
        leftColumn.addView(
                metaControls,
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) }
        )

        horizontalScrollRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val horizontalScrollBar =
                FrameLayout(this).apply {
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(2), Color.parseColor("#334155"))
                                cornerRadius = dp(16).toFloat()
                            }
                    background = shape
                    isClickable = true
                    addView(
                            TextView(this@MainActivity).apply {
                                text = "↔"
                                setTextColor(Color.parseColor("#64748b"))
                                textSize = 28f
                                includeFontPadding = false
                                gravity = Gravity.CENTER
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            },
                            FrameLayout.LayoutParams(-1, -1)
                    )

                    var scrollStartX = 0f
                    setOnTouchListener { _, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                scrollStartX = event.x
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                val dx = event.x - scrollStartX
                                scrollStartX = event.x
                                controllerServer.sendScroll(-dx * trackpadSensitivity, 0f)
                                true
                            }
                            else -> true
                        }
                    }
                }
        horizontalScrollRow.addView(horizontalScrollBar, LinearLayout.LayoutParams(-1, dp(52)))

        upperRow.addView(
                leftColumn,
                LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = dp(8) }
        )

        scrollBar =
                FrameLayout(this).apply {
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(2), Color.parseColor("#334155"))
                                cornerRadius = dp(16).toFloat()
                            }
                    background = shape
                    isClickable = true
                    addView(
                            TextView(this@MainActivity).apply {
                                text = "↕"
                                setTextColor(Color.parseColor("#64748b"))
                                textSize = 28f
                                includeFontPadding = false
                                gravity = Gravity.CENTER
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            },
                            FrameLayout.LayoutParams(-1, -1)
                    )

                    var scrollStartY = 0f
                    setOnTouchListener { _, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                scrollStartY = event.y
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                val dy = event.y - scrollStartY
                                scrollStartY = event.y
                                controllerServer.sendScroll(0f, -dy * trackpadSensitivity)
                                true
                            }
                            else -> true
                        }
                    }
                }
        upperRow.addView(scrollBar, LinearLayout.LayoutParams(dp(56), -1))

        trackpadContainer.addView(
                upperRow,
                LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(8) }
        )
        trackpadContainer.addView(
                horizontalScrollRow,
                LinearLayout.LayoutParams(-1, dp(52))
        )

        root.addView(
                trackpadContainer,
                LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(8) }
        )

        keyboardPanel =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    setPadding(0, 0, 0, dp(8))
                }
        phoneKeyboardInput =
                GlassesTypingField(this).apply {
                    onDeleteWhenEmpty = { controllerServer.sendKey("backspace") }
                    hint = "Type for glasses"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#94a3b8"))
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(1), Color.parseColor("#334155"))
                                cornerRadius = dp(12).toFloat()
                            }
                    background = shape
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    setSingleLine(true)
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                            sendBufferedKeyboardText()
                            true
                        } else {
                            false
                        }
                    }
                }
        keyboardPanel.addView(
                phoneKeyboardInput,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        )

        fun keyboardKey(label: String, color: String) =
                createModernButton(label, color).apply {
                    textSize = 16f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    includeFontPadding = false
                    minHeight = 0
                    minWidth = 0
                    setPadding(0, 0, 0, 0)
                    gravity = Gravity.CENTER
                }
        fun keyParams(last: Boolean = false) =
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (!last) rightMargin = dp(8) }

        val keyRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    // Baseline alignment shifts the ⌫ glyph's button and clips the row.
                    isBaselineAligned = false
                }
        keyRow.addView(
                keyboardKey("Send", "#10b981").apply {
                    setOnClickListener { sendBufferedKeyboardText() }
                },
                keyParams()
        )
        keyRow.addView(
                createModernButton("⌫", "#f97316").apply {
                    textSize = 20f
                    contentDescription = "Backspace on glasses"
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    includeFontPadding = false
                    minHeight = 0
                    minWidth = 0
                    setPadding(0, 0, 0, 0)
                    gravity = Gravity.CENTER
                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                    val repeatRunnable = object : Runnable {
                        override fun run() {
                            controllerServer.sendKey("backspace")
                            handler.postDelayed(this, 100)
                        }
                    }
                    setOnTouchListener { v, event ->
                        when (event.action) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                controllerServer.sendKey("backspace")
                                handler.postDelayed(repeatRunnable, 400)
                                v.isPressed = true
                            }
                            android.view.MotionEvent.ACTION_MOVE -> {
                                val x = event.x
                                val y = event.y
                                val isOutside = x < 0 || x > v.width || y < 0 || y > v.height
                                if (isOutside && v.isPressed) {
                                    handler.removeCallbacks(repeatRunnable)
                                    v.isPressed = false
                                }
                            }
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                handler.removeCallbacks(repeatRunnable)
                                v.isPressed = false
                            }
                        }
                        true
                    }
                },
                keyParams()
        )
        keyRow.addView(
                keyboardKey("Enter", "#8b5cf6").apply {
                    setOnClickListener { controllerServer.sendKey("enter") }
                },
                keyParams()
        )
        keyRow.addView(
                keyboardKey("Done", "#ef4444").apply {
                    setOnClickListener {
                        controllerServer.sendKey("hideKeyboard")
                        setPhoneKeyboardVisible(false)
                    }
                },
                keyParams(last = true)
        )
        keyboardPanel.addView(keyRow, LinearLayout.LayoutParams(-1, -2))
        root.addView(keyboardPanel, LinearLayout.LayoutParams(-1, -2))



        actionRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
        val zoomOutButton = createModernButton("−", "#64748b").apply {
            setOnClickListener { controllerServer.sendKey("zoomOut") }
        }
        actionRow.addView(zoomOutButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(4) })
        val zoomInButton = createModernButton("+", "#64748b").apply {
            setOnClickListener { controllerServer.sendKey("zoomIn") }
        }
        actionRow.addView(zoomInButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(8) })
        toggleMaskButton =
                createModernButton("Toggle Screen", "#eab308").apply {
                    setOnClickListener { onToggleScreenPressed() }
                }
        actionRow.addView(toggleMaskButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        root.addView(aiSection, LinearLayout.LayoutParams(-1, -2))

        updateModeChrome()
        refreshTapLinkChrome()
        return root
    }

    private fun buildAiPanel(): View {
        val panel =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(1), Color.parseColor("#334155"))
                                cornerRadius = dp(16).toFloat()
                            }
                    background = shape
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                }

        val headerRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

        headerRow.addView(
                TextView(this).apply {
                    text = "TapLink X3 AI"
                    setTextColor(Color.parseColor("#f8fafc"))
                    textSize = 18f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                },
                LinearLayout.LayoutParams(0, -2, 1f)
        )

        panel.addView(headerRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        aiResponseText =
                TextView(this).apply {
                    text =
                            "Enter a prompt and tap Ask. The TapLink X3 AI window will automatically open on the glasses and answer there."
                    setTextColor(Color.parseColor("#94a3b8"))
                    textSize = 14f
                    maxLines = 7
                }
        panel.addView(
                aiResponseText,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        )

        val inputRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
        aiInput =
                createModernEditText("Ask TapLink X3 AI").apply {
                    setSingleLine(false)
                    minLines = 1
                    maxLines = 3
                }
        inputRow.addView(
                aiInput,
                LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) }
        )

        aiAskButton =
                createModernButton("Ask", "#8b5cf6").apply { setOnClickListener { askPhoneAi() } }
        inputRow.addView(
                aiAskButton,
                LinearLayout.LayoutParams(dp(80), dp(52)).apply { rightMargin = dp(8) }
        )

        val clearBtn =
                createModernButton("Clear", "#64748b").apply {
                    setOnClickListener {
                        aiInput.setText("")
                        aiResponseText.text = "Prompt cleared."
                    }
                }
        inputRow.addView(clearBtn, LinearLayout.LayoutParams(dp(80), dp(52)))
        panel.addView(inputRow, LinearLayout.LayoutParams(-1, -2))

        return panel
    }

    private fun buildMetaControls(): View {
        val panel =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    val shape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                setStroke(dp(2), Color.parseColor("#334155"))
                                cornerRadius = dp(24).toFloat()
                            }
                    background = shape
                    setPadding(dp(20), dp(20), dp(20), dp(20))
                }

        fun arrowButton(label: String, key: String, color: String = "#334155") =
                createModernButton(label, color).apply {
                    textSize = 28f
                    if (key == "Enter") {
                        setOnClickListener { controllerServer.sendKey(key) }
                    } else {
                        val handler = android.os.Handler(android.os.Looper.getMainLooper())
                        val repeatRunnable = object : Runnable {
                            override fun run() {
                                controllerServer.sendKey(key)
                                handler.postDelayed(this, 150)
                            }
                        }
                        setOnTouchListener { v, event ->
                            when (event.action) {
                                android.view.MotionEvent.ACTION_DOWN -> {
                                    controllerServer.sendKey(key)
                                    handler.postDelayed(repeatRunnable, 500)
                                    v.isPressed = true
                                }
                                android.view.MotionEvent.ACTION_MOVE -> {
                                    val x = event.x
                                    val y = event.y
                                    val isOutside = x < 0 || x > v.width || y < 0 || y > v.height
                                    if (isOutside && v.isPressed) {
                                        handler.removeCallbacks(repeatRunnable)
                                        v.isPressed = false
                                    }
                                }
                                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                    handler.removeCallbacks(repeatRunnable)
                                    v.isPressed = false
                                }
                            }
                            true
                        }
                    }
                }

        fun rowParams() = LinearLayout.LayoutParams(-1, 0, 1f)
        fun buttonParams() =
                LinearLayout.LayoutParams(0, -1, 1f).apply {
                    setMargins(dp(6), dp(6), dp(6), dp(6))
                }
        fun spacerParams() = LinearLayout.LayoutParams(0, 1, 1f)

        panel.addView(
                LinearLayout(this).apply {
                    gravity = Gravity.CENTER
                    addView(View(this@MainActivity), spacerParams())
                    addView(arrowButton("▲", "ArrowUp"), buttonParams())
                    addView(View(this@MainActivity), spacerParams())
                },
                rowParams()
        )
        panel.addView(
                LinearLayout(this).apply {
                    gravity = Gravity.CENTER
                    addView(arrowButton("◀", "ArrowLeft"), buttonParams())
                    addView(arrowButton("Enter", "Enter", "#3b82f6"), buttonParams())
                    addView(arrowButton("▶", "ArrowRight"), buttonParams())
                },
                rowParams()
        )
        panel.addView(
                LinearLayout(this).apply {
                    gravity = Gravity.CENTER
                    addView(View(this@MainActivity), spacerParams())
                    addView(arrowButton("▼", "ArrowDown"), buttonParams())
                    addView(View(this@MainActivity), spacerParams())
                },
                rowParams()
        )
        return panel
    }

    private fun startBluetoothController() {
        if (!hasBluetoothPermission()) {
            ensureBluetoothPermission()
            return
        }
        if (controllerServer.start()) {
            controllerServer.setMode(mode)
        }
        helperLink.start()
    }

    private fun saveAndSendGroqApiKey() {
        val key = apiKeyInput.text.toString().trim()
        if (key.isBlank()) {
            Toast.makeText(this, "Enter a Groq API key first", Toast.LENGTH_SHORT).show()
            return
        }

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_GROQ_API_KEY, key)
                .apply()
        controllerServer.sendGroqApiKey(key)
        Toast.makeText(
                        this,
                        if (controllerServer.isConnected()) "Groq API key sent to glasses"
                        else "Groq API key saved; start Bluetooth to send it",
                        Toast.LENGTH_SHORT
                )
                .show()
    }

    private fun askPhoneAi() {
        val key =
                apiKeyInput.text.toString().trim().ifBlank {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .getString(KEY_GROQ_API_KEY, "")
                            .orEmpty()
                            .trim()
                }
        val message = aiInput.text.toString().trim()
        if (key.isBlank()) {
            Toast.makeText(this, "Enter and save a Groq API key first", Toast.LENGTH_SHORT).show()
            return
        }
        if (message.isBlank()) {
            Toast.makeText(this, "Ask a question first", Toast.LENGTH_SHORT).show()
            return
        }

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_GROQ_API_KEY, key)
                .apply()
        controllerServer.sendGroqApiKey(key)

        // Send AI prompt directly to the glasses
        controllerServer.sendAiPrompt(message)

        aiInput.setText("")
        aiResponseText.text = "Prompt sent to glasses: \"$message\""
    }

    private fun sendSavedGroqApiKeyIfPresent() {
        val key =
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(KEY_GROQ_API_KEY, null)
                        ?.trim()
        if (!key.isNullOrBlank()) {
            controllerServer.sendGroqApiKey(key)
        }
    }

    private fun handleTrackpadTouch(view: View, event: MotionEvent): Boolean {
        val isAirMouse = mode == TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE
        val isMeta = mode == TapLinkBluetoothControllerServer.ControllerMode.META

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (x, y) = trackpadCentroid(event)
                tapTracker.onDown(x, y)
                if (isMeta) {
                    metaGestureStartX = x
                    metaGestureStartY = y
                    lastPadX = x
                    lastPadY = y
                    maxPointerCountInGesture = event.pointerCount
                    return true
                }
                lastPadX = x
                lastPadY = y
                maxPointerCountInGesture = event.pointerCount

                resetTrackpadAccumulator(x, y, event.pointerCount)
                if (!isAirMouse) {
                    controllerServer.sendTrackpadGesture(
                            TapLinkBluetoothControllerServer.TrackpadAction.DOWN,
                            event.pointerCount
                    )
                }

                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (isMeta) {
                    maxPointerCountInGesture = maxOf(maxPointerCountInGesture, event.pointerCount)
                    return true
                }
                flushPendingTrackpadDelta((event.pointerCount - 1).coerceAtLeast(1))
                val (x, y) = trackpadCentroid(event)
                resetTrackpadAccumulator(x, y, event.pointerCount)
                if (!isAirMouse) {
                    controllerServer.sendTrackpadGesture(
                            TapLinkBluetoothControllerServer.TrackpadAction.POINTER,
                            event.pointerCount
                    )
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val (x, y) = trackpadCentroid(event)
                if (isMeta) {
                    tapTracker.onMove(x, y, event.pointerCount)
                    lastPadX = x
                    lastPadY = y
                    maxPointerCountInGesture = maxOf(maxPointerCountInGesture, event.pointerCount)
                    return true
                }
                processTrackpadSample(x, y, event.pointerCount, isAirMouse)

                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (isMeta) {
                    maxPointerCountInGesture = maxOf(maxPointerCountInGesture, event.pointerCount)
                    return true
                }
                flushPendingTrackpadDelta(event.pointerCount)
                val remainingPointerCount = (event.pointerCount - 1).coerceAtLeast(1)
                val (x, y) = trackpadCentroid(event, excludeActionPointer = true)
                resetTrackpadAccumulator(x, y, remainingPointerCount)
                if (!isAirMouse) {
                    controllerServer.sendTrackpadGesture(
                            TapLinkBluetoothControllerServer.TrackpadAction.POINTER,
                            remainingPointerCount
                    )
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val (x, y) = trackpadCentroid(event)
                if (isMeta) {
                    sendMetaGestureKey(x, y)
                    return true
                }
                processTrackpadSample(x, y, event.pointerCount, isAirMouse)

                if (!isAirMouse) {
                    flushPendingTrackpadDelta(event.pointerCount)
                    controllerServer.sendTrackpadGesture(
                            TapLinkBluetoothControllerServer.TrackpadAction.UP,
                            event.pointerCount
                    )
                } else {
                    pendingTrackpadDx = 0f
                    pendingTrackpadDy = 0f
                    hasPendingTrackpadDelta = false
                }

                if (maxPointerCountInGesture == 1 && tapTracker.isTap) {
                    controllerServer.sendTap()
                }

                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isMeta) return true
                flushPendingTrackpadDelta(event.pointerCount)
                if (!isAirMouse) {
                    controllerServer.sendTrackpadGesture(
                            TapLinkBluetoothControllerServer.TrackpadAction.CANCEL,
                            event.pointerCount
                    )
                }
                return true
            }
        }

        return false
    }

    private fun sendMetaGestureKey(x: Float, y: Float) {
        if (maxPointerCountInGesture > 1) return
        val dx = x - metaGestureStartX
        val dy = y - metaGestureStartY
        tapTracker.onMove(x, y)
        val key =
                if (tapTracker.isTap) {
                    "Enter"
                } else if (abs(dx) > abs(dy)) {
                    if (dx < 0f) "ArrowLeft" else "ArrowRight"
                } else {
                    if (dy < 0f) "ArrowUp" else "ArrowDown"
                }
        controllerServer.sendKey(key)
    }

    private fun resetTrackpadAccumulator(x: Float, y: Float, pointerCount: Int) {
        lastPadX = x
        lastPadY = y
        pendingTrackpadDx = 0f
        pendingTrackpadDy = 0f
        hasPendingTrackpadDelta = false
        maxPointerCountInGesture = maxOf(maxPointerCountInGesture, pointerCount)
    }

    private fun processTrackpadSample(
            x: Float,
            y: Float,
            pointerCount: Int,
            isAirMouse: Boolean
    ) {
        val dx = x - lastPadX
        val dy = y - lastPadY

        tapTracker.onMove(x, y, pointerCount)
        lastPadX = x
        lastPadY = y
        maxPointerCountInGesture = maxOf(maxPointerCountInGesture, pointerCount)

        if (isAirMouse) return

        if (pointerCount >= 2) {
            flushPendingTrackpadDelta(pointerCount)
            if (abs(dy) >= TRACKPAD_MIN_DELTA || abs(dx) >= TRACKPAD_MIN_DELTA) {
                controllerServer.sendScroll(-dx * trackpadSensitivity, -dy * trackpadSensitivity)
            }
            return
        }

        // Hold the cursor still until this is clearly a drag, so a tap clicks where it was aimed.
        if (!tapTracker.isDragging) return

        pendingTrackpadDx += dx * trackpadSensitivity
        pendingTrackpadDy += dy * trackpadSensitivity
        hasPendingTrackpadDelta = true
        startFrameCallbackIfNeeded()
    }

    private fun trackpadCentroid(
            event: MotionEvent,
            historyIndex: Int? = null,
            excludeActionPointer: Boolean = false
    ): Pair<Float, Float> {
        val ignoredIndex = if (excludeActionPointer) event.actionIndex else -1
        var x = 0f
        var y = 0f
        var count = 0

        for (pointerIndex in 0 until event.pointerCount) {
            if (pointerIndex == ignoredIndex) continue
            x +=
                    if (historyIndex == null) {
                        event.getX(pointerIndex)
                    } else {
                        event.getHistoricalX(pointerIndex, historyIndex)
                    }
            y +=
                    if (historyIndex == null) {
                        event.getY(pointerIndex)
                    } else {
                        event.getHistoricalY(pointerIndex, historyIndex)
                    }
            count++
        }

        return if (count > 0) x / count to y / count else event.x to event.y
    }

    private fun flushPendingTrackpadDelta(pointerCount: Int = 1) {
        if (!hasPendingTrackpadDelta) return

        val dx = pendingTrackpadDx
        val dy = pendingTrackpadDy
        pendingTrackpadDx = 0f
        pendingTrackpadDy = 0f
        hasPendingTrackpadDelta = false

        if (abs(dx) >= TRACKPAD_MIN_DELTA || abs(dy) >= TRACKPAD_MIN_DELTA) {
            controllerServer.sendTrackpadDelta(
                    dx,
                    dy,
                    pointerCount,
                    TapLinkBluetoothControllerServer.TrackpadAction.MOVE
            )
        }
    }

    private fun updateModeChrome() {
        val isAirMouse = mode == TapLinkBluetoothControllerServer.ControllerMode.AIR_MOUSE
        val isMeta = mode == TapLinkBluetoothControllerServer.ControllerMode.META
        trackpad.visibility = if (isMeta) View.GONE else View.VISIBLE
        metaControls.visibility = if (isMeta) View.VISIBLE else View.GONE
        scrollBar.visibility = if (isMeta) View.GONE else View.VISIBLE
        val typing = keyboardPanel.visibility == View.VISIBLE
        horizontalScrollRow.visibility = if (isMeta) View.GONE else View.VISIBLE
        // While typing, the trackpad, scroll strips and zoom row keep the room above the phone
        // keyboard; the mode switch and AI section step aside.
        modeRow.visibility = if (typing) View.GONE else View.VISIBLE
        actionRow.visibility = View.VISIBLE
        aiSection.visibility = if (typing) View.GONE else View.VISIBLE
        trackpad.alpha = if (isAirMouse) 0.45f else 1f
        recenterButton.visibility = if (isAirMouse) View.VISIBLE else View.GONE
        (trackpad as? ViewGroup)?.findViewById<TextView>(android.R.id.text1)?.text = "Trackpad Area"
    }

    /**
     * Wakes the glasses if their display is off (opening TapLink too if it is closed). Otherwise it
     * blanks or restores TapLink's screen, or, with TapLink closed (the RayNeo launcher
     * force-stops it), asks the helper on the glasses to open TapLink.
     */
    private fun onToggleScreenPressed() {
        val wifiAddress = controllerServer.lastGlassesAddress()
        val tapLinkRunning =
                controllerServer.isConnected() || controllerServer.isTapLinkAnsweringOverWifi()
        when {
            helperLink.glassesDisplayOn == false -> {
                // Waking must not also blank the screen, or the glasses wake to black.
                if (tapLinkRunning) helperLink.wakeGlasses(wifiAddress)
                else helperLink.openTapLink(wifiAddress) // the helper wakes the display first
                Toast.makeText(this, "Waking the glasses", Toast.LENGTH_SHORT).show()
            }
            tapLinkRunning -> controllerServer.sendKey("toggleMask")
            else -> {
                helperLink.openTapLink(wifiAddress)
                Toast.makeText(this, "Opening TapLink on the glasses", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshTapLinkChrome() {
        if (!::toggleMaskButton.isInitialized) return
        toggleMaskButton.text =
                when {
                    helperLink.glassesDisplayOn == false -> "Wake glasses"
                    tapLinkConnected -> "Toggle Screen"
                    else -> "Open TapLink"
                }
        statusText.text =
                when {
                    tapLinkConnected -> serverStatus
                    helperLink.isConnected() ->
                            "TapLink is closed on the glasses. Tap ${toggleMaskButton.text}."
                    else -> serverStatus
                }
    }

    private fun sendBufferedKeyboardText() {
        val text = phoneKeyboardInput.text?.toString().orEmpty()
        if (text.isEmpty()) {
            // Nothing typed: Send confirms instead (for example saving a bookmark or submitting a
            // search), which is what pressing it with an empty box means.
            controllerServer.sendKey("enter")
            return
        }

        sendKeyboardText(text)
        phoneKeyboardInput.text?.clear()
    }

    private fun sendKeyboardText(text: String) {
        text.forEach { char -> controllerServer.sendKey(if (char == '\n') "enter" else char.toString()) }
    }

    private fun setPhoneKeyboardVisible(visible: Boolean) {
        keyboardPanel.visibility = if (visible) View.VISIBLE else View.GONE
        updateModeChrome()
        if (visible) {
            phoneKeyboardInput.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(phoneKeyboardInput, InputMethodManager.SHOW_IMPLICIT)
        } else {
            phoneKeyboardInput.clearFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(phoneKeyboardInput.windowToken, 0)
        }
    }

    private fun showSettingsDialog() {
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        val dialogView =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#1e293b"))
                    setPadding(dp(24), dp(24), dp(24), dp(24))
                    val bgShape =
                            android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.parseColor("#1e293b"))
                                cornerRadius = dp(16).toFloat()
                                setStroke(dp(2), Color.parseColor("#334155"))
                            }
                    background = bgShape
                    layoutParams =
                            ViewGroup.LayoutParams(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT)
                }

        val titleView =
                TextView(this).apply {
                    text = "Cursor Sensitivity"
                    setTextColor(Color.parseColor("#f8fafc"))
                    textSize = 20f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                }
        dialogView.addView(
                titleView,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) }
        )

        // Trackpad Sensitivity Section
        val trackpadLabel =
                TextView(this).apply {
                    text = String.format("Trackpad Sensitivity: %.2fx", trackpadSensitivity)
                    setTextColor(Color.parseColor("#cbd5e1"))
                    textSize = 15f
                }
        dialogView.addView(
                trackpadLabel,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        )

        val trackpadSeekBar =
                android.widget.SeekBar(this).apply {
                    max = 45 // 0.5 to 5.0 with step 0.1 (0 to 45 progress)
                    progress = ((trackpadSensitivity - 0.5f) * 10f).toInt().coerceIn(0, 45)
                    setOnSeekBarChangeListener(
                            object : android.widget.SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(
                                        seekBar: android.widget.SeekBar?,
                                        progress: Int,
                                        fromUser: Boolean
                                ) {
                                    val newVal = 0.5f + (progress / 10f)
                                    trackpadSensitivity = newVal
                                    trackpadLabel.text =
                                            String.format("Trackpad Sensitivity: %.2fx", newVal)
                                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                            .edit()
                                            .putFloat(KEY_TRACKPAD_SENSITIVITY, newVal)
                                            .apply()
                                }
                                override fun onStartTrackingTouch(
                                        seekBar: android.widget.SeekBar?
                                ) {}
                                override fun onStopTrackingTouch(
                                        seekBar: android.widget.SeekBar?
                                ) {}
                            }
                    )
                }
        dialogView.addView(
                trackpadSeekBar,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) }
        )

        // Air Mouse Sensitivity Section
        val airMouseLabel =
                TextView(this).apply {
                    text = String.format("Air Mouse Sensitivity: %.2fx", airMouseSensitivity)
                    setTextColor(Color.parseColor("#cbd5e1"))
                    textSize = 15f
                }
        dialogView.addView(
                airMouseLabel,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        )

        val airMouseSeekBar =
                android.widget.SeekBar(this).apply {
                    max = 28 // 0.2 to 3.0 with step 0.1 (0 to 28 progress)
                    progress = ((airMouseSensitivity - 0.2f) * 10f).toInt().coerceIn(0, 28)
                    setOnSeekBarChangeListener(
                            object : android.widget.SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(
                                        seekBar: android.widget.SeekBar?,
                                        progress: Int,
                                        fromUser: Boolean
                                ) {
                                    val newVal = 0.2f + (progress / 10f)
                                    airMouseSensitivity = newVal
                                    airMouseLabel.text =
                                            String.format("Air Mouse Sensitivity: %.2fx", newVal)
                                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                            .edit()
                                            .putFloat(KEY_AIR_MOUSE_SENSITIVITY, newVal)
                                            .apply()
                                }
                                override fun onStartTrackingTouch(
                                        seekBar: android.widget.SeekBar?
                                ) {}
                                override fun onStopTrackingTouch(
                                        seekBar: android.widget.SeekBar?
                                ) {}
                            }
                    )
                }
        dialogView.addView(
                airMouseSeekBar,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) }
        )

        // Close button
        val closeBtn =
                createModernButton("Close", "#3b82f6").apply {
                    setOnClickListener { dialog.dismiss() }
                }
        dialogView.addView(closeBtn, LinearLayout.LayoutParams(-1, dp(44)))

        dialog.setContentView(dialogView)
        dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        dialog.show()
    }

    private fun ensureBluetoothPermission() {
        if (hasBluetoothPermission()) return
        val permission =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        Manifest.permission.BLUETOOTH_CONNECT
                else Manifest.permission.BLUETOOTH
        ActivityCompat.requestPermissions(this, arrayOf(permission), REQUEST_BLUETOOTH_PERMISSION)
    }

    private fun hasBluetoothPermission(): Boolean {
        val permission =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        Manifest.permission.BLUETOOTH_CONNECT
                else Manifest.permission.BLUETOOTH
        return ContextCompat.checkSelfPermission(this, permission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun angleDelta(value: Float, baseline: Float): Float {
        var delta = value - baseline
        while (delta > PI) delta -= (2 * PI).toFloat()
        while (delta < -PI) delta += (2 * PI).toFloat()
        return delta
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_BLUETOOTH_PERMISSION = 2001
        private const val INITIAL_STATUS = "Start Bluetooth, then open TapLink X3 on the paired glasses."
        private const val PREFS_NAME = "TapLinkControllerPrefs"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_TRACKPAD_SENSITIVITY = "trackpad_sensitivity"
        private const val KEY_AIR_MOUSE_SENSITIVITY = "air_mouse_sensitivity"
        private const val DEFAULT_TRACKPAD_SENSITIVITY = 2.25f
        private const val PREVIOUS_DEFAULT_TRACKPAD_SENSITIVITY = 1.5f
        private const val LEGACY_TRACKPAD_SENSITIVITY = 2.5f
        private const val DEFAULT_AIR_MOUSE_SENSITIVITY = 1.5f
        private const val MIN_TAP_SLOP_PX = 24f
        private const val TRACKPAD_MIN_DELTA = 0.05f
        private const val AIR_MOUSE_YAW_RANGE = PI.toFloat() / 3f
        private const val AIR_MOUSE_PITCH_RANGE = PI.toFloat() / 4f
    }
}
