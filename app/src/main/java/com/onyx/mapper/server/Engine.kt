package com.onyx.mapper.server

import android.os.Process
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Turns controller state into touches.
 *  btn   = hold a finger on a spot while a button / trigger / d-pad direction is held
 *  stick = virtual on-screen joystick (movement): finger goes down at the center and follows the stick
 *  cam   = look/aim: a finger drags across the screen at a speed set by the stick, re-centering
 *          when it reaches the edge of its area (runs on a 250 Hz loop so camera motion is smooth)
 */
class Engine(val touch: Touch) {
    var link: AppLink? = null
    var pads: PadManager? = null

    @Volatile var enabled = true
    @Volatile var learn = false
    @Volatile var grab = true
    @Volatile var fgPkg = ""
    @Volatile var screenW = 2400f
    @Volatile var screenH = 1080f

    class El(o: JSONObject) {
        val type: String = o.optString("t")
        val bind: String = o.optString("b")
        val x = o.optDouble("x", 0.5).toFloat()
        val y = o.optDouble("y", 0.5).toFloat()
        val r = o.optDouble("r", 0.05).toFloat()
        val w = o.optDouble("w", 0.4).toFloat()
        val h = o.optDouble("h", 0.5).toFloat()
        val ax = o.optInt("ax", 0)
        val ay = o.optInt("ay", 1)
        val sens = o.optDouble("s", 1.0).toFloat()
        var pid = -1
        var pressed = false
        var camX = 0f
        var camY = 0f
        var lastActive = 0L
        var lastUp = 0L
    }

    private val keys = HashSet<Int>()
    private val axes = HashMap<Int, Float>()
    private val learnLatch = HashSet<Int>()
    private var profiles = JSONObject()
    private var els: List<El> = emptyList()
    private var deadzone = 0.12f
    @Volatile private var stateDirty = false

    // ---------------- profiles ----------------

    fun loadProfiles() {
        try { profiles = JSONObject(File(Server.PROFILES).readText()) } catch (_: Exception) {}
    }

    @Synchronized fun setProfiles(p: JSONObject) {
        profiles = p
        try { File(Server.PROFILES).writeText(p.toString()) } catch (_: Exception) {}
        select(fgPkg)
    }

    @Synchronized private fun select(pkg: String) {
        resetTouches()
        val prof = profiles.optJSONObject(pkg)
        val arr = prof?.optJSONArray("els") ?: JSONArray()
        deadzone = prof?.optDouble("dz", 0.12)?.toFloat() ?: 0.12f
        els = (0 until arr.length()).map { El(arr.getJSONObject(it)) }
    }

    @Synchronized fun changeEnabled(on: Boolean) { enabled = on; resetTouches() }

    fun changeGrab(on: Boolean) {
        if (grab == on) return
        grab = on
        synchronized(this) { resetTouches() }
        pads?.reopen()
    }

    private fun resetTouches() {
        touch.releaseAll()
        for (e in els) { e.pid = -1; e.pressed = false }
    }

    @Synchronized fun padGone() { keys.clear(); axes.clear(); resetTouches() }

    // ---------------- input ----------------

    @Synchronized fun onKey(code: Int, down: Boolean) {
        if (down == keys.contains(code)) return
        if (down) keys.add(code) else keys.remove(code)
        if (down && learn) link?.sendRaw("K$code")
        stateDirty = true
        applyButtons()
    }

    @Synchronized fun onAbs(code: Int, v: Float) {
        axes[code] = v
        if (learn) {
            if (abs(v) > 0.6f && learnLatch.add(code)) link?.sendRaw("A$code${if (v > 0) "+" else "-"}")
            else if (abs(v) < 0.3f) learnLatch.remove(code)
        }
        stateDirty = true
        applyButtons()
    }

    @Synchronized fun onSync() { applySticks() }

    private fun pressed(bind: String): Boolean {
        if (bind.length < 2) return false
        return when (bind[0]) {
            'K' -> bind.substring(1).toIntOrNull()?.let { keys.contains(it) } ?: false
            'A' -> {
                val code = bind.substring(1, bind.length - 1).toIntOrNull() ?: return false
                val v = axes[code] ?: 0f
                if (bind.last() == '+') v > 0.5f else v < -0.5f
            }
            else -> false
        }
    }

    private fun applyButtons() {
        for (e in els) {
            if (e.type != "btn") continue
            val p = enabled && pressed(e.bind)
            if (p == e.pressed) continue
            e.pressed = p
            if (p) e.pid = touch.down(e.x * screenW, e.y * screenH)
            else if (e.pid >= 0) { touch.up(e.pid); e.pid = -1 }
        }
    }

