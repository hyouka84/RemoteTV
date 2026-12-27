package com.remotetv

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.*
import android.text.InputType
import android.view.*
import android.widget.*
import java.net.Inet4Address
import java.util.LinkedList
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

class MainActivity : Activity() {
    private val tv = Tv()
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("tv", Context.MODE_PRIVATE) }
    private val nsd by lazy { getSystemService(Context.NSD_SERVICE) as NsdManager }
    @Volatile private var running = false
    private var foreground = false
    private var pairingNow = false
    private var repeater: Runnable? = null

    private lateinit var status: TextView
    private lateinit var scanButton: TextView
    private lateinit var list: LinearLayout
    private lateinit var codeBox: LinearLayout
    private lateinit var chooser: LinearLayout
    private lateinit var keyboard: EditText
    private val pages = ArrayList<View>()
    private val tabs = ArrayList<TextView>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(fill: Int, stroke: Boolean, r: Int) = GradientDrawable().apply {
        setColor(fill); setCornerRadius(dp(r).toFloat())
        if (stroke) setStroke(dp(1), Color.WHITE)
    }
    private fun label(t: String, size: Float = 14f) = TextView(this).apply { text = t; textSize = size; setTextColor(Color.WHITE) }
    private fun button(t: String, r: Int = 30, stroke: Boolean = true, size: Float = 14f, click: () -> Unit) = label(t, size).apply {
        gravity = Gravity.CENTER
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(0xFF444444.toInt(), stroke, r))
            addState(intArrayOf(), shape(if (stroke) Color.BLACK else Color.TRANSPARENT, stroke, r))
        }
        isClickable = true
        setOnClickListener { click() }
    }
    private fun column(vararg v: View) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; v.forEach { addView(it) } }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        setGravity(Gravity.CENTER_VERTICAL)
        v.forEachIndexed { i, child ->
            if (i > 0) addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(child)
        }
    }
    private fun <T : View> T.size(w: Int, h: Int): T { layoutParams = LinearLayout.LayoutParams(if (w < 0) w else dp(w), if (h < 0) h else dp(h)); return this }
    private fun <T : View> T.block(h: Int = 52): T { size(-1, h); (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10); return this }
    private fun round(t: String, code: Int) = button(t) { key(code) }.size(60, 60)
    private fun <T : View> T.repeats(code: Int): T {
        setOnClickListener { key(code) }  // accessibility services
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopRepeat(); v.isPressed = true; key(code)
                    val r = object : Runnable { override fun run() { key(code); ui.postDelayed(this, 120) } }
                    repeater = r; ui.postDelayed(r, 400)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; stopRepeat() }
            }
            true
        }
        return this
    }
    private fun stopRepeat() { repeater?.let { ui.removeCallbacks(it) }; repeater = null }
    private fun space() = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) }
    private fun field(h: String, type: Int) = EditText(this).apply {
        hint = h; inputType = type; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        background = shape(Color.BLACK, true, 16); setPadding(dp(16), 0, dp(16), 0); textDirection = View.TEXT_DIRECTION_FIRST_STRONG
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        status = label("Not connected", 12f)
        val power = object : View(this) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = dp(2).toFloat() }
            override fun onDraw(c: Canvas) {
                val x = width / 2f; val y = height / 2f; val r = dp(10).toFloat()
                c.drawCircle(x, y, width / 2f - dp(1), p)
                c.drawArc(RectF(x - r, y - r, x + r, y + r), -55f, 290f, false, p)
                c.drawLine(x, y - r - dp(2), x, y - dp(2), p)
            }
        }.apply { contentDescription = "Power"; setOnClickListener { key(26) } }.size(60, 60)
        val header = row(column(label("Remote TV", 18f).apply { typeface = Typeface.DEFAULT_BOLD }, status), power)

        // Connect
        val ip = field("192.168.1.20", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val code = field("Code on TV", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        codeBox = column(code.block(), button("Pair", 16) { finish(code.text.toString().trim()) }.block(),
            button("Cancel", 16) { codeStep(false); status.text = "Not connected" }.block())
        codeBox.visibility = View.GONE
        scanButton = button("Scan for TV", 16) { scan() }.block()
        list = column()
        val connectPage = ScrollView(this).apply {
            setVerticalScrollBarEnabled(false)
            chooser = column(scanButton, list, label("Or enter the IP address", 12f).block(24), ip.block(),
                button("Connect", 16) { pair(ip.text.toString().trim()) }.block())
            addView(column(chooser, codeBox))
        }

        // Remote
        val pad = FrameLayout(this).apply { background = shape(Color.BLACK, true, 120) }
        fun place(t: String, c: Int, g: Int, s: Int, stroke: Boolean = false) =
            pad.addView(button(t, s / 2, stroke) { key(c) }.apply { if (c != 23) repeats(c) }, FrameLayout.LayoutParams(dp(s), dp(s), g))
        place("▲", 19, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 70)
        place("▼", 20, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 70)
        place("◀", 21, Gravity.LEFT or Gravity.CENTER_VERTICAL, 70)
        place("▶", 22, Gravity.RIGHT or Gravity.CENTER_VERTICAL, 70)
        place("OK", 23, Gravity.CENTER, 86, true)
        pad.size(230, 230); (pad.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
        fun rocker(name: String, up: Int, down: Int) = column(
            button("+", 28, false, 22f) {}.repeats(up).size(64, 52),
            label(name, 12f).apply { gravity = Gravity.CENTER }.size(64, 24),
            button("−", 28, false, 22f) {}.repeats(down).size(64, 52)
        ).apply { background = shape(Color.BLACK, true, 34); setPadding(dp(2), dp(4), dp(2), dp(4)) }.size(68, -2)
        val remotePage = column(row(round("Back", 4), round("Home", 3), round("Menu", 82)), space(), pad, space(),
            row(View(this).size(60, 1), rocker("VOL", 24, 25), round("Mute", 164)), space(),
            LinearLayout(this).apply {
                addView(button("Play / Pause") { key(85) }, LinearLayout.LayoutParams(0, dp(46), 1f))
                addView(button("Keyboard") { show(2); keyboard.requestFocus() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { leftMargin = dp(12) })
            })

        // Touch
        val area = label("Swipe to move · Tap to select").apply {
            gravity = Gravity.CENTER; background = shape(Color.BLACK, true, 24)
            var x = 0f; var y = 0f
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_DOWN) { x = e.x; y = e.y }
                if (e.action == MotionEvent.ACTION_UP) {
                    val dx = e.x - x; val dy = e.y - y
                    key(if (hypot(dx, dy) < dp(20)) 23 else if (abs(dx) > abs(dy)) (if (dx > 0) 22 else 21) else (if (dy > 0) 20 else 19))
                }
                true
            }
        }
        area.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        keyboard = field("Type on TV…", InputType.TYPE_CLASS_TEXT)
        val touchPage = column(area, keyboard.block(), button("Send text", 16) {
            val t = keyboard.text.toString()
            if (!tv.connected) connect() else job("Send failed") { tv.text(t); ui.post { if (keyboard.text.toString() == t) keyboard.setText("") } }
        }.block())

        // Settings
        fun toggle(name: String, pref: String, def: Boolean): TextView {
            val b = button("", 16) {}
            fun draw() { b.text = name + ": " + if (prefs.getBoolean(pref, def)) "On" else "Off"; awake() }
            b.setOnClickListener { prefs.edit().putBoolean(pref, !prefs.getBoolean(pref, def)).apply(); draw() }
            draw()
            return b.block()
        }
        val settingsPage = column(toggle("Keep screen awake", "wake", false),
            button("Change TV", 16) { show(0) }.block(),
            button("Forget TV", 16) { prefs.edit().remove("ip").remove("pin").apply(); Thread { tv.close() }.start(); status.text = "Not connected"; show(0) }.block(),
            space(), label("Remote TV · Version 3.1", 12f))

        val body = FrameLayout(this)
        listOf(connectPage, remotePage, touchPage, settingsPage).forEach { pages.add(it); body.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        body.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        body.setPadding(0, dp(14), 0, dp(14))
        val nav = LinearLayout(this)
        listOf("Remote", "Touch", "Settings").forEachIndexed { i, t ->
            val b = button(t, 0, false) { show(i + 1) }
            tabs.add(b); nav.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        val root = column(header, body, nav).apply { setPadding(dp(20), dp(20), dp(20), dp(12)); setBackgroundColor(Color.BLACK); layoutDirection = View.LAYOUT_DIRECTION_LTR }
        setContentView(root)
        show(0)
        if (prefs.contains("pin")) connect() else scan()
    }

    private fun show(n: Int) {
        pages.forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { i, t -> t.paintFlags = if (i + 1 == n) t.paintFlags or Paint.UNDERLINE_TEXT_FLAG else t.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv() }
    }
    private fun awake() {
        if (prefs.getBoolean("wake", false)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun post(m: String) { ui.post { status.text = m } }
    private fun job(error: String, work: () -> Unit) { io.execute { try { work() } catch (e: Exception) { post(error) } } }
    private fun key(code: Int) {
        if (tv.connected) job("Send failed") { tv.key(code) } else connect()
    }
    private fun pair(ip: String) {
        if (ip.isEmpty()) { status.text = "Enter an IP address"; return }
        status.text = "Connecting…"
        pairingNow = true
        io.execute { try {
            tv.startPairing(ip)
            prefs.edit().putString("ip", ip).remove("pin").apply()
            ui.post { stopScan(); scanButton.text = "Scan again"; codeStep(true); status.text = "Enter the code shown on TV" }
        } catch (e: Exception) { ui.post { pairingNow = false; status.text = "Cannot reach TV" } } }
    }
    private fun codeStep(on: Boolean) {
        pairingNow = on
        chooser.visibility = if (on) View.GONE else View.VISIBLE
        codeBox.visibility = if (on) View.VISIBLE else View.GONE
        (codeBox.getChildAt(0) as EditText).setText("")
    }
    private fun finish(code: String) = job("Pairing failed. Press Cancel and try again") {
        tv.finishPairing(code)
        prefs.edit().putString("pin", tv.serverPin).apply()
        ui.post { codeStep(false); connect() }
    }
    override fun onResume() {
        super.onResume()
        foreground = true
        startService(android.content.Intent(this, ExitService::class.java))
        if (prefs.contains("pin")) connect(false)
    }
    override fun onPause() { foreground = false; stopRepeat(); super.onPause() }

    private fun connect(jump: Boolean = true) {
        if (pairingNow) return
        val ip = prefs.getString("ip", null); val pin = prefs.getString("pin", null)
        if (ip == null || pin == null) { show(0); return }
        if (running) return
        running = true
        if (jump) show(1)
        status.text = "Connecting…"
        Thread {
            var wasReady = false
            try { tv.run(ip, pin) { wasReady = true; post("Connected") } }
            catch (e: Exception) { post("Disconnected. Tap a button to retry") }
            finally {
                running = false
                // A dropped connection is retried once while the app is on screen.
                if (wasReady) ui.postDelayed({ if (foreground) connect(false) }, 1000)
            }
        }.start()
    }

    // Discovery. Android resolves one service at a time.
    private var finder: NsdManager.DiscoveryListener? = null
    private var lock: WifiManager.MulticastLock? = null
    private val found = LinkedList<NsdServiceInfo>()
    private val ips = HashSet<String>()
    private var resolving = false
    private val timeout = Runnable { stopScan(); scanButton.text = if (ips.isEmpty()) "No TV found. Scan again" else "Scan again" }

    private fun scan() {
        stopScan(); ips.clear(); list.removeAllViews(); scanButton.text = "Scanning…"
        lock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("remotetv").apply { acquire() }
        finder = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(s: NsdServiceInfo) { ui.post { found.add(s); resolveNext() } }
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { post("Scan failed. Type the IP") }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        nsd.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, finder)
        ui.postDelayed(timeout, 10000)
    }
    private fun resolveNext() {
        if (resolving || found.isEmpty()) return
        resolving = true
        nsd.resolveService(found.removeFirst(), object : NsdManager.ResolveListener {
            override fun onServiceResolved(s: NsdServiceInfo) { done(s) }
            override fun onResolveFailed(s: NsdServiceInfo, e: Int) { done(null) }
        })
    }
    private fun done(s: NsdServiceInfo?) {
        ui.post {
            resolving = false
            val host = s?.host
            val ip = if (host is Inet4Address) host.hostAddress else null
            if (s != null && ip != null && ips.add(ip)) list.addView(button(s.serviceName, 16) { pair(ip) }.block())
            resolveNext()
        }
    }
    private fun stopScan() {
        ui.removeCallbacks(timeout); found.clear()
        finder?.let { try { nsd.stopServiceDiscovery(it) } catch (e: IllegalArgumentException) {} }
        finder = null
        lock?.let { if (it.isHeld) it.release() }
    }
    override fun onDestroy() { stopScan(); Thread { tv.close() }.start(); io.shutdown(); super.onDestroy() }
}
