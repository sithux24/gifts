package com.sithux24.handcontrol

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.exp
import kotlin.math.hypot

enum class MenuAction(val label: String) {
    HOME("Home"),
    BACK("Back"),
    RECENTS("Recent apps"),
    NOTIFICATIONS("Notifications"),
    QUICK_SETTINGS("Quick settings"),
    SCREENSHOT("Screenshot"),
    VOLUME_UP("Volume +"),
    VOLUME_DOWN("Volume -"),
    MUTE("Mute"),
    PLAY_PAUSE("Play / pause"),
    LOCK("Lock screen"),
    POWER("Power menu"),
    PAUSE("Pause"),
    CLOSE("Close menu")
}

/**
 * Full-screen, touch-transparent overlay. Draws the hand cursor, hold progress,
 * status text and the quick menu. The menu is hit-tested here, so it never
 * depends on injected touches reaching it. The cursor glides toward its target
 * every screen refresh, so it looks smooth even when the camera gives ~20 frames a second.
 */
class OverlayView(context: Context) : View(context) {

    var cursor: CursorState? = null
        set(value) {
            if (value == null) seeded = false
            field = value
        }
    var statusText: String? = null
    var showLabels = true
    var cursorDp = 9
    var menuOpen = false
        set(value) {
            field = value
            hover = null
        }

    private var hover: MenuAction? = null
    private val tileRects = LinkedHashMap<MenuAction, RectF>()
    private val loc = IntArray(2)

    private var seeded = false
    private var dispX = 0f
    private var dispY = 0f
    private var lastDraw = 0L

    private var flashX = 0f
    private var flashY = 0f
    private var flashStart = 0L
    private var flashColor = Color.GREEN

    private val density = resources.displayMetrics.density

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val arcRect = RectF()

