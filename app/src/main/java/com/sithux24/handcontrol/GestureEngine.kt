package com.sithux24.handcontrol

import android.content.Context
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** One tracked hand. nx/ny are 0..1 in the upright, mirrored camera frame. aspect = width / height. */
class Hand(val nx: FloatArray, val ny: FloatArray, val aspect: Float)

enum class Pose { NONE, POINT, PINCH, TWO, PALM, FIST, THUMB_UP, THUMB_DOWN, OTHER }

enum class CursorMode { IDLE, POINT, PINCH, DRAG, SCROLL }

data class CursorState(
    val x: Float,
    val y: Float,
    val mode: CursorMode,
    val progress: Float = 0f,
    val label: String? = null,
    val anchorX: Float = 0f,
    val anchorY: Float = 0f,
    val dim: Boolean = false
)

/** Everything the engine needs from the phone side. Implemented by HandControlService. */
interface ControlSink {
    fun screenWidth(): Int
    fun screenHeight(): Int
    fun cursor(state: CursorState)
    fun hideCursor()
    fun tap(x: Float, y: Float)
    fun longPress(x: Float, y: Float)
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long)
    fun isGestureBusy(): Boolean
    fun menuVisible(): Boolean
    fun toggleMenu()
    fun menuTap(x: Float, y: Float)
    fun home()
    fun back()
    fun isRinging(): Boolean
    fun answerCall()
    fun declineCall()
    fun isPaused(): Boolean
    fun setPaused(paused: Boolean)
}

/**
 * Turns hand landmarks into phone actions.
 *
 *  Point (index finger only)      move the cursor
 *  Pinch (thumb + index) quick    tap where you pinched
 *  Pinch, hold still              long press
 *  Pinch, move, release           swipe from pinch point to release point
 *  Two fingers up                 scroll: hand above start = page up/down continuously
 *  Open palm, hold                open / close the quick menu
 *  Thumb up, hold                 Home (or answer a ringing call)
 *  Thumb down, hold               Back (or decline a ringing call)
 *  Fist                           rest, does nothing
 */
class GestureEngine(context: Context, private val sinkProvider: () -> ControlSink?) {

    private val ctx = context.applicationContext
    private val fx = OneEuroFilter(1.0, 0.012)
    private val fy = OneEuroFilter(1.0, 0.012)

    private class Sample(val t: Long, val x: Float, val y: Float)

    private val history = java.util.ArrayDeque<Sample>()

    private var curX = 0f
    private var curY = 0f
    private var hasPos = false
    private var handY = 0f

    private var pose = Pose.NONE
    private var cand = Pose.NONE
    private var candSince = 0L
    private var pinchRaw = false
    private var lastSeen = 0L

    // pinch
    private var pinchStart = 0L
    private var anchorX = 0f
    private var anchorY = 0f
    private var dragging = false
    private var longFired = false

    // scroll
    private var scrollRef = 0f
    private var lastScroll = 0L

    // hold gestures
    private var holdPose = Pose.NONE
    private var holdStart = 0L
    private var holdFired = false
    private var cooldownUntil = 0L

    fun onFrame(hand: Hand?, now: Long) {
        val s = sinkProvider() ?: return
        if (hand == null) {
            handleLost(s, now)
            return
        }
        val cfg = Prefs.load(ctx)
        val px = FloatArray(21) { hand.nx[it] * hand.aspect }
        val py = hand.ny
        val hs = dist(px, py, 0, 9)
        if (hs < 0.03f) {
            handleLost(s, now)
            return
        }
        val w = s.screenWidth().toFloat()
        val h = s.screenHeight().toFloat()
        if (w <= 0f || h <= 0f) return

        lastSeen = now
        handY = (hand.ny[8] + hand.ny[12]) / 2f

        // Map index fingertip to the screen using a central part of the camera view.
        val region = 0.72f - 0.42f * cfg.speed / 100f
        val tx = (((hand.nx[8] - 0.5f) / region + 0.5f).coerceIn(0f, 1f)) * w
        val ty = (((hand.ny[8] - 0.45f) / (region * 0.9f) + 0.5f).coerceIn(0f, 1f)) * h
        val minCut = 3.0 - 2.6 * cfg.smoothing / 100.0
        fx.setParams(minCut, 0.012)
        fy.setParams(minCut, 0.012)
        val tSec = now / 1000.0
        val sx = fx.filter(tx.toDouble(), tSec).toFloat()
        val sy = fy.filter(ty.toDouble(), tSec).toFloat()
        if (!hasPos) {
            curX = sx
            curY = sy
            hasPos = true
        }
        history.addLast(Sample(now, sx, sy))
        while (history.size > 1 && now - history.peekFirst()!!.t > 700L) history.pollFirst()

        // Pose with a short stability window to avoid flicker.
        val raw = classify(px, py, hs)
        if (raw != cand) {
            cand = raw
            candSince = now
        }
        if (cand != pose && now - candSince >= STABLE_MS) {
            val old = pose
            pose = cand
            onPoseChange(s, old, now, w)
        }

        // Paused: only the "open palm" resume gesture is listened to.
        if (s.isPaused()) {
            val hold = holdStep(s, now, cfg)
            if (hold.first > 0f) {
                s.cursor(CursorState(w / 2f, h / 2f, CursorMode.IDLE, hold.first, hold.second))
            } else {
                s.hideCursor()
            }
            return
        }

        val hold = holdStep(s, now, cfg)
        when (pose) {
            Pose.POINT -> {
                curX = sx
                curY = sy
                s.cursor(CursorState(curX, curY, CursorMode.POINT, 0f, "Move"))
            }
            Pose.PINCH -> pinchUpdate(s, now, sx, sy, w)
            Pose.TWO -> scrollUpdate(s, now, cfg, w, h)
            else -> {
                val label = hold.second ?: when (pose) {
                    Pose.FIST -> "Rest"
                    else -> null
                }
                s.cursor(CursorState(curX, curY, CursorMode.IDLE, hold.first, label))
            }
        }
    }

