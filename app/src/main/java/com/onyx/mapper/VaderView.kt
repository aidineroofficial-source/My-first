package com.onyx.mapper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import org.json.JSONObject

/** Live drawing of the Vader 5 Pro: sticks move, buttons and triggers light up as you press them. */
class VaderView(ctx: Context) : View(ctx) {
    private val keys = HashSet<Int>()
    private val axes = HashMap<Int, Float>()
    private var centered: Set<Int> = setOf(0, 1, 3, 4)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setCentered(c: Set<Int>) { if (c.isNotEmpty()) centered = c; invalidate() }

    fun update(state: JSONObject) {
        keys.clear(); axes.clear()
        state.optJSONArray("k")?.let { for (i in 0 until it.length()) keys.add(it.getInt(i)) }
        state.optJSONObject("a")?.let { a -> for (k in a.keys()) axes[k.toInt()] = a.getDouble(k).toFloat() }
        invalidate()
    }

    private fun ax(c: Int) = axes[c] ?: 0f
    private fun rightPair(): Pair<Int, Int> {
        val rx = Labels.axisFor("Z", "RX"); val ry = Labels.axisFor("RZ", "RY")
        if (rx != null && ry != null) return rx to ry
        return if (3 in centered && 4 in centered) 3 to 4 else 2 to 5
    }
    private fun k(name: String, def: Int) = keys.contains(Labels.codeFor(name, def))
    private fun trig(left: Boolean): Float {
        val named = if (left) Labels.axisFor("LTRIGGER", "BRAKE") else Labels.axisFor("RTRIGGER", "GAS")
        if (named != null && axes.containsKey(named)) return ax(named)
        val cands = if (left) listOf(10, 2) else listOf(9, 5)
        for (c in cands) if (c !in centered && axes.containsKey(c)) return ax(c)
        return if (k(if (left) "BUTTON_L2" else "BUTTON_R2", if (left) 312 else 313)) 1f else 0f
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val s = minOf(w / 360f, h / 200f)
        c.save()
        c.translate((w - 360f * s) / 2f, (h - 200f * s) / 2f)
        c.scale(s, s)

        // triggers + bumpers
        drawTrigger(c, RectF(58f, 4f, 128f, 22f), trig(true), "LT")
        drawTrigger(c, RectF(232f, 4f, 302f, 22f), trig(false), "RT")
        drawBumper(c, RectF(52f, 26f, 134f, 40f), k("BUTTON_L1", 310), "LB")
        drawBumper(c, RectF(226f, 26f, 308f, 40f), k("BUTTON_R1", 311), "RB")

        // body with grips
        val p = Path().apply {
            moveTo(70f, 44f); lineTo(290f, 44f)
            cubicTo(335f, 44f, 352f, 80f, 356f, 130f)
            cubicTo(360f, 178f, 340f, 198f, 318f, 196f)
            cubicTo(296f, 194f, 284f, 168f, 262f, 150f)
            lineTo(98f, 150f)
            cubicTo(76f, 168f, 64f, 194f, 42f, 196f)
            cubicTo(20f, 198f, 0f, 178f, 4f, 130f)
            cubicTo(8f, 80f, 25f, 44f, 70f, 44f)
            close()
        }
        body.shader = LinearGradient(0f, 44f, 0f, 196f, Color.parseColor("#1D1D2B"), Color.parseColor("#0E0E16"), Shader.TileMode.CLAMP)
        c.drawPath(p, body)
        stroke.color = Color.parseColor("#33334D"); stroke.strokeWidth = 1.5f
        c.drawPath(p, stroke)

        // sticks
        drawStick(c, 92f, 88f, ax(0), ax(1), k("BUTTON_THUMBL", 317))
        val (rx, ry) = rightPair()
        drawStick(c, 232f, 128f, ax(rx), ax(ry), k("BUTTON_THUMBR", 318))

        // d-pad (buttons or hat axes)
        val hx = ax(16); val hy = ax(17)
        drawPad(c, 128f, 128f, up = hy < -0.5f || k("DPAD_UP", 544), down = hy > 0.5f || k("DPAD_DOWN", 545),
            left = hx < -0.5f || k("DPAD_LEFT", 546), right = hx > 0.5f || k("DPAD_RIGHT", 547))

        // face buttons
        drawFace(c, 270f, 104f, "A", k("BUTTON_A", 304), Color.parseColor("#34D399"))
        drawFace(c, 292f, 82f, "B", k("BUTTON_B", 305), Color.parseColor("#F87171"))
        drawFace(c, 248f, 82f, "X", k("BUTTON_X", 307), Color.parseColor("#60A5FA"))
        drawFace(c, 270f, 60f, "Y", k("BUTTON_Y", 308), Color.parseColor("#FBBF24"))

        // view / menu / home
        drawSmall(c, 158f, 74f, k("BUTTON_SELECT", 314))
        drawSmall(c, 202f, 74f, k("BUTTON_START", 315))
        drawSmall(c, 180f, 100f, k("BUTTON_MODE", 316), 8f)

        // back paddles hint (any extra key lights the logo)
        val extra = keys.any { it !in setOf(304, 305, 307, 308, 310, 311, 312, 313, 314, 315, 316, 317, 318, 544, 545, 546, 547) }
        text.textSize = 9f; text.color = if (extra) Theme.CYAN else Color.parseColor("#4B4B66")
        c.drawText("VADER 5 PRO", 180f, 140f, text)
        c.restore()
    }

