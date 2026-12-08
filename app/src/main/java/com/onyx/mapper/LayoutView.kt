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
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Draws a game layout over the screen. In edit mode you drag elements to move them and drag the
 * round handle to resize. In hint mode it just shows faint labels while you play.
 */
@SuppressLint("ViewConstructor")
class LayoutView(ctx: Context, private val edit: Boolean) : View(ctx) {
    val els = ArrayList<JSONObject>()
    var selected: JSONObject? = null
        set(v) { field = v; onSelect(v); invalidate() }
    var awaiting: JSONObject? = null
        set(v) { field = v; invalidate() }
    var onSelect: (JSONObject?) -> Unit = {}

    private val d = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); color = Color.WHITE
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    private var mode = 0 // 0 none, 1 move, 2 resize
    private var offX = 0f
    private var offY = 0f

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

    override fun onDraw(c: Canvas) {
        for (e in els) when (e.optString("t")) {
            "btn" -> drawBtn(c, e)
            "stick" -> drawStick(c, e)
            "cam" -> drawCam(c, e)
        }
        val s = selected
        if (edit && s != null) {
            val (hx, hy) = handle(s)
            fill.shader = null; fill.color = Theme.CYAN
            c.drawCircle(hx, hy, 11f * d, fill)
            ring.color = Color.WHITE; ring.strokeWidth = 2f * d
            c.drawCircle(hx, hy, 11f * d, ring)
        }
    }

    private fun label(e: JSONObject): String = when (e.optString("t")) {
        "btn" -> if (e === awaiting) "PRESS" else Labels.of(e.optString("b"))
        "stick" -> if (e === awaiting) "MOVE A STICK" else "MOVE"
        else -> if (e === awaiting) "MOVE A STICK" else "LOOK"
    }

    private fun drawBtn(c: Canvas, e: JSONObject) {
        val x = cx(e); val y = cy(e); val r = rad(e)
        val sel = e === selected
        fill.shader = RadialGradient(x, y - r * 0.3f, r * 1.2f,
            Color.argb(if (edit) 200 else 120, 139, 92, 246), Color.argb(if (edit) 110 else 60, 20, 18, 40), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, fill)
        ring.strokeWidth = (if (sel) 3.5f else 2f) * d
        ring.color = if (sel) Theme.CYAN else Color.argb(220, 255, 255, 255)
        c.drawCircle(x, y, r, ring)
        text.textSize = (r * 0.62f).coerceIn(10f * d, 26f * d)
        if (e === awaiting) text.textSize = 11f * d
        c.drawText(label(e), x, y + text.textSize * 0.36f, text)
    }

    private fun drawStick(c: Canvas, e: JSONObject) {
        val x = cx(e); val y = cy(e); val r = rad(e)
        val sel = e === selected
        fill.shader = RadialGradient(x, y, r, Color.argb(if (edit) 70 else 35, 34, 211, 238), Color.argb(0, 34, 211, 238), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, fill)
        ring.strokeWidth = (if (sel) 3.5f else 2f) * d
        ring.color = if (sel) Theme.CYAN else Color.argb(200, 34, 211, 238)
        c.drawCircle(x, y, r, ring)
        fill.shader = null; fill.color = Color.argb(if (edit) 170 else 90, 255, 255, 255)
        c.drawCircle(x, y, r * 0.32f, fill)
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
        fill.shader = null; fill.color = Color.argb(if (edit) 40 else 18, 139, 92, 246)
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

    private fun hit(e: JSONObject, x: Float, y: Float): Boolean = when (e.optString("t")) {
        "cam" -> camRect(e).contains(x, y)
        else -> hypot(x - cx(e), y - cy(e)) <= rad(e) * 1.1f
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!edit) return false
        val x = ev.x; val y = ev.y
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val s = selected
                if (s != null) {
                    val (hx, hy) = handle(s)
                    if (hypot(x - hx, y - hy) < 26f * d) { mode = 2; return true }
                }
                // Buttons are on top of joysticks, which are on top of the camera area.
                val order = els.sortedBy { when (it.optString("t")) { "cam" -> 0; "stick" -> 1; else -> 2 } }.reversed()
                val h = order.firstOrNull { hit(it, x, y) }
                selected = h
                if (h != null) { mode = 1; offX = x - cx(h); offY = y - cy(h) } else mode = 0
            }
            MotionEvent.ACTION_MOVE -> {
                val s = selected ?: return true
                if (mode == 1) {
                    s.put("x", ((x - offX) / width).coerceIn(0f, 1f).toDouble())
                    s.put("y", ((y - offY) / height).coerceIn(0f, 1f).toDouble())
                } else if (mode == 2) {
                    if (s.optString("t") == "cam") {
                        s.put("w", (2f * abs(x - cx(s)) / width).coerceIn(0.1f, 1f).toDouble())
                        s.put("h", (2f * abs(y - cy(s)) / height).coerceIn(0.1f, 1f).toDouble())
                    } else {
                        s.put("r", (hypot(x - cx(s), y - cy(s)) / 0.71f / width).coerceIn(0.015f, 0.3f).toDouble())
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> mode = 0
        }
        return true
    }
}
