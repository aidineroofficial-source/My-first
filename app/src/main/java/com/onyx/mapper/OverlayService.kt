package com.onyx.mapper

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** The floating bubble, the in-game editor and the optional button hints. */
class OverlayService : Service() {

    companion object {
        @Volatile var running = false
        const val ACTION_STOP = "com.onyx.mapper.STOP"
    }

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var hints: LayoutView? = null
    private var editor: FrameLayout? = null
    private var editView: LayoutView? = null
    private var banner: TextView? = null
    private var panel: LinearLayout? = null
    private var editPkg = ""
    private var lastFg = ""
    private val d get() = resources.displayMetrics.density

    private val listener: (JSONObject) -> Unit = { m -> onMsg(m) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        wm = getSystemService(WindowManager::class.java)
        goForeground()
        Link.start(this)
        Link.listeners.add(listener)
        if (Settings.canDrawOverlays(this)) {
            addBubble()
            refreshHints()
        } else {
            Toast.makeText(this, "Onyx Mapper needs \"display over other apps\" — run the activation command", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        running = false
        Link.listeners.remove(listener)
        closeEditor(save = false)
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        hints?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mapper", "Onyx Mapper", NotificationManager.IMPORTANCE_MIN))
        val stop = PendingIntent.getService(this, 0, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "mapper")
            .setContentTitle("Onyx Mapper")
            .setContentText("Tap the bubble over your game to edit its layout")
            .setSmallIcon(R.drawable.ic_mapper)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(7, n)
    }

    private fun overlayParams(w: Int, h: Int, touchable: Boolean): WindowManager.LayoutParams {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, f, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
    }

    /** Full logical screen, so the layout's coordinates line up exactly with where touches land. */
    private fun fullParams(touchable: Boolean): WindowManager.LayoutParams {
        val pt = android.graphics.Point()
        @Suppress("DEPRECATION")
        getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0).getRealSize(pt)
        return overlayParams(pt.x, pt.y, touchable)
    }

    // ---------------- bubble ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val size = (54 * d).toInt()
        val v = TextView(this).apply {
            text = "◎"; textSize = 24f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            background = Theme.accent(this@OverlayService, 27f)
            elevation = 12 * d
            alpha = 0.92f
        }
        val p = overlayParams(size, size, true).apply { x = (12 * d).toInt(); y = (180 * d).toInt() }
        var sx = 0f; var sy = 0f; var px = 0; var py = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; px = p.x; py = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (abs(dx) + abs(dy) > 12 * d) moved = true
                    p.x = px + dx.toInt(); p.y = py + dy.toInt()
                    try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    }.start()
                    if (editor == null) openEditor() else closeEditor(save = true)
                } else {
                    // Glide to the nearest screen edge.
                    val pt = android.graphics.Point()
                    @Suppress("DEPRECATION")
                    getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0).getRealSize(pt)
                    val target = if (p.x + size / 2 < pt.x / 2) (8 * d).toInt() else pt.x - size - (8 * d).toInt()
                    val from = p.x
                    android.animation.ValueAnimator.ofInt(from, target).apply {
                        duration = 220
                        interpolator = android.view.animation.DecelerateInterpolator()
                        addUpdateListener { a -> p.x = a.animatedValue as Int; try { wm.updateViewLayout(v, p) } catch (_: Exception) {} }
                        start()
                    }
                }
            }
            true
        }
        wm.addView(v, p)
        bubble = v
    }

    // ---------------- hints ----------------

    private fun refreshHints() {
        val show = Store.flag(this, "hints", true) && editor == null && Settings.canDrawOverlays(this)
        val fg = Link.fg()
        val els = Store.profile(this, fg).optJSONArray("els") ?: JSONArray()
        if (!show || fg.isEmpty() || els.length() == 0) {
            hints?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            hints = null
            return
        }
        val h = hints ?: LayoutView(this, edit = false).also {
            // Touches pass through windows of <=80% opacity on Android 12+; keep it subtle.
            wm.addView(it, fullParams(false).apply { alpha = 0.55f })
            hints = it
        }
        h.els.clear()
        for (i in 0 until els.length()) h.els.add(els.getJSONObject(i))
        h.invalidate()
    }

    // ---------------- editor ----------------

    private fun chip(label: String, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; setTextColor(Color.WHITE)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
        background = if (primary) Theme.accent(this@OverlayService, 20f) else Theme.pill(this@OverlayService, Color.argb(230, 24, 24, 36), 20f)
        setOnClickListener { onClick() }
    }

    /** A glowing orb in the dock. Drag it out onto the game to create that control. */
    @SuppressLint("ClickableViewAccessibility")
    private fun orb(label: String, sub: String, type: String, lv: LayoutView): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams((76 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val ball = TextView(this).apply {
            text = label; gravity = Gravity.CENTER; textSize = 13f; setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = when (type) {
                "stick" -> android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.argb(90, 34, 211, 238)); setStroke((2 * d).toInt(), Theme.CYAN)
                }
                "cam" -> android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 14 * d; setColor(Color.argb(70, 139, 92, 246)); setStroke((2 * d).toInt(), Theme.VIOLET)
                }
                else -> android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(Theme.VIOLET, Color.parseColor("#4C1D95"))
                ).apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke((2 * d).toInt(), Color.WHITE) }
            }
            elevation = 8 * d
        }
        box.addView(ball, LinearLayout.LayoutParams((50 * d).toInt(), (50 * d).toInt()))
        box.addView(TextView(this).apply {
            text = sub; setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER
            maxLines = 1; setPadding(0, (4 * d).toInt(), 0, 0)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        var drag: JSONObject? = null
        box.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val el = newElement(type)
                    lv.els.add(el); lv.selected = el; lv.awaiting = null
                    lv.dragTo(el, e.rawX, e.rawY)
                    drag = el
                    box.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start()
                }
                MotionEvent.ACTION_MOVE -> drag?.let { lv.dragTo(it, e.rawX, e.rawY) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    box.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                    drag?.let { listen(lv, it) }
                    drag = null
                }
            }
            true
        }
        return box
    }

    private fun newElement(type: String): JSONObject {
        val e = JSONObject().put("t", type)
        when (type) {
            "btn" -> e.put("r", 0.038).put("b", "")
            "stick" -> e.put("r", 0.1).put("ax", 0).put("ay", 1)
            "cam" -> e.put("w", 0.42).put("h", 0.55).put("s", 1.0).put("ax", 3).put("ay", 4)
        }
        return e.put("x", 0.5).put("y", 0.5)
    }

    private fun listen(lv: LayoutView, e: JSONObject) {
        lv.selected = e
        lv.awaiting = e
        say(if (e.optString("t") == "btn") "Now press the Vader button for this spot" else "Now move the stick that should drive this")
    }

    private fun openEditor() {
        val pkg = Link.fg()
        if (!Link.connected) { Toast.makeText(this, "Engine not running — open Onyx Mapper and activate it", Toast.LENGTH_LONG).show(); return }
        if (pkg.isEmpty()) { Toast.makeText(this, "Open your game first, then tap the bubble", Toast.LENGTH_LONG).show(); return }
        editPkg = pkg
        hints?.let { try { wm.removeView(it) } catch (_: Exception) {} }; hints = null
        Link.send(JSONObject().put("type", "enable").put("on", false))
        Link.send(JSONObject().put("type", "learn").put("on", true))

        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(60, 0, 0, 0)); alpha = 0f }
        val lv = LayoutView(this, edit = true)
        val prof = Store.profile(this, pkg)
        val arr = prof.optJSONArray("els") ?: JSONArray()
        for (i in 0 until arr.length()) lv.els.add(JSONObject(arr.getJSONObject(i).toString()))
        lv.onSelect = { showPanel(it) }
        lv.onTapElement = { listen(lv, it) }
        root.addView(lv, FrameLayout.LayoutParams(-1, -1))

        // Dock with draggable orbs (left edge)
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding((10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt())
            background = Theme.pill(this@OverlayService, Color.argb(215, 14, 14, 22), 28f)
            elevation = 10 * d
        }
        dock.addView(orb("A", "Button", "btn", lv))
        dock.addView(View(this), LinearLayout.LayoutParams(1, (16 * d).toInt()))
        dock.addView(orb("◉", "Joystick", "stick", lv))
        dock.addView(View(this), LinearLayout.LayoutParams(1, (16 * d).toInt()))
        dock.addView(orb("⌖", "Camera", "cam", lv))
        root.addView(dock, FrameLayout.LayoutParams((96 * d).toInt(), FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = (16 * d).toInt() })

        // Actions (top right)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams((8 * d).toInt(), 1) }
        bar.addView(chip("Clear") {
            val sel = lv.selected
            if (sel == null) say("Tap a control first, then Clear removes just that one")
            else { lv.els.remove(sel); lv.awaiting = null; lv.selected = null; lv.invalidate(); say("Removed") }
        }); bar.addView(gap())
        var armed = false
        lateinit var clearAll: TextView
        clearAll = chip("Clear all") {
            if (!armed) {
                armed = true; clearAll.text = "Tap again to clear all"
                clearAll.postDelayed({ armed = false; clearAll.text = "Clear all" }, 2500)
            } else {
                armed = false; clearAll.text = "Clear all"
                lv.els.clear(); lv.selected = null; lv.awaiting = null; lv.invalidate(); say("Layout cleared")
            }
        }
        bar.addView(clearAll); bar.addView(gap())
        bar.addView(chip("Cancel") { closeEditor(save = false) }); bar.addView(gap())
        bar.addView(chip("Save", primary = true) { closeEditor(save = true) })
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = (14 * d).toInt(); rightMargin = (16 * d).toInt()
        })

        val b = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            background = Theme.pill(this@OverlayService, Color.argb(210, 10, 10, 16), 16f)
        }
        b.maxWidth = (560 * d).toInt()
        banner = b
        root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (78 * d).toInt() })
        say("${appName(pkg)} · drag an orb onto the game, or just press a Vader button")

        val pn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = Theme.pill(this@OverlayService, Color.argb(225, 16, 16, 26), 22f)
            visibility = View.GONE
        }
        panel = pn
        root.addView(pn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (18 * d).toInt() })

        wm.addView(root, fullParams(true))
        root.animate().alpha(1f).setDuration(180).start()
        editor = root
        editView = lv
    }

    private fun say(t: String) {
        val b = banner ?: return
        b.text = t
        b.alpha = 0.4f; b.animate().alpha(1f).setDuration(160).start()
    }

    private fun stickPair(code: Int): Pair<Int, Int> = Labels.stickPair(code)

    /** Smart mapping: binds whatever is waiting, otherwise creates or highlights controls by itself. */
    private fun onRaw(id: String) {
        val lv = editView ?: return
        val isAxis = id.startsWith("A")
        var code = -1
        if (isAxis) code = id.substring(1, id.length - 1).toIntOrNull() ?: return
        val isHat = code == 16 || code == 17
        val centered = Link.status.optJSONArray("centered")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() } ?: emptySet()
        // A centered axis that isn't the d-pad is a stick; triggers and d-pad act like buttons.
        val named = Labels.axisName(code)
        val isStick = isAxis && !isHat && !Labels.isTriggerOrHat(code) &&
            (named in setOf("X", "Y", "Z", "RZ", "RX", "RY") || code in centered || (centered.isEmpty() && code in listOf(0, 1, 3, 4)))

        val e = lv.awaiting
        if (e != null) {
            if (e.optString("t") == "btn") {
                if (isStick) return
                e.put("b", id)
                say("Mapped to ${Labels.of(id)} ✓  drag it onto the game's button")
            } else {
                if (!isStick) return
                val (ax, ay) = stickPair(code)
                e.put("ax", ax).put("ay", ay)
                say("${Labels.stickName(ax)} ✓  place it over the game's ${if (e.optString("t") == "cam") "camera area" else "joystick"}")
            }
            lv.awaiting = null
            lv.flash(e); lv.haptic(); lv.invalidate()
            showPanel(lv.selected)
            return
        }

        // Nothing waiting: highlight what's already mapped, or drop a new control in.
        if (!isStick) {
            val existing = lv.els.filter { it.optString("t") == "btn" && it.optString("b") == id }
            if (existing.isNotEmpty()) { existing.forEach { lv.flash(it) }; say("${Labels.of(id)} is mapped here"); return }
            val n = newElement("btn").put("b", id)
            val k = lv.els.count { it.optString("t") == "btn" }
            n.put("x", 0.55 + (k % 5) * 0.06).put("y", 0.3 + (k / 5 % 4) * 0.12)
            lv.els.add(n); lv.selected = n; lv.flash(n); lv.haptic()
            say("New ${Labels.of(id)} button — drag it onto the game")
        } else {
            val (ax, ay) = stickPair(code)
            if (lv.els.any { (it.optString("t") == "stick" || it.optString("t") == "cam") && it.optInt("ax") == ax }) {
                lv.els.filter { it.optInt("ax", -1) == ax && it.optString("t") != "btn" }.forEach { lv.flash(it) }
                return
            }
            val isLeft = Labels.stickName(ax) == "L-STICK"
            val n = newElement(if (isLeft) "stick" else "cam").put("ax", ax).put("ay", ay)
            if (isLeft) n.put("x", 0.17).put("y", 0.68) else n.put("x", 0.66).put("y", 0.42)
            lv.els.add(n); lv.selected = n; lv.flash(n); lv.haptic()
            say(if (isLeft) "Joystick added for ${Labels.stickName(ax)} — place it over the game's stick"
                else "Camera added for ${Labels.stickName(ax)} — size it over the look area")
        }
        lv.invalidate()
    }

    private fun showPanel(e: JSONObject?) {
        val pn = panel ?: return
        val lv = editView ?: return
        pn.removeAllViews()
        if (e == null) { pn.visibility = View.GONE; return }
        pn.visibility = View.VISIBLE
        pn.alpha = 0f; pn.animate().alpha(1f).setDuration(140).start()
        fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams((8 * d).toInt(), 1) }
        pn.addView(chip("Remap") { listen(lv, e) })
        pn.addView(gap())
        pn.addView(chip("Delete") { lv.els.remove(e); lv.awaiting = null; lv.selected = null; lv.invalidate() })
        if (e.optString("t") == "cam") {
            pn.addView(gap())
            val modeChip = chip(if (e.optString("m", "swipe") == "swipe") "Mode: Swipe" else "Mode: Stick") {}
            modeChip.setOnClickListener {
                val next = if (e.optString("m", "swipe") == "swipe") "stick" else "swipe"
                e.put("m", next)
                modeChip.text = if (next == "swipe") "Mode: Swipe" else "Mode: Stick"
                say(if (next == "swipe") "Swipe: keeps turning while you hold the stick" else "Stick: precise, but turns only as far as the finger can slide")
            }
            pn.addView(modeChip)
            pn.addView(gap())
            val lbl = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; text = "Speed %.1f".format(e.optDouble("s", 1.0)) }
            pn.addView(lbl)
            val sb = SeekBar(this).apply {
                max = 28; progress = ((e.optDouble("s", 1.0) - 0.2) * 10).toInt().coerceIn(0, 28)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                        val v = 0.2 + p / 10.0
                        e.put("s", v); lbl.text = "Speed %.1f".format(v); lv.invalidate()
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            pn.addView(sb, LinearLayout.LayoutParams((180 * d).toInt(), -2))
        }
        pn.addView(gap())
        pn.addView(TextView(this).apply { text = "pinch to resize"; setTextColor(Theme.DIM); textSize = 11f })
    }

    private fun closeEditor(save: Boolean) {
        val root = editor ?: return
        val lv = editView
        if (save && lv != null && editPkg.isNotEmpty()) {
            val prof = Store.profile(this, editPkg)
            val arr = JSONArray()
            for (e in lv.els) if (e.optString("t") != "btn" || e.optString("b").isNotEmpty()) arr.put(e)
            prof.put("els", arr).put("name", appName(editPkg))
            Store.putProfile(this, editPkg, prof)
            Toast.makeText(this, "Layout saved for ${appName(editPkg)}", Toast.LENGTH_SHORT).show()
        }
        try { wm.removeView(root) } catch (_: Exception) {}
        editor = null; editView = null; banner = null; panel = null
        Link.send(JSONObject().put("type", "learn").put("on", false))
        Link.send(JSONObject().put("type", "enable").put("on", true))
        refreshHints()
    }

    private fun appName(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun onMsg(m: JSONObject) {
        when (m.optString("type")) {
            "raw" -> onRaw(m.optString("id"))
            "status" -> {
                val fg = m.optString("fg")
                if (fg != lastFg) { lastFg = fg; if (editor == null) refreshHints() }
            }
            "hints" -> refreshHints()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation: resize the full-screen windows to the new screen.
        hints?.let { try { wm.updateViewLayout(it, fullParams(false).apply { alpha = 0.55f }) } catch (_: Exception) {} }
        editor?.let { try { wm.updateViewLayout(it, fullParams(true)) } catch (_: Exception) {} }
    }
}