    fun reset() {
        pose = Pose.NONE
        cand = Pose.NONE
        holdPose = Pose.NONE
        lastSeen = 0L
        hasPos = false
        history.clear()
        fx.reset()
        fy.reset()
    }

    // ---------------------------------------------------------------- pose

    private fun classify(px: FloatArray, py: FloatArray, hs: Float): Pose {
        fun ext(tip: Int, pip: Int) = dist(px, py, tip, 0) - dist(px, py, pip, 0) > 0.18f * hs

        val idx = ext(8, 6)
        val mid = ext(12, 10)
        val ring = ext(16, 14)
        val pnk = ext(20, 18)
        val thumbOut = dist(px, py, 4, 5) > 0.7f * hs

        // Pinch with hysteresis. The index must not be tucked into a fist.
        val pr = dist(px, py, 4, 8) / hs
        val indexNotCurled = dist(px, py, 8, 0) > 1.15f * hs
        val pinch = (if (pinchRaw) pr < 0.45f else pr < 0.30f) && indexNotCurled
        pinchRaw = pinch
        if (pinch) return Pose.PINCH

        if (idx && !mid && !ring && !pnk) return Pose.POINT
        if (idx && mid && !ring && !pnk) return Pose.TWO
        if (idx && mid && ring && pnk) return Pose.PALM
        if (!idx && !mid && !ring && !pnk) {
            if (thumbOut) {
                val vy = (py[0] - py[4]) / hs   // image y grows downward
                if (vy > 0.6f) return Pose.THUMB_UP
                if (vy < -0.6f) return Pose.THUMB_DOWN
            }
            return Pose.FIST
        }
        return Pose.OTHER
    }

    private fun dist(px: FloatArray, py: FloatArray, a: Int, b: Int): Float =
        hypot(px[a] - px[b], py[a] - py[b])

    private fun onPoseChange(s: ControlSink, old: Pose, now: Long, w: Float) {
        if (old == Pose.PINCH) pinchEnd(s, now, w)
        if (pose == Pose.PINCH) pinchBegin(now)
        if (pose == Pose.TWO) {
            scrollRef = handY
            lastScroll = now
        }
    }

    // ---------------------------------------------------------------- pinch

    private fun positionAt(t: Long): Pair<Float, Float> {
        var found: Sample? = null
        val iter = history.descendingIterator()
        while (iter.hasNext()) {
            val sm = iter.next()
            found = sm
            if (sm.t <= t) break
        }
        return if (found != null) Pair(found.x, found.y) else Pair(curX, curY)
    }

    private fun pinchBegin(now: Long) {
        pinchStart = now
        dragging = false
        longFired = false
        // Use where the fingertip was just before the pinch, so closing the fingers does not shift the tap.
        val p = positionAt(now - ANCHOR_LAG_MS)
        anchorX = p.first
        anchorY = p.second
    }

    private fun pinchUpdate(s: ControlSink, now: Long, sx: Float, sy: Float, w: Float) {
        curX = sx
        curY = sy
        val menu = s.menuVisible()
        if (!dragging && !longFired && !menu) {
            val d = hypot(curX - anchorX, curY - anchorY)
            if (d > 0.06f * w) {
                dragging = true
            } else if (now - pinchStart > LONG_PRESS_MS) {
                longFired = true
                s.longPress(anchorX, anchorY)
            }
        }
        if (dragging) {
            s.cursor(CursorState(curX, curY, CursorMode.DRAG, 0f, "Swipe", anchorX, anchorY))
        } else {
            val prog = if (longFired || menu) 0f
            else ((now - pinchStart).toFloat() / LONG_PRESS_MS).coerceIn(0f, 1f)
            s.cursor(CursorState(anchorX, anchorY, CursorMode.PINCH, prog, if (longFired) "Long press" else "Click"))
        }
    }

