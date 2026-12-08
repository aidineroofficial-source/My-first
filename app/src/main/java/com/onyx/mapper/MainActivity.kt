package com.onyx.mapper

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var col: LinearLayout
    private lateinit var engineDot: View
    private lateinit var engineText: TextView
    private lateinit var activateBox: LinearLayout
    private lateinit var startEngineBtn: TextView
    private lateinit var engineOut: TextView
    private lateinit var padText: TextView
    private lateinit var vader: VaderView
    private lateinit var startBtn: TextView
    private lateinit var profilesBox: LinearLayout
    private val listener: (JSONObject) -> Unit = { onMsg(it) }

    private fun dp(v: Float) = Theme.dp(this, v).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG
        Link.start(this)

        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(26f), dp(18f), dp(30f))
        }

        // ---- header
        val title = TextView(this).apply {
            text = "ONYX MAPPER"; textSize = 30f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.06f
            post { paint.shader = LinearGradient(0f, 0f, width.toFloat(), 0f, Theme.VIOLET, Theme.CYAN, Shader.TileMode.CLAMP); invalidate() }
            setTextColor(Color.WHITE)
        }
        col.addView(title)
        col.addView(TextView(this).apply {
            text = "Controller-to-touch mapping, tuned for the Flydigi Vader 5 Pro"
            setTextColor(Theme.DIM); textSize = 14f; setPadding(0, dp(2f), 0, dp(14f))
        })

        // ---- engine card
        val engine = card()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        engineDot = View(this).apply { background = Theme.pill(this@MainActivity, Theme.RED, 6f) }
        row.addView(engineDot, LinearLayout.LayoutParams(dp(12f), dp(12f)))
        engineText = TextView(this).apply {
            setTextColor(Theme.TEXT); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(10f), 0, 0, 0)
            text = "Engine offline"
        }
        row.addView(engineText)
        engine.addView(row)
        activateBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        activateBox.addView(body("The engine runs with shell rights so it can read your Vader directly and tap the screen like real fingers. Start Shizuku first (after a restart), then tap:"))
        startEngineBtn = button("Start engine with Shizuku", primary = true) { startEngine() }
        activateBox.addView(startEngineBtn, LinearLayout.LayoutParams(-1, dp(54f)).apply { topMargin = dp(12f) })
        engineOut = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(Theme.DIM); visibility = View.GONE
            setTextIsSelectable(true)
            background = Theme.pill(this@MainActivity, Color.parseColor("#0C0C14"), 12f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        activateBox.addView(engineOut, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        activateBox.addView(body("No Shizuku? Paste this in Termux instead:"))
        val cmd = Store.activationCommand(this)
        activateBox.addView(TextView(this).apply {
            text = cmd; typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(Theme.CYAN)
            setTextIsSelectable(true)
            background = Theme.pill(this@MainActivity, Color.parseColor("#0C0C14"), 12f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        activateBox.addView(button("Copy Termux command") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Onyx Mapper", cmd))
            Toast.makeText(this, "Copied — paste it in Termux", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-1, dp(50f)).apply { topMargin = dp(12f) })
        activateBox.addView(body("Uses the same wireless ADB you set up for the Fire Stick (port 5555 on this phone)."))
        engine.addView(activateBox)
        col.addView(engine, cardLp())

        // ---- controller card
        val pad = card()
        pad.addView(heading("Controller"))
        padText = body("Pair your Vader 5 Pro over Bluetooth")
        pad.addView(padText)
        vader = VaderView(this)
        pad.addView(vader, LinearLayout.LayoutParams(-1, dp(190f)).apply { topMargin = dp(8f) })
        pad.addView(toggle("Exclusive mode", "Hide the controller from Android while mapping, so B can't trigger Back", "grab", true) {
            Link.send(JSONObject().put("type", "grab").put("on", it))
        })
        col.addView(pad, cardLp())

        // ---- overlay card
        val ov = card()
        ov.addView(heading("In-game overlay"))
        ov.addView(body("Start the bubble, open your game, tap the bubble, then add buttons, a joystick and a camera area. Layouts are saved per game and switch automatically."))
        startBtn = button("Start Onyx Mapper", primary = true) { toggleOverlay() }
        ov.addView(startBtn, LinearLayout.LayoutParams(-1, dp(54f)).apply { topMargin = dp(12f) })
        ov.addView(toggle("Show button hints while playing", "Faint labels over the game so you remember the layout", "hints", true) {
            Link.listeners.forEach { l -> l(JSONObject().put("type", "hints")) }
        })
        col.addView(ov, cardLp())

        // ---- profiles card
        val pc = card()
        pc.addView(heading("Game layouts"))
        profilesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pc.addView(profilesBox)
        col.addView(pc, cardLp())

        col.addView(TextView(this).apply {
            text = "Heads up: some online games treat mapping tools as third-party software. Use it at your own risk on accounts you care about."
            setTextColor(Theme.DIM); textSize = 12f; setPadding(dp(6f), dp(4f), dp(6f), 0)
        })

        setContentView(ScrollView(this).apply { setBackgroundColor(Theme.BG); addView(col); isVerticalScrollBarEnabled = false })

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() {
        super.onResume()
        Link.listeners.add(listener)
        Link.send(JSONObject().put("type", "watch").put("on", true))
        renderEngine()
        renderProfiles()
        // Smart start: if Shizuku is ready and the engine is off, start it automatically once.
        if (!autoTried) {
            autoTried = true
            window.decorView.postDelayed({
                if (!Link.connected && EngineStarter.shizukuRunning() && EngineStarter.granted()) startEngine()
            }, 1200)
        }
        startBtn.text = if (OverlayService.running) "Stop Onyx Mapper" else "Start Onyx Mapper"
    }

    override fun onPause() {
        super.onPause()
        Link.send(JSONObject().put("type", "watch").put("on", false))
        Link.listeners.remove(listener)
    }

    private fun onMsg(m: JSONObject) {
        when (m.optString("type")) {
            "state" -> vader.update(m)
            "status", "link" -> renderEngine()
        }
    }

    private fun renderEngine() {
        val on = Link.connected
        engineDot.background = Theme.pill(this, if (on) Theme.GREEN else Theme.RED, 6f)
        engineText.text = if (on) "Engine running" else "Engine offline"
        activateBox.visibility = if (on) View.GONE else View.VISIBLE
        val st = Link.status
        val pads = st.optJSONArray("pads")
        padText.text = if (pads != null && pads.length() > 0) "Connected: ${pads.getString(0)}" else
            if (on) "No controller found — pair the Vader 5 Pro over Bluetooth" else "Start the engine to see your controller"
        st.optJSONArray("centered")?.let { a -> vader.setCentered((0 until a.length()).map { a.getInt(it) }.toSet()) }
        if (on) Link.send(JSONObject().put("type", "watch").put("on", true))
    }

    private var autoTried = false

    private fun startEngine() {
        startEngineBtn.text = "Starting…"
        EngineStarter.start(this) { ok, out ->
            startEngineBtn.text = "Start engine with Shizuku"
            engineOut.visibility = if (!ok) View.VISIBLE else View.GONE
            engineOut.text = out.ifBlank { "(the engine printed nothing — it never launched)" }
            Toast.makeText(this, if (ok) "Engine started" else "Engine didn't start — see details", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderProfiles() {
        profilesBox.removeAllViews()
        val all = Store.profiles(this)
        if (all.length() == 0) { profilesBox.addView(body("No layouts yet. Open a game and tap the bubble to make one.")); return }
        for (pkg in all.keys()) {
            val p = all.getJSONObject(pkg)
            val n = p.optJSONArray("els")?.length() ?: 0
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f), 0, dp(4f))
            }
            r.addView(TextView(this).apply {
                text = "${p.optString("name", pkg)}\n$n controls"
                setTextColor(Theme.TEXT); textSize = 15f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(button("Delete") { Store.deleteProfile(this, pkg); renderProfiles() },
                LinearLayout.LayoutParams(dp(90f), dp(40f)))
            profilesBox.addView(r)
        }
    }

    private fun toggleOverlay() {
        if (OverlayService.running) {
            stopService(Intent(this, OverlayService::class.java))
            startBtn.text = "Start Onyx Mapper"
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow \"Display over other apps\" (or run the activation command)", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        startForegroundService(Intent(this, OverlayService::class.java))
        startBtn.text = "Stop Onyx Mapper"
    }

    // ---------------- styling helpers ----------------

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Theme.card(this@MainActivity)
        setPadding(dp(18f), dp(16f), dp(18f), dp(18f))
    }

    private fun cardLp() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14f) }

    private fun heading(t: String) = TextView(this).apply {
        text = t; setTextColor(Theme.TEXT); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
    }

    private fun body(t: String) = TextView(this).apply {
        text = t; setTextColor(Theme.DIM); textSize = 13.5f; setPadding(0, dp(6f), 0, 0)
        setLineSpacing(0f, 1.15f)
    }

    private fun button(t: String, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = t; gravity = Gravity.CENTER; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = if (primary) Theme.accent(this@MainActivity) else Theme.pill(this@MainActivity, Color.parseColor("#22223A"))
        setOnClickListener { onClick() }
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private fun toggle(t: String, sub: String, key: String, def: Boolean, onChange: (Boolean) -> Unit): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14f), 0, 0)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply { text = t; setTextColor(Theme.TEXT); textSize = 15f })
        texts.addView(TextView(this).apply { text = sub; setTextColor(Theme.DIM); textSize = 12f })
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        r.addView(Switch(this).apply {
            isChecked = Store.flag(this@MainActivity, key, def)
            setOnCheckedChangeListener { _, v -> Store.setFlag(this@MainActivity, key, v); onChange(v) }
        })
        return r
    }
}
