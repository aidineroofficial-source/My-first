package com.onyx.bubble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import kotlin.math.abs

class BubbleService : Service() {
    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        var running = false
    }

    private lateinit var wm: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private lateinit var bubble: ImageView
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private var panel: LinearLayout? = null
    private lateinit var answer: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: Button
    private var session: String? = null

    private val rose = Color.parseColor("#FF4F7B")
    private val ink = Color.parseColor("#F6ECE6")
    private val card = Color.parseColor("#22101A")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); wm = getSystemService(WindowManager::class.java) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (data != null && projection == null) startCapture(code, data)
        if (!running) { showBubble(); running = true }
        Termux.startBridge(this)
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bubble", "Onyx Bubble", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, BubbleService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "bubble")
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle("Onyx Bubble is on")
            .setContentText("Tap the bubble to ask about your screen")
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .setOngoing(true).build()
    }

    // ---------- screen capture ----------
    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: return
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { display?.release(); display = null; projection = null }
        }, main)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        // capture at half size: plenty for reading text, lighter to send
        val w = m.widthPixels / 2; val h = m.heightPixels / 2
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        display = mp.createVirtualDisplay("onyx", w, h, m.densityDpi / 2,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, main)
    }

    private fun grab(): ByteArray? {
        val img = reader?.acquireLatestImage() ?: return null
        return try {
            val p = img.planes[0]
            val rowPad = p.rowStride - p.pixelStride * img.width
            val bmp = Bitmap.createBitmap(img.width + rowPad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(p.buffer)
            val crop = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            val out = ByteArrayOutputStream()
            crop.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        } catch (e: Exception) { null } finally { img.close() }
    }

    // ---------- bubble ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val size = dp(58)
        bubble = ImageView(this).apply {
            setImageResource(R.drawable.ic_bubble)
            elevation = dp(8).toFloat()
        }
        bubbleLp = WindowManager.LayoutParams(size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(220) }

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = bubbleLp.x; startY = bubbleLp.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    bubbleLp.x = startX + dx.toInt(); bubbleLp.y = startY + dy.toInt()
                    wm.updateViewLayout(bubble, bubbleLp); true
                }
                MotionEvent.ACTION_UP -> { if (!moved) togglePanel(); true }
                else -> false
            }
        }
        wm.addView(bubble, bubbleLp)
    }

    private fun togglePanel() { if (panel == null) openPanel() else closePanel() }

    private fun openPanel() {
        val bg = GradientDrawable().apply { setColor(card); cornerRadius = dp(20).toFloat(); setStroke(dp(1), Color.parseColor("#4A2434")) }
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = bg
            setPadding(dp(16), dp(14), dp(16), dp(14)); elevation = dp(12).toFloat()
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply {
            text = "Ask about your screen"; setTextColor(ink); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(smallBtn("New") { session = null; answer.text = "New chat. What do you need?" })
        top.addView(smallBtn("✕") { closePanel() })
        p.addView(top)

        answer = TextView(this).apply {
            setTextColor(ink); textSize = 16f; setLineSpacing(0f, 1.2f); setTextIsSelectable(true)
            text = if (session == null) "Type your question. I'll look at what's on your screen." else answerCache
        }
        val scroll = ScrollView(this).apply { addView(answer) }
        p.addView(scroll, LinearLayout.LayoutParams(-1, dp(260)).apply { topMargin = dp(10); bottomMargin = dp(10) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            hint = "e.g. What do I put here?"; setTextColor(ink); setHintTextColor(Color.parseColor("#9C8682"))
            textSize = 16f; imeOptions = EditorInfo.IME_ACTION_SEND; setSingleLine(false); maxLines = 4
            background = GradientDrawable().apply { setColor(Color.parseColor("#2C1521")); cornerRadius = dp(14).toFloat() }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        sendBtn = Button(this).apply {
            text = "Ask"; setTextColor(Color.WHITE); isAllCaps = false; textSize = 16f
            background = GradientDrawable().apply { setColor(rose); cornerRadius = dp(22).toFloat() }
            setOnClickListener { send() }
        }
        row.addView(sendBtn, LinearLayout.LayoutParams(dp(76), dp(48)).apply { leftMargin = dp(8) })
        p.addView(row)

        val lp = WindowManager.LayoutParams(-1, -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM; y = dp(12); horizontalMargin = 0.03f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        wm.addView(p, lp); panel = p
        input.requestFocus()
        main.postDelayed({ getSystemService(InputMethodManager::class.java).showSoftInput(input, 0) }, 150)
    }

    private var answerCache: CharSequence = ""

    private fun closePanel() {
        panel?.let { answerCache = answer.text; wm.removeView(it) }
        panel = null
    }

    private fun send() {
        val q = input.text.toString().trim()
        if (q.isEmpty()) return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        sendBtn.isEnabled = false
        answer.text = "Looking at your screen…"
        // hide the bubble and panel for a moment so the screenshot shows only your screen
        panel?.visibility = View.INVISIBLE; bubble.visibility = View.INVISIBLE
        scope.launch {
            delay(450)
            val shot = withContext(Dispatchers.Default) { grab() }
            panel?.visibility = View.VISIBLE; bubble.visibility = View.VISIBLE
            answer.text = if (shot == null) "Thinking… (couldn't capture the screen this time)" else "Thinking…"
            val a = withContext(Dispatchers.IO) { Termux.ask(q, shot, session) }
            if (a.ok) { session = a.session ?: session; answer.text = a.text; input.setText("") }
            else answer.text = if (a.needsLogin) "Claude needs you to log in again. Open Onyx Bubble and tap \"Log in to Claude\"." else a.text
            answerCache = answer.text
            sendBtn.isEnabled = true
        }
    }

    private fun smallBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(ink); textSize = 15f; setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        running = false
        scope.cancel()
        try { panel?.let { wm.removeView(it) } } catch (e: Exception) {}
        try { wm.removeView(bubble) } catch (e: Exception) {}
        display?.release(); projection?.stop(); reader?.close()
        super.onDestroy()
    }
}
