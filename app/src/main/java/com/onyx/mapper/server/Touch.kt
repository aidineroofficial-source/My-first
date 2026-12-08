package com.onyx.mapper.server

import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.Method

/** Calls the system's injectInputEvent (allowed because we run as the ADB shell user). */
class Injector {
    private val target: Any
    private val method: Method

    init {
        var t: Any? = null
        var m: Method? = null
        try {
            val c = Class.forName("android.hardware.input.InputManagerGlobal") // Android 14+
            t = c.getMethod("getInstance").invoke(null)
            m = c.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        } catch (_: Throwable) {}
        if (t == null || m == null) {
            val c = Class.forName("android.hardware.input.InputManager")
            t = c.getDeclaredMethod("getInstance").invoke(null)
            m = c.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        }
        target = t!!
        method = m!!
    }

    fun inject(e: InputEvent): Boolean = try {
        method.invoke(target, e, 0) as Boolean // 0 = async: never wait on the game
    } catch (t: Throwable) { false }
}

/** Up to 10 virtual fingers, sent as one proper multi-touch stream (like a real screen). */
class Touch(private val inj: Injector) {
    private class P(val id: Int, var x: Float, var y: Float)
    private val ptrs = ArrayList<P>()
    private var downTime = 0L
    private val deviceId: Int = run {
        var id = 0
        try {
            for (d in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(d) ?: continue
                if (dev.sources and InputDevice.SOURCE_TOUCHSCREEN == InputDevice.SOURCE_TOUCHSCREEN) { id = d; break }
            }
        } catch (_: Throwable) {}
        id
    }

    @Synchronized fun down(x: Float, y: Float): Int {
        var id = 0
        while (ptrs.any { it.id == id }) id++
        if (id >= 10) return -1
        ptrs.add(P(id, x, y))
        val now = SystemClock.uptimeMillis()
        if (ptrs.size == 1) {
            downTime = now
            send(MotionEvent.ACTION_DOWN, now)
        } else {
            send(MotionEvent.ACTION_POINTER_DOWN or ((ptrs.size - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), now)
        }
        return id
    }

    @Synchronized fun move(id: Int, x: Float, y: Float) {
        val p = ptrs.firstOrNull { it.id == id } ?: return
        if (p.x == x && p.y == y) return
        p.x = x; p.y = y
        send(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
    }

    private var dirty = false

    /** Update a finger without sending yet; flush() sends one MOVE for all fingers (like a real panel scan). */
    @Synchronized fun set(id: Int, x: Float, y: Float) {
        val p = ptrs.firstOrNull { it.id == id } ?: return
        if (p.x == x && p.y == y) return
        p.x = x; p.y = y; dirty = true
    }

    @Synchronized fun flush() {
        if (!dirty || ptrs.isEmpty()) { dirty = false; return }
        dirty = false
        send(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
    }

    @Synchronized fun up(id: Int) {
        val i = ptrs.indexOfFirst { it.id == id }
        if (i < 0) return
        val now = SystemClock.uptimeMillis()
        if (dirty) { dirty = false; send(MotionEvent.ACTION_MOVE, now) } // land pending moves first
        if (ptrs.size == 1) send(MotionEvent.ACTION_UP, now)
        else send(MotionEvent.ACTION_POINTER_UP or (i shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), now)
        ptrs.removeAt(i)
    }

    @Synchronized fun releaseAll() {
        while (ptrs.isNotEmpty()) up(ptrs.last().id)
    }

    private fun send(action: Int, now: Long) {
        val n = ptrs.size
        val props = Array(n) { i -> MotionEvent.PointerProperties().apply { id = ptrs[i].id; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(n) { i -> MotionEvent.PointerCoords().apply { x = ptrs[i].x; y = ptrs[i].y; pressure = 1f; size = 0.05f } }
        val ev = MotionEvent.obtain(downTime, now, action, n, props, coords, 0, 0, 1f, 1f,
            deviceId, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        inj.inject(ev)
        ev.recycle()
    }
}
