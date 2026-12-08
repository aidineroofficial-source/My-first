package com.onyx.mapper

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

object Theme {
    val BG = Color.parseColor("#09090E")
    val CARD = Color.parseColor("#13131B")
    val STROKE = Color.parseColor("#24243A")
    val TEXT = Color.parseColor("#F4F4FA")
    val DIM = Color.parseColor("#8A8AA3")
    val VIOLET = Color.parseColor("#8B5CF6")
    val CYAN = Color.parseColor("#22D3EE")
    val GREEN = Color.parseColor("#34D399")
    val RED = Color.parseColor("#F87171")

    fun dp(ctx: Context, v: Float) = v * ctx.resources.displayMetrics.density

    fun card(ctx: Context, radius: Float = 22f) = GradientDrawable().apply {
        setColor(CARD); cornerRadius = dp(ctx, radius); setStroke(dp(ctx, 1f).toInt(), STROKE)
    }

    fun accent(ctx: Context, radius: Float = 18f) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(VIOLET, CYAN)
    ).apply { cornerRadius = dp(ctx, radius) }

    fun pill(ctx: Context, color: Int, radius: Float = 14f) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(ctx, radius)
    }
}

/** Human names for what the engine reports. Linux gamepad codes, as the Vader 5 Pro sends them over Bluetooth. */
object Labels {
    private val fallbackKeys = mapOf(
        304 to "A", 305 to "B", 306 to "C", 307 to "X", 308 to "Y", 309 to "Z",
        310 to "LB", 311 to "RB", 312 to "LT", 313 to "RT", 314 to "VIEW", 315 to "MENU",
        316 to "HOME", 317 to "L3", 318 to "R3", 544 to "↑", 545 to "↓", 546 to "←", 547 to "→",
        158 to "BACK", 172 to "HOME", 139 to "MENU"
    )
    private val pretty = mapOf(
        "BUTTON_A" to "A", "BUTTON_B" to "B", "BUTTON_C" to "C", "BUTTON_X" to "X", "BUTTON_Y" to "Y", "BUTTON_Z" to "Z",
        "BUTTON_L1" to "LB", "BUTTON_R1" to "RB", "BUTTON_L2" to "LT", "BUTTON_R2" to "RT",
        "BUTTON_THUMBL" to "L3", "BUTTON_THUMBR" to "R3", "BUTTON_SELECT" to "VIEW", "BUTTON_START" to "MENU",
        "BUTTON_MODE" to "HOME", "BACK" to "BACK", "HOME" to "HOME", "MENU" to "MENU",
        "DPAD_UP" to "↑", "DPAD_DOWN" to "↓", "DPAD_LEFT" to "←", "DPAD_RIGHT" to "→"
    )

    private fun keyNames(): JSONObject = Link.status.optJSONObject("kn") ?: JSONObject()
    private fun axisNames(): JSONObject = Link.status.optJSONObject("an") ?: JSONObject()
    fun axisName(code: Int): String = axisNames().optString(code.toString())

    fun of(bind: String): String {
        if (bind.isEmpty()) return "?"
        if (bind[0] == 'K') {
            val c = bind.substring(1).toIntOrNull() ?: return bind
            val n = keyNames().optString(c.toString())
            if (n.isNotEmpty()) return pretty[n] ?: n.removePrefix("BUTTON_")
            return fallbackKeys[c] ?: if (c in 0x2c0..0x2ff) "P${c - 0x2c0 + 1}" else "K$c"
        }
        if (bind[0] == 'A' && bind.length >= 3) {
            val c = bind.substring(1, bind.length - 1).toIntOrNull() ?: return bind
            val plus = bind.last() == '+'
            when (axisName(c)) {
                "LTRIGGER", "BRAKE" -> return "LT"
                "RTRIGGER", "GAS" -> return "RT"
                "HAT_X" -> return if (plus) "→" else "←"
                "HAT_Y" -> return if (plus) "↓" else "↑"
            }
            return when (c) {
                16 -> if (plus) "→" else "←"
                17 -> if (plus) "↓" else "↑"
                10, 2 -> "LT"
                9, 5 -> "RT"
                else -> "AX$c${if (plus) "+" else "−"}"
            }
        }
        return bind
    }

    /** Which code goes with this one to make a stick (X↔Y, Z↔RZ, RX↔RY), using the pad's real layout. */
    fun stickPair(code: Int): Pair<Int, Int> {
        val partner = mapOf("X" to "Y", "Y" to "X", "Z" to "RZ", "RZ" to "Z", "RX" to "RY", "RY" to "RX")
        val n = axisName(code)
        val pn = partner[n]
        if (pn != null) {
            val an = axisNames()
            for (k in an.keys()) if (an.optString(k) == pn) {
                val other = k.toInt()
                val horizontal = n == "X" || n == "Z" || n == "RX"
                return if (horizontal) code to other else other to code
            }
        }
        return when (code) { 0, 1 -> 0 to 1; 3, 4 -> 3 to 4; 2, 5 -> 2 to 5; else -> if (code % 2 == 0) code to code + 1 else code - 1 to code }
    }

    fun isTriggerOrHat(code: Int): Boolean = axisName(code) in setOf("LTRIGGER", "RTRIGGER", "BRAKE", "GAS", "HAT_X", "HAT_Y")

    fun stickName(ax: Int): String = when (axisName(ax)) {
        "X", "Y" -> "L-STICK"
        "Z", "RZ", "RX", "RY" -> "R-STICK"
        else -> when (ax) { 0, 1 -> "L-STICK"; 3, 4, 2, 5 -> "R-STICK"; else -> "STICK" }
    }

