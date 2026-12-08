package com.onyx.stream.host

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.onyx.stream.common.Proto
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var ipField: EditText
    private lateinit var statusText: TextView
    private lateinit var foundBox: LinearLayout
    private lateinit var startBtn: Button
    private lateinit var q1080: RadioButton
    private lateinit var q720: RadioButton
    private lateinit var b10: RadioButton
    private lateinit var b20: RadioButton
    private lateinit var b35: RadioButton
    private lateinit var audioBox: CheckBox
    private val found = LinkedHashMap<String, String>()

    @Volatile private var discSock: DatagramSocket? = null
    private var mcLock: WifiManager.MulticastLock? = null

    private val bg = Color.parseColor("#0B0B10")
    private val accent = Color.parseColor("#8B5CF6")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        fun label(t: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; setTextColor(Color.WHITE)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(14), 0, dp(6))
        }
        col.addView(label("ONYX STREAM", 26f, true))
        col.addView(TextView(this).apply {
            text = "Play phone games on your TV. Pair your controller to this phone, open Onyx Stream TV on the TV, then pick it below."
            setTextColor(Color.LTGRAY); textSize = 14f
        })

        col.addView(label("TVs found on your Wi-Fi", 16f, true))
        foundBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        foundBox.addView(TextView(this).apply {
            text = "Searching… (open Onyx Stream TV on the TV)"; setTextColor(Color.GRAY)
        })
        col.addView(foundBox)

        col.addView(label("TV address", 16f, true))
        ipField = EditText(this).apply {
            hint = "e.g. 192.168.1.50"; setText(prefs.getString("ip", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        col.addView(ipField)

        col.addView(label("Picture", 16f, true))
        q1080 = radio("1080p — sharpest"); q720 = radio("720p — lightest on Wi-Fi")
        col.addView(group(q1080, q720))
        if (prefs.getInt("q", 1080) == 720) q720.isChecked = true else q1080.isChecked = true

        col.addView(label("Bitrate", 16f, true))
        b10 = radio("10 Mbps"); b20 = radio("20 Mbps (recommended)"); b35 = radio("35 Mbps")
        col.addView(group(b10, b20, b35))
        when (prefs.getInt("br", 20)) { 10 -> b10.isChecked = true; 35 -> b35.isChecked = true; else -> b20.isChecked = true }

        audioBox = CheckBox(this).apply {
            text = "Send game sound to the TV"; setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("audio", true)
        }
        col.addView(audioBox)

        startBtn = Button(this).apply {
            text = "Start streaming"; textSize = 18f
            setBackgroundColor(accent); setTextColor(Color.WHITE)
            setOnClickListener { onStartClicked() }
        }
        col.addView(startBtn, LinearLayout.LayoutParams(-1, dp(60)).apply { topMargin = dp(20) })

        statusText = label("", 14f)
        statusText.setTextColor(Color.LTGRAY)
        col.addView(statusText)

        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(col) })
        ui.post(tick)
    }

    private fun radio(t: String) = RadioButton(this).apply { text = t; setTextColor(Color.WHITE); id = View.generateViewId() }
    private fun group(vararg r: RadioButton) = RadioGroup(this).apply { r.forEach { addView(it) } }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val tick = object : Runnable {
        override fun run() {
            statusText.text = StreamService.status
            startBtn.text = if (StreamService.running) "Stop streaming" else "Start streaming"
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); startDiscovery() }
    override fun onPause() { super.onPause(); stopDiscovery() }

    // ---------- discovery ----------

    private fun startDiscovery() {
        if (discSock != null) return
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            mcLock = wm?.createMulticastLock("onyx-disc")?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
        Thread {
            try {
                val s = DatagramSocket(null).apply {
                    reuseAddress = true; broadcast = true; soTimeout = 1000
                    bind(InetSocketAddress(Proto.DISCOVERY_PORT))
                }
                discSock = s
                val buf = ByteArray(512)
                val pk = DatagramPacket(buf, buf.size)
                while (discSock === s) {
                    try { pk.length = buf.size; s.receive(pk) } catch (_: java.net.SocketTimeoutException) { continue }
                    if (!Proto.isOurs(buf, pk.length) || Proto.type(buf) != Proto.T_BEACON) continue
                    val name = String(buf, 4, pk.length - 4, Charsets.UTF_8)
                    val addr = pk.address.hostAddress ?: continue
                    ui.post { addFound(addr, name) }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun stopDiscovery() {
        val s = discSock; discSock = null
        try { s?.close() } catch (_: Exception) {}
        try { mcLock?.release() } catch (_: Exception) {}
    }

    private fun addFound(addr: String, name: String) {
        if (found.containsKey(addr)) return
        if (found.isEmpty()) foundBox.removeAllViews()
        found[addr] = name
        foundBox.addView(Button(this).apply {
            text = "$name  ($addr)"; isAllCaps = false
            setOnClickListener { ipField.setText(addr) }
        })
        if (ipField.text.isBlank()) ipField.setText(addr)
    }

    // ---------- start / stop ----------

    private fun onStartClicked() {
        if (StreamService.running) {
            startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            return
        }
        val ip = ipField.text.toString().trim()
        if (ip.isEmpty()) { statusText.text = "Pick your TV above or type its address."; return }
        getPreferences(MODE_PRIVATE).edit()
            .putString("ip", ip)
            .putInt("q", if (q720.isChecked) 720 else 1080)
            .putInt("br", if (b10.isChecked) 10 else if (b35.isChecked) 35 else 20)
            .putBoolean("audio", audioBox.isChecked)
            .apply()

        val need = ArrayList<String>()
        if (audioBox.isChecked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 2) return
        if (resultCode != RESULT_OK || data == null) { statusText.text = "Screen capture wasn't allowed."; return }
        val p = getPreferences(MODE_PRIVATE)
        val is720 = p.getInt("q", 1080) == 720
        val i = Intent(this, StreamService::class.java)
            .putExtra("code", resultCode)
            .putExtra("data", data)
            .putExtra("ip", p.getString("ip", ""))
            .putExtra("maxW", if (is720) 1280 else 1920)
            .putExtra("maxH", if (is720) 720 else 1080)
            .putExtra("bitrate", p.getInt("br", 20) * 1_000_000)
            .putExtra("audio", p.getBoolean("audio", true))
        startForegroundService(i)
        statusText.text = "Starting… now switch to your game."
    }
}