    fun flash(x: Float, y: Float, color: Int) {
        flashX = x
        flashY = y
        flashColor = color
        flashStart = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    /** Returns the tile under a screen position, or null. */
    fun tileAt(sx: Float, sy: Float): MenuAction? {
        getLocationOnScreen(loc)
        val x = sx - loc[0]
        val y = sy - loc[1]
        for ((a, r) in tileRects) if (r.contains(x, y)) return a
        return null
    }

    /** Recomputes which menu tile the cursor is over. */
    fun updateHover() {
        val c = cursor
        hover = if (menuOpen && c != null && !c.dim) tileAt(c.x, c.y) else null
    }

    private fun layoutTiles() {
        tileRects.clear()
        val w = width.toFloat()
        val h = height.toFloat()
        val actions = MenuAction.values()
        val cols = 3
        val gap = w * 0.03f
        val tileW = (w * 0.9f - gap * (cols - 1)) / cols
        val tileH = h * 0.07f
        val left = w * 0.05f
        val top = h * 0.17f
        for ((i, a) in actions.withIndex()) {
            val col = i % cols
            val row = i / cols
            val l = left + col * (tileW + gap)
            val t = top + row * (tileH + gap)
            tileRects[a] = RectF(l, t, l + tileW, t + tileH)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutTiles()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)
        if (menuOpen) drawMenu(canvas)
        drawCursor(canvas)
        drawFlash(canvas)
        drawStatus(canvas)
    }

    private fun drawMenu(canvas: Canvas) {
        fill.color = Color.argb(150, 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        text.textSize = width * 0.04f
        for ((a, r) in tileRects) {
            val hot = a == hover
            fill.color = if (hot) Color.argb(240, 41, 182, 246) else Color.argb(220, 40, 44, 52)
            canvas.drawRoundRect(r, 28f, 28f, fill)
            ring.color = if (hot) Color.WHITE else Color.argb(120, 255, 255, 255)
            ring.strokeWidth = if (hot) 6f else 2f
            canvas.drawRoundRect(r, 28f, 28f, ring)
            text.color = Color.WHITE
            canvas.drawText(a.label, r.centerX(), r.centerY() + text.textSize * 0.35f, text)
        }
        text.textSize = width * 0.038f
        canvas.drawText(
            "Point at a tile, then pinch to choose",
            width / 2f, height * 0.17f - width * 0.05f, text
        )
    }

    private fun drawCursor(canvas: Canvas) {
        val c = cursor ?: return
        val now = SystemClock.uptimeMillis()
        if (!seeded) {
            dispX = c.x
            dispY = c.y
            seeded = true
            lastDraw = now
        } else {
            val dt = (now - lastDraw).coerceIn(1L, 50L).toFloat()
            val k = 1f - exp(-dt / 30f)
            dispX += (c.x - dispX) * k
            dispY += (c.y - dispY) * k
            lastDraw = now
        }
        if (hypot(c.x - dispX, c.y - dispY) > 0.6f) postInvalidateOnAnimation()

        val cx = dispX - loc[0]
        val cy = dispY - loc[1]
        val r = cursorDp * density
        val alpha = if (c.dim) 80 else 255
        val color = when (c.mode) {
            CursorMode.POINT -> Color.rgb(41, 182, 246)
            CursorMode.PINCH -> Color.rgb(102, 187, 106)
            CursorMode.DRAG -> Color.rgb(255, 167, 38)
            CursorMode.SCROLL -> Color.rgb(171, 71, 188)
            CursorMode.IDLE -> Color.rgb(200, 200, 200)
        }

        if (c.mode == CursorMode.DRAG) {
            line.color = Color.argb(alpha, 255, 167, 38)
            line.strokeWidth = 2.5f * density
            canvas.drawLine(c.anchorX - loc[0], c.anchorY - loc[1], cx, cy, line)
            fill.color = Color.argb(alpha, 255, 167, 38)
            canvas.drawCircle(c.anchorX - loc[0], c.anchorY - loc[1], r * 0.35f, fill)
        }
        if (c.mode == CursorMode.PINCH) {
            fill.color = Color.argb(110, 102, 187, 106)
            canvas.drawCircle(cx, cy, r, fill)
        }
        ring.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
        ring.strokeWidth = 2f * density
        canvas.drawCircle(cx, cy, r, ring)
        fill.color = Color.argb(alpha, 255, 255, 255)
        canvas.drawCircle(cx, cy, r * 0.25f, fill)

        if (c.progress > 0f) {
            ring.color = Color.argb(alpha, 255, 235, 59)
            ring.strokeWidth = 3f * density
            val rr = r + 5f * density
            arcRect.set(cx - rr, cy - rr, cx + rr, cy + rr)
            canvas.drawArc(arcRect, -90f, 360f * c.progress, false, ring)
        }
        val label = c.label
        if (showLabels && label != null && !c.dim) {
            text.textSize = 13f * density
            val ty = cy + r + 26f * density
            val tw = text.measureText(label)
            fill.color = Color.argb(170, 0, 0, 0)
            canvas.drawRoundRect(
                RectF(cx - tw / 2f - 10f * density, ty - 18f * density, cx + tw / 2f + 10f * density, ty + 7f * density),
                14f * density, 14f * density, fill
            )
            text.color = Color.WHITE
            canvas.drawText(label, cx, ty, text)
        }
    }

    private fun drawFlash(canvas: Canvas) {
        if (flashStart == 0L) return
        val t = SystemClock.uptimeMillis() - flashStart
        if (t > 300L) {
            flashStart = 0L
            return
        }
        val f = t / 300f
        ring.color = Color.argb((255 * (1f - f)).toInt(), Color.red(flashColor), Color.green(flashColor), Color.blue(flashColor))
        ring.strokeWidth = 3f * density
        canvas.drawCircle(flashX - loc[0], flashY - loc[1], cursorDp * density * (1f + 1.8f * f), ring)
        postInvalidateOnAnimation()
    }

    private fun drawStatus(canvas: Canvas) {
        val msg = statusText ?: return
        text.textSize = 15f * density
        val tw = text.measureText(msg)
        val cx = width / 2f
        val cy = height * 0.07f
        fill.color = Color.argb(200, 20, 20, 20)
        canvas.drawRoundRect(
            RectF(cx - tw / 2f - 18f * density, cy - 24f * density, cx + tw / 2f + 18f * density, cy + 12f * density),
            22f * density, 22f * density, fill
        )
        text.color = Color.WHITE
        canvas.drawText(msg, cx, cy, text)
    }
}