    private fun drawTrigger(c: Canvas, r: RectF, v: Float, label: String) {
        fill.shader = null; fill.color = Color.parseColor("#1A1A26")
        c.drawRoundRect(r, 8f, 8f, fill)
        if (v > 0.01f) {
            val fr = RectF(r.left, r.top, r.left + r.width() * v.coerceIn(0f, 1f), r.bottom)
            fill.shader = LinearGradient(r.left, 0f, r.right, 0f, Theme.VIOLET, Theme.CYAN, Shader.TileMode.CLAMP)
            c.drawRoundRect(fr, 8f, 8f, fill); fill.shader = null
        }
        text.textSize = 9f; text.color = Theme.TEXT
        c.drawText(label, r.centerX(), r.centerY() + 3f, text)
    }

    private fun drawBumper(c: Canvas, r: RectF, on: Boolean, label: String) {
        fill.shader = null; fill.color = if (on) Theme.VIOLET else Color.parseColor("#1A1A26")
        c.drawRoundRect(r, 7f, 7f, fill)
        text.textSize = 8f; text.color = Theme.TEXT
        c.drawText(label, r.centerX(), r.centerY() + 3f, text)
    }

    private fun drawStick(c: Canvas, cx: Float, cy: Float, x: Float, y: Float, click: Boolean) {
        fill.shader = null; fill.color = Color.parseColor("#0A0A10")
        c.drawCircle(cx, cy, 22f, fill)
        stroke.color = if (click) Theme.CYAN else Color.parseColor("#2C2C44"); stroke.strokeWidth = 2f
        c.drawCircle(cx, cy, 22f, stroke)
        val kx = cx + x * 12f; val ky = cy + y * 12f
        val active = x * x + y * y > 0.02f
        if (active) {
            glow.shader = RadialGradient(kx, ky, 22f, Color.argb(140, 139, 92, 246), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(kx, ky, 22f, glow)
        }
        fill.shader = RadialGradient(kx - 4f, ky - 4f, 16f, Color.parseColor("#3A3A55"), Color.parseColor("#1B1B28"), Shader.TileMode.CLAMP)
        c.drawCircle(kx, ky, 14f, fill); fill.shader = null
        stroke.color = if (active) Theme.VIOLET else Color.parseColor("#44445E")
        c.drawCircle(kx, ky, 14f, stroke)
    }

    private fun drawPad(c: Canvas, cx: Float, cy: Float, up: Boolean, down: Boolean, left: Boolean, right: Boolean) {
        fun seg(r: RectF, on: Boolean) {
            fill.shader = null; fill.color = if (on) Theme.VIOLET else Color.parseColor("#1F1F2E")
            c.drawRoundRect(r, 3f, 3f, fill)
        }
        seg(RectF(cx - 6f, cy - 19f, cx + 6f, cy - 6f), up)
        seg(RectF(cx - 6f, cy + 6f, cx + 6f, cy + 19f), down)
        seg(RectF(cx - 19f, cy - 6f, cx - 6f, cy + 6f), left)
        seg(RectF(cx + 6f, cy - 6f, cx + 19f, cy + 6f), right)
        seg(RectF(cx - 6f, cy - 6f, cx + 6f, cy + 6f), false)
    }

    private fun drawFace(c: Canvas, cx: Float, cy: Float, label: String, on: Boolean, color: Int) {
        if (on) {
            glow.shader = RadialGradient(cx, cy, 20f, color, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, 20f, glow)
        }
        fill.shader = null; fill.color = if (on) color else Color.parseColor("#1F1F2E")
        c.drawCircle(cx, cy, 10f, fill)
        text.textSize = 10f; text.color = if (on) Color.BLACK else color
        c.drawText(label, cx, cy + 3.5f, text)
    }

    private fun drawSmall(c: Canvas, cx: Float, cy: Float, on: Boolean, r: Float = 5f) {
        fill.shader = null; fill.color = if (on) Theme.CYAN else Color.parseColor("#26263A")
        c.drawCircle(cx, cy, r, fill)
    }
}
