package com.onyx.bubble

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import kotlinx.coroutines.*

/** One-time setup checklist. After setup, you only use the bubble. */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private val bg = Color.parseColor("#170A10")
    private val ink = Color.parseColor("#F6ECE6")
    private val soft = Color.parseColor("#CDB8B3")
    private val rose = Color.parseColor("#FF4F7B")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(20), dp(28), dp(20), dp(20)) }
        root.addView(TextView(this).apply { text = "Onyx Bubble"; textSize = 30f; typeface = Typeface.DEFAULT_BOLD; setTextColor(ink) })
        root.addView(TextView(this).apply { text = "One-time setup. After this, just tap the bubble."; textSize = 15f; setTextColor(soft); setPadding(0, dp(4), 0, dp(16)) })
        status = TextView(this).apply { textSize = 15f; setTextColor(ink); setPadding(0, 0, 0, dp(12)) }
        root.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        list.removeAllViews()
        val hasTermux = Termux.installed(this)
        val hasRun = checkSelfPermission("com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasNotif = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val noBattery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

        step(1, "Install Termux", "Get it from F-Droid (not the Play Store).", hasTermux, "Open F-Droid page") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/")))
        }
        step(2, "Set up Claude Code (once)", "Tap the button to copy the setup command, then Termux opens. Long-press, Paste, Enter. When it asks, log in with your Claude Max account. Then come back here.", false, "Copy command + open Termux") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("setup", Termux.SETUP_COMMAND))
            Toast.makeText(this, "Copied. Paste it in Termux.", Toast.LENGTH_LONG).show()
            packageManager.getLaunchIntentForPackage(Termux.PKG)?.let { startActivity(it) }
        }
        step(3, "Let Onyx Bubble control Termux", "So Termux can run quietly in the background.", hasRun, "Allow") {
            requestPermissions(arrayOf("com.termux.permission.RUN_COMMAND"), 2)
        }
        step(4, "Allow the bubble over other apps", "", hasOverlay, "Open setting") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        step(5, "Allow notifications", "Shows that the bubble is on, with a Turn off button.", hasNotif, "Allow") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        }
        step(6, "Don't let Android kill it", "Turns off battery limits for Onyx Bubble.", noBattery, "Allow") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        val ready = hasTermux && hasRun && hasOverlay
        list.addView(Button(this).apply {
            text = if (BubbleService.running) "Bubble is on" else "Start the bubble"
            isAllCaps = false; textSize = 18f; setTextColor(Color.WHITE); isEnabled = ready
            background = GradientDrawable().apply { setColor(if (ready) rose else Color.parseColor("#4A2434")); cornerRadius = dp(28).toFloat() }
            setOnClickListener {
                Termux.startBridge(this@MainActivity)
                startActivity(Intent(this@MainActivity, CaptureActivity::class.java))
            }
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(18) })
        list.addView(Button(this).apply {
            text = "Log in to Claude again"; isAllCaps = false; setTextColor(ink)
            background = GradientDrawable().apply { setStroke(dp(1), Color.parseColor("#4A2434")); cornerRadius = dp(28).toFloat() }
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("login", Termux.LOGIN_COMMAND))
                Toast.makeText(this@MainActivity, "Paste the copied command in Termux and log in, then come back.", Toast.LENGTH_LONG).show()
                packageManager.getLaunchIntentForPackage(Termux.PKG)?.let { startActivity(it) }
            }
        }, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(10) })

        status.text = "Checking Claude…"
        if (hasRun) Termux.startBridge(this)
        scope.launch {
            delay(1200)
            val up = withContext(Dispatchers.IO) { Termux.ping() }
            status.text = if (up) "✓ Claude is connected in the background" else if (hasRun) "Claude isn't running yet. Finish steps 1–3, then tap Start." else "Finish the steps below."
        }
    }

    private fun step(n: Int, title: String, desc: String, done: Boolean, action: String, onClick: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply { setColor(Color.parseColor("#22101A")); cornerRadius = dp(16).toFloat() }
        }
        box.addView(TextView(this).apply {
            text = (if (done) "✓ " else "$n. ") + title; textSize = 17f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (done) Color.parseColor("#7CE0A3") else ink)
        })
        if (desc.isNotEmpty() && !done) box.addView(TextView(this).apply { text = desc; textSize = 14f; setTextColor(soft); setPadding(0, dp(4), 0, 0) })
        if (!done) box.addView(Button(this).apply {
            text = action; isAllCaps = false; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(rose); cornerRadius = dp(20).toFloat() }
            setOnClickListener { onClick() }
        }, LinearLayout.LayoutParams(-2, dp(44)).apply { topMargin = dp(10) })
        list.addView(box, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { super.onRequestPermissionsResult(c, p, r); render() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
