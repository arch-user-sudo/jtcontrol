package dev.jt.control

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Remote control for jtlabwc: while connected the whole screen is a
 * touchpad over the gradient with a keyboard icon; while disconnected a
 * minimal connect list is shown.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var gradient: GradientView
    private lateinit var touchpad: TouchpadView
    private lateinit var statusText: TextView
    private lateinit var keyboardButton: ImageButton
    private lateinit var textInput: EditText
    private lateinit var connectPanel: View
    private lateinit var peerList: LinearLayout
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectButton: Button
    private lateinit var rescanButton: Button

    private var client: ControlClient? = null
    private var generation = 0
    private var scanning = false
    private var autoReconnect = false
    private var baseAccent = GradientView.DEFAULT_ACCENT
    private var currentAccent = GradientView.DEFAULT_ACCENT
    private var rainbow = false
    private var imeVisible = false
    private var sentText = ""
    private var suppressText = false
    private var lastPeers: List<Peer> = emptyList()
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastRetry = 0L
    private var acceleration = true

    private var pendingDx = 0f
    private var pendingDy = 0f
    private var pendingScrollDx = 0f
    private var pendingScrollDy = 0f
    private var flushPosted = false
    private var lastFlush = 0L
    private var accel = 1f
    private var smoothing = true
    private var lastMoveAt = 0L
    private val filterX = OneEuroFilter()
    private val filterY = OneEuroFilter()

    private val handler = Handler(Looper.getMainLooper())

    private val flushMotion = Runnable {
        flushPosted = false
        val now = SystemClock.uptimeMillis()
        val elapsed = (now - lastFlush).coerceAtLeast(1L)
        lastFlush = now
        if (pendingDx != 0f || pendingDy != 0f) {
            // Touchpad-style acceleration: slow moves stay precise, fast
            // flicks cover ground. The factor is smoothed to avoid jitter.
            if (acceleration) {
                val speed = sqrt(pendingDx * pendingDx + pendingDy * pendingDy) /
                    elapsed
                val target = 1f + (speed * 0.2f).coerceAtMost(1.2f)
                accel += (target - accel) * 0.35f
            } else {
                accel = 1f
            }
            client?.sendMotion(pendingDx * accel, pendingDy * accel, scroll = false)
            pendingDx = 0f
            pendingDy = 0f
        }
        if (pendingScrollDx != 0f || pendingScrollDy != 0f) {
            client?.sendMotion(pendingScrollDx, pendingScrollDy, scroll = true)
            pendingScrollDx = 0f
            pendingScrollDy = 0f
        }
    }

    private val hideStatus = Runnable {
        statusText.visibility = View.INVISIBLE
    }

    private val rainbowTick = object : Runnable {
        override fun run() {
            if (!rainbow) {
                return
            }
            val hsv = FloatArray(3)
            Color.colorToHSV(baseAccent, hsv)
            val hue = (SystemClock.uptimeMillis() % RAINBOW_PERIOD_MS) /
                RAINBOW_PERIOD_MS.toFloat() * 360f
            applyAccent(
                Color.HSVToColor(
                    floatArrayOf(
                        hue,
                        hsv[1].coerceAtLeast(0.55f),
                        hsv[2].coerceAtLeast(0.75f),
                    ),
                ),
            )
            handler.postDelayed(this, RAINBOW_TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("jtcontrol", MODE_PRIVATE)

        gradient = findViewById(R.id.gradient)
        touchpad = findViewById(R.id.touchpad)
        statusText = findViewById(R.id.statusText)
        keyboardButton = findViewById(R.id.keyboardButton)
        textInput = findViewById(R.id.textInput)
        connectPanel = findViewById(R.id.connectPanel)
        peerList = findViewById(R.id.peerList)
        hostInput = findViewById(R.id.hostInput)
        portInput = findViewById(R.id.portInput)
        connectButton = findViewById(R.id.connectButton)
        rescanButton = findViewById(R.id.rescanButton)

        hostInput.setText(prefs.getString("host", ""))
        portInput.setText(prefs.getInt("port", Discovery.DEFAULT_PORT).toString())
        textInput.isFocusableInTouchMode = false
        touchpad.sensitivity = prefs.getFloat("sensitivity", 1.0f)
        touchpad.scrollScale = prefs.getFloat("scrollSpeed", 0.25f)
        acceleration = prefs.getBoolean("acceleration", true)
        smoothing = prefs.getBoolean("smoothing", true)

        wire()
        watchIme()
        applyAccent(baseAccent)
        // Fill the whole panel, notch/cutout included.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
            }
        }
        goFullscreen()
        showConnectPanel()
        scan(autoConnect = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            goFullscreen()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        generation++
        client?.close()
        client = null
        setLinkActive(false)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (client == null) {
            retryConnection()
        }
    }

    /** Volume buttons drive the PC's volume while connected. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (client != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    send("key tap XF86AudioRaiseVolume")
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    send("key tap XF86AudioLowerVolume")
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_MUTE -> {
                    send("key tap XF86AudioMute")
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (imeVisible) {
            toggleKeyboard()
        } else {
            super.onBackPressed()
        }
    }

    private fun goFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    /** Keep the screen and the Wi-Fi radio awake while the link is in use. */
    private fun setLinkActive(active: Boolean) {
        if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (wifiLock == null) {
                runCatching {
                    val wifi = applicationContext
                        .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wifi?.createWifiLock(mode, "jtcontrol")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            runCatching { wifiLock?.release() }
            wifiLock = null
        }
    }

    private fun wire() {
        touchpad.listener = object : TouchpadView.Listener {
            override fun onMove(dx: Float, dy: Float) {
                if (client == null) {
                    nudgeReconnect()
                    return
                }
                var moveX = dx
                var moveY = dy
                if (smoothing) {
                    val now = SystemClock.uptimeMillis()
                    val gap = now - lastMoveAt
                    lastMoveAt = now
                    if (gap > 100) {
                        // New gesture (or a stall): start the filters fresh.
                        filterX.reset()
                        filterY.reset()
                    }
                    val dt = (if (gap in 1L..100L) gap else 8L) / 1000f
                    moveX = filterX.filter(dx, dt)
                    moveY = filterY.filter(dy, dt)
                }
                pendingDx += moveX
                pendingDy += moveY
                scheduleFlush()
            }

            override fun onButton(button: String, down: Boolean) {
                if (client == null) {
                    nudgeReconnect()
                    return
                }
                flushMotionNow()
                send("pointer button $button ${if (down) "down" else "up"}")
            }

            override fun onScroll(dx: Float, dy: Float) {
                if (client == null) {
                    nudgeReconnect()
                    return
                }
                // Inverted: wheel direction follows the fingers instead of
                // the content. Covers both two-finger and edge scrolling.
                pendingScrollDx -= dx
                pendingScrollDy -= dy
                scheduleFlush()
            }

            override fun onScrollEnd() {
                // Flush the last deltas before closing the axis sequence,
                // or the tail of the scroll would arrive after the stop.
                flushMotionNow()
                send("pointer scroll stop")
            }

            override fun onMenu() {
                openMenu()
            }
        }

        touchpad.setOnClickListener {
            if (client == null) {
                retryConnection()
            }
        }

        keyboardButton.setOnClickListener { toggleKeyboard() }
        keyboardButton.setOnLongClickListener {
            // Open the Slab Hub on the PC: the daemon forwards "hub" to
            // jtlabwc's control socket, which launches jthub.
            send("hub")
            true
        }

        connectButton.setOnClickListener { manualConnect() }
        rescanButton.setOnClickListener { scan(autoConnect = false) }

        textInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressText) {
                    return
                }
                val newText = s?.toString() ?: ""
                val old = sentText
                var prefix = 0
                while (prefix < old.length && prefix < newText.length &&
                    old[prefix] == newText[prefix]
                ) {
                    prefix++
                }
                repeat(old.length - prefix) { tapKey("BackSpace") }
                sendText(newText.substring(prefix))
                sentText = newText
                if (sentText.length > MAX_SENT_TEXT) {
                    suppressText = true
                    textInput.setText("")
                    suppressText = false
                    sentText = ""
                }
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })
        textInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                tapKey("Return")
                true
            } else {
                false
            }
        }
    }

    /* ---------------- connect screen ---------------- */

    private fun showConnectPanel() {
        connectPanel.visibility = View.VISIBLE
        keyboardButton.visibility = View.INVISIBLE
        touchpad.clickZonesEnabled = false
        renderPeers(lastPeers)
    }

    private fun hideConnectPanel() {
        connectPanel.visibility = View.GONE
        keyboardButton.visibility = View.VISIBLE
        touchpad.clickZonesEnabled = true
    }

    private fun renderPeers(peers: List<Peer>) {
        peerList.removeAllViews()
        if (peers.isEmpty()) {
            val empty = TextView(this)
            empty.text = "no PC found · rescan or enter an address"
            empty.setTextColor(DIM)
            empty.textSize = 12f
            empty.setPadding(dp(4), dp(8), dp(4), dp(8))
            peerList.addView(empty)
            return
        }
        for (peer in peers) {
            val row = TextView(this)
            row.text = "${peer.name}   ${peer.host}"
            row.textSize = 15f
            row.setTextColor(Color.WHITE)
            row.setPadding(dp(8), dp(10), dp(8), dp(10))
            row.setOnClickListener { connect(peer.host, peer.port) }
            peerList.addView(row)
        }
    }

    private fun manualConnect() {
        val host = hostInput.text.toString().trim()
        if (host.isEmpty()) {
            hostInput.error = "enter the PC address"
            return
        }
        val port = portInput.text.toString().toIntOrNull() ?: Discovery.DEFAULT_PORT
        connect(host, port)
    }

    private fun scan(autoConnect: Boolean) {
        if (scanning) {
            return
        }
        scanning = true
        showStatus("scanning…")
        Thread {
            val peers = runCatching {
                val wifi =
                    applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lock = wifi?.createMulticastLock("jtcontrol")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                try {
                    Discovery.scan()
                } finally {
                    lock?.release()
                }
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed) {
                    return@runOnUiThread
                }
                scanning = false
                lastPeers = peers
                renderPeers(peers)
                if (!peers.isEmpty()) {
                    val lastId = prefs.getString("peerId", "")
                    val target = peers.firstOrNull { it.id == lastId }
                    if (autoConnect && target != null) {
                        connect(target.host, target.port)
                        return@runOnUiThread
                    }
                }
                if (client == null) {
                    showStatus(
                        if (peers.isEmpty()) "no PC found" else "pick a PC",
                    )
                }
            }
        }.start()
    }

    private fun connect(host: String, port: Int) {
        disconnect()
        val gen = ++generation
        showStatus("connecting…")
        val callback = object : ControlClient.Callback {
            override fun onGreeting(
                id: String,
                name: String,
                accent: Int?,
                authRequired: Boolean,
                systemRainbow: Boolean,
            ) {
                runOnUiThread {
                    if (gen != generation) {
                        return@runOnUiThread
                    }
                    prefs.edit()
                        .putString("host", host)
                        .putInt("port", port)
                        .putString("peerId", id)
                        .apply()
                    setLinkActive(true)
                    hideConnectPanel()
                    autoReconnect = true
                    accent?.let { setBaseAccent(it) }
                    setRainbow(systemRainbow)
                    showStatus("connected · $name", autoHide = true)
                }
            }

            override fun onLine(line: String) {
                runOnUiThread {
                    if (gen != generation) {
                        return@runOnUiThread
                    }
                    when {
                        line.startsWith("ACCENT ") -> {
                            val hex = line.substring(7).trim()
                            runCatching { Color.parseColor(hex) }
                                .getOrNull()
                                ?.let { setBaseAccent(it) }
                        }
                        line.startsWith("RAINBOW ") ->
                            setRainbow(line.endsWith(" on"))
                        line.startsWith("ERR") -> showStatus(line)
                    }
                }
            }

            override fun onDisconnected(reason: String) {
                runOnUiThread {
                    if (gen != generation) {
                        return@runOnUiThread
                    }
                    client = null
                    setLinkActive(false)
                    setRainbow(false)
                    showConnectPanel()
                    showStatus(
                        if (reason == "connection closed") "disconnected" else "error: $reason",
                    )
                    if (autoReconnect) {
                        handler.postDelayed(reconnectTick, RECONNECT_MS)
                    }
                }
            }
        }
        val connection = ControlClient(host, port, prefs.getString("token", "") ?: "", callback)
        client = connection
        connection.start()
    }

    private fun disconnect() {
        autoReconnect = false
        handler.removeCallbacks(reconnectTick)
        generation++
        client?.close()
        client = null
        setLinkActive(false)
        setRainbow(false)
    }

    /** After a drop (or a touch while disconnected) come back on our own. */
    private val reconnectTick = object : Runnable {
        override fun run() {
            if (client != null || !autoReconnect) {
                return
            }
            val host = prefs.getString("host", null)
            if (!host.isNullOrEmpty()) {
                connect(host, prefs.getInt("port", Discovery.DEFAULT_PORT))
                // connect() resets it; keep retrying until a greeting arrives.
                autoReconnect = true
            } else {
                scan(autoConnect = true)
            }
        }
    }

    private fun retryConnection() {
        if (client != null) {
            return
        }
        autoReconnect = true
        handler.removeCallbacks(reconnectTick)
        reconnectTick.run()
    }

    /** Touches while disconnected reconnect immediately (throttled). */
    private fun nudgeReconnect() {
        if (client != null) {
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastRetry < 1000L) {
            return
        }
        lastRetry = now
        retryConnection()
    }

    /* ---------------- hidden menu ---------------- */

    private fun openMenu() {
        val labels = ArrayList<String>()
        for (peer in lastPeers) {
            labels.add("${peer.name}  (${peer.host})")
        }
        labels.add("Sensitivity…")
        labels.add("Scroll speed…")
        labels.add("Acceleration: ${if (acceleration) "on" else "off"}")
        labels.add("Smoothing: ${if (smoothing) "on" else "off"}")
        labels.add("Set token…")
        AlertDialog.Builder(this)
            .setTitle("JT Control")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < lastPeers.size -> {
                        val peer = lastPeers[which]
                        connect(peer.host, peer.port)
                        return@setItems
                    }
                    which == lastPeers.size -> promptNumber(
                        "Sensitivity",
                        "sensitivity",
                        1.0f,
                    ) { touchpad.sensitivity = it }
                    which == lastPeers.size + 1 -> promptNumber(
                        "Scroll speed",
                        "scrollSpeed",
                        0.25f,
                    ) { touchpad.scrollScale = it }
                    which == lastPeers.size + 2 -> {
                        acceleration = !acceleration
                        prefs.edit().putBoolean("acceleration", acceleration).apply()
                        reopenMenu()
                    }
                    which == lastPeers.size + 3 -> {
                        smoothing = !smoothing
                        prefs.edit().putBoolean("smoothing", smoothing).apply()
                        if (!smoothing) {
                            filterX.reset()
                            filterY.reset()
                        }
                        reopenMenu()
                    }
                    else -> promptToken()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Show the menu again after a change so the settings stay on screen. */
    private fun reopenMenu() {
        handler.post { openMenu() }
    }

    private fun promptNumber(title: String, key: String, fallback: Float, apply: (Float) -> Unit) {
        val input = EditText(this)
        input.inputType =
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        input.setText(prefs.getFloat(key, fallback).toString())
        var changed = false
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = input.text.toString().toFloatOrNull() ?: return@setPositiveButton
                prefs.edit().putFloat(key, value).apply()
                apply(value)
                changed = true
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (changed) reopenMenu() }
            .show()
    }

    private fun promptToken() {
        val input = EditText(this)
        input.setText(prefs.getString("token", ""))
        input.hint = "daemon token (empty: none)"
        var changed = false
        AlertDialog.Builder(this)
            .setTitle("Token")
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.edit().putString("token", input.text.toString()).apply()
                changed = true
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (changed) reopenMenu() }
            .show()
    }

    /* ---------------- keyboard ---------------- */

    /** Follow the real IME visibility: the keyboard can also be dismissed by
     * a back gesture or the IME itself, not just by our button. */
    private fun watchIme() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            val shown = insets.isVisible(WindowInsets.Type.ime())
            if (shown != imeVisible) {
                imeVisible = shown
                if (!shown) {
                    textInput.isFocusableInTouchMode = false
                }
                updateKeyboardTint()
            }
            view.onApplyWindowInsets(insets)
        }
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (imeVisible) {
            imm.hideSoftInputFromWindow(textInput.windowToken, 0)
            textInput.clearFocus()
            textInput.isFocusableInTouchMode = false
            imeVisible = false
        } else {
            textInput.isFocusableInTouchMode = true
            textInput.requestFocus()
            imm.showSoftInput(textInput, InputMethodManager.SHOW_IMPLICIT)
            imeVisible = true
        }
        updateKeyboardTint()
    }

    private fun updateKeyboardTint() {
        val color = if (imeVisible) currentAccent else DIM
        keyboardButton.imageTintList = ColorStateList.valueOf(color)
    }

    /* ---------------- text ---------------- */

    private fun sendText(text: String) {
        if (text.isEmpty()) {
            return
        }
        val part = StringBuilder()
        fun flush() {
            if (part.isNotEmpty()) {
                send("text $part")
                part.setLength(0)
            }
        }
        for (ch in text) {
            when (ch) {
                '\n', '\r' -> {
                    flush()
                    tapKey("Return")
                }
                // The line protocol trims trailing whitespace, so a lone
                // space or tab sent as text would vanish; type it as a key.
                ' ' -> {
                    flush()
                    tapKey("space")
                }
                '\t' -> {
                    flush()
                    tapKey("Tab")
                }
                else -> part.append(ch)
            }
        }
        flush()
    }

    private fun tapKey(name: String) {
        send("key $name tap")
    }

    /* ---------------- outgoing ---------------- */

    private fun scheduleFlush() {
        if (!flushPosted) {
            flushPosted = true
            // Runs right after the current batch of touch events: one send
            // per frame instead of a fixed delay that can quantize to 30 Hz.
            // Front of the queue: pointer motion is the most latency
            // sensitive thing this app does.
            handler.postAtFrontOfQueue(flushMotion)
        }
    }

    private fun flushMotionNow() {
        if (flushPosted) {
            handler.removeCallbacks(flushMotion)
            flushMotion.run()
        }
    }

    private fun send(line: String) {
        client?.send(line)
    }

    /* ---------------- status / accent ---------------- */

    private fun showStatus(text: String, autoHide: Boolean = false) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
        handler.removeCallbacks(hideStatus)
        if (autoHide) {
            handler.postDelayed(hideStatus, 2500)
        }
    }

    private fun setBaseAccent(color: Int) {
        baseAccent = color
        if (!rainbow) {
            applyAccent(color)
        }
    }

    private fun setRainbow(enabled: Boolean) {
        if (rainbow == enabled) {
            return
        }
        rainbow = enabled
        handler.removeCallbacks(rainbowTick)
        if (enabled) {
            handler.post(rainbowTick)
        } else {
            applyAccent(baseAccent)
        }
    }

    private fun applyAccent(color: Int) {
        currentAccent = color
        gradient.accentColor = color
        updateKeyboardTint()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val RAINBOW_PERIOD_MS = 8000L
        private const val RAINBOW_TICK_MS = 250L
        private const val MAX_SENT_TEXT = 400
        private const val RECONNECT_MS = 1500L
        private val DIM: Int = Color.parseColor("#8C8C8C")
    }
}

/**
 * Speed-adaptive low-pass filter: smooths slow, precise motion while fast
 * flicks pass almost unfiltered, so smoothing costs little perceived lag.
 */
private class OneEuroFilter(
    private val minCutoff: Float = 1.0f,
    private val beta: Float = 0.05f,
    private val derivativeCutoff: Float = 1.0f,
) {
    private var value = 0f
    private var derivative = 0f
    private var started = false

    fun reset() {
        started = false
        derivative = 0f
    }

    fun filter(input: Float, dt: Float): Float {
        if (!started) {
            started = true
            value = input
            return input
        }
        val rate = (input - value) / dt
        derivative = lowpass(rate, derivative, derivativeCutoff, dt)
        val cutoff = minCutoff + beta * abs(derivative)
        value = lowpass(input, value, cutoff, dt)
        return value
    }

    private fun lowpass(input: Float, previous: Float, cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        val alpha = 1f / (1f + tau / dt)
        return alpha * input + (1f - alpha) * previous
    }
}
