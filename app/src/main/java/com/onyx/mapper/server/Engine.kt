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
        /** Camera mode: "stick" = finger follows the stick like the left joystick (default); "swipe" = continuous drag. */
        val mode: String = o.optString("m", "swipe")
        var pid = -1
        var pressed = false
        var camX = 0f
        var camY = 0f
        var lastActive = 0L
        var lastUp = 0L
        var tx = 0f; var ty = 0f      // where the finger should be
        var fx = 0f; var fy = 0f      // where the finger is (eased toward the target)
        var sx = 0f; var sy = 0f      // smoothed stick
        var bx = 0f; var by = 0f      // camera base point (finger = base + stick offset)
        var peak = 0f                 // strongest push since the finger went down
        var lockout = false           // lifted on release; wait for the stick to settle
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

    /** Joystick: on input, set the target; the 250 Hz loop glides the finger there like a real thumb. */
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
                e.tx = cx + x / mag * s * rad
                e.ty = cy + y / mag * s * rad
                if (e.pid < 0) {
                    e.pid = touch.down(cx, cy)
                    e.fx = cx; e.fy = cy
                }
            } else if (e.pid >= 0) {
                touch.up(e.pid); e.pid = -1
            }
        }
    }

    private var lastTickNs = 0L

    @Synchronized private fun tick() {
        val nowNs = System.nanoTime()
        val dt = if (lastTickNs == 0L) 0.004f else ((nowNs - lastTickNs) / 1e9f).coerceIn(0.0005f, 0.05f)
        lastTickNs = nowNs
        val now = SystemClock.uptimeMillis()
        val kFinger = 1f - kotlin.math.exp(-dt / 0.007f).toFloat()   // ~7 ms glide: smooth, still instant-feeling
        val kStick = 1f - kotlin.math.exp(-dt / 0.012f).toFloat()    // filters coarse Bluetooth stick steps

        for (e in els) {
            when (e.type) {
                "stick" -> if (e.pid >= 0) {
                    e.fx += (e.tx - e.fx) * kFinger
                    e.fy += (e.ty - e.fy) * kFinger
                    touch.set(e.pid, e.fx, e.fy)
                }
                "cam" -> if (e.mode == "stick") tickCamStick(e, dt, kFinger) else tickCam(e, dt, now, kStick)
            }
        }
        touch.flush() // one MOVE carrying every finger, every 4 ms
    }

    /**
     * Camera in stick mode (hybrid):
     *  - finger = base + stick offset, gliding like the left joystick (precise aiming)
     *  - pushed past ~85%, the base keeps sliding that way → the camera keeps turning while held
     *  - out of room: a new finger lands on the far side BEFORE the old one lifts (no gap, no chop)
     *  - stick snapping back: lift at once so the camera stays where you left it
     */
    private fun tickCamStick(e: El, dt: Float, kFinger: Float) {
        val x = axes[e.ax] ?: 0f
        val y = axes[e.ay] ?: 0f
        val mag = hypot(x, y)
        val s = shaped(mag)
        val cx = e.x * screenW
        val cy = e.y * screenH
        val hw = e.w * screenW / 2f
        val hh = e.h * screenH / 2f

        if (!enabled || s <= 0f) {
            if (e.pid >= 0) { touch.up(e.pid); e.pid = -1 }
            e.lockout = false; e.peak = 0f
            return
        }
        if (e.lockout) return
        val dx = x / mag; val dy = y / mag
        val radius = minOf(hw, hh) * 0.55f

        if (e.pid < 0) {
            // Start a bit behind center (opposite the push) to leave room to travel.
            e.bx = cx - dx * hw * 0.35f; e.by = cy - dy * hh * 0.35f
            e.fx = e.bx; e.fy = e.by
            e.pid = touch.down(e.bx, e.by)
            e.peak = 0f
        }

        // Released: the stick is springing back toward center — lift now so the view doesn't swing back.
        if (e.peak > 0.45f && s < e.peak - 0.38f) {
            touch.up(e.pid); e.pid = -1; e.lockout = true
            return
        }
        e.peak = maxOf(e.peak, s)

        // Near the edge of the stick: keep turning by sliding the base.
        if (s > 0.85f) {
            val push = (s - 0.85f) / 0.15f
            val speed = e.sens * screenW * 0.9f * push
            e.bx += dx * speed * dt; e.by += dy * speed * dt
        }
        e.tx = e.bx + dx * s * radius
        e.ty = e.by + dy * s * radius
        e.fx += (e.tx - e.fx) * kFinger
        e.fy += (e.ty - e.fy) * kFinger

        if (e.fx < cx - hw || e.fx > cx + hw || e.fy < cy - hh || e.fy > cy + hh) {
            // Out of room: land a new finger on the far side first, then lift the old one.
            val nx = (cx - dx * hw * 0.8f).coerceIn(cx - hw, cx + hw)
            val ny = (cy - dy * hh * 0.8f).coerceIn(cy - hh, cy + hh)
            val old = e.pid
            e.pid = touch.down(nx, ny)
            touch.up(old)
            e.bx = nx - dx * s * radius; e.by = ny - dy * s * radius
            e.fx = nx; e.fy = ny
            return
        }
        touch.set(e.pid, e.fx, e.fy)
    }

    /**
     * Camera (swipe, the original feel): the finger drags at a speed set by the smoothed stick, so the view
     * keeps turning while you hold it. Smoothness fixes:
     *  - the finger starts in the camera area but may travel almost the whole screen → far fewer re-grips
     *  - re-grip lands the new finger BEFORE lifting the old one → the game never sees "no finger"
     *  - one batched move every 4 ms from a filtered stick → constant speed at every angle
     */
    private fun tickCam(e: El, dt: Float, now: Long, kStick: Float) {
        val rx = axes[e.ax] ?: 0f
        val ry = axes[e.ay] ?: 0f
        e.sx += (rx - e.sx) * kStick
        e.sy += (ry - e.sy) * kStick
        val x = e.sx; val y = e.sy
        val mag = hypot(x, y)
        val s = shaped(mag, 1.6f)
        val cx = e.x * screenW
        val cy = e.y * screenH
        val hw = e.w * screenW / 2f
        val hh = e.h * screenH / 2f
        val mx = screenW * 0.02f; val my = screenH * 0.03f   // travel limits: nearly the whole screen
        if (enabled && s > 0f && hypot(rx, ry) > deadzone * 0.8f) {
            e.lastActive = now
            val dx = x / mag; val dy = y / mag
            if (e.pid < 0) {
                // Start on the far side of the camera area from where we're heading: longest run.
                e.camX = (cx - dx * hw * 0.8f); e.camY = (cy - dy * hh * 0.8f)
                e.pid = touch.down(e.camX, e.camY)
                return
            }
            val speed = e.sens * screenW * 1.1f * s
            e.camX += dx * speed * dt
            e.camY += dy * speed * dt
            if (e.camX < mx || e.camX > screenW - mx || e.camY < my || e.camY > screenH - my) {
                // Out of screen: new finger first, then lift the old one — no gap.
                val nx = (cx - dx * hw * 0.8f).coerceIn(mx, screenW - mx)
                val ny = (cy - dy * hh * 0.8f).coerceIn(my, screenH - my)
                val old = e.pid
                e.pid = touch.down(nx, ny)
                touch.up(old)
                e.camX = nx; e.camY = ny
            } else {
                touch.set(e.pid, e.camX, e.camY)
            }
        } else if (e.pid >= 0 && now - e.lastActive > 40) {
            touch.up(e.pid); e.pid = -1; e.lastUp = now
            e.sx = 0f; e.sy = 0f
        }
    }

    // ---------------- loops ----------------

    fun start() {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val period = 4_000_000L
            var next = System.nanoTime()
            while (true) {
                try { tick() } catch (t: Throwable) { Server.log("tick: $t") }
                next += period
                var wait = next - System.nanoTime()
                if (wait < -period) { next = System.nanoTime(); wait = 0 } // fell behind: resync, don't burst
                if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait)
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
