package com.onyx.stream.receiver

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.onyx.stream.common.Proto

class MainActivity : Activity(), SurfaceHolder.Callback {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var idle: TextView
    private lateinit var stats: TextView
    private lateinit var engine: ReceiverEngine
    private var showStats = true
    private val locks = ArrayList<WifiManager.WifiLock>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        video = SurfaceView(this)
        video.holder.addCallback(this)
        root.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        idle = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 26f; gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B0B10"))
        }
        root.addView(idle, FrameLayout.LayoutParams(-1, -1))

        stats = TextView(this).apply {
            setTextColor(Color.parseColor("#C4B5FD")); textSize = 13f
            typeface = Typeface.MONOSPACE
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setPadding(24, 16, 24, 16)
        }
        root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        setContentView(root)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (engine.videoW > 0) fitVideo(engine.videoW, engine.videoH) }

        engine = ReceiverEngine { w, h -> ui.post { fitVideo(w, h) } }
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.let {
            engine.refreshHz = it.refreshRate
            engine.vsyncOffsetNs = it.appVsyncOffsetNanos
        }
        engine.start()
        lockWifi()
        ui.post(tick)
    }

    @Suppress("DEPRECATION")
    private fun lockWifi() {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        try {
            locks.add(wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "onyx-hp").apply { acquire() })
            if (Build.VERSION.SDK_INT >= 29)
                locks.add(wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "onyx-ll").apply { acquire() })
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun fitVideo(w: Int, h: Int) {
        val rw = root.width; val rh = root.height
        if (rw == 0 || rh == 0 || w == 0 || h == 0) return
        val s = minOf(rw.toFloat() / w, rh.toFloat() / h)
        val nw = (w * s).toInt(); val nh = (h * s).toInt()
        val lp = video.layoutParams
        if (lp != null && lp.width == nw && lp.height == nh) return // avoid layout loops
        video.layoutParams = FrameLayout.LayoutParams(nw, nh, Gravity.CENTER)
    }

    private var lastBytes = 0L
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val live = engine.isLive(now)
            if (live) {
                idle.visibility = View.GONE
            } else {
                idle.visibility = View.VISIBLE
                idle.text = "ONYX STREAM\n\nWaiting for your phone…\n\nOpen Onyx Stream on your phone and pick this TV.\n\nThis TV's address:  ${Proto.localIPv4() ?: "not on Wi-Fi"}"
            }
            val b = engine.bytes.get()
            val mbps = (b - lastBytes) * 8 / 1_000_000.0
            lastBytes = b
            val fps = engine.shown.getAndSet(0)
            stats.visibility = if (showStats && live) View.VISIBLE else View.GONE
            val rtt = if (engine.rttMs < 0) "—" else "%.0f".format(engine.rttMs)
            val modeName = when (engine.mode) { 0 -> "lowest-latency"; 2 -> "smoothest"; else -> "balanced" }
            stats.text = "%dx%d %s  %d fps  %.1f Mbps  %s\nping %s ms  decode %.0f ms  FEC fixed %d  drops %d".format(
                engine.videoW, engine.videoH, if (engine.hevc) "HEVC" else "H.264", fps, mbps, modeName,
                rtt, engine.decodeMs, engine.fecFixed.get(), engine.drops.get())
            ui.postDelayed(this, 1000)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            showStats = !showStats; return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) { engine.setSurface(holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { engine.setSurface(null) }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        engine.stop()
        for (l in locks) try { l.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