    /** Raw code Android calls `name` (e.g. BUTTON_A), or the usual default. */
    fun codeFor(name: String, def: Int): Int {
        val kn = keyNames()
        for (k in kn.keys()) if (kn.optString(k) == name) return k.toInt()
        return def
    }

    fun axisFor(vararg names: String): Int? {
        val an = axisNames()
        for (n in names) for (k in an.keys()) if (an.optString(k) == n) return k.toInt()
        return null
    }
}

/** Saved layouts, one per game package. */
object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("onyx", Context.MODE_PRIVATE)

    fun token(ctx: Context): String {
        val p = prefs(ctx)
        p.getString("token", null)?.let { return it }
        val b = ByteArray(12); SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        p.edit().putString("token", t).apply()
        return t
    }

    fun profiles(ctx: Context): JSONObject =
        try { JSONObject(prefs(ctx).getString("profiles", "{}")!!) } catch (_: Exception) { JSONObject() }

    fun saveProfiles(ctx: Context, p: JSONObject) {
        prefs(ctx).edit().putString("profiles", p.toString()).apply()
        Link.send(JSONObject().put("type", "profiles").put("data", p))
    }

    fun profile(ctx: Context, pkg: String): JSONObject =
        profiles(ctx).optJSONObject(pkg) ?: JSONObject().put("els", JSONArray())

    fun putProfile(ctx: Context, pkg: String, prof: JSONObject) {
        val all = profiles(ctx); all.put(pkg, prof); saveProfiles(ctx, all)
    }

    fun deleteProfile(ctx: Context, pkg: String) {
        val all = profiles(ctx); all.remove(pkg); saveProfiles(ctx, all)
    }

    fun flag(ctx: Context, key: String, def: Boolean) = prefs(ctx).getBoolean(key, def)
    fun setFlag(ctx: Context, key: String, v: Boolean) = prefs(ctx).edit().putBoolean(key, v).apply()

    /** The command run as the shell user (by Shizuku, or inside `adb shell`). Waits until the engine says it's listening. */
    /** Run as the shell user (by Shizuku, or inside `adb shell`). Stops the old engine by its saved PID — never by name. */
    fun shellStartCommand(ctx: Context): String {
        val t = token(ctx)
        val d = "/data/local/tmp"
        return "echo '[1] stopping old engine'; P=\$(cat $d/onyx_mapper.pid 2>/dev/null); [ -n \"\$P\" ] && grep -q onyx /proc/\$P/cmdline 2>/dev/null && kill \$P; " +
            "appops set com.onyx.mapper SYSTEM_ALERT_WINDOW allow; rm -f $d/onyx_mapper.log $d/onyx_mapper.out; " +
            "APK=\$(pm path com.onyx.mapper | head -1 | cut -d: -f2); echo \"[2] apk: \$APK\"; " +
            "CLASSPATH=\$APK nohup app_process / com.onyx.mapper.server.Server $t >$d/onyx_mapper.out 2>&1 & " +
            "echo \"[3] launched pid \$!\"; " +
            "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16; do sleep 0.5; grep -q listening $d/onyx_mapper.log 2>/dev/null && break; done; " +
            "echo '[4] engine output:'; cat $d/onyx_mapper.out 2>/dev/null; echo '[5] engine log:'; cat $d/onyx_mapper.log 2>/dev/null; " +
            "echo '[6] running:'; ps -A -o PID,ARGS 2>/dev/null | grep app_proces[s]"
    }

    fun activationCommand(ctx: Context): String {
        // Same steps as Shizuku, sent through adb (single quotes keep Termux from touching the $ signs).
        val cmd = shellStartCommand(ctx).replace("'", "'\\''")
        return "adb connect 127.0.0.1:5555 >/dev/null; adb -s 127.0.0.1:5555 shell '$cmd'"
    }
}

/** Connection to the engine. Reconnects on its own; listeners get messages on the main thread. */
object Link {
    @Volatile var connected = false; private set
    @Volatile var status: JSONObject = JSONObject(); private set
    val listeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val tx = Executors.newSingleThreadExecutor()
    @Volatile private var out: BufferedWriter? = null
    @Volatile private var started = false
    private lateinit var app: Context

    fun start(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        Thread({ loop() }, "onyx-link").start()
    }

    private fun loop() {
        while (true) {
            try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", 27199), 800)
                s.tcpNoDelay = true
                val w = BufferedWriter(OutputStreamWriter(s.getOutputStream()))
                w.write(JSONObject().put("auth", Store.token(app)).toString()); w.newLine(); w.flush()
                out = w
                send(JSONObject().put("type", "profiles").put("data", Store.profiles(app)))
                send(JSONObject().put("type", "grab").put("on", Store.flag(app, "grab", true)))
                val r = s.getInputStream().bufferedReader()
                while (true) {
                    val line = r.readLine() ?: break
                    val m = try { JSONObject(line) } catch (_: Exception) { continue }
                    if (m.optString("type") == "status") { status = m; setConnected(true) }
                    main.post { for (l in listeners) l(m) }
                }
                s.close()
            } catch (_: Exception) {}
            out = null
            setConnected(false)
            try { Thread.sleep(1000) } catch (_: InterruptedException) {}
        }
    }

    private fun setConnected(v: Boolean) {
        if (connected == v) return
        connected = v
        val m = JSONObject().put("type", "link").put("on", v)
        main.post { for (l in listeners) l(m) }
    }

    fun send(o: JSONObject) {
        tx.execute {
            val w = out ?: return@execute
            try { w.write(o.toString()); w.newLine(); w.flush() } catch (_: Exception) {}
        }
    }

    fun fg(): String = status.optString("fg")
}