    private fun pinchEnd(s: ControlSink, now: Long, w: Float) {
        if (s.menuVisible()) {
            if (!longFired) s.menuTap(anchorX, anchorY)
            return
        }
        when {
            dragging -> {
                val d = hypot(curX - anchorX, curY - anchorY)
                val dur = (d / 3f).toLong().coerceIn(120L, 450L)
                s.swipe(anchorX, anchorY, curX, curY, dur)
            }
            longFired -> Unit
            else -> s.tap(anchorX, anchorY)
        }
        dragging = false
    }

    // ---------------------------------------------------------------- scroll

    private fun scrollUpdate(s: ControlSink, now: Long, cfg: Cfg, w: Float, h: Float) {
        val dy = handY - scrollRef          // negative = hand moved up
        val dead = 0.08f
        val mag = abs(dy)
        var label = "Scroll"
        if (mag > dead) {
            val handUp = dy < 0f
            val contentUp = handUp != cfg.invertScroll    // finger swipes up -> reveals content below
            label = if (contentUp) "Scroll down" else "Scroll up"
            val interval = (420f - 220f * min(1f, (mag - dead) / 0.15f)).toLong()
            if (now - lastScroll > interval && !s.isGestureBusy()) {
                val len = 0.30f * h
                val cx = curX.coerceIn(0.1f * w, 0.9f * w)
                val cy = h / 2f
                if (contentUp) s.swipe(cx, cy + len / 2f, cx, cy - len / 2f, 280L)
                else s.swipe(cx, cy - len / 2f, cx, cy + len / 2f, 280L)
                lastScroll = now
            }
        }
        s.cursor(CursorState(curX, curY, CursorMode.SCROLL, 0f, label))
    }

    // ---------------------------------------------------------------- hold gestures

    private fun holdNeeded(s: ControlSink, cfg: Cfg): Long {
        if (s.isPaused()) return if (pose == Pose.PALM) cfg.holdMs * 3L / 2L else 0L
        return when (pose) {
            Pose.PALM, Pose.THUMB_UP, Pose.THUMB_DOWN -> cfg.holdMs.toLong()
            else -> 0L
        }
    }

    private fun holdLabel(s: ControlSink): String? = when (pose) {
        Pose.PALM -> if (s.isPaused()) "Resume" else if (s.menuVisible()) "Close menu" else "Menu"
        Pose.THUMB_UP -> if (s.isRinging()) "Answer" else "Home"
        Pose.THUMB_DOWN -> if (s.isRinging()) "Decline" else "Back"
        else -> null
    }

    private fun holdStep(s: ControlSink, now: Long, cfg: Cfg): Pair<Float, String?> {
        val need = holdNeeded(s, cfg)
        if (need <= 0L) {
            holdPose = Pose.NONE
            return Pair(0f, null)
        }
        if (holdPose != pose) {
            holdPose = pose
            holdStart = now
            holdFired = false
        }
        if (now < cooldownUntil) {
            holdStart = now
            return Pair(0f, null)
        }
        if (holdFired) return Pair(0f, null)
        val p = ((now - holdStart).toFloat() / need).coerceIn(0f, 1f)
        if (p >= 1f) {
            holdFired = true
            cooldownUntil = now + COOLDOWN_MS
            fireHold(s)
            return Pair(0f, null)
        }
        return Pair(p, holdLabel(s))
    }

    private fun fireHold(s: ControlSink) {
        when {
            s.isPaused() -> s.setPaused(false)
            pose == Pose.PALM -> s.toggleMenu()
            pose == Pose.THUMB_UP -> if (s.isRinging()) s.answerCall() else s.home()
            pose == Pose.THUMB_DOWN -> if (s.isRinging()) s.declineCall() else s.back()
        }
    }

    // ---------------------------------------------------------------- hand lost

    private fun handleLost(s: ControlSink, now: Long) {
        if (lastSeen == 0L) return
        val gap = now - lastSeen
        if (gap < 350L) return
        pose = Pose.NONE
        cand = Pose.NONE
        holdPose = Pose.NONE
        pinchRaw = false
        dragging = false
        history.clear()
        fx.reset()
        fy.reset()
        if (s.isPaused() || gap > 2500L || !hasPos) {
            s.hideCursor()
        } else {
            s.cursor(CursorState(curX, curY, CursorMode.IDLE, 0f, null, 0f, 0f, true))
        }
    }

    companion object {
        private const val STABLE_MS = 70L
        private const val ANCHOR_LAG_MS = 180L
        private const val LONG_PRESS_MS = 650L
        private const val COOLDOWN_MS = 900L
    }
}
