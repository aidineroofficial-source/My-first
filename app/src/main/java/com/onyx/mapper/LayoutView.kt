package com.onyx.mapper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws a game layout over the screen.
 * Edit mode: drag to move, pinch (or drag the handle) to resize, tap to select + remap.
 * Elements waiting for a controller press pulse; freshly mapped ones flash.
 * Hint mode: faint labels while you play.
 */
@SuppressLint("ViewConstructor")
class LayoutView(ctx: Context, private val edit: Boolean) : View(ctx) {
    val els = ArrayList<JSONObject>()
    var selected: JSONObject? = null
        set(v) { field = v; onSelect(v); invalidate() }
    var awaiting: JSONObject? = null
        set(v) { field = v; animate(); invalidate() }
    var onSelect: (JSONObject?) -> Unit = {}
    var onTapElement: (JSONObject) -> Unit = {}

    private val d = ctx.resources.displayMetrics.density
    private val flashes = HashMap<JSONObject, Long>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); color = Color.WHITE
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    private var mode = 0 // 0 none, 1 move, 2 resize, 3 pinch
    private var offX = 0f
    private var offY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var pinchStart = 0f
    private var pinchR = 0f
    private var pinchW = 0f
    private var pinchH = 0f

    // ---------------- geometry ----------------

    private fun cx(e: JSONObject) = e.optDouble("x", 0.5).toFloat() * width
    private fun cy(e: JSONObject) = e.optDouble("y", 0.5).toFloat() * height
    private fun rad(e: JSONObject) = e.optDouble("r", 0.05).toFloat() * width
    private fun camRect(e: JSONObject): RectF {
        val hw = e.optDouble("w", 0.4).toFloat() * width / 2f
        val hh = e.optDouble("h", 0.5).toFloat() * height / 2f
        return RectF(cx(e) - hw, cy(e) - hh, cx(e) + hw, cy(e) + hh)
    }
    private fun handle(e: JSONObject): Pair<Float, Float> =
        if (e.optString("t") == "cam") camRect(e).let { it.right to it.bottom }
        else (cx(e) + rad(e) * 0.71f) to (cy(e) + rad(e) * 0.71f)

    fun flash(e: JSONObject) { flashes[e] = SystemClock.uptimeMillis(); animate() }

    fun haptic() { performHapticFeedback(HapticFeedbackConstants.CONFIRM) }

    private fun animate() { postInvalidateOnAnimation() }

    // ---------------- external drag (from the dock) ----------------

    fun dragTo(e: JSONObject, rawX: Float, rawY: Float) {
        val loc = IntArray(2); getLocationOnScreen(loc)
        e.put("x", ((rawX - loc[0]) / width).coerceIn(0f, 1f).toDouble())
        e.put("y", ((rawY - loc[1]) / height).coerceIn(0f, 1f).toDouble())
        invalidate()
    }

    // ---------------- drawing ----------------

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val ordered = els.sortedBy { when (it.optString("t")) { "cam" -> 0; "stick" -> 1; else -> 2 } }
        for (e in ordered) {
            if (e === awaiting) drawPulse(c, e, now)
            when (e.optString("t")) {
                "btn" -> drawBtn(c, e)
                "stick" -> drawStick(c, e)
                "cam" -> drawCam(c, e)
            }
            flashes[e]?.let { t -> drawFlash(c, e, now - t) }
        }
        flashes.entries.removeAll { now - it.value > 500 }
        val s = selected
        if (edit && s != null) {
            val (hx, hy) = handle(s)
            fill.shader = null; fill.color = Theme.CYAN
            c.drawCircle(hx, hy, 11f * d, fill)
            ring.color = Color.WHITE; ring.strokeWidth = 2f * d
            c.drawCircle(hx, hy, 11f * d, ring)
        }
        if (awaiting != null || flashes.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun size(e: JSONObject): Float = if (e.optString("t") == "cam") minOf(camRect(e).width(), camRect(e).height()) / 2f else rad(e)

    private fun drawPulse(c: Canvas, e: JSONObject, now: Long) {
        val base = size(e)
        for (i in 0..1) {
            val ph = ((now + i * 450) % 900) / 900f
            ring.strokeWidth = 3f * d
            ring.color = Color.argb(((1f - ph) * 200).toInt(), 34, 211, 238)
            if (e.optString("t") == "cam") {
                val r = camRect(e); val g = ph * 18f * d
                c.drawRoundRect(RectF(r.left - g, r.top - g, r.right + g, r.bottom + g), 28f * d, 28f * d, ring)
            } else c.drawCircle(cx(e), cy(e), base * (1f + ph * 0.45f), ring)
        }
    }

    private fun drawFlash(c: Canvas, e: JSONObject, age: Long) {
        val a = (1f - age / 500f).coerceIn(0f, 1f)
        val r = size(e) * (1f + (1f - a) * 0.3f)
        fill.shader = RadialGradient(cx(e), cy(e), r * 1.4f, Color.argb((a * 220).toInt(), 52, 211, 153), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawCircle(cx(e), cy(e), r * 1.4f, fill)
        fill.shader = null
    }

    private fun label(e: JSONObject): String = when (e.optString("t")) {
        "btn" -> if (e === awaiting) "PRESS" else Labels.of(e.optString("b"))
        "stick" -> if (e === awaiting) "MOVE STICK" else "MOVE"
        else -> if (e === awaiting) "MOVE STICK" else "LOOK"
    }

    private fun drawBtn(c: Canvas, e: JSONObject) {
        val x = cx(e); val y = cy(e); val r = rad(e)
        val sel = e === selected
        val bob = if (e === awaiting) sin(SystemClock.uptimeMillis() / 160.0).toFloat() * 1.5f * d else 0f
        fill.shader = RadialGradient(x, y - r * 0.35f, r * 1.25f,
            Color.argb(if (edit) 215 else 120, 139, 92, 246), Color.argb(if (edit) 120 else 60, 20, 18, 40), Shader.TileMode.CLAMP)
        c.drawCircle(x, y + bob, r, fill)
        // glossy highlight
        fill.shader = RadialGradient(x - r * 0.3f, y - r * 0.4f + bob, r * 0.7f, Color.argb(if (edit) 90 else 40, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawCircle(x, y + bob, r, fill)
        fill.shader = null
        ring.strokeWidth = (if (sel) 3.5f else 2f) * d
        ring.color = if (sel) Theme.CYAN else Color.argb(220, 255, 255, 255)
        c.drawCircle(x, y + bob, r, ring)
        text.textSize = (r * 0.62f).coerceIn(10f * d, 26f * d)
        if (e === awaiting) text.textSize = (r * 0.38f).coerceIn(9f * d, 14f * d)
        c.drawText(label(e), x, y + bob + text.textSize * 0.36f, text)
    }

    private fun drawStick(c: Canvas, e: JSONObject) {
        val x = cx(e); val y = cy(e); val r = rad(e)
        val sel = e === selected
        fill.shader = RadialGradient(x, y, r, Color.argb(if (edit) 80 else 35, 34, 211, 238), Color.argb(0, 34, 211, 238), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, fill)
        ring.strokeWidth = (if (sel) 3.5f else 2f) * d
        ring.color = if (sel) Theme.CYAN else Color.argb(200, 34, 211, 238)
        c.drawCircle(x, y, r, ring)
        fill.shader = RadialGradient(x - r * 0.1f, y - r * 0.1f, r * 0.4f, Color.argb(if (edit) 230 else 110, 255, 255, 255), Color.argb(if (edit) 120 else 50, 140, 140, 170), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r * 0.32f, fill); fill.shader = null
        text.textSize = 12f * d
        c.drawText(label(e), x, y + r + 18f * d, text)
        if (e !== awaiting) {
            text.textSize = 10f * d
            c.drawText(Labels.stickName(e.optInt("ax", 0)), x, y + r + 32f * d, text)
        }
    }

    private fun drawCam(c: Canvas, e: JSONObject) {
        val r = camRect(e)
        val sel = e === selected
        fill.shader = null; fill.color = Color.argb(if (edit) 40 else 16, 139, 92, 246)
        c.drawRoundRect(r, 24f * d, 24f * d, fill)
        dash.strokeWidth = (if (sel) 3f else 2f) * d
        dash.color = if (sel) Theme.CYAN else Color.argb(200, 139, 92, 246)
        c.drawRoundRect(r, 24f * d, 24f * d, dash)
        ring.strokeWidth = 2f * d; ring.color = Color.argb(160, 255, 255, 255)
        val x = r.centerX(); val y = r.centerY()
        c.drawCircle(x, y, 14f * d, ring)
        c.drawLine(x - 22f * d, y, x - 8f * d, y, ring); c.drawLine(x + 8f * d, y, x + 22f * d, y, ring)
        c.drawLine(x, y - 22f * d, x, y - 8f * d, ring); c.drawLine(x, y + 8f * d, x, y + 22f * d, ring)
        text.textSize = 12f * d
        c.drawText(label(e), x, y + 44f * d, text)
        if (e !== awaiting) {
            text.textSize = 10f * d
            c.drawText("${Labels.stickName(e.optInt("ax", 3))} · speed ${"%.1f".format(e.optDouble("s", 1.0))}", x, y + 58f * d, text)
        }
    }

    // ---------------- touch ----------------

    private fun hit(e: JSONObject, x: Float, y: Float): Boolean = when (e.optString("t")) {
        "cam" -> camRect(e).contains(x, y)
        else -> hypot(x - cx(e), y - cy(e)) <= rad(e) * 1.15f
    }

    private fun spread(ev: MotionEvent) = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!edit) return false
        val x = ev.x; val y = ev.y
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x; downY = y; downTime = SystemClock.uptimeMillis(); moved = false
                val s = selected
                if (s != null) {
                    val (hx, hy) = handle(s)
                    if (hypot(x - hx, y - hy) < 26f * d) { mode = 2; return true }
                }
                val order = els.sortedBy { when (it.optString("t")) { "cam" -> 0; "stick" -> 1; else -> 2 } }.reversed()
                val h = order.firstOrNull { hit(it, x, y) }
                selected = h
                if (h != null) { mode = 1; offX = x - cx(h); offY = y - cy(h) } else mode = 0
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val s = selected
                if (s != null && ev.pointerCount == 2) {
                    mode = 3; pinchStart = spread(ev)
                    pinchR = s.optDouble("r", 0.05).toFloat()
                    pinchW = s.optDouble("w", 0.4).toFloat(); pinchH = s.optDouble("h", 0.5).toFloat()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val s = selected ?: return true
                if (abs(x - downX) + abs(y - downY) > 10f * d) moved = true
                when (mode) {
                    1 -> {
                        s.put("x", ((x - offX) / width).coerceIn(0f, 1f).toDouble())
                        s.put("y", ((y - offY) / height).coerceIn(0f, 1f).toDouble())
                    }
                    2 -> if (s.optString("t") == "cam") {
                        s.put("w", (2f * abs(x - cx(s)) / width).coerceIn(0.1f, 1f).toDouble())
                        s.put("h", (2f * abs(y - cy(s)) / height).coerceIn(0.1f, 1f).toDouble())
                    } else {
                        s.put("r", (hypot(x - cx(s), y - cy(s)) / 0.71f / width).coerceIn(0.015f, 0.3f).toDouble())
                    }
                    3 -> if (ev.pointerCount >= 2 && pinchStart > 0f) {
                        val k = spread(ev) / pinchStart
                        if (s.optString("t") == "cam") {
                            s.put("w", (pinchW * k).coerceIn(0.1f, 1f).toDouble())
                            s.put("h", (pinchH * k).coerceIn(0.1f, 1f).toDouble())
                        } else s.put("r", (pinchR * k).coerceIn(0.015f, 0.3f).toDouble())
                        moved = true
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> if (mode == 3) mode = 0
            MotionEvent.ACTION_UP -> {
                val s = selected
                if (s != null && !moved && mode == 1 && SystemClock.uptimeMillis() - downTime < 350) onTapElement(s)
                mode = 0
            }
            MotionEvent.ACTION_CANCEL -> mode = 0
        }
        return true
    }
}
