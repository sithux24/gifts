package com.sithux24.handcontrol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Close mode: the hand is 3-4 cm from the camera, so there is nothing to "see", only light and dark.
 *  - Pass a hand up / down / left / right over the camera: swipe that way.
 *  - Cover the camera for 1 second and lift: tap the middle of the screen.
 *  - Cover the camera for 2 seconds: Back.
 * Input is a tiny upright, mirrored brightness grid (values 0..255).
 */
class CloseModeDetector(private val sinkProvider: () -> ControlSink?) {

    private class P(val t: Long, val x: Float, val y: Float)

    private val trail = java.util.ArrayDeque<P>()
    private var baseline = -1f
    private var coveredSince = 0L
    private var backFired = false
    private var rearmAt = 0L

    fun reset() {
        trail.clear()
        baseline = -1f
        coveredSince = 0L
        backFired = false
        rearmAt = 0L
        sinkProvider()?.hideCursor()
    }

    fun onLuma(l: IntArray, w: Int, h: Int, now: Long) {
        val s = sinkProvider() ?: return
        if (s.isPaused()) return
        val sw = s.screenWidth().toFloat()
        val sh = s.screenHeight().toFloat()
        if (sw <= 0f || sh <= 0f) return

        var sum = 0L
        for (v in l) sum += v
        val mean = sum.toFloat() / l.size
        if (baseline < 0f) baseline = mean

        val thr = max(18f, baseline * 0.45f)
        var dark = 0
        var sx = 0f
        var sy = 0f
        for (i in l.indices) {
            if (l[i] < thr) {
                dark++
                sx += (i % w).toFloat()
                sy += (i / w).toFloat()
            }
        }
        val frac = dark.toFloat() / l.size

        // Learn the normal brightness only while the view is mostly clear.
        if (frac < 0.2f) baseline = baseline * 0.97f + mean * 0.03f

        val covered = if (coveredSince != 0L) frac > 0.6f else frac > 0.85f

        if (covered) {
            if (coveredSince == 0L) {
                coveredSince = now
                backFired = false
                trail.clear()
            }
            val dur = now - coveredSince
            if (!backFired && dur >= 2000L) {
                backFired = true
                s.perform(MenuAction.BACK)
            }
            val prog = if (backFired) 0f else min(1f, dur / 2000f)
            val label = when {
                backFired -> null
                dur < 1000L -> "Keep covering"
                else -> "Lift = tap, hold = back"
            }
            s.cursor(CursorState(sw / 2f, sh / 2f, CursorMode.IDLE, prog, label))
            return
        }

        if (coveredSince != 0L) {
            val dur = now - coveredSince
            coveredSince = 0L
            s.hideCursor()
            if (!backFired && dur >= 1000L) s.tap(sw / 2f, sh / 2f)
            rearmAt = now + 700L
            trail.clear()
            return
        }

        if (now < rearmAt) return

        if (dark >= 4 && frac in 0.05f..0.8f) {
            val cx = sx / dark / (w - 1)
            val cy = sy / dark / (h - 1)
            trail.addLast(P(now, cx, cy))
            while (trail.size > 1 && now - trail.peekFirst()!!.t > 600L) trail.pollFirst()
            if (trail.size >= 3) {
                val first = trail.peekFirst()!!
                val dx = cx - first.x
                val dy = cy - first.y
                if (max(abs(dx), abs(dy)) > 0.42f) {
                    rearmAt = now + 800L
                    trail.clear()
                    val horizontal = abs(dx) >= abs(dy)
                    val len = if (horizontal) sw * 0.45f else sh * 0.30f
                    val mx = sw / 2f
                    val my = sh / 2f
                    if (horizontal) {
                        val sign = if (dx > 0f) 1f else -1f
                        s.swipe(mx - sign * len / 2f, my, mx + sign * len / 2f, my, 220L)
                    } else {
                        val sign = if (dy > 0f) 1f else -1f
                        s.swipe(mx, my - sign * len / 2f, mx, my + sign * len / 2f, 220L)
                    }
                }
            }
        } else if (frac < 0.03f) {
            trail.clear()
        }
    }
}