    private fun shaped(mag: Float, curve: Float = 1f): Float {
        if (mag <= deadzone) return 0f
        return ((mag - deadzone) / (1f - deadzone)).coerceIn(0f, 1f).pow(curve)
    }

    private fun applySticks() {
        for (e in els) {
            if (e.type != "stick") continue
            val x = axes[e.ax] ?: 0f
            val y = axes[e.ay] ?: 0f
            val mag = hypot(x, y)
            val s = shaped(mag)
            val cx = e.x * screenW
            val cy = e.y * screenH
            if (enabled && s > 0f) {
                val rad = e.r * screenW
                val px = cx + x / mag * s * rad
                val py = cy + y / mag * s * rad
                if (e.pid < 0) e.pid = touch.down(cx, cy)
                touch.move(e.pid, px, py)
            } else if (e.pid >= 0) {
                touch.up(e.pid); e.pid = -1
            }
        }
    }

    private var lastTickNs = 0L

    @Synchronized private fun tickCamera() {
        val nowNs = System.nanoTime()
        val dt = if (lastTickNs == 0L) 0.004f else ((nowNs - lastTickNs) / 1e9f).coerceAtMost(0.05f)
        lastTickNs = nowNs
        val now = SystemClock.uptimeMillis()
        for (e in els) {
            if (e.type != "cam") continue
            val x = axes[e.ax] ?: 0f
            val y = axes[e.ay] ?: 0f
            val mag = hypot(x, y)
            val s = shaped(mag, 1.6f)
            val cx = e.x * screenW
            val cy = e.y * screenH
            val hw = e.w * screenW / 2f
            val hh = e.h * screenH / 2f
            if (enabled && s > 0f) {
                e.lastActive = now
                if (e.pid < 0) {
                    if (now - e.lastUp >= 12) { e.camX = cx; e.camY = cy; e.pid = touch.down(cx, cy) }
                    continue
                }
                val speed = e.sens * screenW * 1.1f * s // px per second at full tilt
                e.camX += x / mag * speed * dt
                e.camY += y / mag * speed * dt
                if (e.camX < cx - hw || e.camX > cx + hw || e.camY < cy - hh || e.camY > cy + hh) {
                    touch.up(e.pid); e.pid = -1; e.lastUp = now   // hit the edge: lift and re-center
                } else {
                    touch.move(e.pid, e.camX, e.camY)
                }
            } else if (e.pid >= 0 && now - e.lastActive > 60) {
                touch.up(e.pid); e.pid = -1; e.lastUp = now
            }
        }
    }

    // ---------------- loops ----------------

    fun start() {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            while (true) {
                try { tickCamera() } catch (t: Throwable) { Server.log("tick: $t") }
                try { Thread.sleep(4) } catch (_: InterruptedException) {}
            }
        }, "cam-tick").start()

        Thread({
            var n = 0
            while (true) {
                try { pollScreen() } catch (_: Throwable) {}
                if (n % 3 == 0) try { pollForeground() } catch (_: Throwable) {}
                n++
                try { Thread.sleep(400) } catch (_: InterruptedException) {}
            }
        }, "watch").start()

        Thread({
            while (true) {
                if (stateDirty && link?.watch == true) { stateDirty = false; link?.sendState(stateJson()) }
                try { Thread.sleep(33) } catch (_: InterruptedException) {}
            }
        }, "state").start()
    }

    private fun pollScreen() {
        val dmg = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val inst = dmg.getMethod("getInstance").invoke(null)
        val info = dmg.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(inst, 0) ?: return
        val w = info.javaClass.getField("logicalWidth").getInt(info)
        val h = info.javaClass.getField("logicalHeight").getInt(info)
        if (w > 0 && h > 0 && (w.toFloat() != screenW || h.toFloat() != screenH)) {
            synchronized(this) { resetTouches(); screenW = w.toFloat(); screenH = h.toFloat() }
        }
    }

    private val pkgRe = Regex("u\\d+ ([A-Za-z0-9_.]+)/")

    private fun pollForeground() {
        val p = ProcessBuilder("sh", "-c", "dumpsys activity activities | grep -m1 topResumedActivity").start()
        val line = p.inputStream.bufferedReader().readText()
        p.waitFor()
        val pkg = pkgRe.find(line)?.groupValues?.get(1) ?: return
        if (pkg == "com.onyx.mapper") return // our own settings screen doesn't change the game profile
        if (pkg != fgPkg) {
            fgPkg = pkg
            select(pkg)
            link?.sendStatus()
        }
    }

    @Synchronized fun stateJson(): JSONObject {
        val k = JSONArray(); for (c in keys) k.put(c)
        val a = JSONObject(); for ((c, v) in axes) a.put(c.toString(), v.toDouble())
        return JSONObject().put("type", "state").put("k", k).put("a", a)
    }
}
